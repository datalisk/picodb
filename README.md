# PicoDB

A minimal, durable, append-only embedded document store for Kotlin/JVM.

## Overview

PicoDB is designed as a simple, predictable, and maintainable local database for desktop applications. It provides a
CRUD-focused API for storing Kotlin data classes as JSON documents in an append-only log.

### Key Features & Design Philosophy

PicoDB is built on a few core principles that define its behavior and suitability for various tasks:

- **Simplicity**: The codebase is very small and readable, prioritizing long-term maintainability
  over complex features.
- **Predictability**: No complex query optimizer or background magic. Performance is consistent and easy to reason
  about.
- **Durability**: Data safety is prioritized via immediate `fsync` after every write operation to the append-only log.
- **In-Memory Indexing**: Fast primary and secondary lookups use memory-resident indices.
- **Startup-Driven**: Indices are rebuilt from the log at startup. While this makes startup time proportional to the
  number of records, it drastically simplifies index management and eliminates complex on-disk index maintenance.
- **Document-Oriented**: Works directly with Kotlin `data class` entities via `kotlinx.serialization`.
- **Compaction**: Support for cleaning up old records by rewriting the current state into a fresh log file.

## Constraints & Limitations

- **What PicoDB is NOT**:
    - **No Transactions**: Operations are atomic at the record level, but there is no multi-record ACID transaction
      support.
    - **No Dynamic Query Engine**: Queries must be supported by pre-defined, fixed indices.
    - **Not a Full DB Engine**: No SQL, no server-client architecture.
- **Single-Process**: Only one process can access the database file at a time.
- **Memory Bound**: Since indices are in-memory, the total number of unique entities should fit in RAM.
- **Startup Performance**: Not a primary goal. Rebuilding indices on startup is an intentional trade-off for
  architectural simplicity.
- **Append-Only**: Deletes are tombstone records. The file only grows until manual compaction is triggered.

## Core Components

### 1. Storage (`picodb.storage`)

The source of truth is a single **NDJSON (Newline-Delimited JSON)** file per entity type. Each line represents a `PUT`or
`DELETE` operation.

- **Durability**: Guaranteed via fsync after writes.
- **Compaction**: Older records for the same ID are removed during a compaction process, keeping the log size
  manageable.
- See `AppendOnlyStorage.kt` for the low-level I/O implementation.

### 2. Repository (`picodb.BaseRepository`)

Provides a high-level CRUD API (`put`, `findById`, `delete`, `scan`).

- **Initialization**: `open()` reads the log to build the primary index and initializes any defined secondary
  indices. Subclasses have a private constructor and a `suspend` factory that calls `open()`.
- **Extensibility**: Users implement their own repositories by extending `BaseRepository`.
- **Concurrency**: Safe for concurrent use from coroutines. Writes are serialized, file reads run on
  `Dispatchers.IO`. Indices are thread-safe and queried without locking; they are updated one after another, so a
  reader can see a write applied to one index but not yet to another.

### 3. Indexing (`picodb.index`)

Indices are kept entirely in memory for maximum performance and simplicity.

- **Primary Index**: A mandatory `String -> Offset` mapping for fast ID-based lookups.
- **Secondary Indices**: Optional indices for querying by other fields:
    - `HashIndex`: For exact matches (O(1)).
    - `SortedIndex`: For range queries (O(log N)).
    - `StringSortedIndex`: Specialized for efficient prefix searches (e.g., `startsWith("App")`).
    - `LatestByDateIndex`: For efficient retrieval of the latest (most recent) entity by a key.
- **Custom indices** must be thread-safe: queries run concurrently with `onPut`/`onDelete`.

## Usage Example

```kotlin
@Serializable
data class User(override val id: String, val email: String, val age: Int) : Entity

class UserRepository private constructor(storage: AppendOnlyStorage) : BaseRepository<User>(
    storage = storage,
    serializer = User.serializer(),
    secondaryIndices = listOf(
        HashIndex { it.email },
        SortedIndex { it.age }
    )
) {
    companion object {
        suspend fun open(dirPath: Path): UserRepository =
            UserRepository(AppendOnlyStorage.open(dirPath, "User")).also { it.open() }
    }
}

// Usage
val repo = UserRepository.open(dirPath)
repo.put(User("1", "alice@example.com", 30))
val user = repo.findById("1")
```

## Advanced: Temporal Indices with LatestByDateIndex

When working with versioned data in an append-only log, you often need to retrieve the latest version of an entity by a key (e.g., latest stock data for a ticker). Rather than fetching all versions and sorting in-memory, use `LatestByDateIndex` for O(1) lookups:

```kotlin
@Serializable
data class MarketData(
    override val id: String,
    val ticker: String,
    val price: Double,
    @Serializable(with = InstantSerializer::class)
    val timestamp: Instant
) : Entity

class MarketDataRepository private constructor(storage: AppendOnlyStorage) : BaseRepository<MarketData>(
    storage = storage,
    serializer = MarketData.serializer(),
    secondaryIndices = listOf(
        LatestByDateIndex(
            keyExtractor = { it.ticker },
            dateExtractor = { it.timestamp }
        )
    )
) {
    suspend fun findLatestForTicker(ticker: String): MarketData? {
        val latestId = (secondaryIndices[0] as LatestByDateIndex).findLatest(ticker) ?: return null
        return findById(latestId)
    }

    companion object {
        suspend fun open(dirPath: Path): MarketDataRepository =
            MarketDataRepository(AppendOnlyStorage.open(dirPath, "MarketData")).also { it.open() }
    }
}
```

This approach:
- Maintains only one entity ID per key (the latest by timestamp)
- Returns results in O(1) time without loading all historical versions
- Simplifies temporal queries for versioned data

## Open Issues

### Correctness

- **Cancellation between append and index update**: `appendBatch` runs in `withContext(Dispatchers.IO)`, which
  throws `CancellationException` on return if the caller was cancelled meanwhile. `putAll`/`deleteAll` then skip
  the index update for records already on disk: until restart, a put entity is not found or a deleted one still is.
  Run append + index update in `withContext(NonCancellable)` inside `writeMutex`.
- **Failed append leaves a partial line**: an exception during `ch.write` (e.g. disk full) leaves a partial line with
  the channel positioned after it. The next append is glued onto it; on the next open it is a malformed line in the
  middle and the read fails. On failure, truncate to the batch start offset and close the channel.
- **Compaction on startup**: `compact()` invalidates the offsets held by the repository's indices and readers don't
  lock, so it must run before the indices are built. Count total vs. live records while building the primary index,
  compact above a dead ratio, then build the indices from the compacted file. Copy live lines as raw bytes at the
  primary index offsets instead of collecting all records as `JsonElement`. Replace main → backup → temp moves (a
  failure in between leaves no main file, the next start creates an empty store) by copy/hard link to backup, then
  `ATOMIC_MOVE` temp over main. Until then `compact()` is public and unsafe on an open repository; it also does
  blocking IO on the caller's dispatcher.
- **`close()` is not coordinated**: `channel` is accessed outside the mutex, and `getChannel()` silently reopens the
  file after `close()`, so a closed storage still accepts writes.
- **Stale secondary key**: `onPut` for an existing id doesn't remove its old secondary key.

### Performance

- **Read path**: `readLineAt` creates a new buffered reader per record, in the sequential case also re-reading ~8 KB
  per line (100k records ≈ 800 MB through the page cache). `open()` reads the whole log twice and decodes every
  record, dead ones included, both times. One byte-level line reader tracking offsets, for both the sequential scan
  and positional reads.
- Optional, if measurements of the read path show it matters: skip entity decoding at startup for indices whose key
  can be derived from the id.
- `putAll` encodes JSON while holding `writeMutex`; encode before taking the lock.

### API

- `keys()` accessor on `SortedIndex` (e.g. list all directories).
- Clearing a repository by replacing the file with an empty one instead of writing a tombstone per id.

### Persistence format

The format is the expensive part to change after shipping. Keep JSON (NDJSON, `\n` terminated). Before the first
release:

- Readers ignore unknown fields in header and records (`ignoreUnknownKeys`). Additive changes (checksum, batch
  marker for atomic `putAll`) then need no version bump and stay readable by older versions.
- Specify the field order `op`, `id`, `data` (already what kotlinx.serialization writes), so the startup scan can
  extract `op` and `id` without parsing `data`.

Non-additive changes bump `logVersion`. Startup compaction rewrites the file anyway, so it doubles as the migration
(read old, write new); only a downgrade can't read the new file.

### Code and tests

- `SortedIndex` KDoc justifies `@Synchronized` with `ConcurrentSkipListMap.compute`, which isn't used. The actual
  reason is the check-then-act in `onDelete` (remove an emptied key set) racing with `onPut` adding to that set.
- No tests for concurrent writes/reads and cancellation.

## Contributing

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/), e.g.
`feat(index): add prefix search to StringSortedIndex` or `build: update to Kotlin 2.4.21`.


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

- **Initialization**: At startup, the repository reads the log to build the primary index and initializes any defined
  secondary indices.
- **Extensibility**: Users implement their own repositories by extending `BaseRepository`.

### 3. Indexing (`picodb.index`)

Indices are kept entirely in memory for maximum performance and simplicity.

- **Primary Index**: A mandatory `String -> Offset` mapping for fast ID-based lookups.
- **Secondary Indices**: Optional indices for querying by other fields:
    - `HashIndex`: For exact matches (O(1)).
    - `SortedIndex`: For range queries (O(log N)).
    - `StringSortedIndex`: Specialized for efficient prefix searches (e.g., `startsWith("App")`).
    - `LatestByDateIndex`: For efficient retrieval of the latest (most recent) entity by a key.

## Usage Example

```kotlin
@Serializable
data class User(override val id: String, val email: String, val age: Int) : Entity

class UserRepository(storage: AppendOnlyStorage) : BaseRepository<User>(
    storage = storage,
    serializer = User.serializer(),
    secondaryIndices = listOf(
        HashIndex { it.email },
        SortedIndex { it.age }
    )
)

// Usage
val repo = UserRepository(storage)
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

class MarketDataRepository(storage: AppendOnlyStorage) : BaseRepository<MarketData>(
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
}
```

This approach:
- Maintains only one entity ID per key (the latest by timestamp)
- Returns results in O(1) time without loading all historical versions
- Simplifies temporal queries for versioned data

## Contributing

Commit messages follow [Conventional Commits](https://www.conventionalcommits.org/en/v1.0.0/), e.g.
`feat(index): add prefix search to StringSortedIndex` or `build: update to Kotlin 2.4.21`.

## TODOs

- concurrency: race condition in putAll between append and index updates?


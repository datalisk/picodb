I'm creating a Kotlin/JVM desktop application and need a local embedded database.
A minimal, durable, append-only embedded document store that remains simple, predictable, and maintainable long-term
without evolving into a full database engine.

What I need:

* Very basic ORM-style usage (work directly with Kotlin data classes via kotlinx.serialization)
* Document-oriented storage (store full entities as-is, no foreign keys, no joins)
* CRUD-focused API
* No transactions, but strong durability (fsync after each write)
* Storage
    * Append-only log events (JSON per line / NDJSON)
    * compaction process (rewrite live documents to new log file)
    * compaction triggered 24h after log creation
* Queries:
    * Full scan
    * No query DSL, No dynamic query planner
* Indexes
    * Indexes are defined as part of the entity class, and rebuilt at startup (application is long-running)
    * Simple in-memory hashmap index (key → file offset)
    * Advanced index with sorting where needed
* Single-process access only
* Lightweight, low memory footprint
* Runtime performance is not important

## Storage Format

Storage is a single append-only log file per entity type.

Format: **NDJSON (newline-delimited JSON)**
The first line contains the schema metadata (version & entity class name).
Each line is one complete log record.
The log is the source of truth.

Each line represents a single operation:

```
{
  "op": "PUT" | "DELETE",
  "id": "string",
  "data": { ... }   // only for PUT
}
```

Fields:

* `op` — operation type
* `id` — primary identifier (string)
* `data` — full serialized entity (for PUT only)

Rules:

* Entities are stored in full (no partial updates).
* DELETE writes a tombstone record (no physical removal).
* The last record for an `id` defines the current state.
* UTF-8
* One JSON object per line
* Each record ends with `\n`
* No pretty printing
* Serialization uses `kotlinx.serialization`.

implement

- indexes
- real app entities e.g. SecurityQuoteRepository (for e.g. stocks,...) with (ISIN, ticker symbol, exchange, quote)
  add tests for all of these

## Index Strategy

### VB Data set

The application currently stores:

SELECT count(full_path) FROM FILE_STATE;
17763

SELECT COUNT(DISTINCT directory) FROM FILE_STATE;
1414

SELECT COUNT(id) FROM METADATA;
32246

FileState must be queried by full_path and with a directory like "$dirPath/%" style query.
METADATA is only queried by ID (a 32 character string).

### Index types

1. Primary index
    - HashMap<String, Long>
    - Maps primary key → file offset
    - Stores full string keys (no hashing)

2. Secondary equality index
    - HashMap<String, MutableList<Long>>
    - Stores full string keys

3. Prefix / ordered index (for directory-like queries)
    - TreeMap<String, MutableList<Long>>
    - Enables prefix range scans via subMap()

How to version the on-disk format for future evolution?



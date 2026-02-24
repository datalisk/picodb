package picodb.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import kotlin.io.path.*

/**
 * Persistent NDJSON storage for entities.
 *
 * ### Crash Safety
 * - **Append-only**: All operations (PUT, DELETE) are appended to the end of the storage.
 * - **Durability**: Every record or batch is followed by an explicit `fsync` (`channel.force(true)`).
 * - **Last-write-wins**: The final state of an entity is determined by its last occurrence in the storage.
 * - **Compaction**: Uses a write-ahead temp file and atomic moves to ensure consistency.
 * - **Corruption**: If a malformed line is encountered, the reader logs a warning and stops.
 */
class AppendOnlyStorage(
    private val dirPath: Path,
    private val entityClassName: String,
) : Closeable {
    companion object {
        private const val LOG_FORMAT_VERSION = 0
        private val CHARSET = StandardCharsets.UTF_8
        private const val NEWLINE = "\n"
    }

    private val path: Path = dirPath / "${entityClassName.lowercase()}.ndjson"
    private val mutex = Mutex()
    private val json = Json { encodeDefaults = true }
    private var channel: FileChannel? = null
    private val logger = LoggerFactory.getLogger(AppendOnlyStorage::class.java)

    init {
        if (!dirPath.exists()) {
            dirPath.createDirectories()
        }
        if (!path.exists()) {
            logger.info("Initializing new storage file for {}: {}", entityClassName, path)
            writeHeader(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE)
        } else {
            // Check version
            val firstLine = Files.newBufferedReader(path, CHARSET).use { it.readLine() }
            if (firstLine != null) {
                try {
                    val header = json.parseToJsonElement(firstLine).jsonObject
                    val fileLogVersion = header["logVersion"]?.jsonPrimitive?.content?.toInt()
                        ?: header["version"]?.jsonPrimitive?.content?.toInt() // Compatibility with old version
                    if (fileLogVersion != LOG_FORMAT_VERSION) {
                        logger.warn(
                            "Log format version mismatch for {}. Expected version {}, found {}",
                            entityClassName,
                            LOG_FORMAT_VERSION,
                            fileLogVersion
                        )
                        throw IllegalStateException("Log file version $fileLogVersion is unsupported")
                    }
                } catch (e: Exception) {
                    logger.warn("Failed to parse header for {}: {}", path, e.message)
                    throw IllegalStateException("Malformed storage header in $path", e)
                }
            }
        }
    }

    // TODO rename to createStoreFile
    private fun writeHeader(targetPath: Path, vararg options: StandardOpenOption) {
        val header = buildJsonObject {
            put("logVersion", LOG_FORMAT_VERSION)
            put("entity", entityClassName)
            put("dataVersion", 0)
            put("createdAt", Instant.now().toString())
        }
        val headerLine = json.encodeToString(header) + NEWLINE
        Files.writeString(targetPath, headerLine, CHARSET, *options)

        // TODO obsolete?
        // If writing to a new channel-based target, we should ensure it's synced if it's the main path
        // But writeHeader is used for new files via Files.writeString which doesn't give us a channel easily
        // and it's called during init or compaction. In compaction we handle sync separately.
    }

    private fun getChannel(): FileChannel {
        val currentChannel = channel
        if (currentChannel != null && currentChannel.isOpen) {
            return currentChannel
        }
        return FileChannel.open(
            path,
            StandardOpenOption.APPEND,
            StandardOpenOption.WRITE
        ).also { channel = it }
    }

    suspend fun append(record: LogRecord): Long = appendBatch(listOf(record)).first()

    /**
     * Appends a batch of records to the storage and forces a single disk sync at the end.
     * Ordering is preserved.
     */
    suspend fun appendBatch(records: List<LogRecord>): List<Long> = mutex.withLock {
        if (records.isEmpty()) return@withLock emptyList()

        withContext(Dispatchers.IO) {
            val ch = getChannel()
            logger.debug("Appending batch of {} records to {}", records.size, entityClassName)
            val offsets = mutableListOf<Long>()

            for (record in records) {
                val currentOffset = ch.position()
                val line = json.encodeToString(record) + NEWLINE
                val bytes = line.toByteArray(CHARSET)
                val buffer = ByteBuffer.wrap(bytes)

                while (buffer.hasRemaining()) {
                    ch.write(buffer)
                }
                offsets.add(currentOffset)
                logger.debug("Wrote record id={} at offset {}", record.id, currentOffset)
            }
            // Explicit fsync after writing all records in the batch
            ch.force(true)
            offsets
        }
    }

    override fun close() {
        channel?.close()
        channel = null
    }

    /**
     * Reads a single record at the given offset.
     * Note: This opens a new file channel. For bulk reads, use [readRecordsAt].
     */
    fun readRecordAt(offset: Long): LogRecord = readRecordsAt(listOf(offset)).first()

    /**
     * Reads multiple records at the given offsets efficiently by keeping the channel open.
     */
    fun readRecordsAt(offsets: Iterable<Long>): Sequence<LogRecord> {
        if (!path.exists()) return emptySequence()

        return sequence {
            FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                // TODO reader unused, resolve comments below
                // TODO shouldn't we sort offsets for better efficiency?
                val reader = Channels.newReader(ch, CHARSET).buffered()
                for (offset in offsets) {
                    ch.position(offset)
                    // We need to clear the buffer of the reader because we changed the position of the underlying channel
                    // Actually, Channels.newReader(ch, CHARSET).buffered() creates a BufferedReader.
                    // If we reuse the same BufferedReader, its buffer will contain data from the previous position.
                    // So we either need a new reader or a way to clear it.
                    // Creating a new reader (not a new channel) is relatively cheap.
                    val lineReader = Channels.newReader(ch, CHARSET).buffered()
                    val line = lineReader.readLine() ?: throw IllegalStateException("No record at offset $offset")
                    try {
                        yield(json.decodeFromString<LogRecord>(line))
                    } catch (e: Exception) {
                        logger.error("Failed to decode record at offset {}: {}", offset, e.message)
                        throw e
                    }
                }
            }
        }
    }

    /**
     * Reads all records from the storage sequentially, returning their offsets.
     * Stops and logs a warning if a corrupted or incomplete line is encountered.
     */
    fun readRecordsWithOffset(): Sequence<Pair<Long, LogRecord>> {
        if (!path.exists()) return emptySequence()

        return sequence {
            FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                val reader = Channels.newReader(ch, CHARSET).buffered()
                // Skip header line
                val firstLine = reader.readLine() ?: return@use
                var currentOffset = firstLine.toByteArray(CHARSET).size + 1L // +1 for newline

                while (true) {
                    val line = reader.readLine() ?: break
                    val lineBytes = line.toByteArray(CHARSET)
                    if (line.isNotBlank()) {
                        try {
                            val record = json.decodeFromString<LogRecord>(line)
                            yield(currentOffset to record)
                        } catch (e: Exception) {
                            logger.warn(
                                "Corrupted or incomplete storage entry detected at offset {} for {}: {}",
                                currentOffset,
                                path.fileName,
                                e.message
                            )
                            break
                        }
                    }
                    currentOffset += lineBytes.size + 1 // +1 for newline
                }
            }
        }
    }

    /**
     * Performs a manual compaction of the storage.
     * 1. Collects the latest state of all entities.
     * 2. Writes the latest state to a temporary file.
     * 3. Syncs and closes the temporary file.
     * 4. Atomically moves the current storage to a backup file.
     * 5. Atomically moves the temporary file to the main storage path.
     * 6. Cleans up old backup files.
     */
    suspend fun compact(keepBackups: Int = 3) = mutex.withLock {
        logger.info("Starting compaction for {}", entityClassName)
        val state = mutableMapOf<String, LogRecord>()
        readRecordsWithOffset().forEach { (_, record) ->
            state[record.id] = record
        }

        val tempPath = dirPath / "${path.name}.tmp"
        try {
            // 1. Write temp file with header
            writeHeader(
                tempPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING
            )

            // 2. Write records to temp file using a channel for explicit sync
            FileChannel.open(tempPath, StandardOpenOption.APPEND, StandardOpenOption.WRITE).use { tempChannel ->
                state.values.filter { it.op == Operation.PUT }.forEach { record ->
                    val line = json.encodeToString(record) + NEWLINE
                    val buffer = ByteBuffer.wrap(line.toByteArray(CHARSET))
                    while (buffer.hasRemaining()) {
                        tempChannel.write(buffer)
                    }
                }
                // 3. Force temp file to disk before moving
                tempChannel.force(true)
            }

            // 4. Close current channel before replacing file
            close()

            // 5. Atomic move original -> backup
            val timestamp = Instant.now().toString().replace(":", "-")
            val backupPath = dirPath / "${path.name}.$timestamp.bak"
            Files.move(path, backupPath, StandardCopyOption.ATOMIC_MOVE)

            // 6. Atomic move temp -> main
            Files.move(tempPath, path, StandardCopyOption.ATOMIC_MOVE)

            logger.info("Compaction finished for {}. Created backup: {}", entityClassName, backupPath.fileName)

            // 7. Keep n last files as backup
            val backups = dirPath.listDirectoryEntries("${path.name}.*.bak")
                .sortedByDescending { it.getLastModifiedTime() }

            if (backups.size > keepBackups) {
                backups.drop(keepBackups).forEach {
                    logger.debug("Deleting old backup: {}", it.fileName)
                    Files.deleteIfExists(it)
                }
            }
        } catch (e: Exception) {
            logger.error("Compaction failed for {}: {}", entityClassName, e.message, e)
            throw e
        } finally {
            Files.deleteIfExists(tempPath)
        }
    }
}

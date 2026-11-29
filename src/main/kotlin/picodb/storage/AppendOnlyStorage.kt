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
 * - **Append-only**: All operations (PUT, DELETE) are appended to the end of the storage. The final state of an entity is determined by its last occurrence in the storage.
 * - **Durability**: Every record or batch is followed by an explicit `fsync` (`channel.force(true)`).
 * - **Compaction**: Uses a write-ahead temp file and atomic moves to ensure consistency.
 * - **Corruption**: A torn last line is truncated on open. Any other malformed line fails the read, as it can only
 *   come from external modification of the file.
 */
class AppendOnlyStorage(
    val dirPath: Path,
    val entityClassName: String,
) : Closeable {
    companion object {
        private const val LOG_FORMAT_VERSION = 0
        private val CHARSET = StandardCharsets.UTF_8
        private const val NEWLINE = "\n"
    }

    private val path = dirPath / "main.ndjson"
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
            createStoreFile(path)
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
            truncateTornTail()
        }
    }

    /**
     * Reads backwards from the end of the file to the last `\n` and cuts off anything after it, logging a warning.
     * A complete last line is left untouched.
     *
     * A crash during [appendBatch] can leave an unterminated last line. Later appends would be glued onto it,
     * so it is removed before the first append.
     */
    private fun truncateTornTail() {
        FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE).use { ch ->
            val size = ch.size()
            val buffer = ByteBuffer.allocate(8192)
            var end = size
            while (end > 0) {
                val start = maxOf(0, end - buffer.capacity())
                buffer.clear().limit((end - start).toInt())
                while (buffer.hasRemaining()) {
                    if (ch.read(buffer, start + buffer.position()) < 0) break
                }
                for (i in buffer.position() - 1 downTo 0) {
                    if (buffer.get(i) == '\n'.code.toByte()) {
                        val validSize = start + i + 1
                        if (validSize < size) {
                            logger.warn("Truncating torn tail of {}: {} bytes after offset {}", path, size - validSize, validSize)
                            ch.truncate(validSize)
                            ch.force(true)
                        }
                        return
                    }
                }
                end = start
            }
        }
    }

    private fun createStoreFile(targetPath: Path) {
        val header = buildJsonObject {
            put("logVersion", LOG_FORMAT_VERSION)
            put("entity", entityClassName)
            put("dataVersion", 0)
            put("createdAt", Instant.now().toString())
        }
        val headerLine = json.encodeToString(header) + NEWLINE
        val bytes = headerLine.toByteArray(CHARSET)

        // using FileChannel instead of Files.writeString to immediately fsync it

        FileChannel.open(
            targetPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING
        ).use { ch ->
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                ch.write(buffer)
            }
            ch.force(true)
        }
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
     * Reads all records from the storage sequentially, returning their offsets.
     * Throws [IllegalStateException] on a malformed line.
     */
    fun readAllRecords(): Sequence<Pair<Long, LogRecord>> = readRecords(null)

    /**
     * Reads multiple records at the given offsets.
     */
    fun readRecordsAt(offsets: Iterable<Long>): Sequence<Pair<Long, LogRecord>> = readRecords(offsets)

    private fun readRecords(offsets: Iterable<Long>?): Sequence<Pair<Long, LogRecord>> {
        if (!path.exists()) return emptySequence()

        return sequence {
            FileChannel.open(path, StandardOpenOption.READ).use { ch ->
                // compute first offset
                val offsetIterator = offsets?.sorted()?.iterator()
                var offset: Long? = if (offsetIterator != null) {
                    if (offsetIterator.hasNext()) offsetIterator.next() else null
                } else {
                    // Sequential: start after header
                    val headerLine = Channels.newReader(ch, CHARSET).buffered().readLine() ?: return@use
                    headerLine.toByteArray(CHARSET).size + 1L
                }

                while (offset != null) {
                    ch.position(offset)
                    val line = Channels.newReader(ch, CHARSET).buffered().readLine()

                    if (line == null) {
                        if (offsets != null) throw IllegalStateException("No record at offset $offset")
                        break
                    } else {
                        val record = try {
                            json.decodeFromString<LogRecord>(line)
                        } catch (e: Exception) {
                            throw IllegalStateException("Malformed record at offset $offset in $path", e)
                        }
                        yield(offset to record)
                    }

                    offset = if (offsetIterator != null) {
                        if (offsetIterator.hasNext()) offsetIterator.next() else null
                    } else {
                        offset + line.toByteArray(CHARSET).size + 1L
                    }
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
        readAllRecords().forEach { (_, record) ->
            state[record.id] = record
        }

        val tempPath = dirPath / "${path.name}.tmp"
        try {
            // 1. Write temp file with header
            createStoreFile(tempPath)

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

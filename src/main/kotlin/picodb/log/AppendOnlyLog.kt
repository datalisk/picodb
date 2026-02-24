package picodb.log

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import kotlin.io.path.*

/**
 * Persistent storage for entities using an append-only log format (NDJSON).
 *
 * Design constraints:
 * - Append-only: all writes are appended to the log; no in-place mutations.
 * - Log is the source of truth: the sequence of operations defines the current state.
 * - Performance: optimized for durability and simplicity; runtime performance is secondary.
 * - Inspectability: storage format is human-readable NDJSON.
 */
class AppendOnlyLog(
    private val dirPath: Path,
    private val entityClassName: String,
) : Closeable {
    companion object {
        private const val CURRENT_VERSION = 0
        private val CHARSET = StandardCharsets.UTF_8
        private const val NEWLINE = "\n"
    }

    private val path: Path = dirPath / "${entityClassName.lowercase()}.ndjson"
    private val mutex = Mutex()
    private val json = Json { encodeDefaults = true }
    private var channel: FileChannel? = null
    private val logger = LoggerFactory.getLogger(AppendOnlyLog::class.java)

    init {
        if (!dirPath.exists()) {
            dirPath.createDirectories()
        }
        if (!path.exists()) {
            writeHeader(path, StandardOpenOption.CREATE, StandardOpenOption.DSYNC)
        } else {
            // Check version
            val firstLine = Files.newBufferedReader(path, CHARSET).use { it.readLine() }
            if (firstLine != null) {
                val header = json.parseToJsonElement(firstLine).jsonObject
                val fileVersion = header["version"]?.jsonPrimitive?.content?.toInt()
                if (fileVersion != CURRENT_VERSION) {
                    throw IllegalStateException("Log file version $fileVersion is unsupported")
                }
            }
        }
    }

    private fun writeHeader(targetPath: Path, vararg options: StandardOpenOption) {
        val header = buildJsonObject {
            put("version", CURRENT_VERSION)
            put("entity", entityClassName)
        }
        val headerLine = json.encodeToString(header) + NEWLINE
        Files.writeString(targetPath, headerLine, CHARSET, *options)
    }

    private fun getChannel(): FileChannel {
        return channel ?: FileChannel.open(
            path,
            StandardOpenOption.APPEND,
            StandardOpenOption.DSYNC
        ).also { channel = it }
    }

    suspend fun append(record: LogRecord) = mutex.withLock {
        withContext(Dispatchers.IO) {
            val line = json.encodeToString(record) + NEWLINE
            getChannel().write(ByteBuffer.wrap(line.toByteArray(CHARSET)))
        }
    }

    override fun close() {
        channel?.close()
        channel = null
    }

    fun readRecords(): Sequence<LogRecord> {
        if (!path.exists()) return emptySequence()

        return sequence {
            Files.newBufferedReader(path, CHARSET).use { reader ->
                // Skip header line
                reader.readLine() ?: return@use
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    try {
                        yield(json.decodeFromString<LogRecord>(line))
                    } catch (e: Exception) {
                        logger.warn(
                            "Corrupted or incomplete log entry detected; stopping scan for {}: {}",
                            path.fileName,
                            e.message
                        )
                        break
                    }
                }
            }
        }
    }

    suspend fun compact(keepBackups: Int = 3) = mutex.withLock {
        val state = mutableMapOf<String, LogRecord>()
        readRecords().forEach { record ->
            state[record.id] = record
        }

        val tempPath = dirPath / "${path.name}.tmp"
        try {
            writeHeader(tempPath, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)

            Files.newBufferedWriter(tempPath, CHARSET, StandardOpenOption.APPEND).use { writer ->
                state.values.filter { it.op == Operation.PUT }.forEach { record ->
                    writer.write(json.encodeToString(record))
                    writer.write(NEWLINE)
                }
            }

            // Close current channel before replacing file
            close()

            // Backup existing file
            val timestamp = Instant.now().toString().replace(":", "-")
            val backupPath = dirPath / "${path.name}.$timestamp.bak"
            Files.move(path, backupPath, StandardCopyOption.ATOMIC_MOVE)

            // Move temp to main
            Files.move(tempPath, path, StandardCopyOption.ATOMIC_MOVE)

            // Keep n last files as backup
            val backups = dirPath.listDirectoryEntries("${path.name}.*.bak")
                .sortedByDescending { it.getLastModifiedTime() }

            if (backups.size > keepBackups) {
                backups.drop(keepBackups).forEach { Files.deleteIfExists(it) }
            }
        } finally {
            Files.deleteIfExists(tempPath)
        }
    }
}

package picodb

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import picodb.log.AppendOnlyLog
import picodb.log.LogRecord
import picodb.log.Operation
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.io.path.createTempDirectory
import kotlin.io.path.div
import kotlin.io.path.listDirectoryEntries

class AppendOnlyLogTest {

    @Test
    fun `append and read records`() = runTest {
        val dir = createTempDirectory("picodb-test-")
        val log = AppendOnlyLog(dir, entityClassName = "User")
        val logPath = dir / "user.ndjson"

        val rec1 = LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alice") })
        val rec2 = LogRecord(Operation.PUT, id = "2", data = buildJsonObject { put("name", "Bob") })
        val rec3 = LogRecord(Operation.DELETE, id = "1", data = null)

        log.append(rec1)
        log.append(rec2)
        log.append(rec3)

        val records = log.readRecords().toList()
        assertEquals(3, records.size)
        assertEquals(listOf(Operation.PUT, Operation.PUT, Operation.DELETE), records.map { it.op })

        // Cleanup
        Files.deleteIfExists(logPath)
        Files.deleteIfExists(dir)
    }

    @Test
    fun `test error recovery of appendonlylog`() = runTest {
        val dir = createTempDirectory("picodb-error-recovery-")
        val log = AppendOnlyLog(dir, entityClassName = "User")
        val logPath = dir / "user.ndjson"

        val rec1 = LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alice") })
        log.append(rec1)
        
        // Manually append an incomplete line
        Files.writeString(logPath, "{\"op\": \"PUT\", \"id\": \"2\", ", StandardCharsets.UTF_8, StandardOpenOption.APPEND)
        
        // Read should ignore the last incomplete line
        val records = log.readRecords().toList()
        assertEquals(1, records.size)
        assertEquals("1", records[0].id)
    }

    @Test
    fun `fail to open when file version is newer`() = runTest {
        val dir = createTempDirectory("picodb-version-")
        val logPath = dir / "user.ndjson"
        val header = "{" + "\"version\": 1, \"entity\": \"User\"}" + "\n"
        Files.writeString(logPath, header, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)
        assertThrows(IllegalStateException::class.java) {
            AppendOnlyLog(dir, entityClassName = "User")
        }
    }

    @Test
    fun `append after close reopens channel`() = runTest {
        val dir = createTempDirectory("picodb-reopen-")
        val log = AppendOnlyLog(dir, entityClassName = "User")
        repeat(10) {
            log.append(LogRecord(Operation.PUT, id = it.toString(), data = buildJsonObject { put("n", it) }))
        }
        log.close()
        repeat(10) {
            log.append(LogRecord(Operation.PUT, id = (it + 10).toString(), data = buildJsonObject { put("n", it + 10) }))
        }
        val records = log.readRecords().toList()
        assertEquals(20, records.size)
    }

    @Test
    fun `compaction rewrites live documents and keeps backups`() = runTest {
        val dir = createTempDirectory("picodb-compact-")
        val log = AppendOnlyLog(dir, entityClassName = "User")

        // initial writes
        log.append(LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alice") }))
        log.append(LogRecord(Operation.PUT, id = "2", data = buildJsonObject { put("name", "Bob") }))
        log.append(LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alicia") }))
        log.append(LogRecord(Operation.DELETE, id = "2", data = null))

        // Force compaction now and keep at most 2 backups
        log.compact(keepBackups = 2)

        // After compaction, only latest PUT for id=1 should remain
        val records = log.readRecords().toList()
        assertEquals(1, records.size)
        assertEquals("1", records[0].id)
        assertEquals(Operation.PUT, records[0].op)

        // There should be at most 2 backup files
        val backups = dir.listDirectoryEntries("user.ndjson.*.bak")
        // Only one compaction run, so exactly 1 backup is expected
        assertEquals(1, backups.size)
    }

    @Test
    fun `backup retention keeps only N most recent`() = runTest {
        val dir = createTempDirectory("picodb-backups-")
        val log = AppendOnlyLog(dir, entityClassName = "User")

        // Write some data
        repeat(3) {
            log.append(LogRecord(Operation.PUT, id = it.toString(), data = buildJsonObject { put("n", it) }))
        }

        // Run compaction multiple times to create several backups
        repeat(4) {
            log.compact(keepBackups = 2)
        }

        val backups = dir.listDirectoryEntries("user.ndjson.*.bak")
        assertEquals(2, backups.size)
    }
}

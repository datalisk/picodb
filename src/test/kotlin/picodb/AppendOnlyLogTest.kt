package picodb

import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import kotlin.test.assertFailsWith
import picodb.storage.AppendOnlyStorage
import picodb.storage.LogRecord
import picodb.storage.Operation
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
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")
        val logPath = dir / "main.ndjson"

        val rec1 = LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alice") })
        val rec2 = LogRecord(Operation.PUT, id = "2", data = buildJsonObject { put("name", "Bob") })
        val rec3 = LogRecord(Operation.DELETE, id = "1", data = null)

        val offset1 = log.append(rec1)
        val offset2 = log.append(rec2)
        val offset3 = log.append(rec3)

        val records = log.readAllRecords().toList()
        assertEquals(3, records.size)
        assertEquals(listOf(Operation.PUT, Operation.PUT, Operation.DELETE), records.map { it.second.op })
        assertEquals(listOf(offset1, offset2, offset3), records.map { it.first })

        // Verify readRecordsAt
        assertEquals(rec1, log.readRecordsAt(listOf(offset1)).single().second)
        assertEquals(rec2, log.readRecordsAt(listOf(offset2)).single().second)
        assertEquals(rec3, log.readRecordsAt(listOf(offset3)).single().second)

        // Cleanup
        Files.deleteIfExists(logPath)
        Files.deleteIfExists(dir)
    }

    @Test
    fun `torn tail is truncated on open and later appends are readable`() = runTest {
        val dir = createTempDirectory("picodb-error-recovery-")
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")
        val logPath = dir / "main.ndjson"

        log.append(LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alice") }))
        log.close()

        Files.writeString(
            logPath,
            "{\"op\": \"PUT\", \"id\": \"2\", ",
            StandardCharsets.UTF_8,
            StandardOpenOption.APPEND
        )

        val log2 = AppendOnlyStorage.open(dir, entityClassName = "User")
        log2.append(LogRecord(Operation.PUT, id = "3", data = buildJsonObject { put("name", "Carol") }))

        assertEquals(listOf("1", "3"), log2.readAllRecords().map { it.second.id }.toList())
    }

    @Test
    fun `fail to open when file version is newer`() = runTest {
        val dir = createTempDirectory("picodb-version-")
        val logPath = dir / "main.ndjson"
        val header = "{" + "\"version\": 1, \"entity\": \"User\"}" + "\n"
        Files.writeString(logPath, header, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)
        assertFailsWith<IllegalStateException> {
            AppendOnlyStorage.open(dir, entityClassName = "User")
        }
    }

    @Test
    fun `append after close reopens channel`() = runTest {
        val dir = createTempDirectory("picodb-reopen-")
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")
        repeat(10) {
            log.append(LogRecord(Operation.PUT, id = it.toString(), data = buildJsonObject { put("n", it) }))
        }
        log.close()
        repeat(10) {
            log.append(
                LogRecord(
                    Operation.PUT,
                    id = (it + 10).toString(),
                    data = buildJsonObject { put("n", it + 10) })
            )
        }
        val records = log.readAllRecords().toList()
        assertEquals(20, records.size)
    }

    @Test
    fun `compaction rewrites live documents and keeps backups`() = runTest {
        val dir = createTempDirectory("picodb-compact-")
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")

        // initial writes
        log.append(LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alice") }))
        log.append(LogRecord(Operation.PUT, id = "2", data = buildJsonObject { put("name", "Bob") }))
        log.append(LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("name", "Alicia") }))
        log.append(LogRecord(Operation.DELETE, id = "2", data = null))

        // Force compaction now and keep at most 2 backups
        log.compact(keepBackups = 2)

        // After compaction, only latest PUT for id=1 should remain
        val records = log.readAllRecords().toList()
        assertEquals(1, records.size)
        assertEquals("1", records[0].second.id)
        assertEquals(Operation.PUT, records[0].second.op)

        // There should be at most 2 backup files
        val backups = dir.listDirectoryEntries("main.ndjson.*.bak")
        // Only one compaction run, so exactly 1 backup is expected
        assertEquals(1, backups.size)
    }

    @Test
    fun `backup retention keeps only N most recent`() = runTest {
        val dir = createTempDirectory("picodb-backups-")
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")

        // Write some data
        repeat(3) {
            log.append(LogRecord(Operation.PUT, id = it.toString(), data = buildJsonObject { put("n", it) }))
        }

        // Run compaction multiple times to create several backups
        repeat(4) {
            log.compact(keepBackups = 2)
        }

        val backups = dir.listDirectoryEntries("main.ndjson.*.bak")
        assertEquals(2, backups.size)
    }

    @Test
    fun `batch append preserves order and is durable`() = runTest {
        val dir = createTempDirectory("picodb-batch-")
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")

        val records = (1..100).map {
            LogRecord(Operation.PUT, id = it.toString(), data = buildJsonObject { put("val", it) })
        }

        log.appendBatch(records)

        // Verify all records exist in order
        val read = log.readAllRecords().toList()
        assertEquals(100, read.size)
        for (i in 0 until 100) {
            assertEquals((i + 1).toString(), read[i].second.id)
        }

        // Close and reopen to verify durability
        log.close()
        val log2 = AppendOnlyStorage.open(dir, entityClassName = "User")
        val read2 = log2.readAllRecords().toList()
        assertEquals(100, read2.size)
        assertEquals(read, read2)
    }

    @Test
    fun `durability across close and reopen`() = runTest {
        val dir = createTempDirectory("picodb-durability-")
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")

        val rec = LogRecord(Operation.PUT, id = "dur1", data = buildJsonObject { put("status", "ok") })
        log.append(rec)

        // Close storage and reopen
        log.close()
        val log2 = AppendOnlyStorage.open(dir, entityClassName = "User")
        val records = log2.readAllRecords().toList()

        assertEquals(1, records.size)
        assertEquals("dur1", records[0].second.id)
    }

    @Test
    fun `malformed line in the middle fails the read`() = runTest {
        val dir = createTempDirectory("picodb-corruption-")
        val log = AppendOnlyStorage.open(dir, entityClassName = "User")

        log.append(LogRecord(Operation.PUT, id = "1", data = buildJsonObject { put("v", 1) }))
        log.append(LogRecord(Operation.PUT, id = "2", data = buildJsonObject { put("v", 2) }))
        log.append(LogRecord(Operation.PUT, id = "3", data = buildJsonObject { put("v", 3) }))
        log.close()

        val logPath = dir / "main.ndjson"
        val lines = Files.readAllLines(logPath, StandardCharsets.UTF_8).toMutableList()
        lines[2] = lines[2].substring(0, lines[2].length / 2)
        Files.write(logPath, lines, StandardCharsets.UTF_8)

        val log2 = AppendOnlyStorage.open(dir, entityClassName = "User")
        assertThrows(IllegalStateException::class.java) {
            log2.readAllRecords().toList()
        }
    }
}

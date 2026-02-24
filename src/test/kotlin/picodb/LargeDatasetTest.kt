package picodb

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import picodb.log.AppendOnlyLog
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.createTempDirectory
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class BigEntity(override val id: String, val value: Int) : Entity

private class BigRepository private constructor(log: AppendOnlyLog) :
    BaseRepository<BigEntity>(log, BigEntity.serializer()) {
    companion object {
        fun create(dirPath: Path = Paths.get(".")): BigRepository {
            return BigRepository(AppendOnlyLog(dirPath, "BigEntity"))
        }
    }
}

class LargeDatasetTest {
    // current runtime ~15s
    @Test
    fun `scan, no OOM and correct`() = runTest(timeout = 30.seconds) {
        val dir = createTempDirectory("picodb-large-")
        val repo = BigRepository.create(dir)

        val total = 10_000
        // Initial writes
        for (i in 0 until total) {
            repo.put(BigEntity(id = i.toString(), value = i))
        }
        // Some updates (last-write-wins)
        for (i in 0 until total step 5) {
            repo.put(BigEntity(id = i.toString(), value = i + 1))
        }
        // Deletes (tombstones) - final state must respect these
        val deleted = mutableSetOf<String>()
        for (i in 0 until total step 3) {
            val id = i.toString()
            repo.delete(id)
            deleted += id
        }

        val live = repo.scan().toList()
        val expectedLiveCount = total - deleted.size
        assertEquals(expectedLiveCount, live.size)

        // Spot-check that last-write-wins applied for non-deleted updated ids
        val sampleId = 10 // divisible by 5 but not by 3
        require(sampleId % 5 == 0 && sampleId % 3 != 0)
        val sample = live.first { it.id == sampleId.toString() }
        assertEquals(sampleId + 1, sample.value)
    }
}

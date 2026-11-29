package picodb

import kotlinx.coroutines.flow.count
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import picodb.storage.AppendOnlyStorage
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.createTempDirectory
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

@Serializable
private data class BigEntity(override val id: String, val value: Int) : Entity

private class BigRepository private constructor(log: AppendOnlyStorage) :
    BaseRepository<BigEntity>(log,emptyList(), BigEntity.serializer()) {
    companion object {
        suspend fun open(dirPath: Path = Paths.get(".")): BigRepository {
            return BigRepository(AppendOnlyStorage.open(dirPath, "BigEntity")).also { it.open() }
        }
    }
}

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LargeDatasetTest {
    private lateinit var dir: Path
    private lateinit var repo: BigRepository
    private val total = 50_000
    private var expectedLiveCount = 0

    @BeforeAll
    fun setup() = runTest(timeout = 60.seconds) {
        dir = createTempDirectory("picodb-large-")
        repo = BigRepository.open(dir)

        val time = measureTime {
            createDataset()
        }
        println("Dataset creation took $time")
    }

    private suspend fun createDataset() {
        // Initial writes in batches
        val batchSize = 1000
        for (i in 0 until total step batchSize) {
            val batch = (i until (i + batchSize).coerceAtMost(total)).map {
                BigEntity(id = it.toString(), value = it)
            }
            repo.putAll(batch)
        }

        // Some updates
        val updates = (0 until total step 5).map {
            BigEntity(id = it.toString(), value = it + 1)
        }
        repo.putAll(updates)

        // Deletes
        val toDelete = (0 until total step 3).map { it.toString() }
        repo.deleteAll(toDelete)

        val deletedCount = (0 until total step 3).count()
        expectedLiveCount = total - deletedCount
    }

    @Test
    fun `primary index size is correct`() = runTest {
        assertEquals(expectedLiveCount, repo.getPrimaryIndexSize())
    }

    @Test
    fun `scan is efficient and correct`() = runTest {
        val count = repo.scan().count()
        assertEquals(expectedLiveCount, count)
    }

    @Test
    fun `reloads data into a new repository instance`() = runTest {
        // Close the current repo to ensure all data is flushed and the file is available
        repo.close()

        val newRepo = BigRepository.open(dir)
        assertEquals(expectedLiveCount, newRepo.getPrimaryIndexSize())

        // Verify a few random lookups on the new repo
        repeat(100) {
            val id = (it * 13 % total).toString()
            val entity = newRepo.findById(id)
            if ((it * 13 % total) % 3 != 0) {
                assertNotNull(entity)
            }
        }
        newRepo.close()
    }

    @Test
    fun `lookup by primary key is fast`() = runTest {
        repeat(1000) {
            val id = (it * 7 % total).toString()
            val entity = repo.findById(id)
            // If not deleted (not divisible by 3)
            if ((it * 7 % total) % 3 != 0) {
                assertNotNull(entity)
                val expectedValue = if ((it * 7 % total) % 5 == 0) (it * 7 % total) + 1 else (it * 7 % total)
                assertEquals(expectedValue, entity?.value)
            }
        }
    }
}

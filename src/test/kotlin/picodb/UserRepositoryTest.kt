package picodb

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import picodb.log.AppendOnlyLog
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

import java.nio.file.Paths

@Serializable
private data class User(val id: String, val name: String)

private class UserRepository private constructor(log: AppendOnlyLog) : BaseRepository<User>(log, User.serializer()) {
    suspend fun get(id: String) = scan().firstOrNull { it.id == id }

    companion object {
        fun create(dirPath: Path = Paths.get(".")): UserRepository {
            return UserRepository(AppendOnlyLog(dirPath, "User"))
        }
    }
}

class UserRepositoryTest {
    @Test
    fun `crud flow`() = runTest {
        val dir = createTempDirectory("picodb-user-")
        val repo = UserRepository.create(dir)

        // Create
        repo.put("1", User("1", "Alice"))
        repo.put("2", User("2", "Bob"))

        // Read
        assertEquals("Alice", repo.get("1")?.name)
        assertEquals("Bob", repo.get("2")?.name)

        // Update (full entity stored)
        repo.put("1", User("1", "Alicia"))
        assertEquals("Alicia", repo.get("1")?.name)

        // Delete
        repo.delete("2")
        assertNull(repo.get("2"))

        // Scan
        val names = repo.scan().map { it.name }.toList()
        assertEquals(listOf("Alicia"), names)
    }

    @Test
    fun `test durability`() = runTest {
        val dir = createTempDirectory("picodb-durability-")
        
        // Write to repo and close
        val repo1 = UserRepository.create(dir)
        repo1.put("1", User("1", "Alice"))
        repo1.put("2", User("2", "Bob"))
        
        // Simulate reopen (new instance on the same directory)
        val repo2 = UserRepository.create(dir)
        assertEquals("Alice", repo2.get("1")?.name)
        assertEquals("Bob", repo2.get("2")?.name)
        
        repo2.put("1", User("1", "Alicia"))
        
        // Simulate reopen again
        val repo3 = UserRepository.create(dir)
        assertEquals("Alicia", repo3.get("1")?.name)
        assertEquals("Bob", repo3.get("2")?.name)
    }
}

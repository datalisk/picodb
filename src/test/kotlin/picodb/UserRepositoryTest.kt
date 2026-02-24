package picodb

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import picodb.storage.AppendOnlyStorage
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.createTempDirectory

@Serializable
private data class User(override val id: String, val name: String) : Entity

private class UserRepository private constructor(log: AppendOnlyStorage) :
    BaseRepository<User>(log, User.serializer()) {
    suspend fun get(id: String) = scan().firstOrNull { it.id == id }

    companion object {
        fun create(dirPath: Path = Paths.get(".")): UserRepository {
            return UserRepository(AppendOnlyStorage(dirPath, "User"))
        }
    }
}

class UserRepositoryTest {
    @Test
    fun `crud flow`() = runTest {
        val dir = createTempDirectory("picodb-user-")
        val repo = UserRepository.create(dir)

        // Create
        repo.put(User("1", "Alice"))
        repo.put(User("2", "Bob"))

        // Read
        assertEquals("Alice", repo.get("1")?.name)
        assertEquals("Bob", repo.get("2")?.name)

        // Update (full entity stored)
        repo.put(User("1", "Alicia"))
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
        repo1.put(User("1", "Alice"))
        repo1.put(User("2", "Bob"))

        // Simulate reopen (new instance on the same directory)
        val repo2 = UserRepository.create(dir)
        assertEquals("Alice", repo2.get("1")?.name)
        assertEquals("Bob", repo2.get("2")?.name)

        repo2.put(User("1", "Alicia"))

        // Simulate reopen again
        val repo3 = UserRepository.create(dir)
        assertEquals("Alicia", repo3.get("1")?.name)
        assertEquals("Bob", repo3.get("2")?.name)
    }
}

package picodb

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import picodb.index.simple.HashIndex
import picodb.index.simple.SortedIndex
import picodb.index.simple.StringSortedIndex
import picodb.storage.AppendOnlyStorage
import java.nio.file.Path
import kotlin.io.path.createTempDirectory

@Serializable
private data class User(
    override val id: String,
    val firstname: String,
    val lastname: String,
    val age: Int
) : Entity

private class UserRepository private constructor(
    storage: AppendOnlyStorage,
    val fullNameIndex: HashIndex<User, String>,
    val lastNameIndex: StringSortedIndex<User>,
    val ageIndex: SortedIndex<User, Int>
) : BaseRepository<User>(
    storage,
    listOf(fullNameIndex, lastNameIndex, ageIndex),
    User.serializer()
) {

    suspend fun findByFullName(first: String, last: String): List<User> {
        val ids = fullNameIndex.findEquals("$first|$last")
        return ids.mapNotNull { findById(it) }
    }

    suspend fun findByLastNamePrefix(prefix: String): List<User> {
        val ids = lastNameIndex.findPrefix(prefix)
        return ids.mapNotNull { findById(it) }
    }

    suspend fun findByAge(min: Int, max: Int): List<User> {
        val ids = ageIndex.findRange(min, max)
        return ids.mapNotNull { findById(it) }
    }

    companion object {
        fun create(dirPath: Path): UserRepository {
            val storage = AppendOnlyStorage(dirPath, "User")
            return UserRepository(
                storage,
                HashIndex { it.firstname + "|" + it.lastname },
                StringSortedIndex { it.lastname },
                SortedIndex { it.age }
            )
        }
    }
}

class UserRepositoryTest {
    @Test
    fun `crud actions`() = runTest {
        val dir = createTempDirectory("picodb-user-")
        val repo = UserRepository.create(dir)

        // Create
        repo.put(User("1", "Alice", "Smith", 30))
        repo.put(User("2", "Bob", "Stone", 25))

        // Read
        assertEquals("Alice", repo.findById("1")?.firstname)
        assertEquals("Bob", repo.findById("2")?.firstname)

        // Update (full entity stored)
        repo.put(User("1", "Alicia", "Smith", 31))
        assertEquals("Alicia", repo.findById("1")?.firstname)
        assertEquals(31, repo.findById("1")?.age)

        // Delete
        repo.delete("2")
        assertNull(repo.findById("2"))

        // Scan
        val names = repo.scan().map { it.firstname }.toList()
        assertEquals(listOf("Alicia"), names)
    }

    @Test
    fun `finder methods using indices`() = runTest {
        val dir = createTempDirectory("picodb-user-index-")
        val repo = UserRepository.create(dir)

        repo.put(User("1", "Alice", "Smith", 30))
        repo.put(User("2", "Bob", "Stone", 25))
        repo.put(User("3", "Alice", "Stone", 35))

        assertEquals(listOf("3"), repo.findByFullName("Alice", "Stone").map { it.id })
        assertEquals(listOf("2", "3"), repo.findByLastNamePrefix("Sto").map { it.id }.sorted())
        assertEquals(listOf("1", "3"), repo.findByAge(26, 40).map { it.id }.sorted())
    }

    @Test
    fun `rebuild after restart supports index queries`() = runTest {
        val dir = createTempDirectory("picodb-rebuild-")

        // Populate
        val repo1 = UserRepository.create(dir)
        repo1.put(User("1", "Alice", "Smith", 30))
        repo1.put(User("2", "Bob", "Stone", 25))
        repo1.close()

        // Restart
        val repo2 = UserRepository.create(dir)
        assertEquals(listOf("1"), repo2.findByFullName("Alice", "Smith").map { it.id })
        assertEquals(listOf("2"), repo2.findByAge(20, 27).map { it.id })
        repo2.close()
    }
}

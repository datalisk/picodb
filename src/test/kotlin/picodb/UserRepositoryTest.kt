package picodb

import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import picodb.index.simple.HashIndex
import picodb.index.simple.LatestByDateIndex
import picodb.index.simple.SortedIndex
import picodb.index.simple.StringSortedIndex
import picodb.storage.AppendOnlyStorage
import java.nio.file.Path
import java.time.Instant
import kotlin.io.path.createTempDirectory

object InstantSerializer : KSerializer<Instant> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Instant) {
        encoder.encodeString(value.toString())
    }

    override fun deserialize(decoder: Decoder): Instant {
        return Instant.parse(decoder.decodeString())
    }
}

@Serializable
private data class User(
    override val id: String,
    val firstname: String,
    val lastname: String,
    val age: Int,
    @Serializable(with = InstantSerializer::class)
    val createDate: Instant
) : Entity

private class UserRepository private constructor(
    storage: AppendOnlyStorage,
    val fullNameIndex: HashIndex<User, String>,
    val lastNameIndex: StringSortedIndex<User>,
    val ageIndex: SortedIndex<User, Int>,
    val latestByFirstNameIndex: LatestByDateIndex<User, String, Instant>
) : BaseRepository<User>(
    storage,
    listOf(fullNameIndex, lastNameIndex, ageIndex, latestByFirstNameIndex),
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

    suspend fun findLatestByFirstName(firstname: String): User? {
        val latestId = latestByFirstNameIndex.findLatest(firstname) ?: return null
        return findById(latestId)
    }

    companion object {
        suspend fun open(dirPath: Path): UserRepository {
            val storage = AppendOnlyStorage.open(dirPath, "User")
            return UserRepository(
                storage,
                HashIndex { it.firstname + "|" + it.lastname },
                StringSortedIndex { it.lastname },
                SortedIndex { it.age },
                LatestByDateIndex({ it.firstname }, { it.createDate })
            ).also { it.open() }
        }
    }
}

class UserRepositoryTest {
    @Test
    fun `crud actions`() = runTest {
        val dir = createTempDirectory("picodb-user-")
        val repo = UserRepository.open(dir)

        // Create
        repo.put(User("1", "Alice", "Smith", 30, Instant.parse("2024-01-01T10:00:00Z")))
        repo.put(User("2", "Bob", "Stone", 25, Instant.parse("2024-01-02T10:00:00Z")))

        // Read
        assertEquals("Alice", repo.findById("1")?.firstname)
        assertEquals("Bob", repo.findById("2")?.firstname)

        // Update (full entity stored)
        repo.put(User("1", "Alicia", "Smith", 31, Instant.parse("2024-01-01T10:00:00Z")))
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
        val repo = UserRepository.open(dir)

        repo.put(User("1", "Alice", "Smith", 30, Instant.parse("2024-01-01T10:00:00Z")))
        repo.put(User("2", "Bob", "Stone", 25, Instant.parse("2024-01-02T10:00:00Z")))
        repo.put(User("3", "Alice", "Stone", 35, Instant.parse("2024-01-03T10:00:00Z")))

        assertEquals(listOf("3"), repo.findByFullName("Alice", "Stone").map { it.id })
        assertEquals(listOf("2", "3"), repo.findByLastNamePrefix("Sto").map { it.id }.sorted())
        assertEquals(listOf("1", "3"), repo.findByAge(26, 40).map { it.id }.sorted())
    }

    @Test
    fun `rebuild after restart supports index queries`() = runTest {
        val dir = createTempDirectory("picodb-rebuild-")

        // Populate
        val repo1 = UserRepository.open(dir)
        repo1.put(User("1", "Alice", "Smith", 30, Instant.parse("2024-01-01T10:00:00Z")))
        repo1.put(User("2", "Bob", "Stone", 25, Instant.parse("2024-01-02T10:00:00Z")))
        repo1.close()

        // Restart
        val repo2 = UserRepository.open(dir)
        assertEquals(listOf("1"), repo2.findByFullName("Alice", "Smith").map { it.id })
        assertEquals(listOf("2"), repo2.findByAge(20, 27).map { it.id })
        repo2.close()
    }

    @Test
    fun `findLatestByFirstName returns the most recently created user with that firstname`() = runTest {
        val dir = createTempDirectory("picodb-latest-")
        val repo = UserRepository.open(dir)

        // Add multiple users with same firstname, different creation dates
        repo.put(User("1", "Alice", "Smith", 30, Instant.parse("2024-01-01T10:00:00Z")))
        repo.put(User("2", "Alice", "Johnson", 25, Instant.parse("2024-01-03T10:00:00Z")))
        repo.put(User("3", "Bob", "Stone", 35, Instant.parse("2024-01-02T10:00:00Z")))

        // Should return the latest Alice (user 2)
        val latestAlice = repo.findLatestByFirstName("Alice")
        assertEquals("2", latestAlice?.id)
        assertEquals("Johnson", latestAlice?.lastname)

        // Should return the only Bob
        val latestBob = repo.findLatestByFirstName("Bob")
        assertEquals("3", latestBob?.id)

        // Should return null for unknown firstname
        assertNull(repo.findLatestByFirstName("Charlie"))
    }
}

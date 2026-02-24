package picodb.index

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import picodb.Entity
import picodb.index.simple.HashIndex

private data class E(override val id: String, val key: String) : Entity

class HashIndexTest {
    @Test
    fun `equals queries and delete update sets`() {
        val idx = HashIndex<E, String> { it.key }
        val e1 = E("1", "A")
        val e2 = E("2", "A")
        val e3 = E("3", "B")

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)
        idx.onPut(e3, 0)

        assertEquals(setOf("1", "2"), idx.findEquals("A"))
        assertEquals(setOf("3"), idx.findEquals("B"))
        assertEquals(emptySet<String>(), idx.findEquals("C"))

        idx.onDelete(e2)
        assertEquals(setOf("1"), idx.findEquals("A"))
        idx.onDelete(e1)
        assertEquals(emptySet<String>(), idx.findEquals("A"))
    }
}

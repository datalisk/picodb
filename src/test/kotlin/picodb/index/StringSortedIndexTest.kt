package picodb.index

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import picodb.Entity
import picodb.index.simple.StringSortedIndex

private data class SE(override val id: String, val name: String) : Entity

class StringSortedIndexTest {
    @Test
    fun `efficient prefix search works`() {
        val idx = StringSortedIndex<SE> { it.name }
        val a = SE("1", "Apple")
        val b = SE("2", "Application")
        val c = SE("3", "Banana")
        val d = SE("4", "App")

        listOf(a, b, c, d).forEach { idx.onPut(it, 0) }

        assertEquals(setOf("1", "2", "4"), idx.findPrefix("App"))
        assertEquals(setOf("1", "2", "4"), idx.findPrefix("A"))
        assertEquals(setOf("3"), idx.findPrefix("Ban"))
        assertEquals(emptySet<String>(), idx.findPrefix("C"))

        idx.onDelete(a)
        assertEquals(setOf("2", "4"), idx.findPrefix("App"))
    }
}

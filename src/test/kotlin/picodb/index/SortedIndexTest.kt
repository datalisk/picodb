package picodb.index

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import picodb.Entity
import picodb.index.simple.SortedIndex

private data class E2(override val id: String, val s: String, val n: Int) : Entity

class SortedIndexTest {
    @Test
    fun `equals and range for numeric keys`() {
        val idx = SortedIndex<E2, Int> { it.n }
        val a = E2("1", "a", 10)
        val b = E2("2", "b", 20)
        val c = E2("3", "c", 25)
        val d = E2("4", "d", 35)

        listOf(a, b, c, d).forEach { idx.onPut(it, 0) }

        assertEquals(setOf("2"), idx.findEquals(20))
        assertEquals(setOf("1", "2", "3"), idx.findRange(10, 25))
        assertEquals(setOf("2", "3", "4"), idx.findRange(20, 99))
        assertEquals(setOf("1", "2"), idx.findRange(0, 20))

        idx.onDelete(b)
        assertEquals(emptySet<String>(), idx.findEquals(20))
        assertEquals(setOf("1", "3", "4"), idx.findRange(null, null))
    }

}

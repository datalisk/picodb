package picodb.index

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import picodb.Entity
import picodb.index.simple.LatestByDateIndex
import java.time.Instant

private data class Event(
    override val id: String,
    val ticker: String,
    val timestamp: Instant
) : Entity

class LatestByDateIndexTest {

    @Test
    fun `puts latest entity based on date for a single key`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = Event("2", "AAPL", Instant.parse("2024-01-02T10:00:00Z"))
        val e3 = Event("3", "AAPL", Instant.parse("2024-01-03T10:00:00Z"))

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)
        idx.onPut(e3, 0)

        assertEquals("3", idx.findLatest("AAPL"))
    }

    @Test
    fun `keeps latest when inserting older entity`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-03T10:00:00Z"))
        val e2 = Event("2", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)

        // Should still be e1 since e1 has later date
        assertEquals("1", idx.findLatest("AAPL"))
    }

    @Test
    fun `tracks latest separately for different keys`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = Event("2", "GOOGL", Instant.parse("2024-01-02T10:00:00Z"))
        val e3 = Event("3", "AAPL", Instant.parse("2024-01-03T10:00:00Z"))
        val e4 = Event("4", "GOOGL", Instant.parse("2024-01-04T10:00:00Z"))

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)
        idx.onPut(e3, 0)
        idx.onPut(e4, 0)

        assertEquals("3", idx.findLatest("AAPL"))
        assertEquals("4", idx.findLatest("GOOGL"))
    }

    @Test
    fun `returns null for unknown key`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        idx.onPut(e1, 0)

        assertNull(idx.findLatest("GOOGL"))
        assertEquals(emptySet<String>(), idx.findEquals("GOOGL"))
    }

    @Test
    fun `deletes entry when latest entity is deleted`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = Event("2", "AAPL", Instant.parse("2024-01-02T10:00:00Z"))

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)
        assertEquals("2", idx.findLatest("AAPL"))

        idx.onDelete(e2)
        // After deleting the latest, the index entry is removed entirely
        assertNull(idx.findLatest("AAPL"))
    }

    @Test
    fun `does not delete entry when older entity is deleted`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = Event("2", "AAPL", Instant.parse("2024-01-02T10:00:00Z"))

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)
        assertEquals("2", idx.findLatest("AAPL"))

        // Delete the older entity e1
        idx.onDelete(e1)
        // Latest should still be e2
        assertEquals("2", idx.findLatest("AAPL"))
    }

    @Test
    fun `handles entities with null extractors gracefully`() {
        data class OptionalEvent(
            override val id: String,
            val ticker: String?,
            val timestamp: Instant?
        ) : Entity

        val idx = LatestByDateIndex<OptionalEvent, String, Instant>(
            { it.ticker ?: "UNKNOWN" },
            { it.timestamp ?: Instant.EPOCH }
        )

        val e1 = OptionalEvent("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = OptionalEvent("2", null, Instant.parse("2024-01-02T10:00:00Z"))
        val e3 = OptionalEvent("3", "AAPL", null)

        // e2 has null ticker, maps to "UNKNOWN"
        idx.onPut(e2, 0)
        assertEquals("2", idx.findLatest("UNKNOWN"))

        // e1 has both key and date
        idx.onPut(e1, 0)
        assertEquals("1", idx.findLatest("AAPL"))

        // e3 has null date, maps to EPOCH
        idx.onPut(e3, 0)
        // e3 has EPOCH as date, e1 has 2024-01-01, so e1 is still latest
        assertEquals("1", idx.findLatest("AAPL"))
    }

    @Test
    fun `findEquals interface returns set with single element`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = Event("2", "AAPL", Instant.parse("2024-01-02T10:00:00Z"))

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)

        val result = idx.findEquals("AAPL")
        assertEquals(setOf("2"), result)
        assertEquals(1, result.size)
    }

    @Test
    fun `findLatestWithDate returns pair of entity id and date`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val date = Instant.parse("2024-01-02T10:00:00Z")
        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = Event("2", "AAPL", date)

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)

        val result = idx.findLatestWithDate("AAPL")
        assertNotNull(result)
        assertEquals("2", result!!.first)
        assertEquals(date, result.second)
    }

    @Test
    fun `keys returns all tracked keys`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val e1 = Event("1", "AAPL", Instant.parse("2024-01-01T10:00:00Z"))
        val e2 = Event("2", "GOOGL", Instant.parse("2024-01-02T10:00:00Z"))
        val e3 = Event("3", "MSFT", Instant.parse("2024-01-03T10:00:00Z"))

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)
        idx.onPut(e3, 0)

        assertEquals(setOf("AAPL", "GOOGL", "MSFT"), idx.keys())
    }

    @Test
    fun `works with comparable types other than Instant`() {
        data class NumericEvent(
            override val id: String,
            val category: String,
            val value: Int
        ) : Entity

        val idx = LatestByDateIndex<NumericEvent, String, Int>(
            { it.category },
            { it.value }
        )

        val e1 = NumericEvent("1", "CAT-A", 100)
        val e2 = NumericEvent("2", "CAT-A", 500)
        val e3 = NumericEvent("3", "CAT-A", 300)

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)
        idx.onPut(e3, 0)

        assertEquals("2", idx.findLatest("CAT-A"))
        assertEquals(500, idx.findLatestWithDate("CAT-A")?.second)
    }

    @Test
    fun `handles date equality - keeps first one when dates are equal`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val sameDate = Instant.parse("2024-01-01T10:00:00Z")
        val e1 = Event("1", "AAPL", sameDate)
        val e2 = Event("2", "AAPL", sameDate)

        idx.onPut(e1, 0)
        idx.onPut(e2, 0)

        // e1 is kept because e2's date is not strictly greater
        assertEquals("1", idx.findLatest("AAPL"))
    }

    @Test
    fun `multiple operations - insert, replace, delete, reinsert`() {
        val idx = LatestByDateIndex<Event, String, Instant>(
            { it.ticker },
            { it.timestamp }
        )

        val d1 = Instant.parse("2024-01-01T10:00:00Z")
        val d2 = Instant.parse("2024-01-02T10:00:00Z")
        val d3 = Instant.parse("2024-01-03T10:00:00Z")

        val e1 = Event("1", "AAPL", d1)
        val e2 = Event("2", "AAPL", d2)
        val e3 = Event("3", "AAPL", d3)

        idx.onPut(e1, 0)
        assertEquals("1", idx.findLatest("AAPL"))

        idx.onPut(e2, 0)
        assertEquals("2", idx.findLatest("AAPL"))

        idx.onPut(e3, 0)
        assertEquals("3", idx.findLatest("AAPL"))

        idx.onDelete(e3)
        assertNull(idx.findLatest("AAPL"))

        // Re-insert an older version
        idx.onPut(e2, 0)
        assertEquals("2", idx.findLatest("AAPL"))

        idx.onPut(e3, 0)
        assertEquals("3", idx.findLatest("AAPL"))
    }
}

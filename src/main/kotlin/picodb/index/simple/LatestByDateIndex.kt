package picodb.index.simple

import picodb.Entity
import picodb.index.SecondaryIndex

/**
 * A secondary index that maintains the latest (most recent) entity for each key,
 * determined by a comparable date/timestamp field.
 *
 * This index is optimized for queries like "find the latest version of an entity by key"
 * without requiring in-memory sorting of all matching records.
 *
 * **Important**: Both extractors must return non-null values for every entity added to this index.
 * If your entity has optional fields, handle nulls in your extractor logic or filter entities
 * before indexing them.
 *
 * @param ENTITY The entity type
 * @param KEY The type of the grouping key (e.g., ISIN)
 * @param DATE The comparable date/timestamp type (e.g., Instant, LocalDate)
 *
 * @param keyExtractor Function to extract the grouping key from an entity. Must not return null.
 * @param dateExtractor Function to extract the date/timestamp from an entity. Must not return null.
 */
class LatestByDateIndex<ENTITY : Entity, KEY : Any, DATE : Comparable<DATE>>(
    private val keyExtractor: (ENTITY) -> KEY,
    private val dateExtractor: (ENTITY) -> DATE
) : SecondaryIndex<ENTITY, KEY> {

    /**
     * Maps a grouping key to a pair of (entityId, date) for the latest entity.
     */
    private val index = mutableMapOf<KEY, Pair<String, DATE>>()

    override fun onPut(entity: ENTITY, offset: Long) {
        val key = keyExtractor(entity)
        val date = dateExtractor(entity)

        val current = index[key]
        // Update if this is the first entity for this key, or if it has a later date
        if (current == null || date > current.second) {
            index[key] = entity.id to date
        }
    }

    override fun onDelete(entity: ENTITY) {
        val key = keyExtractor(entity)
        val current = index[key]

        // Only remove if the deleted entity is the current "latest"
        if (current?.first == entity.id) {
            index.remove(key)
        }
    }

    /**
     * Finds the ID of the latest entity for the given key.
     *
     * @param key The grouping key
     * @return The entity ID of the latest version, or null if no matching entity exists
     */
    fun findLatest(key: KEY): String? {
        return index[key]?.first
    }

    /**
     * Finds the entity ID and its corresponding date for the given key.
     *
     * @param key The grouping key
     * @return A pair of (entityId, date) for the latest version, or null if no matching entity exists
     */
    fun findLatestWithDate(key: KEY): Pair<String, DATE>? {
        return index[key]
    }

    /**
     * Returns a copy of all currently tracked keys.
     * Useful for testing and introspection.
     */
    fun keys(): Set<KEY> {
        return index.keys.toSet()
    }

    /**
     * For LatestByDateIndex, this returns a set with a single element (the latest).
     */
    override fun findEquals(key: KEY): Set<String> {
        return findLatest(key)?.let { setOf(it) } ?: emptySet()
    }
}

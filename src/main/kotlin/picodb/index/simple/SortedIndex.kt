package picodb.index.simple

import picodb.Entity
import picodb.index.SecondaryIndex
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap

/**
 * A sorted secondary index for range queries.
 *
 * Writes are synchronized because [ConcurrentSkipListMap.compute] is not atomic: concurrent writers could lose an id
 * from a key's set. Queries don't lock.
 */
open class SortedIndex<ENTITY : Entity, KEY>(
    private val keyExtractor: (ENTITY) -> KEY?
) : SecondaryIndex<ENTITY, KEY> where KEY : Any, KEY : Comparable<KEY> {

    protected val index = ConcurrentSkipListMap<KEY, MutableSet<String>>()

    @Synchronized
    override fun onPut(entity: ENTITY, offset: Long) {
        val key = keyExtractor(entity)
        if (key != null) {
            index.getOrPut(key) { ConcurrentHashMap.newKeySet() }.add(entity.id)
        }
    }

    @Synchronized
    override fun onDelete(entity: ENTITY) {
        val key = keyExtractor(entity)
        if (key != null) {
            index[key]?.remove(entity.id)
            if (index[key]?.isEmpty() == true) {
                index.remove(key)
            }
        }
    }

    override fun findEquals(key: KEY): Set<String> {
        return index[key]?.toSet() ?: emptySet()
    }

    /**
     * Finds all entity IDs within the given range (inclusive).
     * If from is null, it's treated as negative infinity.
     * If to is null, it's treated as positive infinity.
     */
    fun findRange(from: KEY?, to: KEY?): Set<String> {
        val subMap = when {
            from != null && to != null -> index.subMap(from, true, to, true)
            from != null -> index.tailMap(from, true)
            to != null -> index.headMap(to, true)
            else -> index
        }

        return subMap.values.flatten().toSet()
    }

}
package picodb.index.simple

import picodb.Entity
import picodb.index.SecondaryIndex
import java.util.*

/**
 * A TreeMap-based secondary index for range and prefix queries.
 */
open class SortedIndex<ENTITY : Entity, KEY>(
    private val keyExtractor: (ENTITY) -> KEY?
) : SecondaryIndex<ENTITY, KEY> where KEY : Any, KEY : Comparable<KEY> {

    protected val index = TreeMap<KEY, MutableSet<String>>()

    override fun onPut(entity: ENTITY, offset: Long) {
        val key = keyExtractor(entity)
        if (key != null) {
            index.getOrPut(key) { mutableSetOf() }.add(entity.id)
        }
    }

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
package picodb.index.simple

import picodb.Entity
import picodb.index.SecondaryIndex
import java.util.concurrent.ConcurrentHashMap

/**
 * A Hash-based secondary index for exact matches.
 */
class HashIndex<ENTITY : Entity, KEY : Any>(
    private val keyExtractor: (ENTITY) -> KEY?
) : SecondaryIndex<ENTITY, KEY> {

    private val index = ConcurrentHashMap<KEY, MutableSet<String>>()

    override fun onPut(entity: ENTITY, offset: Long) {
        val key = keyExtractor(entity)
        if (key != null) {
            index.compute(key) { _, ids -> (ids ?: ConcurrentHashMap.newKeySet()).apply { add(entity.id) } }
        }
    }

    override fun onDelete(entity: ENTITY) {
        val key = keyExtractor(entity)
        if (key != null) {
            index.computeIfPresent(key) { _, ids -> ids.apply { remove(entity.id) }.takeIf { it.isNotEmpty() } }
        }
    }

    override fun findEquals(key: KEY): Set<String> {
        return index[key]?.toSet() ?: emptySet()
    }
}
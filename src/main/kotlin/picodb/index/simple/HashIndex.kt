package picodb.index.simple

import picodb.Entity
import picodb.index.SecondaryIndex

/**
 * A Hash-based secondary index for exact matches.
 */
class HashIndex<ENTITY : Entity, KEY : Any>(
    private val keyExtractor: (ENTITY) -> KEY?
) : SecondaryIndex<ENTITY, KEY> {

    private val index = mutableMapOf<KEY, MutableSet<String>>()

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
}
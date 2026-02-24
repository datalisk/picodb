package picodb.index

import picodb.Entity

/**
 * A secondary index that maps an entity's key to a set of entity IDs.
 */
interface SecondaryIndex<ENTITY : Entity, KEY : Any> : Index<ENTITY> {

    /**
     * Finds all entity IDs that match the given key.
     */
    fun findEquals(key: KEY): Set<String>

}
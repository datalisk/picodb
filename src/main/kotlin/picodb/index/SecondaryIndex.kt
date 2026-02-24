package picodb.index

import picodb.Entity

interface SecondaryIndex<ENTITY : Entity, KEY : Any> {

    /**
     * Called when an entity is put into the repository.
     */
    fun onPut(entity: ENTITY)

    /**
     * Called when an entity is deleted from the repository.
     */
    fun onDelete(entity: ENTITY)

    /**
     * Finds all entity IDs that match the given key.
     */
    fun findEquals(key: KEY): Set<String>
}


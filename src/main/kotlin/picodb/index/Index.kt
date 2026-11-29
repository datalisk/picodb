package picodb.index

import picodb.Entity

/**
 * Common interface for primary and secondary indices in the repository.
 *
 * Implementations must be thread-safe: queries run concurrently with [onPut] and [onDelete] without external locking.
 */
interface Index<in ENTITY : Entity> {

    /**
     * Called when an entity is put into the repository.
     */
    fun onPut(entity: ENTITY, offset: Long)

    /**
     * Called when an entity is deleted from the repository.
     */
    fun onDelete(entity: ENTITY)

}


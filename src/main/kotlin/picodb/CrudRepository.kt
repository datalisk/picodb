package picodb

/**
 * Minimal CRUD contract for a document store.
 *
 * Design constraints:
 * - Last-write-wins: for a given `id`, the most recently stored entity defines the current state.
 * - Single-process: concurrency and multi-process access are out of scope.
 * - Simple and predictable: provides basic storage and retrieval without complex query logic.
 */
interface CrudRepository<T : Entity> {
    /**
     * Store or replace an entity.
     * If an entity with the same [Entity.id] already exists, it is replaced.
     */
    suspend fun put(entity: T)

    /**
     * Remove the entity with the given [id].
     * If the entity does not exist, this operation has no effect.
     */
    suspend fun delete(id: String)

    /**
     * Stream all current entities as a [Sequence].
     */
    suspend fun scan(): Sequence<T>
}


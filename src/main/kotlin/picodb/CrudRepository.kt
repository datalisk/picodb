package picodb

import kotlinx.coroutines.flow.Flow
import java.io.Closeable

/**
 * Minimal CRUD contract for a document store.
 *
 * Design constraints:
 * - Last-write-wins: for a given `id`, the most recently stored entity defines the current state.
 * - Single-process: safe for concurrent use within one process; multi-process access is out of scope.
 * - Simple and predictable: provides basic storage and retrieval without complex query logic.
 */
interface CrudRepository<T : Entity> : Closeable {
    /**
     * Store or replace an entity.
     * If an entity with the same [Entity.id] already exists, it is replaced.
     */
    suspend fun put(entity: T)

    /**
     * Store or replace a batch of entities.
     */
    suspend fun putAll(entities: List<T>)

    /**
     * Retrieve an entity by its [id].
     * Returns `null` if the entity does not exist or has been deleted.
     */
    suspend fun findById(id: String): T?

    /**
     * Remove the entity with the given [id].
     * If the entity does not exist, this operation has no effect.
     */
    suspend fun delete(id: String)

    /**
     * Remove all entities with the given [ids].
     * If an entity does not exist, it is ignored.
     */
    suspend fun deleteAll(ids: List<String>)

    /**
     * Stream all current entities. The set of entities is fixed when collection starts.
     */
    fun scan(): Flow<T>
}


package picodb

interface CrudRepository<T> {
    suspend fun put(id: String, entity: T)
    suspend fun delete(id: String)
    suspend fun scan(): Sequence<T>
}


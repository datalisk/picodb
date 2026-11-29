package picodb

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import picodb.index.IndexBuilder
import picodb.index.PrimaryIndex
import picodb.index.SecondaryIndex
import picodb.storage.AppendOnlyStorage
import picodb.storage.LogRecord
import picodb.storage.Operation

/**
 * Base implementation of [CrudRepository] using JSON serialization.
 *
 * Concurrency: writers are serialized by [writeMutex] across append and index update, so indices are updated in
 * append order. Readers query the thread-safe indices without locking and never wait for a disk write. Each index
 * is updated on its own, so a reader can see a batch partially applied, or an id in a secondary index that
 * [findById] no longer or not yet returns.
 */
abstract class BaseRepository<ENTITY_TYPE : Entity>(
    protected val storage: AppendOnlyStorage,
    protected val secondaryIndices: List<SecondaryIndex<ENTITY_TYPE, *>> = emptyList(),
    protected val serializer: KSerializer<ENTITY_TYPE>
) : CrudRepository<ENTITY_TYPE> {
    protected val json = Json { encodeDefaults = true }
    private val logger = LoggerFactory.getLogger(javaClass)
    private val primaryIndex = PrimaryIndex()
    private val writeMutex = Mutex()

    val entityName = storage.entityClassName

    /**
     * Builds the indices from the storage. Subclasses have a private constructor and call this in their factory,
     * so that no instance with empty indices escapes.
     */
    protected suspend fun open() = writeMutex.withLock {
        logger.info("Opening repository for {}", storage)

        withContext(Dispatchers.IO) {
            IndexBuilder.initPrimaryIndex(primaryIndex, storage.readAllRecords())

            val liveOffsets = primaryIndex.values.toHashSet()
            IndexBuilder.initSecondaryIndices(
                recordsWithOffset = storage.readAllRecords().filter { (offset, _) -> offset in liveOffsets },
                secondaryIndices = secondaryIndices,
                decoder = ::decode
            )
        }
    }

    protected fun decode(elem: JsonElement): ENTITY_TYPE {
        return json.decodeFromJsonElement(serializer, elem)
    }

    override suspend fun put(entity: ENTITY_TYPE) {
        putAll(listOf(entity))
    }

    override suspend fun putAll(entities: List<ENTITY_TYPE>) {
        if (entities.isEmpty()) return

        val startTime = System.currentTimeMillis()

        writeMutex.withLock {
            val offsets = storage.appendBatch(entities.map { entity ->
                val elem: JsonElement = json.encodeToJsonElement(serializer, entity)
                LogRecord(Operation.PUT, id = entity.id, data = elem)
            })

            for (i in entities.indices) {
                val e = entities[i]
                val offset = offsets[i]
                primaryIndex.onPut(e, offset)
                for (idx in secondaryIndices) idx.onPut(e, offset)
            }
        }

        val duration = System.currentTimeMillis() - startTime
        logger.debug("PUT_ALL count={} finished in {}ms", entities.size, duration)
    }

    override suspend fun findById(id: String): ENTITY_TYPE? {
        val offset = primaryIndex[id] ?: return null
        val (_, record) = storage.readRecordsAt(listOf(offset)).single()
        return record.data?.let { decode(it) }
    }

    override suspend fun delete(id: String) {
        deleteAll(listOf(id))
    }

    override suspend fun deleteAll(ids: List<String>) {
        if (ids.isEmpty()) return
        logger.debug("DELETE_ALL count={}", ids.size)

        writeMutex.withLock {
            val offsetsToFetch = ids.mapNotNull { primaryIndex[it] }

            val existingEntities = storage.readRecordsAt(offsetsToFetch).mapNotNull { (_, record) ->
                record.data?.let { decode(it) }
            }.toList()

            storage.appendBatch(ids.map { id ->
                LogRecord(Operation.DELETE, id = id, data = null)
            })

            for (e in existingEntities) {
                primaryIndex.onDelete(e)
                for (idx in secondaryIndices) idx.onDelete(e)
            }
        }
    }

    override fun scan(): Flow<ENTITY_TYPE> = flow {
        logger.debug("SCAN start")
        var emitCount = 0
        try {
            val offsets = primaryIndex.values.toList()
            storage.readRecordsAt(offsets).collect { (_, record) ->
                val elem = record.data
                if (elem != null) {
                    emit(decode(elem))
                    emitCount++
                }
            }
        } finally {
            logger.debug("SCAN finish; emitted={}", emitCount)
        }
    }

    override fun close() {
        logger.info("Closing repository for {}", storage)
        storage.close()
    }

    fun getPrimaryIndexSize(): Int = primaryIndex.size

}

package picodb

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
 */
abstract class BaseRepository<ENTITY_TYPE : Entity>(
    protected val storage: AppendOnlyStorage,
    protected val secondaryIndices: List<SecondaryIndex<ENTITY_TYPE, *>> = emptyList(),
    protected val serializer: KSerializer<ENTITY_TYPE>
) : CrudRepository<ENTITY_TYPE> {
    protected val json = Json { encodeDefaults = true }
    private val logger = LoggerFactory.getLogger(javaClass)
    private val primaryIndex: PrimaryIndex

    val entityName = storage.entityClassName

    init {
        logger.info("Initializing repository for {}", storage)

        primaryIndex = IndexBuilder.createPrimaryIndex(storage.readAllRecords())

        IndexBuilder.initSecondaryIndices(
            recordsWithOffset = storage.readRecordsAt(primaryIndex.values),
            secondaryIndices = secondaryIndices,
            decoder = ::decode
        )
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

        val offsets = storage.appendBatch(entities.map { entity ->
            val elem: JsonElement = json.encodeToJsonElement(serializer, entity)
            LogRecord(Operation.PUT, id = entity.id, data = elem)
        })

        // update indices
        for (i in entities.indices) {
            val e = entities[i]
            val offset = offsets[i]
            primaryIndex.onPut(e, offset)
            for (idx in secondaryIndices) idx.onPut(e, offset)
        }

        val duration = System.currentTimeMillis() - startTime
        logger.debug("PUT_ALL count={} finished in {}ms", entities.size, duration)
    }

    override suspend fun findById(id: String): ENTITY_TYPE? {
        val offset = primaryIndex[id] ?: return null
        val (_, record) = storage.readRecordsAt(listOf(offset)).first()
        return record.data?.let { decode(it) }
    }

    override suspend fun delete(id: String) {
        deleteAll(listOf(id))
    }

    override suspend fun deleteAll(ids: List<String>) {
        if (ids.isEmpty()) return
        logger.debug("DELETE_ALL count={}", ids.size)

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

    override suspend fun scan(): Sequence<ENTITY_TYPE> {
        logger.debug("SCAN start")
        var yieldCount = 0
        return sequence {
            try {
                val records = storage.readRecordsAt(primaryIndex.values)
                for ((_, record) in records) {
                    val elem = record.data
                    if (elem != null) {
                        val entity = decode(elem)
                        yield(entity)
                        yieldCount++
                    }
                }
            } finally {
                logger.debug("SCAN finish; yielded={}", yieldCount)
            }
        }
    }

    override fun close() {
        logger.info("Closing repository for {}", storage)
        storage.close()
    }

    fun getPrimaryIndexSize(): Int = primaryIndex.size

}
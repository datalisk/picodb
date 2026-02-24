package picodb

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer
import org.slf4j.LoggerFactory
import picodb.index.IndexBuilder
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
    private val primaryIndex: MutableMap<String, Long>

    init {
        logger.info("Initializing repository for {}", storage)
        val result = IndexBuilder.buildPrimaryIndex(storage.readRecordsWithOffset())
        primaryIndex = result.index
        logger.info("Index rebuild finished in {}ms. Indexed live entities: {}", result.durationMs, primaryIndex.size)

        // init secondary indices
        val secondaryResult =
            IndexBuilder.initSecondaryIndices(storage, primaryIndex, secondaryIndices, serializer, json)
        if (secondaryIndices.isNotEmpty()) {
            logger.info(
                "Rebuilt {} secondary indices for {} live entities in {}ms",
                secondaryIndices.size,
                secondaryResult.count,
                secondaryResult.durationMs
            )
        }
    }

    override suspend fun put(entity: ENTITY_TYPE) {
        putAll(listOf(entity))
    }

    override suspend fun putAll(entities: List<ENTITY_TYPE>) {
        if (entities.isEmpty()) return
        val startTime = System.currentTimeMillis()
        val records = entities.map { entity ->
            val elem: JsonElement = json.encodeToJsonElement(serializer, entity)
            LogRecord(Operation.PUT, id = entity.id, data = elem)
        }
        val offsets = storage.appendBatch(records)
        for (i in entities.indices) {
            val e = entities[i]
            primaryIndex[e.id] = offsets[i]
        }
        // update secondary indices after append to maintain deterministic order
        if (secondaryIndices.isNotEmpty()) {
            for (e in entities) for (idx in secondaryIndices) idx.onPut(e)
        }
        val duration = System.currentTimeMillis() - startTime
        logger.debug("PUT_ALL count={} finished in {}ms", entities.size, duration)
    }

    override suspend fun findById(id: String): ENTITY_TYPE? {
        val offset = primaryIndex[id] ?: return null
        val record = storage.readRecordAt(offset)
        return record.data?.let { json.decodeFromJsonElement(serializer, it) }
    }

    override suspend fun delete(id: String) {
        deleteAll(listOf(id))
    }

    override suspend fun deleteAll(ids: List<String>) {
        if (ids.isEmpty()) return
        logger.debug("DELETE_ALL count={}", ids.size)
        val existing = ids.mapNotNull { id ->
            val e = findById(id)
            if (e != null) id to e else null
        }.toMap()
        val records = ids.map { id ->
            LogRecord(Operation.DELETE, id = id, data = null)
        }
        storage.appendBatch(records)
        for (id in ids) {
            primaryIndex.remove(id)
        }
        if (secondaryIndices.isNotEmpty()) {
            for ((_, e) in existing) for (idx in secondaryIndices) idx.onDelete(e)
        }
    }

    override suspend fun scan(): Sequence<ENTITY_TYPE> {
        logger.debug("SCAN start")
        var yieldCount = 0
        return sequence {
            try {
                val records = storage.readRecordsAt(primaryIndex.values)
                for (record in records) {
                    val elem = record.data
                    if (elem != null) {
                        val entity = json.decodeFromJsonElement(serializer, elem)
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

    protected fun getIndexSize(): Int = primaryIndex.size

}
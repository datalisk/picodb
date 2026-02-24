package picodb

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer
import org.slf4j.LoggerFactory
import picodb.storage.AppendOnlyStorage
import picodb.storage.LogRecord
import picodb.storage.Operation

/**
 * Base implementation of [CrudRepository] using JSON serialization.
 *
 * Specific storage and indexing strategies are deferred to the [AppendOnlyStorage]
 * and the implementation of [scan].
 */
abstract class BaseRepository<T : Entity>(
    protected val storage: AppendOnlyStorage,
    protected val serializer: KSerializer<T>
) : CrudRepository<T> {
    protected val json = Json { encodeDefaults = true }
    private val logger = LoggerFactory.getLogger(javaClass)
    private val primaryIndex: MutableMap<String, Long>

    init {
        logger.info("Initializing repository for {}", storage)
        val result = IndexBuilder.buildPrimaryIndex(storage.readRecordsWithOffset())
        primaryIndex = result.index
        logger.info("Index rebuild finished in {}ms. Indexed live entities: {}", result.durationMs, primaryIndex.size)
    }

    override suspend fun put(entity: T) {
        logger.debug("PUT id={} entityClass={}", entity.id, entity.javaClass.simpleName)
        val elem: JsonElement = json.encodeToJsonElement(serializer, entity)
        val offset = storage.append(LogRecord(Operation.PUT, id = entity.id, data = elem))
        primaryIndex[entity.id] = offset
    }

    override suspend fun putAll(entities: List<T>) {
        if (entities.isEmpty()) return
        val startTime = System.currentTimeMillis()
        val records = entities.map { entity ->
            val elem: JsonElement = json.encodeToJsonElement(serializer, entity)
            LogRecord(Operation.PUT, id = entity.id, data = elem)
        }
        val offsets = storage.appendBatch(records)
        for (i in entities.indices) {
            primaryIndex[entities[i].id] = offsets[i]
        }
        val duration = System.currentTimeMillis() - startTime
        logger.debug("PUT_ALL count={} finished in {}ms", entities.size, duration)
    }

    override suspend fun findById(id: String): T? {
        val offset = primaryIndex[id] ?: return null
        val record = storage.readRecordAt(offset)
        return record.data?.let { json.decodeFromJsonElement(serializer, it) }
    }

    override suspend fun delete(id: String) {
        logger.debug("DELETE id={}", id)
        storage.append(LogRecord(Operation.DELETE, id = id, data = null))
        primaryIndex.remove(id)
    }

    override suspend fun deleteAll(ids: List<String>) {
        if (ids.isEmpty()) return
        logger.debug("DELETE_ALL count={}", ids.size)
        val records = ids.map { id ->
            LogRecord(Operation.DELETE, id = id, data = null)
        }
        storage.appendBatch(records)
        for (id in ids) {
            primaryIndex.remove(id)
        }
    }

    override suspend fun scan(): Sequence<T> {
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

    companion object {
        inline fun <reified T : Entity> of(log: AppendOnlyStorage): BaseRepository<T> =
            object : BaseRepository<T>(log, serializer()) {}
    }
}
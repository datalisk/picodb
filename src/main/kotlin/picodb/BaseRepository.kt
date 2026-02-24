package picodb

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.serializer
import org.slf4j.LoggerFactory
import picodb.log.AppendOnlyLog
import picodb.log.LogRecord
import picodb.log.Operation

/**
 * Base implementation of [CrudRepository] using JSON serialization.
 *
 * Specific storage and indexing strategies are deferred to the [AppendOnlyLog]
 * and the implementation of [scan].
 */
abstract class BaseRepository<T : Entity>(
    protected val log: AppendOnlyLog,
    protected val serializer: KSerializer<T>
) : CrudRepository<T> {
    protected val json = Json { encodeDefaults = true }
    private val logger = LoggerFactory.getLogger(javaClass)

    init {
        logger.info("Initialized repository for ${log}")
    }

    override suspend fun put(entity: T) {
        logger.debug("PUT id={} entityClass={}", entity.id, entity.javaClass.simpleName)
        val elem: JsonElement = json.encodeToJsonElement(serializer, entity)
        log.append(LogRecord(Operation.PUT, id = entity.id, data = elem))
    }

    override suspend fun delete(id: String) {
        logger.debug("DELETE id={}", id)
        log.append(LogRecord(Operation.DELETE, id = id, data = null))
    }

    override suspend fun scan(): Sequence<T> {
        logger.debug("SCAN start")
        // First pass: track last index and last operation per id
        val lastIndex = mutableMapOf<String, Int>()
        val lastOp = mutableMapOf<String, Operation>()
        var idx = 0
        for (rec in log.readRecords()) {
            lastIndex[rec.id] = idx
            lastOp[rec.id] = rec.op
            idx++
        }

        // Second pass: stream only final live entities
        var yieldCount = 0
        return sequence {
            var idx2 = 0
            try {
                for (rec in log.readRecords()) {
                    if (rec.op == Operation.PUT && lastOp[rec.id] == Operation.PUT && lastIndex[rec.id] == idx2) {
                        val elem = rec.data
                        if (elem != null) {
                            val entity = json.decodeFromJsonElement(serializer, elem)
                            yield(entity)
                            yieldCount++
                        }
                    }
                    idx2++
                }
            } finally {
                logger.debug("SCAN finish; yielded={}", yieldCount)
            }
        }.also {
            // Log when the sequence is fully consumed by attaching onClose-like behavior is not trivial.
            // We log finish after creation for symmetry and leave detailed finish logging to consumers if needed.
            logger.debug(
                "SCAN prepared; liveIds={} (may log finish on consumer side)",
                lastOp.count { it.value == Operation.PUT })
        }
    }

    companion object {
        inline fun <reified T : Entity> of(log: AppendOnlyLog): BaseRepository<T> =
            object : BaseRepository<T>(log, serializer()) {}
    }
}
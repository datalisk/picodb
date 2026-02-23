package picodb

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import picodb.log.AppendOnlyLog
import picodb.log.LogRecord
import picodb.log.Operation

abstract class BaseRepository<T>(
    protected val log: AppendOnlyLog,
    protected val serializer: KSerializer<T>
) : CrudRepository<T> {
    protected val json = Json { encodeDefaults = true }

    override suspend fun put(id: String, entity: T) {
        val elem: JsonElement = json.encodeToJsonElement(serializer, entity)
        log.append(LogRecord(Operation.PUT, id = id, data = elem))
    }

    override suspend fun delete(id: String) {
        log.append(LogRecord(Operation.DELETE, id = id, data = null))
    }

    override suspend fun scan(): Sequence<T> {
        val state = linkedMapOf<String, JsonElement?>()
        for (rec in log.readRecords()) {
            when (rec.op) {
                Operation.PUT -> state[rec.id] = rec.data
                Operation.DELETE -> state[rec.id] = null
            }
        }
        return state.asSequence().mapNotNull { (_, elem) ->
            elem?.let { json.decodeFromJsonElement(serializer, it) }
        }
    }
}
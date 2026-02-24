package picodb.index

import picodb.storage.LogRecord
import picodb.storage.Operation

data class BuildResult<T>(val index: T, val durationMs: Long)

data class SecondaryIndexInitResult(val count: Int, val durationMs: Long)

object IndexBuilder {

    fun buildPrimaryIndex(
        records: Sequence<Pair<Long, LogRecord>>
    ): BuildResult<MutableMap<String, Long>> {
        val startTime = System.currentTimeMillis()
        val index = mutableMapOf<String, Long>()
        for ((offset, record) in records) {
            when (record.op) {
                Operation.PUT -> index[record.id] = offset
                Operation.DELETE -> index.remove(record.id)
            }
        }
        val duration = System.currentTimeMillis() - startTime
        return BuildResult(index, duration)
    }

    fun <ENTITY_TYPE : picodb.Entity> initSecondaryIndices(
        storage: picodb.storage.AppendOnlyStorage,
        primaryIndex: Map<String, Long>,
        secondaryIndices: List<SecondaryIndex<ENTITY_TYPE, *>>,
        serializer: kotlinx.serialization.KSerializer<ENTITY_TYPE>,
        json: kotlinx.serialization.json.Json
    ): SecondaryIndexInitResult {
        if (secondaryIndices.isEmpty()) return SecondaryIndexInitResult(0, 0)
        val start = System.currentTimeMillis()
        val records = storage.readRecordsAt(primaryIndex.values)
        var count = 0
        for (record in records) {
            val elem = record.data ?: continue
            val entity = json.decodeFromJsonElement(serializer, elem)
            for (idx in secondaryIndices) idx.onPut(entity)
            count++
        }
        val duration = System.currentTimeMillis() - start
        return SecondaryIndexInitResult(count, duration)
    }

}

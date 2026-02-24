package picodb

import kotlinx.serialization.json.JsonElement
import picodb.storage.LogRecord
import picodb.storage.Operation

data class BuildResult<T>(val index: T, val durationMs: Long)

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

    fun <K> buildSecondaryIndex(
        records: Sequence<Pair<Long, LogRecord>>,
        keyExtractor: (JsonElement) -> K?
    ): BuildResult<MutableMap<K, MutableSet<String>>> {
        val startTime = System.currentTimeMillis()
        val index = mutableMapOf<K, MutableSet<String>>()
        for ((_, record) in records) {
            val key = record.data?.let { keyExtractor(it) }
            if (key != null) {
                when (record.op) {
                    Operation.PUT -> index.getOrPut(key) { mutableSetOf() }.add(record.id)
                    Operation.DELETE -> index[key]?.remove(record.id)
                }
            }
        }
        val duration = System.currentTimeMillis() - startTime
        return BuildResult(index, duration)
    }
}

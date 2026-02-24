package picodb.index

import org.slf4j.LoggerFactory
import picodb.storage.LogRecord
import picodb.storage.Operation

object IndexBuilder {

    private val logger = LoggerFactory.getLogger(javaClass)

    fun createPrimaryIndex(
        records: Sequence<Pair<Long, LogRecord>>
    ): PrimaryIndex {
        val startTime = System.currentTimeMillis()
        val index = PrimaryIndex()
        for ((offset, record) in records) {
            when (record.op) {
                Operation.PUT -> index.onPut(object : picodb.Entity {
                    override val id: String = record.id
                }, offset)
                Operation.DELETE -> index.remove(record.id)
            }
        }
        val duration = System.currentTimeMillis() - startTime
        logger.info("Primary index created in {}ms. Indexed live entities: {}", duration, index.size)
        return index
    }

    fun <ENTITY_TYPE : picodb.Entity> initSecondaryIndices(
        recordsWithOffset: Sequence<Pair<Long, LogRecord>>,
        secondaryIndices: List<SecondaryIndex<ENTITY_TYPE, *>>,
        decoder: (kotlinx.serialization.json.JsonElement) -> ENTITY_TYPE
    ) {
        if (secondaryIndices.isEmpty()) return
        val start = System.currentTimeMillis()
        var count = 0
        for ((offset, record) in recordsWithOffset) {
            val elem = record.data ?: continue
            val entity = decoder(elem)
            for (idx in secondaryIndices) idx.onPut(entity, offset)
            count++
        }
        val duration = System.currentTimeMillis() - start
        logger.info("Initialized {} secondary indices for {} live entities in {}ms", secondaryIndices.size, count, duration)
    }

}

package picodb.index

import picodb.Entity
import java.util.concurrent.ConcurrentHashMap

/**
 * The primary index that maps entity ID to a single storage offset.
 */
class PrimaryIndex : Index<Entity> {

    private val index = ConcurrentHashMap<String, Long>()

    override fun onPut(entity: Entity, offset: Long) {
        index[entity.id] = offset
    }

    override fun onDelete(entity: Entity) {
        index.remove(entity.id)
    }

    fun remove(id: String) {
        index.remove(id)
    }

    operator fun get(id: String): Long? = index[id]

    val size: Int get() = index.size

    val values: Collection<Long> get() = index.values

}

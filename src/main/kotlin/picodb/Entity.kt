package picodb

/**
 * Marker interface for persistable entities.
 * `id` is a String owned by the entity itself.
 */
interface Entity {
    val id: String
}

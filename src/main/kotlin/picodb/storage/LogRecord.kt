package picodb.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
enum class Operation {
    PUT, DELETE
}

@Serializable
data class LogRecord(
    val op: Operation,
    val id: String,
    val data: JsonElement? = null
)

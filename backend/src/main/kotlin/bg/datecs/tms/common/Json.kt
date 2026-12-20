package bg.datecs.tms.common

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Толерантно четене на JSON от терминалите (заданието, раздел "POS API"). */
object Json {
    val mapper: ObjectMapper = jacksonObjectMapper()
        .registerModule(JavaTimeModule())
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    /** Празно тяло = празен обект. Невалиден JSON = null. */
    fun parseOrNull(body: String?): JsonNode? =
        if (body.isNullOrBlank()) mapper.createObjectNode()
        else try { mapper.readTree(body) } catch (_: Exception) { null }

    fun write(value: Any?): String = mapper.writeValueAsString(value)

    @Suppress("UNCHECKED_CAST")
    fun toMap(json: String?): Map<String, Any?> =
        if (json.isNullOrBlank()) emptyMap() else mapper.readValue(json, Map::class.java) as Map<String, Any?>
}

/**
 * Поле по едно от няколко имена; ако няма точно съвпадение – без значение от главни/малки букви
 * (xparams / xParams, datawireUrl / dataWireUrl). Стойност null се приема за липсваща.
 */
fun JsonNode.field(vararg names: String): JsonNode? {
    if (!isObject) return null
    for (n in names) get(n)?.let { if (!it.isNull) return it }
    for ((k, v) in properties()) {
        if (!v.isNull && names.any { it.equals(k, ignoreCase = true) }) return v
    }
    return null
}

fun JsonNode.obj(vararg names: String): JsonNode? = field(*names)?.takeIf { it.isObject }

fun JsonNode.text(vararg names: String): String? =
    field(*names)?.takeIf { it.isValueNode }?.asText()?.trim()?.takeIf { it.isNotEmpty() }

/** true / "true" / 1 */
fun JsonNode.bool(vararg names: String): Boolean? = field(*names)?.let {
    when {
        it.isBoolean -> it.booleanValue()
        it.isNumber -> it.intValue() != 0
        it.isTextual -> when (it.textValue().trim().lowercase()) {
            "true", "1", "yes", "y" -> true
            "false", "0", "no", "n" -> false
            else -> null
        }
        else -> null
    }
}

fun JsonNode.int(vararg names: String): Int? = field(*names)?.let {
    when {
        it.isNumber -> it.intValue()
        it.isTextual -> it.textValue().trim().toIntOrNull()
        else -> null
    }
}

/** ISO-8601 (без зона = UTC), epoch милисекунди/секунди или "yyyy-MM-dd HH:mm:ss". */
fun parseInstantLenient(value: String?): OffsetDateTime? {
    if (value.isNullOrBlank()) return null
    val v = value.trim()
    v.toLongOrNull()?.let { n ->
        val instant = if (n > 100_000_000_000L) Instant.ofEpochMilli(n) else Instant.ofEpochSecond(n)
        return instant.atOffset(ZoneOffset.UTC)
    }
    runCatching { return OffsetDateTime.parse(v) }
    runCatching { return LocalDateTime.parse(v).atOffset(ZoneOffset.UTC) }
    runCatching { return LocalDateTime.parse(v, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")).atOffset(ZoneOffset.UTC) }
    return null
}

/** Отговорите не носят празни полета. */
fun MutableMap<String, Any?>.putNotNull(key: String, value: Any?) {
    if (value != null) put(key, value)
}

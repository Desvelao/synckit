package dev.synckit.server.dsl

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/** Raised by validators and hooks to reject a change with VALIDATION_FAILED. */
class ValidationException(message: String) : RuntimeException(message)

/**
 * Read access to a record's payload for validators, merges and hooks. Missing or mistyped fields throw
 * [ValidationException], so `validate { it.string("name") }` rejects records without a name.
 */
open class RecordData(
    val type: String,
    val id: String,
    val spaceId: String,
    open val fields: JsonObject,
) {
    operator fun get(name: String): JsonElement? = fields[name]
    fun has(name: String): Boolean = fields[name] != null && fields[name] !is JsonNull

    fun string(name: String): String = stringOrNull(name) ?: missing(name, "string")
    fun stringOrNull(name: String): String? = (fields[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    fun long(name: String): Long = longOrNull(name) ?: missing(name, "integer")
    fun longOrNull(name: String): Long? = (fields[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull

    fun double(name: String): Double = doubleOrNull(name) ?: missing(name, "number")
    fun doubleOrNull(name: String): Double? = (fields[name] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull

    fun boolean(name: String): Boolean = booleanOrNull(name) ?: missing(name, "boolean")
    fun booleanOrNull(name: String): Boolean? = (fields[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

    private fun missing(name: String, kind: String): Nothing =
        throw ValidationException("$type.$name must be a $kind")

    override fun toString() = "RecordData($type/$id in $spaceId: $fields)"
}

/** A record as stored after a write (for afterWrite hooks). */
class StoredRecord(
    type: String,
    id: String,
    spaceId: String,
    fields: JsonObject,
    val serverSeq: Long,
    val deleted: Boolean,
    val updatedBy: String?,
) : RecordData(type, id, spaceId, fields)

/** A write about to happen (for beforeWrite hooks): fields can be replaced, or the write rejected. */
class PendingWrite(
    type: String,
    id: String,
    spaceId: String,
    override var fields: JsonObject,
    val deleted: Boolean,
    /** The stored copy before this write, null for a new record. */
    val previous: StoredRecord?,
) : RecordData(type, id, spaceId, fields) {
    fun reject(message: String): Nothing = throw ValidationException(message)
}

/** A payload being upgraded from an older app schema. */
class UpcastRecord(val type: String, var fields: MutableMap<String, JsonElement>) {
    fun rename(from: String, to: String) {
        fields.remove(from)?.let { fields[to] = it }
    }
    fun remove(name: String) { fields.remove(name) }
    fun set(name: String, value: JsonElement) { fields[name] = value }
    fun set(name: String, value: String?) { fields[name] = JsonPrimitive(value) }
    fun set(name: String, value: Number?) { fields[name] = JsonPrimitive(value) }
    fun set(name: String, value: Boolean?) { fields[name] = JsonPrimitive(value) }
    fun setDefault(name: String, value: JsonElement) { fields.putIfAbsent(name, value) }
    operator fun get(name: String): JsonElement? = fields[name]
}

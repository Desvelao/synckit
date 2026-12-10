package dev.synckit.server.records

import dev.synckit.server.dsl.StoredRecord
import kotlinx.serialization.json.JsonObject
import java.sql.Connection

/**
 * What hooks can do inside the push transaction. Server-side writes skip validators and role checks
 * (the app is trusted) but get new server_seq values, so every device pulls them.
 */
class HookScope internal constructor(
    /** The push transaction, for the app's own tables. */
    val connection: Connection,
    /** The user whose push triggered the hook (null for jobs/admin). */
    val userId: String?,
    private val engine: RecordsEngine,
    internal val depth: Int,
) {
    /** The live record of [type] with [id], in any space. */
    fun find(type: String, id: String): StoredRecord? = engine.findLive(connection, type, id)?.toStored()

    /** Live records of [type] in [spaceId], optionally where the top-level string field [field] equals [equals]. */
    fun findRecords(spaceId: String, type: String, field: String? = null, equals: String? = null): List<StoredRecord> =
        engine.findInSpace(connection, spaceId, type, field, equals).map { it.toStored() }

    /** Moves a live record (and its attachments) to [toSpaceId]; runs onShare hooks of its type. */
    fun moveRecord(type: String, id: String, toSpaceId: String): StoredRecord? =
        engine.serverMove(this, type, id, toSpaceId)

    /** Creates or replaces a record's whole payload. */
    fun upsert(type: String, id: String, spaceId: String, fields: JsonObject): StoredRecord =
        engine.serverUpsert(this, type, id, spaceId, fields)

    /** Deletes a live record (tombstone). Returns false when there was none. */
    fun delete(type: String, id: String): Boolean = engine.serverDelete(this, type, id)

    internal fun nested(): HookScope {
        check(depth < MAX_DEPTH) { "Hooks nested more than $MAX_DEPTH levels deep" }
        return HookScope(connection, userId, engine, depth + 1)
    }

    private companion object { const val MAX_DEPTH = 8 }
}

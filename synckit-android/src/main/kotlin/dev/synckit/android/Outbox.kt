package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.AttachmentRef
import dev.synckit.protocol.model.Change
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * The outbox: one row per record and server with local changes not yet accepted by that server.
 *
 * Call [record] in the same transaction as the local write (client contract rule 2), e.g. inside
 * `roomDb.withTransaction { dao.update(x); Outbox.record(roomDb.openHelper.writableDatabase, ...) }`.
 * Repeated edits merge into one row; the base_seq of the first edit is kept.
 *
 * `server` is the [ServerRef] id of the connection the change goes to; it defaults to
 * [ServerRef.DEFAULT_ID], so a single-server app never passes it.
 */
object Outbox {
    data class Entry(
        val type: String,
        val id: String,
        val spaceId: String,
        val baseSeq: Long,
        val fields: JsonObject,
        val deleted: Boolean,
        val attachments: List<AttachmentRef>?,
        val version: Long,
        val server: String = ServerRef.DEFAULT_ID,
    ) {
        fun toChange() = Change(type, id, spaceId, baseSeq, fields, deleted, attachments)
    }

    private val refs = ListSerializer(AttachmentRef.serializer())

    /**
     * Records a local change: [fields] are the changed fields (all fields for a new record), [baseSeq] the
     * record's `server_seq` before the change (0 when new). [attachments], when given, is the record's
     * full attachment list.
     */
    fun record(
        db: SupportSQLiteDatabase,
        type: String,
        id: String,
        spaceId: String,
        fields: JsonObject,
        baseSeq: Long,
        attachments: List<AttachmentRef>? = null,
        server: String = ServerRef.DEFAULT_ID,
    ) = db.inTransaction {
        val prev = get(this, type, id, server)
        val merged = if (prev == null || prev.deleted) fields else JsonObject(prev.fields + fields)
        write(this, Entry(type, id, spaceId, prev?.baseSeq ?: baseSeq, merged, false, attachments ?: prev?.attachments, (prev?.version ?: 0) + 1, server))
    }

    /** Records a local delete. */
    fun recordDelete(
        db: SupportSQLiteDatabase, type: String, id: String, spaceId: String, baseSeq: Long, server: String = ServerRef.DEFAULT_ID,
    ) = db.inTransaction {
        val prev = get(this, type, id, server)
        if (prev != null && prev.baseSeq == 0L && !prev.deleted) {
            // Created and deleted before it ever synced: nothing to tell the server.
            delete("synckit_outbox", "server_id = ? AND type = ? AND id = ?", arrayOf(server, type, id))
        } else {
            write(this, Entry(type, id, spaceId, prev?.baseSeq ?: baseSeq, JsonObject(emptyMap()), true, null, (prev?.version ?: 0) + 1, server))
        }
    }

    fun get(db: SupportSQLiteDatabase, type: String, id: String, server: String = ServerRef.DEFAULT_ID): Entry? =
        db.rows("SELECT * FROM synckit_outbox WHERE server_id = ? AND type = ? AND id = ?", server, type, id, read = ::entry).firstOrNull()

    fun pending(db: SupportSQLiteDatabase, limit: Int = 500, server: String = ServerRef.DEFAULT_ID): List<Entry> =
        db.rows("SELECT * FROM synckit_outbox WHERE server_id = ? ORDER BY rowid LIMIT ?", server, limit, read = ::entry)

    /** Pending changes of [server], or of every server when null. */
    fun count(db: SupportSQLiteDatabase, server: String? = ServerRef.DEFAULT_ID): Int =
        if (server == null) db.rows("SELECT COUNT(*) AS n FROM synckit_outbox") { it.long("n").toInt() }.single()
        else db.rows("SELECT COUNT(*) AS n FROM synckit_outbox WHERE server_id = ?", server) { it.long("n").toInt() }.single()

    /** Removes [entry] once the server took it, unless the record changed again meanwhile. */
    fun ack(db: SupportSQLiteDatabase, entry: Entry) {
        db.delete("synckit_outbox", "server_id = ? AND type = ? AND id = ? AND version = ?", arrayOf<Any>(entry.server, entry.type, entry.id, entry.version))
    }

    fun drop(db: SupportSQLiteDatabase, type: String, id: String, server: String = ServerRef.DEFAULT_ID) {
        db.delete("synckit_outbox", "server_id = ? AND type = ? AND id = ?", arrayOf(server, type, id))
    }

    /** Drops every pending change of [server] (the connection was removed). */
    fun dropAll(db: SupportSQLiteDatabase, server: String) {
        db.delete("synckit_outbox", "server_id = ?", arrayOf(server))
    }

    /** SHA-256 of every file a pending change of any server attaches (they must not be evicted). */
    internal fun attachedFiles(db: SupportSQLiteDatabase, server: String? = null): Set<String> {
        val sql = "SELECT attachments FROM synckit_outbox WHERE attachments IS NOT NULL" + if (server != null) " AND server_id = ?" else ""
        val args: Array<Any?> = if (server != null) arrayOf(server) else emptyArray()
        return db.rows(sql, *args) { it.str("attachments") }.flatMap { json ->
            json?.let { SynckitJson.decodeFromString(refs, it) }.orEmpty().map { r -> r.sha256 }
        }.toSet()
    }

    private fun write(db: SupportSQLiteDatabase, e: Entry) {
        db.insert(
            "synckit_outbox", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            values(
                "server_id" to e.server, "type" to e.type, "id" to e.id, "space_id" to e.spaceId, "base_seq" to e.baseSeq,
                "fields" to e.fields.toString(), "deleted" to e.deleted,
                "attachments" to e.attachments?.let { SynckitJson.encodeToString(refs, it) }, "version" to e.version,
            ),
        )
    }

    private fun entry(c: android.database.Cursor) = Entry(
        type = c.str("type")!!,
        id = c.str("id")!!,
        spaceId = c.str("space_id")!!,
        baseSeq = c.long("base_seq"),
        fields = SynckitJson.parseToJsonElement(c.str("fields")!!).jsonObject,
        deleted = c.long("deleted") == 1L,
        attachments = c.str("attachments")?.let { SynckitJson.decodeFromString(refs, it) },
        version = c.long("version"),
        server = c.str("server_id")!!,
    )
}

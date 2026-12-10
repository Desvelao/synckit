package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.synckit.protocol.model.AttachmentRef
import kotlinx.serialization.json.JsonObject

/** A pulled record ready to be written locally. Pending local edits are already laid on top of [fields]. */
data class RemoteRecord(
    val type: String,
    val id: String,
    val spaceId: String,
    val serverSeq: Long,
    val fields: JsonObject,
    val attachments: List<AttachmentRef>,
    val updatedBy: String?,
)

/** A local record's full payload, for the first upload of an install that was used offline. */
data class LocalRecord(val id: String, val fields: JsonObject, val attachments: List<AttachmentRef>? = null)

/**
 * The bridge between synckit and one of the app's tables; synckit never depends on Room or the app's
 * schema. All methods run inside a synckit transaction on the app's database.
 */
interface EntityAdapter {
    val type: String

    /** Inserts or updates the row, storing [RemoteRecord.serverSeq] and [RemoteRecord.spaceId] too. */
    fun applyRemote(db: SupportSQLiteDatabase, record: RemoteRecord)

    /** Deletes (or soft-deletes) the row. */
    fun applyDelete(db: SupportSQLiteDatabase, id: String)

    /** Deletes every row of [spaceId] (the user left the space or lost access). */
    fun deleteSpace(db: SupportSQLiteDatabase, spaceId: String)

    /** Rows never synced (server_seq = 0), for the first sync of an existing offline install. */
    fun unsynced(db: SupportSQLiteDatabase): List<LocalRecord>

    /** The local row's server_seq and space, or null when missing; used for conflict bookkeeping. */
    fun meta(db: SupportSQLiteDatabase, id: String): Pair<Long, String?>?

    // Multi-server: synckit calls these, naming the connection. Their default bodies call the methods
    // above, which is right for an app with one server. An app that connects to several overrides them
    // and keeps its bookkeeping (server_seq, space) per server.

    fun applyRemote(db: SupportSQLiteDatabase, server: ServerRef, record: RemoteRecord) = applyRemote(db, record)

    fun applyDelete(db: SupportSQLiteDatabase, server: ServerRef, id: String) = applyDelete(db, id)

    fun deleteSpace(db: SupportSQLiteDatabase, server: ServerRef, spaceId: String) = deleteSpace(db, spaceId)

    /** Rows for the first upload to [server]; by default only the default connection gets them. */
    fun unsynced(db: SupportSQLiteDatabase, server: ServerRef): List<LocalRecord> =
        if (server.id == ServerRef.DEFAULT_ID) unsynced(db) else emptyList()

    fun meta(db: SupportSQLiteDatabase, server: ServerRef, id: String): Pair<Long, String?>? = meta(db, id)
}

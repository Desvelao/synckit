package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.UploadStatus
import dev.synckit.protocol.model.Accepted
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.ErrorResponse
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.PullResponse
import dev.synckit.protocol.model.PushRequest
import dev.synckit.protocol.model.PushResponse
import dev.synckit.protocol.model.Rejected
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceKind
import dev.synckit.protocol.model.SpaceList
import dev.synckit.protocol.model.SyncRecord
import dev.synckit.protocol.model.TokenResponse
import dev.synckit.protocol.model.User
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest

/** An in-memory app database with a `notes` table synced through [NoteAdapter]. */
fun testDatabase(): SupportSQLiteDatabase = FrameworkSQLiteOpenHelperFactory().create(
    SupportSQLiteOpenHelper.Configuration.builder(ApplicationProvider.getApplicationContext())
        .name(null)
        .callback(object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                SynckitSchema.create(db)
                db.execSQL("CREATE TABLE notes (id TEXT PRIMARY KEY NOT NULL, title TEXT, body TEXT)")
                SynckitSchema.metadataColumns("notes").forEach(db::execSQL)
            }
            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        })
        .build()
).writableDatabase

/** What an app writes: one adapter per synced table. */
class NoteAdapter : EntityAdapter {
    override val type = "note"

    override fun applyRemote(db: SupportSQLiteDatabase, record: RemoteRecord) {
        db.insert(
            "notes", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            values(
                "id" to record.id, "title" to (record.fields["title"] as? JsonPrimitive)?.content,
                "body" to (record.fields["body"] as? JsonPrimitive)?.content,
                "server_seq" to record.serverSeq, "space_id" to record.spaceId,
            ),
        )
    }

    override fun applyDelete(db: SupportSQLiteDatabase, id: String) {
        db.delete("notes", "id = ?", arrayOf(id))
    }

    override fun deleteSpace(db: SupportSQLiteDatabase, spaceId: String) {
        db.delete("notes", "space_id = ?", arrayOf(spaceId))
    }

    override fun unsynced(db: SupportSQLiteDatabase): List<LocalRecord> =
        db.rows("SELECT id, title FROM notes WHERE server_seq = 0") {
            LocalRecord(it.str("id")!!, buildJsonObject { put("title", it.str("title")) })
        }

    override fun meta(db: SupportSQLiteDatabase, id: String): Pair<Long, String?>? =
        db.rows("SELECT server_seq, space_id FROM notes WHERE id = ?", id) { it.long("server_seq") to it.str("space_id") }.firstOrNull()
}

/** The app's write path: change the row and record it in the outbox in one transaction. */
fun SupportSQLiteDatabase.editNote(id: String, title: String? = null, body: String? = null, space: String = "personal") = inTransaction {
    val meta = NoteAdapter().meta(this, id)
    val fields = buildJsonObject { title?.let { put("title", it) }; body?.let { put("body", it) } }
    if (meta == null) {
        insert("notes", android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT, values("id" to id, "title" to title, "body" to body, "space_id" to space))
    } else {
        title?.let { execSQL("UPDATE notes SET title = ? WHERE id = ?", arrayOf<Any>(it, id)) }
        body?.let { execSQL("UPDATE notes SET body = ? WHERE id = ?", arrayOf<Any>(it, id)) }
    }
    Outbox.record(this, "note", id, meta?.second ?: space, fields, meta?.first ?: 0)
}

fun SupportSQLiteDatabase.note(id: String): Map<String, Any?>? =
    rows("SELECT * FROM notes WHERE id = ?", id) { mapOf("title" to it.str("title"), "body" to it.str("body"), "seq" to it.long("server_seq"), "space" to it.str("space_id")) }.firstOrNull()

/**
 * A scriptable synckit server for engine tests: records in memory, global seq, spaces, and hooks to
 * reject changes or force errors.
 */
class FakeServer : Dispatcher() {
    data class Rec(val type: String, val id: String, val space: String, val seq: Long, val deleted: Boolean, val fields: JsonObject)

    var seq = 0L
    val records = mutableListOf<Rec>()
    var spaces = mutableListOf("personal")
    val requests = mutableListOf<RecordedRequest>()
    val pushed = mutableListOf<Change>()
    var rejectIds = mapOf<String, ErrorCode>()
    var accessToken = "token-1"
    var refreshes = 0
    var resyncBefore = 0L
    val blobs = mutableSetOf<String>()
    /** Uploads refused with 507 QUOTA_EXCEEDED while this is true. */
    var storageFull = false
    val pushRequests = mutableListOf<PushRequest>()
    /** Spaces served anonymously by `GET /feeds/{id}/records` (public feeds). */
    var publicFeeds = mutableSetOf<String>()
    /** Invites listed by `GET /spaces/{id}/invites` (any space); `DELETE .../invites/{id}` removes one. */
    val invites = mutableListOf<dev.synckit.protocol.model.SpaceInvite>()

    fun add(type: String, id: String, space: String, fields: JsonObject, deleted: Boolean = false): Rec =
        Rec(type, id, space, ++seq, deleted, fields).also { r -> records.removeAll { it.type == type && it.id == id && it.space == space }; records += r }

    private fun json(code: Int, body: String) = MockResponse.Builder().code(code).addHeader("Content-Type", "application/json").body(body).build()
    private fun error(code: Int, err: ErrorCode) = json(code, SynckitJson.encodeToString(ErrorResponse.serializer(), ErrorResponse(err, err.value)))

    override fun dispatch(request: RecordedRequest): MockResponse {
        requests += request
        val full = request.url.encodedPath
        if (!full.startsWith(Protocol.API_PREFIX + "/")) return error(404, ErrorCode.NOT_FOUND)
        val path = full.removePrefix(Protocol.API_PREFIX)
        if (path == "/auth/refresh") {
            refreshes++
            accessToken = "token-${refreshes + 1}"
            return json(200, SynckitJson.encodeToString(TokenResponse.serializer(), tokens(accessToken)))
        }
        if (request.method == "GET" && path.startsWith("/feeds/") && path.endsWith("/records")) {
            val feed = path.removePrefix("/feeds/").removeSuffix("/records")
            if (feed !in publicFeeds) return error(404, ErrorCode.NOT_FOUND)
            val since = request.url.queryParameter("since")!!.toLong()
            val limit = request.url.queryParameter("limit")!!.toInt()
            val all = records.filter { it.seq > since && it.space == feed }.sortedBy { it.seq }
            val page = all.take(limit)
            return json(200, SynckitJson.encodeToString(PullResponse.serializer(), PullResponse(page.map(::wire), page.lastOrNull()?.seq ?: since, all.size > limit)))
        }
        if (request.headers["Authorization"] != "Bearer $accessToken") return error(401, ErrorCode.UNAUTHORIZED)
        if (path.startsWith("/blobs/")) {
            val sha = path.removePrefix("/blobs/")
            return when (request.method) {
                "HEAD" -> if (sha in blobs) MockResponse.Builder().code(200).build()
                    else MockResponse.Builder().code(404).addHeader(Protocol.HEADER_UPLOAD_OFFSET, "0").build()
                "PUT" -> {
                    if (storageFull) return error(507, ErrorCode.QUOTA_EXCEEDED)
                    blobs += sha
                    val size = request.body!!.size.toLong()
                    json(200, SynckitJson.encodeToString(UploadStatus.serializer(), UploadStatus(sha, size, true, size)))
                }
                else -> error(404, ErrorCode.NOT_FOUND)
            }
        }
        if (path.startsWith("/spaces/") && path.contains("/invites")) {
            val inviteId = path.substringAfter("/invites", "").removePrefix("/")
            return when {
                request.method == "GET" && inviteId.isEmpty() ->
                    json(200, SynckitJson.encodeToString(dev.synckit.protocol.model.SpaceInviteList.serializer(), dev.synckit.protocol.model.SpaceInviteList(invites)))
                request.method == "DELETE" && invites.removeAll { it.id == inviteId } -> MockResponse.Builder().code(204).build()
                else -> error(404, ErrorCode.NOT_FOUND)
            }
        }
        if (request.method == "DELETE" && path.startsWith("/spaces/")) {
            val id = path.removePrefix("/spaces/")
            if (id !in spaces || id == "personal") return error(403, ErrorCode.FORBIDDEN)
            spaces.remove(id)
            records.removeAll { it.space == id }
            return MockResponse.Builder().code(204).build()
        }
        return when (path) {
            "/sync/push" -> {
                val req = SynckitJson.decodeFromString(PushRequest.serializer(), request.body!!.utf8())
                pushed += req.changes
                pushRequests += req
                val acc = mutableListOf<Accepted>()
                val rej = mutableListOf<Rejected>()
                req.changes.forEach { c ->
                    val code = rejectIds[c.id]
                    if (code != null) {
                        val cur = records.lastOrNull { it.id == c.id }
                        rej += Rejected(c.type, c.id, code, "no", cur?.let(::wire))
                    } else {
                        val old = records.lastOrNull { it.id == c.id && !it.deleted }?.fields ?: JsonObject(emptyMap())
                        val r = add(c.type, c.id, c.spaceId, if (c.deleted == true) JsonObject(emptyMap()) else JsonObject(old + (c.fields ?: JsonObject(emptyMap()))), c.deleted == true)
                        acc += Accepted(c.type, c.id, r.seq, false)
                    }
                }
                json(200, SynckitJson.encodeToString(PushResponse.serializer(), PushResponse(acc, rej)))
            }
            "/sync/pull" -> {
                val since = request.url.queryParameter("since")!!.toLong()
                if (since in 1 until resyncBefore) return error(410, ErrorCode.RESYNC_REQUIRED)
                val limit = request.url.queryParameter("limit")!!.toInt()
                val space = request.url.queryParameter("space")
                val all = records.filter { it.seq > since && (if (space != null) it.space == space else it.space in spaces) }.sortedBy { it.seq }
                val page = all.take(limit)
                json(200, SynckitJson.encodeToString(PullResponse.serializer(), PullResponse(page.map(::wire), page.lastOrNull()?.seq ?: since, all.size > limit)))
            }
            "/sync/spaces" -> json(200, SynckitJson.encodeToString(SpaceList.serializer(), SpaceList(
                spaces.map { Space(it, if (it == "personal") SpaceKind.PERSONAL else SpaceKind.SHARED, it, FeedVisibility.NONE, "alice", false) }, seq,
            )))
            else -> error(404, ErrorCode.NOT_FOUND)
        }
    }

    private fun wire(r: Rec) = SyncRecord(r.type, r.id, r.space, r.seq, r.deleted, r.fields, 0, emptyList(), "alice")

    companion object {
        fun tokens(access: String) = TokenResponse(User("u1", "alice", false), "d1", access, Long.MAX_VALUE, "refresh-$access", "personal")
    }
}

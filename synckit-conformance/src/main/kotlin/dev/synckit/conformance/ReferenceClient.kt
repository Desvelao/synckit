package dev.synckit.conformance

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.AttachmentRef
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.PullResponse
import dev.synckit.protocol.model.PushRequest
import dev.synckit.protocol.model.PushResponse
import dev.synckit.protocol.model.RefreshRequest
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.SpaceList
import dev.synckit.protocol.model.SyncRecord
import dev.synckit.protocol.model.TokenResponse
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.net.URLEncoder
import java.net.http.HttpRequest
import java.security.MessageDigest

/**
 * A complete client following the client contract, with an in-memory "database". It is the executable
 * description of the contract: read it alongside the spec when writing a client in another language.
 */
class ReferenceClient(baseUrl: String, appSchema: Int, private val chunkSize: Int = 64 * 1024) : ClientAdapter {
    private val http = Http(baseUrl, appSchema)
    private lateinit var tokens: TokenResponse

    private data class Local(val spaceId: String, val fields: Map<String, JsonElement>, val serverSeq: Long, val attachments: List<AttachmentRef>)
    private data class Pending(val spaceId: String, val fields: Map<String, JsonElement>, val baseSeq: Long, val deleted: Boolean, val attachments: List<AttachmentRef>?)

    private val store = mutableMapOf<Pair<String, String>, Local>()
    // Rule 2: every local change is recorded in the outbox together with the change (same "transaction").
    private val outbox = linkedMapOf<Pair<String, String>, Pending>()
    private val files = mutableMapOf<String, ByteArray>()      // local file cache by sha256
    private val pendingUploads = linkedSetOf<String>()
    private val knownSpaces = mutableSetOf<String>()
    private var cursor = 0L

    override val accessToken get() = tokens.accessToken
    override val personalSpaceId get() = tokens.personalSpaceId

    override fun register(username: String, password: String, deviceName: String, inviteCode: String?) {
        tokens = http.json("POST", "/auth/register", RegisterRequest.serializer(), RegisterRequest(username, password, deviceName, inviteCode), TokenResponse.serializer())
        http.token = tokens.accessToken
    }

    override fun login(username: String, password: String, deviceName: String) {
        tokens = http.json("POST", "/auth/login", LoginRequest.serializer(), LoginRequest(username, password, deviceName), TokenResponse.serializer())
        http.token = tokens.accessToken
    }

    override fun edit(type: String, id: String, fields: JsonObject, spaceId: String?) {
        val key = type to id
        val old = store[key]
        val space = spaceId ?: old?.spaceId ?: outbox[key]?.spaceId ?: personalSpaceId
        store[key] = Local(space, (old?.fields ?: emptyMap()) + fields, old?.serverSeq ?: 0, old?.attachments ?: emptyList())
        val prev = outbox[key]
        outbox[key] = Pending(space, (prev?.fields ?: emptyMap()) + fields, prev?.baseSeq ?: old?.serverSeq ?: 0, false, prev?.attachments)
    }

    override fun delete(type: String, id: String) {
        val key = type to id
        val old = store.remove(key) ?: return
        outbox[key] = Pending(old.spaceId, emptyMap(), outbox[key]?.baseSeq ?: old.serverSeq, true, null)
    }

    override fun attach(type: String, id: String, name: String, bytes: ByteArray, mimeType: String) {
        val key = type to id
        val sha = sha256(bytes)
        files[sha] = bytes
        pendingUploads += sha
        val local = store[key] ?: error("attach to an unknown record")
        val refs = local.attachments.filter { it.name != name } + AttachmentRef(sha, name, bytes.size.toLong(), mimeType)
        store[key] = local.copy(attachments = refs)
        val prev = outbox[key]
        outbox[key] = Pending(local.spaceId, prev?.fields ?: emptyMap(), prev?.baseSeq ?: local.serverSeq, false, refs)
    }

    override fun sync() = authed {
        uploadBlobs()
        push()
        refreshSpaces()
        cursor = try {
            pullLoop(cursor, null)
        } catch (e: HttpError) {
            if (e.error?.code != ErrorCode.RESYNC_REQUIRED) throw e
            // Rule 7: the cursor is older than the tombstone purge: start again from 0.
            store.keys.removeIf { it !in outbox }
            pullLoop(0, null)
        }
    }

    override fun records(): Map<Pair<String, String>, JsonObject> = store.mapValues { JsonObject(it.value.fields) }

    override fun attachment(type: String, id: String, name: String): ByteArray? {
        val ref = store[type to id]?.attachments?.firstOrNull { it.name == name } ?: return null
        files[ref.sha256]?.let { return it }
        return authed {
            val res = http.request("GET", "/blobs/${ref.sha256}")
            if (res.statusCode() != 200) throw HttpError(res.statusCode(), null, res.body().decodeToString())
            res.body().also { check(sha256(it) == ref.sha256) { "downloaded file does not match its hash" }; files[ref.sha256] = it }
        }
    }

    // Rule 3a: upload missing blobs first (HEAD, then resumable chunks from the server's offset). A file
    // refused for the storage quota (507 QUOTA_EXCEEDED) stays pending; the other uploads and the push go on.
    private fun uploadBlobs() {
        upload@ for (sha in pendingUploads.toList()) {
            val bytes = files.getValue(sha)
            val head = http.request("HEAD", "/blobs/$sha")
            if (head.statusCode() == 200) { pendingUploads -= sha; continue }
            var offset = head.headers().firstValue(Protocol.HEADER_UPLOAD_OFFSET).map { it.toLong() }.orElse(0L).toInt()
            while (offset < bytes.size) {
                val end = minOf(offset + chunkSize, bytes.size)
                val res = http.request(
                    "PUT", "/blobs/$sha", HttpRequest.BodyPublishers.ofByteArray(bytes, offset, end - offset),
                    mapOf("Content-Type" to "application/octet-stream", "Content-Range" to "bytes $offset-${end - 1}/${bytes.size}")
                        .let { h -> mimeOf(sha)?.let { h + ("Content-Type" to it) } ?: h },
                )
                when (res.statusCode()) {
                    200 -> offset = end
                    507 -> continue@upload
                    409 -> offset = res.headers().firstValue(Protocol.HEADER_UPLOAD_OFFSET).orElseThrow().toInt()
                    else -> throw HttpError(res.statusCode(), null, res.body().decodeToString())
                }
            }
            pendingUploads -= sha
        }
    }

    private fun mimeOf(sha: String): String? = store.values.flatMap { it.attachments }.firstOrNull { it.sha256 == sha }?.mimeType

    // Rule 3b: push the outbox in batches; accepted entries leave the outbox, rejected ones take the server copy.
    // Changes whose files are not uploaded wait. A QUOTA_EXCEEDED rejection is not final: the change and the
    // local copy stay and go up in a later sync (deletes, always accepted, free the space).
    private fun push() {
        val held = mutableSetOf<Pair<String, String>>()
        while (true) {
            val batch = outbox.entries
                .filter { e -> e.key !in held && e.value.attachments.orEmpty().none { it.sha256 in pendingUploads } }
                .take(Protocol.MAX_CHANGES_PER_PUSH).associate { it.key to it.value }
            if (batch.isEmpty()) return
            val res = http.json(
                "POST", "/sync/push", PushRequest.serializer(),
                PushRequest(
                    batch.map { (k, p) -> Change(k.first, k.second, p.spaceId, p.baseSeq, JsonObject(p.fields), p.deleted, p.attachments) },
                    retriesQuotaRejections = true,
                ),
                PushResponse.serializer(),
            )
            res.accepted.forEach { a -> val key = a.type to a.id; if (outbox[key] == batch[key]) outbox.remove(key) }
            res.rejected.forEach { r ->
                val key = r.type to r.id
                if (r.code == ErrorCode.QUOTA_EXCEEDED) { held += key; return@forEach }
                outbox.remove(key)
                val cur = r.current
                if (cur == null || cur.deleted) store.remove(key) else store[key] = local(cur)
            }
            if (batch.keys.all { it in outbox && it !in held }) error("push made no progress")
        }
    }

    // Rule 6: backfill spaces that are new to the device; drop spaces that are gone.
    private fun refreshSpaces() {
        val spaces = http.json("GET", "/sync/spaces", SpaceList.serializer()).spaces.map { it.id }.toSet()
        (knownSpaces - spaces).forEach { gone -> store.entries.removeIf { it.value.spaceId == gone && it.key !in outbox } }
        if (cursor > 0) (spaces - knownSpaces).forEach { pullLoop(0, it) }
        knownSpaces.clear()
        knownSpaces += spaces
    }

    // Rules 3c and 4: pull from the cursor until has_more is false, applying records by serverSeq.
    private fun pullLoop(from: Long, space: String?): Long {
        var c = from
        while (true) {
            val q = "/sync/pull?since=$c&limit=200" + (space?.let { "&space=" + URLEncoder.encode(it, Charsets.UTF_8) } ?: "")
            val page = http.json("GET", q, PullResponse.serializer())
            page.records.sortedBy { it.serverSeq }.forEach(::apply)
            c = page.next
            if (!page.hasMore) return if (space == null) c else from
        }
    }

    private fun apply(r: SyncRecord) {
        val key = r.type to r.id
        val local = store[key]
        if (local != null && local.serverSeq >= r.serverSeq) return
        if (r.deleted) {
            if ((local == null || local.spaceId == r.spaceId) && outbox[key]?.deleted != false) store.remove(key)
            return
        }
        val pending = outbox[key]?.takeIf { !it.deleted }
        store[key] = local(r).let { if (pending == null) it else it.copy(fields = it.fields + pending.fields, attachments = pending.attachments ?: it.attachments) }
    }

    private fun local(r: SyncRecord) = Local(r.spaceId, r.fields, r.serverSeq, r.attachments.orEmpty())

    /** Runs [block], refreshing the access token once on 401. */
    private fun <T> authed(block: () -> T): T = try {
        block()
    } catch (e: HttpError) {
        if (e.status != 401) throw e
        tokens = http.json("POST", "/auth/refresh", RefreshRequest.serializer(), RefreshRequest(tokens.refreshToken), TokenResponse.serializer())
        http.token = tokens.accessToken
        block()
    }

    companion object {
        fun sha256(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
    }
}

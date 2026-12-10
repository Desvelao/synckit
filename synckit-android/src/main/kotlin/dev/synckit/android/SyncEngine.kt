package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.synckit.protocol.Protocol
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.SyncRecord
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * [quotaBlocked]: changes and files the server refused because a space owner's storage quota is full.
 * They stay queued (not counted in [rejected]) and go up once space is freed.
 */
data class SyncReport(val pushed: Int, val pulled: Int, val rejected: Int, val uploadedFiles: Int, val quotaBlocked: Int = 0)

data class SyncStatus(
    val signedIn: Boolean = false,
    val running: Boolean = false,
    val lastSyncAt: Long? = null,
    val lastError: String? = null,
    /** The server needs a newer app (426). */
    val updateRequired: Boolean = false,
    val lastReport: SyncReport? = null,
    /**
     * The last sync left changes or files queued because a storage quota is full (the user's, or a
     * shared space owner's). Deleting data frees space; see [SyncSettingsController.usage].
     */
    val quotaExceeded: Boolean = false,
)

/**
 * Runs one sync of one server ([server]) in the order of the client contract: upload files, push the
 * outbox, refresh spaces (backfill new ones, drop lost ones), then pull from the cursor until there is no
 * more. Only one sync per server runs at a time. A [ConnectionMode.PUBLIC] connection only pulls the public
 * feeds it follows, without a token.
 */
class SyncEngine(
    private val db: () -> SupportSQLiteDatabase,
    private val api: SynckitApi,
    adapters: List<EntityAdapter>,
    private val sessions: SessionStore,
    private val attachments: AttachmentStore? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val pullPageSize: Int = Protocol.DEFAULT_PULL_LIMIT,
    val server: ServerRef = ServerRef.DEFAULT,
) {
    private val adapters = adapters.associateBy { it.type }
    private val sid = server.id
    private val mutex = Mutex()
    private val _status = MutableStateFlow(SyncStatus(signedIn = sessions.session != null))
    val status: StateFlow<SyncStatus> = _status.asStateFlow()

    fun refreshSignedIn() = _status.update { it.copy(signedIn = sessions.session != null) }

    suspend fun sync(uploadAttachments: Boolean = true): SyncReport = mutex.withLock {
        if (server.mode == ConnectionMode.PUBLIC) return@withLock syncPublic()
        val session = sessions.session ?: throw SyncHttpException(401, null).also { refreshSignedIn() }
        _status.update { it.copy(running = true) }
        try {
            val d = db()
            initialUpload(d, session.personalSpaceId)
            var quotaBlocked = 0
            val uploaded = if (uploadAttachments) attachments?.uploadPending { quotaBlocked++ } ?: 0 else 0
            val (pushed, rejected, quotaRejected) = push(d)
            quotaBlocked += quotaRejected
            refreshSpaces(d)
            val pulled = try {
                pullLoop(d)
            } catch (e: SyncHttpException) {
                if (e.code != ErrorCode.RESYNC_REQUIRED) throw e
                resync(d)
            }
            SyncReport(pushed, pulled, rejected, uploaded, quotaBlocked).also { r ->
                _status.update { SyncStatus(signedIn = true, lastSyncAt = now(), lastReport = r, quotaExceeded = quotaBlocked > 0) }
            }
        } catch (e: SyncHttpException) {
            _status.update {
                it.copy(running = false, signedIn = sessions.session != null, updateRequired = e.clientTooOld, lastError = e.error?.message ?: e.message)
            }
            throw e
        } catch (e: IOException) {
            _status.update { it.copy(running = false, lastError = e.message ?: "Network error") }
            throw e
        }
    }

    /** Rule: the first sync of an install used offline uploads all local data into the personal space. */
    private fun initialUpload(d: SupportSQLiteDatabase, personal: String) {
        if (SyncState.initialUploadDone(d, sid)) return
        d.inTransaction {
            adapters.values.forEach { a ->
                a.unsynced(this, server).forEach { rec ->
                    if (Outbox.get(this, a.type, rec.id, sid) == null) Outbox.record(this, a.type, rec.id, personal, rec.fields, 0, rec.attachments, sid)
                }
            }
            SyncState.setInitialUploadDone(this, sid)
        }
    }

    /** Returns pushed, rejected and quota-blocked counts. */
    private suspend fun push(d: SupportSQLiteDatabase): Triple<Int, Int, Int> {
        var pushed = 0
        var rejected = 0
        var quotaBlocked = 0
        // Changes whose files are not uploaded yet wait for the attachment job.
        val ready = Outbox.pending(d, Int.MAX_VALUE, sid).filter { e ->
            attachments == null || e.attachments.orEmpty().all { attachments.isUploaded(it.sha256) }
        }
        for (batch in ready.chunked(Protocol.MAX_CHANGES_PER_PUSH)) {
            val res = api.push(batch.map { it.toChange() })
            val byKey = batch.associateBy { it.type to it.id }
            d.inTransaction {
                res.accepted.forEach { a -> byKey[a.type to a.id]?.let { Outbox.ack(this, it); pushed++ } }
                res.rejected.forEach { r ->
                    // Not final: keep the change and the local copy, and push it again once space is freed.
                    if (r.code == ErrorCode.QUOTA_EXCEEDED) { quotaBlocked++; return@forEach }
                    rejected++
                    Outbox.drop(this, r.type, r.id, sid)
                    val adapter = adapters[r.type] ?: return@forEach
                    val cur = r.current
                    // The server copy wins: overwrite (or delete) the local one.
                    when {
                        cur == null -> if (r.code == ErrorCode.CONFLICT || r.code == ErrorCode.FORBIDDEN) adapter.applyDelete(this, server, r.id)
                        cur.deleted -> adapter.applyDelete(this, server, r.id)
                        else -> adapter.applyRemote(this, server, remote(cur, null))
                    }
                }
            }
        }
        return Triple(pushed, rejected, quotaBlocked)
    }

    private suspend fun refreshSpaces(d: SupportSQLiteDatabase) {
        val spaces = api.spaces().spaces.map { it.id }.toSet()
        // Only this server's spaces: another connection's are none of this server's business.
        val known = SyncState.knownSpaces(d, sid)
        val gone = known - spaces
        if (gone.isNotEmpty()) d.inTransaction { gone.forEach { s -> adapters.values.forEach { it.deleteSpace(this, server, s) } } }
        // New spaces: their older records are behind the global cursor, so backfill them.
        if (SyncState.cursor(d, sid) > 0) (spaces - known).forEach { space -> pullLoop(d, space) }
        d.inTransaction { SyncState.setKnownSpaces(this, spaces, sid) }
    }

    private suspend fun pullLoop(d: SupportSQLiteDatabase, space: String? = null): Int {
        var cursor = if (space == null) SyncState.cursor(d, sid) else 0
        var n = 0
        while (true) {
            val page = api.pull(cursor, pullPageSize, space)
            d.inTransaction {
                page.records.sortedBy { it.serverSeq }.forEach { apply(this, it) }
                if (space == null) SyncState.setCursor(this, page.next, sid)
            }
            n += page.records.size
            cursor = page.next
            if (!page.hasMore) return n
        }
    }

    /** The cursor is older than the server's tombstone purge: drop synced data and pull everything. */
    private suspend fun resync(d: SupportSQLiteDatabase): Int {
        d.inTransaction {
            SyncState.knownSpaces(this, sid).forEach { s -> adapters.values.forEach { it.deleteSpace(this, server, s) } }
            SyncState.setCursor(this, 0, sid)
        }
        return pullLoop(d)
    }

    // ------------------------------------------------------------------ public connections

    /** Whether this (public) connection follows any feed; read on the caller's thread. */
    fun followsPublicFeeds(): Boolean = runCatching { SyncState.publicFeeds(db(), sid).isNotEmpty() }.getOrDefault(false)

    /** Public feeds followed by this connection (no account: kept on the phone). */
    fun publicFeedsFollowed(): Set<String> = SyncState.publicFeeds(db(), sid)

    /** Follows or unfollows a public feed; the next sync pulls it, or deletes its copies. */
    fun setPublicFeedFollowed(feedId: String, follow: Boolean) = db().inTransaction {
        val now = SyncState.publicFeeds(this, sid)
        SyncState.setPublicFeeds(this, sid, if (follow) now + feedId else now - feedId)
    }

    private suspend fun syncPublic(): SyncReport {
        _status.update { it.copy(running = true) }
        try {
            val d = db()
            val follows = SyncState.publicFeeds(d, sid)
            val known = SyncState.knownSpaces(d, sid)
            d.inTransaction {
                (known - follows).forEach { feed ->
                    adapters.values.forEach { it.deleteSpace(this, server, feed) }
                    SyncState.dropFeedCursor(this, sid, feed)
                }
            }
            var pulled = 0
            val kept = mutableSetOf<String>()
            for (feed in follows) {
                try {
                    pulled += pullFeed(d, feed)
                    kept += feed
                } catch (e: SyncHttpException) {
                    when {
                        // No longer public (or gone): drop its copies and the follow.
                        e.status == 404 -> d.inTransaction {
                            adapters.values.forEach { it.deleteSpace(this, server, feed) }
                            SyncState.dropFeedCursor(this, sid, feed)
                            SyncState.setPublicFeeds(this, sid, SyncState.publicFeeds(this, sid) - feed)
                        }
                        e.code == ErrorCode.RESYNC_REQUIRED -> {
                            d.inTransaction {
                                adapters.values.forEach { it.deleteSpace(this, server, feed) }
                                SyncState.setFeedCursor(this, sid, feed, 0)
                            }
                            pulled += pullFeed(d, feed)
                            kept += feed
                        }
                        else -> throw e
                    }
                }
            }
            d.inTransaction { SyncState.setKnownSpaces(this, kept, sid) }
            return SyncReport(0, pulled, 0, 0).also { r ->
                _status.update { SyncStatus(signedIn = false, lastSyncAt = now(), lastReport = r) }
            }
        } catch (e: SyncHttpException) {
            _status.update { it.copy(running = false, updateRequired = e.clientTooOld, lastError = e.error?.message ?: e.message) }
            throw e
        } catch (e: IOException) {
            _status.update { it.copy(running = false, lastError = e.message ?: "Network error") }
            throw e
        }
    }

    private suspend fun pullFeed(d: SupportSQLiteDatabase, feed: String): Int {
        var cursor = SyncState.feedCursor(d, sid, feed)
        var n = 0
        while (true) {
            val page = api.feedRecords(feed, cursor, pullPageSize)
            d.inTransaction {
                page.records.sortedBy { it.serverSeq }.forEach { apply(this, it) }
                SyncState.setFeedCursor(this, sid, feed, page.next)
            }
            n += page.records.size
            cursor = page.next
            if (!page.hasMore) return n
        }
    }

    /** Drops everything synckit keeps for this server (the connection is being removed). */
    fun forget() = db().inTransaction {
        if (server.mode == ConnectionMode.PUBLIC) {
            // Copies of public feeds are read-only mirrors: they go with the connection.
            SyncState.knownSpaces(this, sid).forEach { s -> adapters.values.forEach { it.deleteSpace(this, server, s) } }
        }
        Outbox.dropAll(this, sid)
        SyncState.forget(this, sid)
        attachments?.forgetServer(this)
    }

    // ------------------------------------------------------------------ apply

    private fun apply(d: SupportSQLiteDatabase, r: SyncRecord) {
        val adapter = adapters[r.type] ?: return // a type this app version does not know
        val meta = adapter.meta(d, server, r.id)
        if (meta != null && meta.first >= r.serverSeq) return
        if (r.deleted) {
            // A tombstone in another space than the live copy is how a move looks.
            if (meta == null || meta.second == null || meta.second == r.spaceId) {
                if (Outbox.get(d, r.type, r.id, sid)?.deleted != false) Outbox.drop(d, r.type, r.id, sid)
                adapter.applyDelete(d, server, r.id)
            }
            return
        }
        adapter.applyRemote(d, server, remote(r, Outbox.get(d, r.type, r.id, sid)))
    }

    private fun remote(r: SyncRecord, pending: Outbox.Entry?): RemoteRecord {
        val overlay = pending?.takeIf { !it.deleted }
        return RemoteRecord(
            r.type, r.id, r.spaceId, r.serverSeq,
            if (overlay == null) r.fields else kotlinx.serialization.json.JsonObject(r.fields + overlay.fields),
            overlay?.attachments ?: r.attachments.orEmpty(), r.updatedBy,
        )
    }
}

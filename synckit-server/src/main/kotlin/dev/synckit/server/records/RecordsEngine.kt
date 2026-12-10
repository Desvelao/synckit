package dev.synckit.server.records

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.Accepted
import dev.synckit.protocol.model.AdminRecord
import dev.synckit.protocol.model.AdminRecordList
import dev.synckit.protocol.model.SpaceKind
import dev.synckit.protocol.model.AttachmentRef
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.PullResponse
import dev.synckit.protocol.model.PushResponse
import dev.synckit.protocol.model.Rejected
import dev.synckit.protocol.model.SyncRecord
import dev.synckit.server.Settings
import dev.synckit.server.db.Db
import dev.synckit.server.db.Jsonb
import dev.synckit.server.db.exec
import dev.synckit.server.db.query
import dev.synckit.server.db.queryOne
import dev.synckit.server.dsl.AppDefinition
import dev.synckit.server.dsl.EntityDefinition
import dev.synckit.server.dsl.MergeContext
import dev.synckit.server.dsl.PendingWrite
import dev.synckit.server.dsl.RecordData
import dev.synckit.server.dsl.StoredRecord
import dev.synckit.server.dsl.UpcastRecord
import dev.synckit.server.dsl.ValidationException
import dev.synckit.server.http.ApiException
import dev.synckit.server.http.forbidden
import dev.synckit.server.spaces.SpaceService
import dev.synckit.server.usage.UsageService
import dev.synckit.server.usage.UsageTracker
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.long
import org.slf4j.LoggerFactory
import java.sql.Connection
import java.sql.ResultSet

/** A row of `records`. */
internal data class Row(
    val spaceId: String,
    val type: String,
    val id: String,
    val seq: Long,
    val deleted: Boolean,
    val versions: Map<String, Long>,
    val payload: JsonObject,
    val updatedBy: String?,
    val updatedAt: Long,
) {
    fun toStored() = StoredRecord(type, id, spaceId, payload, seq, deleted, updatedBy)
}

/** Thrown inside one change's savepoint to reject that change only. */
private class Reject(val code: ErrorCode, message: String, val current: Row? = null) : RuntimeException(message)

/**
 * The generic sync engine: push (validate, merge per field, write with a new server_seq, hooks) and
 * pull (changed records of readable spaces after a cursor).
 *
 * Ordering: every transaction that writes `records` first takes [WRITE_LOCK]; it takes nextval only
 * after that, so records commit in server_seq order and a pull cursor never skips a slower writer.
 */
class RecordsEngine(
    private val db: Db,
    private val app: AppDefinition,
    private val spaces: SpaceService,
    private val settings: Settings,
    private val usage: UsageService,
    private val now: () -> Long,
) {
    private val log = LoggerFactory.getLogger(RecordsEngine::class.java)

    /** Set while a push enforces the storage quota; every write in that push (hooks too) reports to it. */
    private val tracker = ThreadLocal<UsageTracker?>()

    // ------------------------------------------------------------------ push

    /**
     * Applies [changes] one by one. With [enforceQuota] (the client retries QUOTA_EXCEEDED rejections), a
     * change that grows the usage of a space owner past their quota is rejected; deletes and changes that
     * shrink usage always pass.
     */
    fun push(userId: String, clientSchema: Int, changes: List<Change>, enforceQuota: Boolean = false): PushResponse {
        if (changes.size > Protocol.MAX_CHANGES_PER_PUSH) {
            throw ApiException(HttpStatusCode.PayloadTooLarge, ErrorCode.PAYLOAD_TOO_LARGE, "At most ${Protocol.MAX_CHANGES_PER_PUSH} changes per push")
        }
        val accepted = mutableListOf<Accepted>()
        val rejected = mutableListOf<Rejected>()
        db.tx { c ->
            lockWrites(c)
            val scope = HookScope(c, userId, this, 0)
            val usageTracker = if (enforceQuota) UsageTracker(usage, c) else null
            tracker.set(usageTracker)
            try {
                for (change in changes) {
                    pushOne(scope, userId, clientSchema, change, usageTracker, accepted, rejected)
                }
            } finally {
                tracker.remove()
            }
        }
        return PushResponse(accepted, rejected)
    }

    private fun pushOne(
        scope: HookScope, userId: String, clientSchema: Int, change: Change, usageTracker: UsageTracker?,
        accepted: MutableList<Accepted>, rejected: MutableList<Rejected>,
    ) {
        val c = scope.connection
        val sp = c.setSavepoint()
        try {
            val result = applyChange(scope, userId, clientSchema, change)
            usageTracker?.overQuota()?.let { owner ->
                throw Reject(
                    ErrorCode.QUOTA_EXCEEDED,
                    if (owner == userId) "Storage quota exceeded" else "The space owner's storage quota is exceeded",
                )
            }
            usageTracker?.commit()
            accepted += result
            c.releaseSavepoint(sp)
        } catch (e: Exception) {
            c.rollback(sp)
            usageTracker?.discard()
            val r = when (e) {
                is Reject -> e
                is ValidationException -> Reject(ErrorCode.VALIDATION_FAILED, e.message ?: "Invalid")
                is IllegalArgumentException, is IllegalStateException ->
                    Reject(ErrorCode.VALIDATION_FAILED, e.message ?: "Invalid")
                is ApiException -> Reject(e.code, e.message ?: "Rejected")
                else -> {
                    log.error("Push of ${change.type}/${change.id} failed", e)
                    Reject(ErrorCode.INTERNAL, "Server error")
                }
            }
            // The server copy lets the client overwrite its local version.
            val current = r.current ?: runCatching { findAny(c, change.type, change.id, change.spaceId) }.getOrNull()
                ?.takeIf { spaces.canRead(c, it.spaceId, userId) }
            rejected += Rejected(change.type, change.id, r.code, r.message ?: r.code.value, current?.let { toSyncRecords(c, listOf(it)).single() })
        }
    }

    private fun applyChange(scope: HookScope, userId: String, clientSchema: Int, change: Change): Accepted {
        val c = scope.connection
        val entity = app.entities[change.type] ?: throw Reject(ErrorCode.UNKNOWN_TYPE, "Unknown type ${change.type}")
        if (!Protocol.ID_REGEX.matches(change.id)) throw Reject(ErrorCode.VALIDATION_FAILED, "Bad id")
        if (change.baseSeq < 0) throw Reject(ErrorCode.VALIDATION_FAILED, "Bad baseSeq")
        val vis = spaces.feedVisibility(c, change.spaceId) ?: throw Reject(ErrorCode.NOT_FOUND, "No such space ${change.spaceId}")
        requireWrite(c, change.spaceId, userId)
        if (!entity.shareable && vis == FeedVisibility.NONE && !spaces.isPersonal(c, change.spaceId)) {
            throw Reject(ErrorCode.NOT_SHAREABLE, "${change.type} records cannot live in shared spaces")
        }
        val incoming = upcast(change.type, clientSchema, change.fields ?: JsonObject(emptyMap()))
        val live = findLive(c, change.type, change.id)
        val moving = live != null && live.spaceId != change.spaceId
        if (moving) requireWrite(c, live!!.spaceId, userId)
        val current = live ?: findIn(c, change.spaceId, change.type, change.id)

        if (change.deleted == true) return applyDelete(scope, entity, change, current, userId)

        if (current != null && current.deleted && change.baseSeq < current.seq) {
            throw Reject(ErrorCode.CONFLICT, "Deleted on the server", current)
        }
        val base = current?.takeUnless { it.deleted }

        // Merge per field.
        val merged: JsonObject
        var wasMerged = false
        if (base == null) {
            merged = incoming
        } else {
            val conflicts = incoming.keys.filter { (base.versions[it] ?: 0) > change.baseSeq && base.payload[it] != incoming[it] }.toSet()
            if (entity.immutable && (incoming.any { (k, v) -> base.payload[k] != v })) {
                throw Reject(ErrorCode.IMMUTABLE, "${change.type} records cannot be changed", base)
            }
            merged = if (conflicts.isNotEmpty() && entity.recordMerge != null) {
                entity.recordMerge.invoke(MergeContext(base.payload, incoming, conflicts))
            } else {
                JsonObject(base.payload + incoming.mapValues { (k, v) ->
                    val fm = entity.fieldMerges[k]
                    if (k in conflicts && fm != null) runCatching { fm(base.payload[k] ?: JsonNull, v) }.getOrDefault(v) else v
                })
            }
            // Also "merged" when the server copy has newer fields the client did not send: its copy is stale.
            wasMerged = incoming.any { (k, v) -> merged[k] != v } ||
                base.versions.any { (k, v) -> v > change.baseSeq && k !in incoming }
        }

        val attachmentsChanged = change.attachments != null &&
            change.attachments!!.map { it.name to it.sha256 }.toSet() != attachmentPairs(c, change.type, change.id)
        val changedKeys = if (base == null) merged.keys else
            (merged.keys + base.payload.keys).filter { merged[it] != base.payload[it] }.toSet()
        if (base != null && changedKeys.isEmpty() && !moving && !attachmentsChanged) {
            return Accepted(change.type, change.id, base.seq, wasMerged) // already applied (retry) or no-op
        }

        val pending = PendingWrite(change.type, change.id, change.spaceId, merged, false, base?.toStored())
        validate(entity, pending)
        app.hooks.before(change.type).forEach { it(scope, pending) }
        validate(entity, RecordData(change.type, change.id, change.spaceId, pending.fields))

        if (moving) tombstone(c, live!!, userId, keepAttachments = true)
        val seq = nextSeq(c)
        val finalFields = pending.fields
        val keys = if (base == null) finalFields.keys else (finalFields.keys + base.payload.keys).filter { finalFields[it] != base.payload[it] }
        val versions = (base?.versions.orEmpty().filterKeys { it in finalFields }) + keys.filter { it in finalFields }.associateWith { seq }
        val row = Row(change.spaceId, change.type, change.id, seq, false, versions, finalFields, userId, now())
        writeRow(c, row)
        if (moving) moveAttachments(c, live!!.spaceId, change.spaceId, change.type, change.id)
        change.attachments?.let { replaceAttachments(c, row, it) }

        val stored = row.toStored()
        if (moving) app.hooks.share(change.type).forEach { it(scope.nested(), stored, live!!.spaceId) }
        app.hooks.after(change.type).forEach { it(scope, stored) }
        return Accepted(change.type, change.id, seq, wasMerged || pending.fields != merged)
    }

    private fun applyDelete(scope: HookScope, entity: EntityDefinition, change: Change, current: Row?, userId: String): Accepted {
        val c = scope.connection
        if (current == null) return Accepted(change.type, change.id, 0, false) // never synced: nothing to delete
        if (current.deleted) return Accepted(change.type, change.id, current.seq, false)
        if (entity.immutable && !entity.immutableAllowsDelete) {
            throw Reject(ErrorCode.IMMUTABLE, "${change.type} records cannot be deleted", current)
        }
        val pending = PendingWrite(change.type, change.id, current.spaceId, current.payload, true, current.toStored())
        app.hooks.before(change.type).forEach { it(scope, pending) }
        val row = tombstone(c, current, userId, keepAttachments = false)
        app.hooks.after(change.type).forEach { it(scope, row.toStored()) }
        return Accepted(change.type, change.id, row.seq, false)
    }

    private fun validate(entity: EntityDefinition, data: RecordData) {
        entity.validators.forEach { v ->
            try {
                v(data)
            } catch (e: ValidationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                throw ValidationException(e.message ?: "${entity.type} is invalid")
            } catch (e: IllegalStateException) {
                throw ValidationException(e.message ?: "${entity.type} is invalid")
            }
        }
    }

    private fun requireWrite(c: Connection, spaceId: String, userId: String) {
        try {
            spaces.requireWrite(c, spaceId, userId)
        } catch (e: ApiException) {
            throw Reject(ErrorCode.FORBIDDEN, e.message ?: "Forbidden")
        }
    }

    private fun upcast(type: String, clientSchema: Int, fields: JsonObject): JsonObject {
        if (clientSchema >= app.schemaVersion) return fields
        val rec = UpcastRecord(type, fields.toMutableMap())
        for (v in clientSchema until app.schemaVersion) app.upcasters[v]?.invoke(rec)
        return JsonObject(rec.fields)
    }

    // --------------------------------------------------------- attachments

    private fun attachmentPairs(c: Connection, type: String, id: String): Set<Pair<String, String>> =
        c.query("SELECT name, blob_sha256 FROM attachments WHERE record_type = ? AND record_id = ?", type, id) {
            it.getString(1) to it.getString(2)
        }.toSet()

    /** A file the server reduced (BlobService) is attached in place of the original that was uploaded. */
    private fun resolveReduced(c: Connection, ref: AttachmentRef): AttachmentRef {
        val reduced = c.queryOne(
            "SELECT b.sha256, b.size, b.mime_type FROM blob_aliases a JOIN blobs b ON b.sha256 = a.reduced_sha256 WHERE a.source_sha256 = ?",
            ref.sha256,
        ) { Triple(it.getString(1), it.getLong(2), it.getString(3)) } ?: return ref
        return ref.copy(sha256 = reduced.first, size = reduced.second, mimeType = reduced.third)
    }

    private fun replaceAttachments(c: Connection, row: Row, incoming: List<AttachmentRef>) {
        val refs = incoming.map { if (Protocol.SHA256_REGEX.matches(it.sha256)) resolveReduced(c, it) else it }
        if (refs.map { it.name }.toSet().size != refs.size) throw Reject(ErrorCode.VALIDATION_FAILED, "Attachment names must be unique")
        refs.forEach { ref ->
            if (!Protocol.SHA256_REGEX.matches(ref.sha256)) throw Reject(ErrorCode.VALIDATION_FAILED, "Bad sha256")
            if (c.queryOne("SELECT 1 FROM blobs WHERE sha256 = ?", ref.sha256) { 1 } == null) {
                throw Reject(ErrorCode.BLOB_MISSING, "Upload blob ${ref.sha256} before pushing the record")
            }
        }
        val t = tracker.get()
        t?.touch(row.spaceId)
        c.exec("DELETE FROM attachments WHERE record_type = ? AND record_id = ?", row.type, row.id)
        t?.filesChanged(row.spaceId)
        refs.forEach { ref ->
            c.exec(
                "INSERT INTO attachments (blob_sha256, space_id, record_type, record_id, name) VALUES (?, ?, ?, ?, ?)",
                ref.sha256, row.spaceId, row.type, row.id, ref.name.take(200),
            )
        }
    }

    private fun moveAttachments(c: Connection, fromSpaceId: String, toSpaceId: String, type: String, id: String) {
        val t = tracker.get()
        t?.touch(fromSpaceId)
        t?.touch(toSpaceId)
        if (c.exec("UPDATE attachments SET space_id = ? WHERE record_type = ? AND record_id = ?", toSpaceId, type, id) > 0) {
            t?.filesChanged(fromSpaceId)
            t?.filesChanged(toSpaceId)
        }
    }

    // --------------------------------------------------------- server-side writes (hooks)

    internal fun serverMove(scope: HookScope, type: String, id: String, toSpaceId: String): StoredRecord? {
        val c = scope.connection
        val live = findLive(c, type, id) ?: return null
        if (live.spaceId == toSpaceId) return live.toStored()
        tombstone(c, live, scope.userId, keepAttachments = true)
        val row = live.copy(spaceId = toSpaceId, seq = nextSeq(c), updatedBy = scope.userId, updatedAt = now())
        writeRow(c, row)
        moveAttachments(c, live.spaceId, toSpaceId, type, id)
        val stored = row.toStored()
        app.hooks.share(type).forEach { it(scope.nested(), stored, live.spaceId) }
        return stored
    }

    internal fun serverUpsert(scope: HookScope, type: String, id: String, spaceId: String, fields: JsonObject): StoredRecord {
        val c = scope.connection
        val live = findLive(c, type, id)
        if (live != null && live.spaceId != spaceId) tombstone(c, live, scope.userId, keepAttachments = true)
        val base = live?.takeIf { it.spaceId == spaceId }
        val seq = nextSeq(c)
        val changed = (fields.keys + base?.payload?.keys.orEmpty()).filter { fields[it] != base?.payload?.get(it) }
        val versions = base?.versions.orEmpty().filterKeys { it in fields } + changed.filter { it in fields }.associateWith { seq }
        val row = Row(spaceId, type, id, seq, false, versions, fields, scope.userId, now())
        writeRow(c, row)
        if (live != null && live.spaceId != spaceId) moveAttachments(c, live.spaceId, spaceId, type, id)
        val stored = row.toStored()
        app.hooks.after(type).forEach { it(scope.nested(), stored) }
        return stored
    }

    internal fun serverDelete(scope: HookScope, type: String, id: String): Boolean {
        val live = findLive(scope.connection, type, id) ?: return false
        val row = tombstone(scope.connection, live, scope.userId, keepAttachments = false)
        app.hooks.after(type).forEach { it(scope.nested(), row.toStored()) }
        return true
    }

    // ------------------------------------------------------------------ pull

    /**
     * Records after [since] in the caller's readable spaces, or in [onlySpace] (backfill of a newly
     * readable space). [userId] null reads [onlySpace] anonymously (public feeds).
     */
    fun pull(userId: String?, since: Long, limit: Int, onlySpace: String?): PullResponse = db.read { c ->
        val lim = limit.coerceIn(1, Protocol.MAX_PULL_LIMIT)
        if (since > 0 && since < settings.purgedSeq(c)) {
            throw ApiException(HttpStatusCode.Gone, ErrorCode.RESYNC_REQUIRED, "Cursor is older than the tombstone retention; resync from 0")
        }
        val spaceIds = when {
            onlySpace == null -> spaces.readableSpaceIds(c, userId ?: forbidden())
            userId == null -> if (spaces.isPublicFeed(c, onlySpace)) listOf(onlySpace) else listOf()
            spaces.canRead(c, onlySpace, userId) -> listOf(onlySpace)
            else -> listOf()
        }
        if (onlySpace != null && spaceIds.isEmpty()) throw ApiException(HttpStatusCode.NotFound, ErrorCode.NOT_FOUND, "No such space")
        if (spaceIds.isEmpty()) return@read PullResponse(emptyList(), since, false)
        val rows = c.query(
            "$ROW_SELECT WHERE r.space_id = ANY(?) AND r.server_seq > ? ORDER BY r.server_seq LIMIT ?",
            spaceIds, since, lim + 1,
        ) { row(it) }
        val page = rows.take(lim)
        PullResponse(toSyncRecords(c, page), page.lastOrNull()?.seq ?: since, rows.size > lim)
    }

    /** Highest committed server_seq (for SpaceList.cursor). */
    fun currentSeq(): Long = db.read { c -> c.queryOne("SELECT COALESCE(MAX(server_seq), 0) FROM records") { it.getLong(1) } ?: 0 }

    /** Every record (tombstones excluded) in spaces the user owns. */
    fun exportOwned(userId: String): List<SyncRecord> = db.read { c ->
        val rows = c.query(
            "$ROW_SELECT JOIN spaces s ON s.id = r.space_id WHERE s.owner_id = ? AND NOT r.deleted ORDER BY r.server_seq",
            userId,
        ) { row(it) }
        toSyncRecords(c, rows)
    }

    /** Admin record browser: newest first, filtered; next page with `before` = the last seq. */
    fun adminBrowse(
        type: String?, space: String?, owner: String?, text: String?, includeDeleted: Boolean, before: Long?, limit: Int,
    ): AdminRecordList = db.read { c ->
        val lim = limit.coerceIn(1, 200)
        data class Meta(val name: String, val kind: String, val owner: String)
        val metas = mutableMapOf<Pair<String, String>, Meta>()
        val rows = c.query(
            """SELECT r.space_id, r.type, r.id, r.server_seq, r.deleted, r.field_versions::text, r.payload::text, r.updated_by, r.updated_at,
                      s.name, s.kind, o.username
               FROM records r JOIN spaces s ON s.id = r.space_id JOIN users o ON o.id = s.owner_id
               WHERE (?::text IS NULL OR r.type = ?) AND (?::text IS NULL OR r.space_id = ?)
                 AND (?::text IS NULL OR o.username = ?) AND (?::text IS NULL OR r.payload::text ILIKE ?)
                 AND (? OR NOT r.deleted) AND (?::bigint IS NULL OR r.server_seq < ?)
               ORDER BY r.server_seq DESC LIMIT ?""",
            type, type, space, space, owner?.lowercase(), owner?.lowercase(),
            text, text?.let { "%" + it.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%" },
            includeDeleted, before, before, lim + 1,
        ) { rs -> row(rs).also { r -> metas[r.type to r.id + "@" + r.spaceId] = Meta(rs.getString(10), rs.getString(11), rs.getString(12)) } }
        val page = rows.take(lim)
        val records = toSyncRecords(c, page)
        AdminRecordList(
            records = records.map { r ->
                val m = metas.getValue(r.type to r.id + "@" + r.spaceId)
                AdminRecord(r, m.name, if (m.kind == "personal") SpaceKind.PERSONAL else SpaceKind.SHARED, m.owner)
            },
            before = if (rows.size > lim) page.last().seq else null,
        )
    }

    /** Live records and tombstones per type, for the admin dashboard. */
    fun countsByType(): Map<String, Pair<Long, Long>> = db.read { c ->
        c.query("SELECT type, COUNT(*) FILTER (WHERE NOT deleted), COUNT(*) FILTER (WHERE deleted) FROM records GROUP BY type") {
            it.getString(1) to (it.getLong(2) to it.getLong(3))
        }.toMap()
    }

    // ------------------------------------------------------------------ jobs

    /** Deletes tombstones older than the retention; cursors older than the newest purged one must resync. */
    fun purgeTombstones(retentionMillis: Long): Int = db.tx { c ->
        lockWrites(c)
        val cutoff = now() - retentionMillis
        val maxSeq = c.queryOne("SELECT MAX(server_seq) FROM records WHERE deleted AND updated_at < ?", cutoff) {
            it.getLong(1).takeUnless { _ -> it.wasNull() }
        } ?: return@tx 0
        val n = c.exec("DELETE FROM records WHERE deleted AND updated_at < ?", cutoff)
        if (maxSeq > settings.purgedSeq(c)) settings.set(c, Settings.PURGED_SEQ, maxSeq.toString())
        n
    }

    // ------------------------------------------------------------------ rows

    private fun lockWrites(c: Connection) {
        c.query("SELECT pg_advisory_xact_lock(?)", WRITE_LOCK) { }
    }

    /**
     * Takes the write lock (again: it is reentrant within a transaction) before nextval, so server-side
     * writes outside push (space hooks, jobs) keep commit order too.
     */
    private fun nextSeq(c: Connection): Long {
        lockWrites(c)
        return c.queryOne("SELECT nextval('server_seq')") { it.getLong(1) }!!
    }

    /** A hook scope with no user, in [c]: for scheduled jobs. */
    internal fun serverScope(c: Connection) = HookScope(c, null, this, 0)

    internal fun findLive(c: Connection, type: String, id: String): Row? =
        c.queryOne("$ROW_SELECT WHERE r.type = ? AND r.id = ? AND NOT r.deleted FOR UPDATE OF r", type, id) { row(it) }

    private fun findIn(c: Connection, spaceId: String, type: String, id: String): Row? =
        c.queryOne("$ROW_SELECT WHERE r.space_id = ? AND r.type = ? AND r.id = ? FOR UPDATE OF r", spaceId, type, id) { row(it) }

    private fun findAny(c: Connection, type: String, id: String, preferSpace: String): Row? =
        findLive(c, type, id) ?: findIn(c, preferSpace, type, id)

    internal fun findInSpace(c: Connection, spaceId: String, type: String, field: String?, equals: String?): List<Row> =
        if (field == null) {
            c.query("$ROW_SELECT WHERE r.space_id = ? AND r.type = ? AND NOT r.deleted ORDER BY r.server_seq", spaceId, type) { row(it) }
        } else {
            c.query(
                "$ROW_SELECT WHERE r.space_id = ? AND r.type = ? AND NOT r.deleted AND r.payload ->> ? = ? ORDER BY r.server_seq",
                spaceId, type, field, equals,
            ) { row(it) }
        }

    private fun tombstone(c: Connection, row: Row, userId: String?, keepAttachments: Boolean): Row {
        val t = Row(row.spaceId, row.type, row.id, nextSeq(c), true, emptyMap(), JsonObject(emptyMap()), userId, now())
        writeRow(c, t)
        if (!keepAttachments && c.exec("DELETE FROM attachments WHERE record_type = ? AND record_id = ?", row.type, row.id) > 0) {
            tracker.get()?.filesChanged(row.spaceId)
        }
        return t
    }

    private fun writeRow(c: Connection, r: Row) {
        val t = tracker.get()
        // Live size before the write (tombstones count as nothing), for the quota of the space's owner.
        val before = t?.let {
            it.touch(r.spaceId)
            c.queryOne("SELECT size_bytes, deleted FROM records WHERE space_id = ? AND type = ? AND id = ?", r.spaceId, r.type, r.id) { rs ->
                if (rs.getBoolean(2)) 0L else rs.getLong(1)
            } ?: 0L
        }
        val size = c.queryOne(
            """INSERT INTO records (space_id, type, id, server_seq, deleted, field_versions, payload, updated_by, updated_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT (space_id, type, id) DO UPDATE SET server_seq = EXCLUDED.server_seq, deleted = EXCLUDED.deleted,
                 field_versions = EXCLUDED.field_versions, payload = EXCLUDED.payload,
                 updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at
               RETURNING size_bytes""",
            r.spaceId, r.type, r.id, r.seq, r.deleted,
            Jsonb(JsonObject(r.versions.mapValues { JsonPrimitive(it.value) }).toString()),
            Jsonb(r.payload.toString()), r.updatedBy, r.updatedAt,
        ) { it.getLong(1) } ?: 0L
        if (t != null && before != null) t.recordDelta(r.spaceId, (if (r.deleted) 0L else size) - before)
    }

    private fun toSyncRecords(c: Connection, rows: List<Row>): List<SyncRecord> {
        if (rows.isEmpty()) return emptyList()
        val names = rows.mapNotNull { it.updatedBy }.distinct().let { ids ->
            if (ids.isEmpty()) emptyMap() else c.query("SELECT id, username FROM users WHERE id = ANY(?)", ids) { it.getString(1) to it.getString(2) }.toMap()
        }
        val atts = c.query(
            """SELECT a.record_type, a.record_id, a.name, a.blob_sha256, b.size, b.mime_type
               FROM attachments a JOIN blobs b ON b.sha256 = a.blob_sha256 WHERE a.record_id = ANY(?) ORDER BY a.name""",
            rows.filter { !it.deleted }.map { it.id }.distinct(),
        ) { (it.getString(1) to it.getString(2)) to AttachmentRef(it.getString(4), it.getString(3), it.getLong(5), it.getString(6)) }
            .groupBy({ it.first }, { it.second })
        return rows.map { r ->
            SyncRecord(
                type = r.type, id = r.id, spaceId = r.spaceId, serverSeq = r.seq, deleted = r.deleted,
                fields = r.payload, updatedAt = r.updatedAt,
                attachments = if (r.deleted) null else atts[r.type to r.id].orEmpty(),
                updatedBy = r.updatedBy?.let { names[it] },
            )
        }
    }

    private fun row(rs: ResultSet) = Row(
        spaceId = rs.getString(1),
        type = rs.getString(2),
        id = rs.getString(3),
        seq = rs.getLong(4),
        deleted = rs.getBoolean(5),
        versions = SynckitJson.parseToJsonElement(rs.getString(6)).jsonObject.mapValues { (it.value as JsonPrimitive).long },
        payload = SynckitJson.parseToJsonElement(rs.getString(7)).jsonObject,
        updatedBy = rs.getString(8),
        updatedAt = rs.getLong(9),
    )

    companion object {
        const val WRITE_LOCK = 7_262_000L
        private const val ROW_SELECT =
            "SELECT r.space_id, r.type, r.id, r.server_seq, r.deleted, r.field_versions::text, r.payload::text, r.updated_by, r.updated_at FROM records r"
    }

    /** Runs the app's space hooks (see [dev.synckit.server.dsl.HooksBuilder.onSpaceUpdate]) in the caller's transaction. */
    fun spaceListener(): dev.synckit.server.spaces.SpaceListener = object : dev.synckit.server.spaces.SpaceListener {
        override fun updated(c: java.sql.Connection, userId: String, change: dev.synckit.server.dsl.SpaceChange) {
            val scope = HookScope(c, userId, this@RecordsEngine, 0)
            app.hooks.spaceUpdate.forEach { it(scope, change) }
        }

        override fun deleting(c: java.sql.Connection, userId: String, space: dev.synckit.server.dsl.SpaceInfo) {
            val scope = HookScope(c, userId, this@RecordsEngine, 0)
            app.hooks.spaceDelete.forEach { it(scope, space) }
        }
    }
}

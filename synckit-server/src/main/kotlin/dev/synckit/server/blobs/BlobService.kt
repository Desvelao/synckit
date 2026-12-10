package dev.synckit.server.blobs

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.UploadStatus
import dev.synckit.server.Ids
import dev.synckit.server.Settings
import dev.synckit.server.db.Db
import dev.synckit.server.db.exec
import dev.synckit.server.db.query
import dev.synckit.server.db.queryOne
import dev.synckit.server.dsl.AttachmentRules
import dev.synckit.server.http.ApiException
import dev.synckit.server.http.badRequest
import dev.synckit.server.http.notFound
import dev.synckit.server.records.RecordsEngine
import dev.synckit.server.spaces.SpaceService
import dev.synckit.server.usage.UsageService
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.sql.Connection

/**
 * Content-addressed file storage on disk: `<blobDir>/ab/cd/<sha256>`. Uploads are resumable: chunks
 * append to `<blobDir>/tmp/<sha256>.<user>.part` and the file is stored once its hash checks out.
 *
 * Access: the uploader, readers of any space with a record that attaches the file, and (when the server
 * allows it) anyone for files attached in a public feed. Knowing a file's SHA-256 is treated as having
 * the file, which is what makes dedup across users safe enough for a self-hosted server.
 */
class BlobService(
    private val db: Db,
    private val dir: Path,
    private val rules: AttachmentRules,
    maxUploadMb: Long?,
    private val spaces: SpaceService,
    private val settings: Settings,
    private val usage: UsageService,
    private val now: () -> Long,
) {
    private val log = LoggerFactory.getLogger(BlobService::class.java)
    val maxBytes: Long = (maxUploadMb ?: rules.maxSizeMb) * Settings.MB
    private val tmp: Path = dir.resolve("tmp")

    init {
        Files.createDirectories(tmp)
    }

    data class Head(val stored: Boolean, val offset: Long)

    fun head(userId: String, sha: String): Head = db.read { c ->
        checkSha(sha)
        if (exists(c, sha)) Head(true, 0)
        else Head(false, c.queryOne("SELECT received FROM blob_uploads WHERE sha256 = ? AND user_id = ?", sha, userId) { it.getLong(1) } ?: 0)
    }

    suspend fun upload(
        userId: String,
        sha: String,
        contentRange: String?,
        contentType: String?,
        contentLength: Long?,
        body: ByteReadChannel,
    ): UploadStatus {
        checkSha(sha)
        val stored = db.read { c -> c.queryOne("SELECT size FROM blobs WHERE sha256 = ?", sha) { it.getLong(1) } }
        if (stored != null) return UploadStatus(sha, stored, true, stored) // already stored: skip

        val range = contentRange?.let(::parseRange)
        val start = range?.start ?: 0
        val total = range?.total ?: contentLength
        val mime = (contentType ?: "application/octet-stream").substringBefore(';').trim().lowercase()
        if (!rules.allows(mime)) {
            throw ApiException(HttpStatusCode.UnsupportedMediaType, ErrorCode.UNSUPPORTED_MEDIA_TYPE, "Type $mime is not allowed")
        }
        if (total != null && total > maxBytes) tooLarge()

        val received = db.tx { c ->
            // Records and files of the spaces the uploader owns (UsageService); a stored file was skipped above.
            val used = if (total != null) usage.usage(c, userId) else null
            if (used != null && used.usedBytes + total!! > used.quotaBytes) {
                throw ApiException(HttpStatusCode.InsufficientStorage, ErrorCode.QUOTA_EXCEEDED, "Storage quota exceeded")
            }
            val row = c.queryOne("SELECT received FROM blob_uploads WHERE sha256 = ? AND user_id = ? FOR UPDATE", sha, userId) { it.getLong(1) }
            val offset = if (start == 0L) 0L else row ?: 0L
            if (start != offset) {
                throw ApiException(
                    HttpStatusCode.Conflict, ErrorCode.CONFLICT, "Upload must continue at byte $offset",
                    mapOf(Protocol.HEADER_UPLOAD_OFFSET to offset.toString()),
                )
            }
            c.exec(
                """INSERT INTO blob_uploads (sha256, user_id, total, received, mime_type, updated_at) VALUES (?, ?, ?, ?, ?, ?)
                   ON CONFLICT (sha256, user_id) DO UPDATE SET total = EXCLUDED.total, mime_type = EXCLUDED.mime_type, updated_at = EXCLUDED.updated_at""",
                sha, userId, total ?: -1, offset, mime, now(),
            )
            offset
        }

        val part = tmp.resolve("$sha.$userId.part")
        val limit = range?.let { it.end - it.start + 1 } ?: ((total ?: maxBytes) - received)
        val written = withContext(Dispatchers.IO) {
            // Bytes past `received` are from a chunk that broke off before it was recorded: drop them.
            FileChannel.open(part, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { ch ->
                ch.truncate(received)
                ch.position(received)
                copyLimited(body, Channels.newOutputStream(ch), limit)
            }
        }
        val now = received + written
        val complete = total == null || now >= total
        if (!complete) {
            db.tx { c -> c.exec("UPDATE blob_uploads SET received = ?, updated_at = ? WHERE sha256 = ? AND user_id = ?", now, now(), sha, userId) }
            return UploadStatus(sha, now, false, total)
        }
        return finish(userId, sha, part, now, mime)
    }

    private suspend fun finish(userId: String, sha: String, part: Path, size: Long, mime: String): UploadStatus {
        val actual = withContext(Dispatchers.IO) { hashFile(part) }
        if (actual != sha) {
            withContext(Dispatchers.IO) { Files.deleteIfExists(part) }
            db.tx { c -> c.exec("DELETE FROM blob_uploads WHERE sha256 = ? AND user_id = ?", sha, userId) }
            throw ApiException(HttpStatusCode.UnprocessableEntity, ErrorCode.HASH_MISMATCH, "Content does not match its SHA-256")
        }
        val reduced = rules.imageReduction?.let { cfg ->
            withContext(Dispatchers.IO) { ImageReducer.reduce(part, mime, cfg) }
        }
        val target = pathFor(sha)
        withContext(Dispatchers.IO) {
            Files.createDirectories(target.parent)
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        val copy = reduced?.let { bytes ->
            val h2 = Ids.hex(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (h2 == sha) null else {
                val path = pathFor(h2)
                withContext(Dispatchers.IO) {
                    if (!Files.exists(path)) {
                        Files.createDirectories(path.parent)
                        val t = Files.createTempFile(tmp, "reduced", ".part")
                        Files.write(t, bytes)
                        Files.move(t, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    }
                }
                Triple(h2, path, bytes.size.toLong())
            }
        }
        db.tx { c ->
            insertBlob(c, sha, size, mime, target, userId)
            if (copy != null) {
                insertBlob(c, copy.first, copy.third, mime, copy.second, userId)
                c.exec(
                    "INSERT INTO blob_aliases (source_sha256, reduced_sha256, created_at) VALUES (?, ?, ?) ON CONFLICT (source_sha256) DO NOTHING",
                    sha, copy.first, now(),
                )
            }
            c.exec("DELETE FROM blob_uploads WHERE sha256 = ? AND user_id = ?", sha, userId)
        }
        return UploadStatus(sha, size, true, size)
    }

    private fun insertBlob(c: Connection, sha: String, size: Long, mime: String, target: Path, userId: String) {
        c.exec(
            "INSERT INTO blobs (sha256, size, mime_type, storage_path, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (sha256) DO NOTHING",
            sha, size, mime, dir.relativize(target).toString(), userId, now(),
        )
    }

    data class Download(val path: Path, val mime: String, val size: Long)

    /** [userId] null: anonymous visitor (public feeds only, when allowed). Admins may read any file. */
    fun download(userId: String?, sha: String, isAdmin: Boolean = false): Download = db.read { c ->
        checkSha(sha)
        val (path, mime, size, creator) = c.queryOne("SELECT storage_path, mime_type, size, created_by FROM blobs WHERE sha256 = ?", sha) {
            listOf(it.getString(1), it.getString(2), it.getLong(3), it.getString(4))
        } ?: notFound("No such blob")
        val allowed = isAdmin || (userId != null && creator == userId) || run {
            val attachedIn = c.query("SELECT DISTINCT space_id FROM attachments WHERE blob_sha256 = ?", sha) { it.getString(1) }
            if (userId != null) {
                val readable = spaces.readableSpaceIds(c, userId).toSet()
                attachedIn.any { it in readable }
            } else {
                settings.publicFeedsAnonymous(c) && attachedIn.any { spaces.isPublicFeed(c, it) }
            }
        }
        if (!allowed) notFound("No such blob")
        Download(dir.resolve(path as String), mime as String, size as Long)
    }

    fun totalBytes(): Long = db.read { c -> c.queryOne("SELECT COALESCE(SUM(size), 0) FROM blobs") { it.getLong(1) } ?: 0 }

    /**
     * Deletes blobs no record references (older than [graceMillis], so a file uploaded just before its
     * push survives) and abandoned partial uploads. Runs under the records write lock so it cannot race a
     * push that links the file.
     */
    fun gc(graceMillis: Long, staleUploadMillis: Long = 7 * 24 * 3_600_000L): Int {
        val doomed = db.tx { c ->
            c.query("SELECT pg_advisory_xact_lock(?)", RecordsEngine.WRITE_LOCK) { }
            val rows = c.query(
                "SELECT sha256, storage_path FROM blobs b WHERE created_at < ? AND NOT EXISTS (SELECT 1 FROM attachments a WHERE a.blob_sha256 = b.sha256)",
                now() - graceMillis,
            ) { it.getString(1) to it.getString(2) }
            if (rows.isNotEmpty()) {
                val shas = rows.map { it.first }
                c.exec("DELETE FROM blobs WHERE sha256 = ANY(?)", shas)
                c.exec("DELETE FROM blob_aliases WHERE source_sha256 = ANY(?) OR reduced_sha256 = ANY(?)", shas, shas)
            }
            val stale = c.query("SELECT sha256, user_id FROM blob_uploads WHERE updated_at < ?", now() - staleUploadMillis) {
                "${it.getString(1)}.${it.getString(2)}.part"
            }
            c.exec("DELETE FROM blob_uploads WHERE updated_at < ?", now() - staleUploadMillis)
            rows.map { dir.resolve(it.second) } + stale.map { tmp.resolve(it) }
        }
        doomed.forEach { runCatching { Files.deleteIfExists(it) }.onFailure { e -> log.warn("Could not delete $it", e) } }
        return doomed.size
    }

    private fun exists(c: Connection, sha: String) = c.queryOne("SELECT 1 FROM blobs WHERE sha256 = ?", sha) { 1 } != null

    private fun pathFor(sha: String): Path = dir.resolve(sha.substring(0, 2)).resolve(sha.substring(2, 4)).resolve(sha)

    private fun checkSha(sha: String) {
        if (!Protocol.SHA256_REGEX.matches(sha)) badRequest("Blob ids are lowercase hex SHA-256")
    }

    private fun tooLarge(): Nothing =
        throw ApiException(HttpStatusCode.PayloadTooLarge, ErrorCode.PAYLOAD_TOO_LARGE, "Files are limited to ${maxBytes / Settings.MB} MB")

    private suspend fun copyLimited(body: ByteReadChannel, out: OutputStream, limit: Long): Long {
        val buf = ByteArray(64 * 1024)
        var n = 0L
        while (true) {
            val r = body.readAvailable(buf, 0, buf.size)
            if (r == -1) break
            if (r == 0) { if (body.isClosedForRead) break else continue }
            n += r
            if (n > limit) tooLarge()
            out.write(buf, 0, r)
        }
        return n
    }

    private data class Range(val start: Long, val end: Long, val total: Long)

    /** `bytes <start>-<end>/<total>` */
    private fun parseRange(header: String): Range {
        val m = Regex("""^bytes (\d+)-(\d+)/(\d+)$""").matchEntire(header.trim()) ?: badRequest("Bad Content-Range")
        val (s, e, t) = m.destructured
        val r = Range(s.toLong(), e.toLong(), t.toLong())
        if (r.start > r.end || r.end >= r.total) badRequest("Bad Content-Range")
        return r
    }

    companion object {
        fun hashFile(path: Path): String {
            val md = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val r = input.read(buf)
                    if (r < 0) break
                    md.update(buf, 0, r)
                }
            }
            return Ids.hex(md.digest())
        }
    }
}

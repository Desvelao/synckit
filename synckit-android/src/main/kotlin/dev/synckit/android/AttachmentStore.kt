package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase
import dev.synckit.protocol.model.AttachmentRef
import dev.synckit.protocol.model.ErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * Local files referenced by SHA-256 (`<dir>/<sha256>`). The app saves a photo or document here first and
 * links the returned [AttachmentRef] to its record; uploads and downloads happen in the background.
 * Downloaded files form a cache limited to [cacheBytes]; the user's own files waiting for upload, and files
 * a pending change attaches, are never evicted.
 *
 * The files are shared by every connection (content-addressed); each connection's store ([server]) uploads
 * to and downloads from its own server and records which files that server has (`synckit_file_upload`).
 */
class AttachmentStore(
    private val dir: File,
    private val db: () -> SupportSQLiteDatabase,
    private val api: SynckitApi,
    private val cacheBytes: Long = 200L * 1024 * 1024,
    private val now: () -> Long = System::currentTimeMillis,
    private val server: String = ServerRef.DEFAULT_ID,
) {
    init { dir.mkdirs() }

    /** Copies [input] into the store and queues it for upload. */
    suspend fun save(input: InputStream, mimeType: String, name: String): AttachmentRef = withContext(Dispatchers.IO) {
        val tmp = File.createTempFile("incoming", ".part", dir)
        val md = MessageDigest.getInstance("SHA-256")
        var size = 0L
        tmp.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                md.update(buf, 0, r); out.write(buf, 0, r); size += r
            }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        val target = File(dir, sha)
        if (target.exists()) tmp.delete() else check(tmp.renameTo(target)) { "Could not store $sha" }
        db().insert(
            "synckit_files", android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            values("sha256" to sha, "size" to size, "mime_type" to mimeType, "state" to PENDING, "last_access" to now()),
        )
        AttachmentRef(sha, name, size, mimeType)
    }

    /** The local file, downloading it from this store's server first when it is not cached. */
    suspend fun file(ref: AttachmentRef): File {
        val f = File(dir, ref.sha256)
        if (!f.exists()) {
            val tmp = File(dir, "${ref.sha256}.download")
            api.downloadBlob(ref.sha256, tmp)
            check(withContext(Dispatchers.IO) { sha256(tmp) } == ref.sha256) { "Downloaded file does not match its hash" }
            tmp.renameTo(f)
            db().insert(
                "synckit_files", android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE,
                values("sha256" to ref.sha256, "size" to f.length(), "mime_type" to (ref.mimeType ?: "application/octet-stream"), "state" to CACHED, "last_access" to now()),
            )
            noteOnServer(db(), ref.sha256) // it came from there
            evict()
        }
        db().execSQL("UPDATE synckit_files SET last_access = ? WHERE sha256 = ?", arrayOf<Any>(now(), ref.sha256))
        return f
    }

    /**
     * Whether this store's server has the file: uploaded there or downloaded from there. A file the phone
     * does not have counts as uploaded (there is nothing to send; the server decides).
     */
    fun isUploaded(sha: String): Boolean = onServer(db(), sha) || !File(dir, sha).exists()

    /**
     * Files to upload to this server: files the app saved and no server took yet (default connection only, as
     * before multi-server), and files that a pending change for this server attaches and the server lacks.
     */
    internal fun pending(): List<Triple<String, File, String>> {
        val d = db()
        val mimes = d.rows("SELECT sha256, mime_type, state FROM synckit_files") { Triple(it.str("sha256")!!, it.str("mime_type")!!, it.str("state")!!) }
            .associateBy { it.first }
        val mine = Outbox.attachedFiles(d, server)
        val wanted = linkedSetOf<String>()
        if (server == ServerRef.DEFAULT_ID) {
            // Saved files no change attaches yet (the app may save before recording the change); never a file that
            // only another server's change attaches, which must not leak to this server.
            val othersOnly = Outbox.attachedFiles(d) - mine
            mimes.values.filter { it.third == PENDING && it.first !in othersOnly }.forEach { wanted += it.first }
        }
        wanted += mine
        return wanted.filter { !onServer(d, it) }.map { sha ->
            Triple(sha, File(dir, sha), mimes[sha]?.second ?: "application/octet-stream")
        }
    }

    /**
     * Uploads every pending file. A file refused for the storage quota (507 QUOTA_EXCEEDED) stays pending,
     * is reported to [onQuotaExceeded] and the others go on, so the sync that follows can still push the
     * deletes that free space. Records attaching it wait in the outbox.
     */
    suspend fun uploadPending(onQuotaExceeded: (sha256: String) -> Unit = {}): Int {
        var n = 0
        for ((sha, file, mime) in pending()) {
            if (!file.exists()) { markUploaded(sha); continue } // lost locally: nothing to send
            try {
                val offset = api.blobOffset(sha)
                if (offset != null) api.uploadBlob(sha, file, mime, offset)
            } catch (e: SyncHttpException) {
                if (e.code != ErrorCode.QUOTA_EXCEEDED) throw e
                onQuotaExceeded(sha)
                continue
            }
            markUploaded(sha)
            n++
        }
        return n
    }

    private fun markUploaded(sha: String) {
        val d = db()
        d.execSQL("UPDATE synckit_files SET state = ? WHERE sha256 = ? AND state = ?", arrayOf<Any>(UPLOADED, sha, PENDING))
        noteOnServer(d, sha)
    }

    private fun noteOnServer(d: SupportSQLiteDatabase, sha: String) {
        d.insert("synckit_file_upload", android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE, values("server_id" to server, "sha256" to sha))
    }

    private fun onServer(d: SupportSQLiteDatabase, sha: String): Boolean =
        d.rows("SELECT 1 AS x FROM synckit_file_upload WHERE server_id = ? AND sha256 = ?", server, sha) { it.long("x") }.isNotEmpty()

    /** Forgets which files this server has (the connection is being removed). */
    internal fun forgetServer(d: SupportSQLiteDatabase) {
        d.delete("synckit_file_upload", "server_id = ?", arrayOf(server))
    }

    /** Drops least recently used downloaded/uploaded files beyond the cache limit (never ones a pending change attaches). */
    fun evict() {
        val d = db()
        val keep = Outbox.attachedFiles(d)
        val files = d.rows("SELECT sha256, size FROM synckit_files WHERE state <> ? ORDER BY last_access DESC", PENDING) {
            it.str("sha256")!! to it.long("size")
        }.filter { it.first !in keep }
        var total = 0L
        files.forEach { (sha, size) ->
            total += size
            if (total > cacheBytes) {
                File(dir, sha).delete()
                d.delete("synckit_files", "sha256 = ?", arrayOf(sha))
            }
        }
    }

    companion object {
        const val PENDING = "pending"
        const val UPLOADED = "uploaded"
        const val CACHED = "cached"

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(64 * 1024)
                while (true) { val r = input.read(buf); if (r < 0) break; md.update(buf, 0, r) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

package dev.synckit.server.usage

import dev.synckit.protocol.model.StorageUsage
import dev.synckit.server.Settings
import dev.synckit.server.db.Db
import dev.synckit.server.db.queryOne
import java.sql.Connection

/**
 * Storage a user occupies, counted against their quota:
 * - **records**: the live records of every space they own (`records.size_bytes`, the length of the
 *   stored JSON). Records in a shared space count against its owner, whoever wrote them.
 * - **files**: the distinct files attached in spaces they own, plus files they uploaded that no record
 *   attaches yet (until garbage collection). A file attached by two owners counts for both.
 */
class UsageService(private val db: Db, private val settings: Settings) {

    fun usage(userId: String): StorageUsage = db.read { c -> usage(c, userId) }

    fun usage(c: Connection, userId: String): StorageUsage {
        val (recordCount, recordBytes) = records(c, userId)
        val (fileCount, fileBytes) = files(c, userId)
        return StorageUsage(recordCount, recordBytes, fileCount, fileBytes, recordBytes + fileBytes, quotaBytes(c, userId))
    }

    /** Count and bytes of the live records in spaces [userId] owns. */
    fun records(c: Connection, userId: String): Pair<Long, Long> =
        c.queryOne(
            """SELECT COUNT(*), COALESCE(SUM(r.size_bytes), 0) FROM records r JOIN spaces s ON s.id = r.space_id
               WHERE s.owner_id = ? AND NOT r.deleted""",
            userId,
        ) { it.getLong(1) to it.getLong(2) } ?: (0L to 0L)

    /** Count and bytes of the files charged to [userId]. */
    fun files(c: Connection, userId: String): Pair<Long, Long> =
        c.queryOne(
            """SELECT COUNT(*), COALESCE(SUM(b.size), 0) FROM blobs b WHERE b.sha256 IN (
                   SELECT a.blob_sha256 FROM attachments a JOIN spaces s ON s.id = a.space_id WHERE s.owner_id = ?
                   UNION
                   SELECT p.sha256 FROM blobs p WHERE p.created_by = ?
                     AND NOT EXISTS (SELECT 1 FROM attachments a2 WHERE a2.blob_sha256 = p.sha256))""",
            userId, userId,
        ) { it.getLong(1) to it.getLong(2) } ?: (0L to 0L)

    fun quotaBytes(c: Connection, userId: String): Long =
        c.queryOne("SELECT quota_bytes FROM users WHERE id = ?", userId) { rs -> rs.getLong(1).takeUnless { rs.wasNull() } }
            ?: settings.defaultQuotaBytes(c)

    /** Bytes of every live record on the server. */
    fun totalRecordBytes(c: Connection): Long =
        c.queryOne("SELECT COALESCE(SUM(size_bytes), 0) FROM records WHERE NOT deleted") { it.getLong(1) } ?: 0

    internal fun ownerOf(c: Connection, spaceId: String): String? =
        c.queryOne("SELECT owner_id FROM spaces WHERE id = ?", spaceId) { it.getString(1) }
}

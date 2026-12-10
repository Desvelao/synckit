package dev.synckit.server.admin

import dev.synckit.protocol.model.AdminUpdateUserRequest
import dev.synckit.protocol.model.AdminStats
import dev.synckit.protocol.model.AdminUser
import dev.synckit.protocol.model.Device
import dev.synckit.protocol.model.TypeStats
import dev.synckit.protocol.model.User
import dev.synckit.protocol.model.UserExport
import dev.synckit.server.Settings
import dev.synckit.server.auth.Passwords
import dev.synckit.server.auth.SyncUser
import dev.synckit.server.db.Db
import dev.synckit.server.db.exec
import dev.synckit.server.db.query
import dev.synckit.server.db.queryOne
import dev.synckit.server.http.badRequest
import dev.synckit.server.http.notFound
import dev.synckit.server.records.RecordsEngine
import dev.synckit.server.spaces.SpaceService
import dev.synckit.server.usage.UsageService

class AdminService(
    private val db: Db,
    private val passwords: Passwords,
    private val usage: UsageService,
    private val spaces: SpaceService,
    private val records: RecordsEngine,
) {
    fun users(): List<AdminUser> = db.read { c ->
        c.query(
            """SELECT u.id, u.username, u.is_admin, u.disabled, u.created_at,
                      (SELECT COUNT(*) FROM devices d WHERE d.user_id = u.id AND NOT d.revoked)
               FROM users u ORDER BY u.created_at""",
        ) { rs -> listOf(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4), rs.getLong(5), rs.getInt(6)) }
            .map { r ->
                val id = r[0] as String
                val u = usage.usage(c, id)
                AdminUser(
                    id, r[1] as String, r[2] as Boolean, r[3] as Boolean, r[4] as Long, r[5] as Int,
                    storageUsedBytes = u.usedBytes, quotaBytes = u.quotaBytes, recordBytes = u.recordBytes, fileBytes = u.fileBytes,
                )
            }
    }

    fun stats(now: Long, typeRules: Map<String, List<String>>): AdminStats = db.read { c ->
        fun count(sql: String, vararg args: Any?) = c.queryOne(sql, *args) { it.getLong(1) } ?: 0L
        val counts = records.countsByType()
        val types = (typeRules.keys + counts.keys).distinct().sorted().map { t ->
            val (live, dead) = counts[t] ?: (0L to 0L)
            TypeStats(t, live, dead, typeRules[t] ?: listOf("not registered"))
        }
        AdminStats(
            users = count("SELECT COUNT(*) FROM users"),
            admins = count("SELECT COUNT(*) FROM users WHERE is_admin"),
            disabledUsers = count("SELECT COUNT(*) FROM users WHERE disabled"),
            devices = count("SELECT COUNT(*) FROM devices WHERE NOT revoked"),
            devicesSeen7d = count("SELECT COUNT(*) FROM devices WHERE NOT revoked AND last_seen > ?", now - 7 * 24 * 3_600_000L),
            personalSpaces = count("SELECT COUNT(*) FROM spaces WHERE kind = 'personal'"),
            sharedSpaces = count("SELECT COUNT(*) FROM spaces WHERE kind = 'shared' AND feed_visibility = 'none'"),
            feeds = count("SELECT COUNT(*) FROM spaces WHERE feed_visibility <> 'none'"),
            types = types,
            blobCount = count("SELECT COUNT(*) FROM blobs"),
            blobBytes = count("SELECT COALESCE(SUM(size), 0) FROM blobs"),
            recordBytes = usage.totalRecordBytes(c),
            currentSeq = count("SELECT COALESCE(MAX(server_seq), 0) FROM records"),
            purgedSeq = c.queryOne("SELECT value FROM server_settings WHERE key = 'purged_seq'") { it.getString(1).toLongOrNull() } ?: 0,
        )
    }

    fun devices(userId: String): List<Device> = db.read { c ->
        c.queryOne("SELECT 1 FROM users WHERE id = ?", userId) { 1 } ?: notFound("No such user")
        c.query(
            "SELECT id, name, created_at, last_seen FROM devices WHERE user_id = ? AND NOT revoked ORDER BY last_seen DESC",
            userId,
        ) { Device(it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), false) }
    }

    fun revokeDevice(deviceId: String) = db.tx { c ->
        if (c.exec("UPDATE devices SET revoked = TRUE WHERE id = ? AND NOT revoked", deviceId) == 0) notFound("No such device")
    }

    fun user(userId: String): AdminUser = users().firstOrNull { it.id == userId } ?: notFound("No such user")

    fun userIdByName(username: String): String =
        db.read { c -> c.queryOne("SELECT id FROM users WHERE username = ?", username.trim().lowercase()) { it.getString(1) } }
            ?: notFound("No such user: $username")

    fun update(actor: String?, userId: String, req: AdminUpdateUserRequest): AdminUser {
        db.tx { c ->
            c.queryOne("SELECT 1 FROM users WHERE id = ?", userId) { 1 } ?: notFound("No such user")
            if (actor == userId && (req.isAdmin == false || req.disabled == true)) badRequest("You cannot demote or disable yourself")
            req.isAdmin?.let { c.exec("UPDATE users SET is_admin = ? WHERE id = ?", it, userId) }
            req.disabled?.let {
                c.exec("UPDATE users SET disabled = ? WHERE id = ?", it, userId)
                if (it) c.exec("UPDATE devices SET revoked = TRUE WHERE user_id = ?", userId)
            }
            req.quotaMb?.let {
                if (it < -1) badRequest("quotaMb must be >= 0, or -1 for the server default")
                c.exec("UPDATE users SET quota_bytes = ? WHERE id = ?", if (it == -1L) null else it * Settings.MB, userId)
            }
        }
        return user(userId)
    }

    fun resetPassword(userId: String, newPassword: String) {
        if (newPassword.length !in 8..256) badRequest("Password must be 8 to 256 characters")
        val hash = passwords.hash(newPassword)
        db.tx { c ->
            if (c.exec("UPDATE users SET password_hash = ? WHERE id = ?", hash, userId) == 0) notFound("No such user")
            c.exec("UPDATE devices SET revoked = TRUE WHERE user_id = ?", userId)
        }
    }

    fun export(userId: String, exportedAt: Long): UserExport {
        val (username, admin) = db.read { c ->
            c.queryOne("SELECT username, is_admin FROM users WHERE id = ?", userId) { it.getString(1) to it.getBoolean(2) }
        } ?: notFound("No such user")
        val user = SyncUser(userId, username, "", admin)
        val owned = spaces.listReadable(user).filter { it.owner == username }
        return UserExport(user = User(userId, username, admin), exportedAt = exportedAt, spaces = owned, records = records.exportOwned(userId))
    }
}

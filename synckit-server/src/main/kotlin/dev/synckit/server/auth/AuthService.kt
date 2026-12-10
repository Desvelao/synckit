package dev.synckit.server.auth

import dev.synckit.protocol.model.ChangePasswordRequest
import dev.synckit.protocol.model.Device
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.TokenResponse
import dev.synckit.protocol.model.User
import dev.synckit.server.Ids
import dev.synckit.server.RegistrationMode
import dev.synckit.server.Settings
import dev.synckit.server.db.Db
import dev.synckit.server.db.exec
import dev.synckit.server.db.query
import dev.synckit.server.db.queryOne
import dev.synckit.server.http.ApiException
import dev.synckit.server.http.badRequest
import dev.synckit.server.http.notFound
import dev.synckit.server.http.unauthorized
import io.ktor.http.HttpStatusCode
import java.sql.Connection
import java.sql.SQLException

class AuthService(
    private val db: Db,
    private val settings: Settings,
    private val passwords: Passwords,
    private val tokens: Tokens,
    private val now: () -> Long,
) {
    private val limiter = RateLimiter(now)
    private val signupLimiter = RateLimiter(now, maxFailures = 20, windowMillis = 60 * 60_000L)

    fun register(req: RegisterRequest, ip: String): TokenResponse {
        val username = req.username.trim().lowercase()
        if (!USERNAME.matches(username)) badRequest("Username must be 3-32 lowercase letters, digits, '.', '_' or '-'")
        checkPassword(req.password)
        val deviceName = checkDeviceName(req.deviceName)
        if (signupLimiter.blocked("signup:$ip")) rateLimited()
        signupLimiter.fail("signup:$ip") // every attempt counts: sign-ups are rare
        // The slow hash runs before a connection is taken, so a burst of sign-ups cannot hold the pool.
        val hash = passwords.hash(req.password)
        return try {
            db.tx { c ->
                // One sign-up at a time: the "first user" check and the insert must not interleave.
                c.query("SELECT pg_advisory_xact_lock(?)", REGISTER_LOCK) { }
                val first = c.queryOne("SELECT COUNT(*) FROM users") { it.getLong(1) } == 0L
                val inviteHash = req.inviteCode?.takeIf { it.isNotBlank() }?.let { Ids.sha256(Ids.normalizeCode(it)) }
                if (!first) {
                    val inviteOk = inviteHash != null && c.queryOne(
                        "SELECT 1 FROM invites WHERE code_hash = ? AND space_id IS NULL AND used_at IS NULL AND expires_at > ?",
                        inviteHash, now(),
                    ) { 1 } != null
                    if (inviteHash != null && !inviteOk) {
                        throw ApiException(HttpStatusCode.BadRequest, ErrorCode.INVITE_INVALID, "Invalid or expired invite code")
                    }
                    if (!inviteOk && settings.registration(c) != RegistrationMode.OPEN) {
                        throw ApiException(HttpStatusCode.Forbidden, ErrorCode.REGISTRATION_CLOSED, "Sign-up needs an invite code")
                    }
                }
                if (c.queryOne("SELECT 1 FROM users WHERE username = ?", username) { 1 } != null) usernameTaken()
                val userId = Ids.uuid7(now())
                c.exec(
                    "INSERT INTO users (id, username, password_hash, is_admin, created_at) VALUES (?, ?, ?, ?, ?)",
                    userId, username, hash, first, now(),
                )
                if (inviteHash != null && !first) {
                    c.exec("UPDATE invites SET used_by = ?, used_at = ? WHERE code_hash = ?", userId, now(), inviteHash)
                }
                val spaceId = Ids.uuid7(now())
                c.exec(
                    "INSERT INTO spaces (id, kind, name, owner_id, created_at) VALUES (?, 'personal', 'Personal', ?, ?)",
                    spaceId, userId, now(),
                )
                c.exec("INSERT INTO space_members (space_id, user_id, role, joined_at) VALUES (?, ?, 'owner', ?)", spaceId, userId, now())
                openDevice(c, User(userId, username, first), deviceName, spaceId)
            }
        } catch (e: SQLException) {
            if (e.sqlState == "23505") usernameTaken() else throw e
        }
    }

    fun login(req: LoginRequest, ip: String): TokenResponse {
        val username = req.username.trim().lowercase()
        val deviceName = checkDeviceName(req.deviceName)
        val keys = listOf("login:$ip:$username", "login-ip:$ip")
        if (keys.any { limiter.blocked(it) }) rateLimited()
        data class Row(val id: String, val hash: String, val admin: Boolean, val disabled: Boolean)
        val row = db.read { c ->
            c.queryOne("SELECT id, password_hash, is_admin, disabled FROM users WHERE username = ?", username) {
                Row(it.getString(1), it.getString(2), it.getBoolean(3), it.getBoolean(4))
            }
        }
        // Hash even for an unknown user so the response time does not reveal which usernames exist.
        val ok = if (row != null) passwords.verify(req.password, row.hash) else passwords.verify(req.password, passwords.dummyHash) && false
        if (!ok || row == null) {
            keys.forEach(limiter::fail)
            throw ApiException(HttpStatusCode.Unauthorized, ErrorCode.INVALID_CREDENTIALS, "Wrong username or password")
        }
        if (row.disabled) throw ApiException(HttpStatusCode.Forbidden, ErrorCode.FORBIDDEN, "Account disabled")
        limiter.succeed(keys[0])
        return db.tx { c -> openDevice(c, User(row.id, username, row.admin), deviceName, personalSpace(c, row.id)) }
    }

    fun refresh(refreshToken: String, ip: String): TokenResponse {
        if (limiter.blocked("refresh:$ip")) rateLimited()
        return db.tx { c ->
            val found = c.queryOne(
                """SELECT d.id, u.id, u.username, u.is_admin FROM devices d JOIN users u ON u.id = d.user_id
                   WHERE d.refresh_token_hash = ? AND NOT d.revoked AND NOT u.disabled FOR UPDATE OF d""",
                Ids.sha256(refreshToken),
            ) { Pair(it.getString(1), User(it.getString(2), it.getString(3), it.getBoolean(4))) }
            if (found == null) {
                limiter.fail("refresh:$ip")
                unauthorized("Refresh token is invalid or the device was revoked")
            }
            val (deviceId, user) = found
            val newRefresh = Ids.token()
            c.exec("UPDATE devices SET refresh_token_hash = ?, last_seen = ? WHERE id = ?", Ids.sha256(newRefresh), now(), deviceId)
            tokenResponse(user, deviceId, newRefresh, personalSpace(c, user.id))
        }
    }

    /**
     * Resolves a verified access token to its caller. The device row is checked on every request so a
     * revoked device stops working at once, not when its access token expires.
     */
    fun principal(userId: String, deviceId: String): SyncUser? = db.read { c ->
        c.queryOne(
            """SELECT u.username, u.is_admin, d.last_seen FROM devices d JOIN users u ON u.id = d.user_id
               WHERE d.id = ? AND u.id = ? AND NOT d.revoked AND NOT u.disabled""",
            deviceId, userId,
        ) { Triple(it.getString(1), it.getBoolean(2), it.getLong(3)) }
            ?.let { (username, admin, lastSeen) ->
                if (now() - lastSeen > LAST_SEEN_RESOLUTION) c.exec("UPDATE devices SET last_seen = ? WHERE id = ?", now(), deviceId)
                SyncUser(userId, username, deviceId, admin)
            }
    }

    fun logout(user: SyncUser) = db.tx { c -> c.exec("UPDATE devices SET revoked = TRUE WHERE id = ?", user.deviceId) }

    fun changePassword(user: SyncUser, req: ChangePasswordRequest) {
        checkPassword(req.newPassword)
        val stored = db.read { c -> c.queryOne("SELECT password_hash FROM users WHERE id = ?", user.userId) { it.getString(1) } }
            ?: unauthorized()
        if (limiter.blocked("password:${user.userId}")) rateLimited()
        if (!passwords.verify(req.currentPassword, stored)) {
            limiter.fail("password:${user.userId}")
            throw ApiException(HttpStatusCode.Unauthorized, ErrorCode.INVALID_CREDENTIALS, "Wrong current password")
        }
        val hash = passwords.hash(req.newPassword)
        db.tx { c ->
            c.exec("UPDATE users SET password_hash = ? WHERE id = ?", hash, user.userId)
            c.exec("UPDATE devices SET revoked = TRUE WHERE user_id = ? AND id <> ?", user.userId, user.deviceId)
        }
    }

    fun devices(user: SyncUser): List<Device> = db.read { c ->
        c.query(
            "SELECT id, name, created_at, last_seen FROM devices WHERE user_id = ? AND NOT revoked ORDER BY last_seen DESC",
            user.userId,
        ) { Device(it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), it.getString(1) == user.deviceId) }
    }

    fun revokeDevice(user: SyncUser, deviceId: String) = db.tx { c ->
        if (c.exec("UPDATE devices SET revoked = TRUE WHERE id = ? AND user_id = ? AND NOT revoked", deviceId, user.userId) == 0) {
            notFound("No such device")
        }
    }

    fun me(user: SyncUser) = User(user.userId, user.username, user.isAdmin)

    private fun openDevice(c: Connection, user: User, deviceName: String, personalSpaceId: String): TokenResponse {
        val deviceId = Ids.uuid7(now())
        val refresh = Ids.token()
        c.exec(
            "INSERT INTO devices (id, user_id, name, refresh_token_hash, created_at, last_seen) VALUES (?, ?, ?, ?, ?, ?)",
            deviceId, user.id, deviceName, Ids.sha256(refresh), now(), now(),
        )
        return tokenResponse(user, deviceId, refresh, personalSpaceId)
    }

    private fun tokenResponse(user: User, deviceId: String, refresh: String, personalSpaceId: String): TokenResponse {
        val access = tokens.issue(user.id, deviceId)
        return TokenResponse(user, deviceId, access.token, access.expiresAt, refresh, personalSpaceId)
    }

    private fun personalSpace(c: Connection, userId: String): String =
        c.queryOne("SELECT id FROM spaces WHERE owner_id = ? AND kind = 'personal'", userId) { it.getString(1) }
            ?: error("User $userId has no personal space")

    private fun checkPassword(password: String) {
        if (password.length !in 8..256) badRequest("Password must be 8 to 256 characters")
    }

    private fun checkDeviceName(name: String): String =
        name.trim().take(100).ifEmpty { "Device" }

    private fun usernameTaken(): Nothing = throw ApiException(HttpStatusCode.Conflict, ErrorCode.USERNAME_TAKEN, "Username already taken")
    private fun rateLimited(): Nothing =
        throw ApiException(HttpStatusCode.TooManyRequests, ErrorCode.RATE_LIMITED, "Too many attempts, try again later")

    companion object {
        val USERNAME = Regex("^[a-z0-9_.-]{3,32}$")
        private const val REGISTER_LOCK = 7_262_001L
        private const val LAST_SEEN_RESOLUTION = 5 * 60_000L
    }
}

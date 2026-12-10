package dev.synckit.server.auth

import dev.synckit.protocol.model.ApiToken
import dev.synckit.protocol.model.CreateApiTokenRequest
import dev.synckit.protocol.model.CreatedApiToken
import dev.synckit.server.Ids
import dev.synckit.server.db.Db
import dev.synckit.server.db.exec
import dev.synckit.server.db.longOrNull
import dev.synckit.server.db.query
import dev.synckit.server.db.queryOne
import dev.synckit.server.http.badRequest
import dev.synckit.server.http.notFound
import java.sql.ResultSet

/**
 * Personal API tokens: `skt_` + 43 random characters, sent as `Authorization: Bearer` by scripts and
 * integrations. A token acts as its user (admin rights included) until it is revoked, expires, or the
 * user is disabled. Only its SHA-256 is stored.
 */
class ApiTokens(private val db: Db, private val now: () -> Long) {
    private val limiter = RateLimiter(now, maxFailures = 20)

    fun create(user: SyncUser, req: CreateApiTokenRequest): CreatedApiToken {
        val name = req.name.trim()
        if (name.isEmpty() || name.length > 100) badRequest("Token name must be 1 to 100 characters")
        val days = req.expiresInDays
        if (days != null && days !in 1..3650) badRequest("expiresInDays must be 1 to 3650")
        val token = PREFIX + Ids.token()
        val info = ApiToken(
            id = Ids.uuid7(now()),
            name = name,
            prefix = token.take(SHOWN_PREFIX),
            createdAt = now(),
            expiresAt = days?.let { now() + it * DAY },
        )
        db.tx { c ->
            if ((c.queryOne(
                    "SELECT COUNT(*) FROM api_tokens WHERE user_id = ? AND NOT revoked AND (expires_at IS NULL OR expires_at > ?)",
                    user.userId, now(),
                ) { it.getLong(1) } ?: 0) >= MAX_PER_USER
            ) badRequest("At most $MAX_PER_USER active tokens per user; revoke one first")
            c.exec(
                "INSERT INTO api_tokens (id, user_id, name, token_hash, prefix, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
                info.id, user.userId, info.name, Ids.sha256(token), info.prefix, info.createdAt, info.expiresAt,
            )
        }
        return CreatedApiToken(token, info)
    }

    /** Active tokens of [userId]: not revoked and not expired. */
    fun list(userId: String): List<ApiToken> = db.read { c ->
        c.query(
            """SELECT id, name, prefix, created_at, expires_at, last_used_at FROM api_tokens
               WHERE user_id = ? AND NOT revoked AND (expires_at IS NULL OR expires_at > ?) ORDER BY created_at DESC""",
            userId, now(),
        ) { it.toApiToken() }
    }

    /** Revokes [tokenId]; when [userId] is given, only if it belongs to that user (404 otherwise). */
    fun revoke(tokenId: String, userId: String? = null) = db.tx { c ->
        val n = if (userId == null) {
            c.exec("UPDATE api_tokens SET revoked = TRUE WHERE id = ? AND NOT revoked", tokenId)
        } else {
            c.exec("UPDATE api_tokens SET revoked = TRUE WHERE id = ? AND user_id = ? AND NOT revoked", tokenId, userId)
        }
        if (n == 0) notFound("No such token")
    }

    /** The caller a raw `skt_` token stands for, or null (counted per [ip], so tokens cannot be guessed at speed). */
    fun principal(raw: String, ip: String): SyncUser? {
        val key = "api-token:$ip"
        if (limiter.blocked(key)) return null
        val found = db.read { c ->
            c.queryOne(
                """SELECT t.id, t.last_used_at, u.id, u.username, u.is_admin FROM api_tokens t JOIN users u ON u.id = t.user_id
                   WHERE t.token_hash = ? AND NOT t.revoked AND (t.expires_at IS NULL OR t.expires_at > ?) AND NOT u.disabled""",
                Ids.sha256(raw), now(),
            ) { r ->
                val lastUsed = r.getLong(2).takeUnless { r.wasNull() }
                Pair(lastUsed, SyncUser(r.getString(3), r.getString(4), r.getString(1), r.getBoolean(5), tokenId = r.getString(1)))
            }
        }
        if (found == null) {
            limiter.fail(key)
            return null
        }
        val (lastUsed, user) = found
        if (lastUsed == null || now() - lastUsed > LAST_USED_RESOLUTION) {
            db.tx { c -> c.exec("UPDATE api_tokens SET last_used_at = ? WHERE id = ?", now(), user.tokenId) }
        }
        return user
    }

    private fun ResultSet.toApiToken() = ApiToken(
        id = getString("id"),
        name = getString("name"),
        prefix = getString("prefix"),
        createdAt = getLong("created_at"),
        expiresAt = longOrNull("expires_at"),
        lastUsedAt = longOrNull("last_used_at"),
    )

    companion object {
        const val PREFIX = "skt_"
        private const val SHOWN_PREFIX = 8
        private const val MAX_PER_USER = 50
        private const val DAY = 24 * 3_600_000L
        private const val LAST_USED_RESOLUTION = 5 * 60_000L
    }
}

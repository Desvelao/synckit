package dev.synckit.server.auth

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTVerifier
import com.auth0.jwt.algorithms.Algorithm
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Date

/** Short-lived HS256 access tokens. Refresh tokens are opaque random strings (see AuthService). */
class Tokens(secret: String, private val appId: String, private val ttlSeconds: Long, private val now: () -> Long) {
    private val algorithm = Algorithm.HMAC256(secret)

    /** Checks expiry against the same clock that issues tokens. */
    val verifier: JWTVerifier = (JWT.require(algorithm).withIssuer(ISSUER).withAudience(appId) as JWTVerifier.BaseVerification)
        .build(object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId?): Clock = this
            override fun instant(): Instant = Instant.ofEpochMilli(now())
        })

    data class Issued(val token: String, val expiresAt: Long)

    fun issue(userId: String, deviceId: String): Issued {
        val expiresAt = now() + ttlSeconds * 1000
        val token = JWT.create()
            .withIssuer(ISSUER)
            .withAudience(appId)
            .withSubject(userId)
            .withClaim(DEVICE_CLAIM, deviceId)
            .withIssuedAt(Date(now()))
            .withExpiresAt(Date(expiresAt))
            .sign(algorithm)
        return Issued(token, expiresAt)
    }

    companion object {
        const val ISSUER = "synckit"
        const val DEVICE_CLAIM = "did"
    }
}

/**
 * The authenticated caller, available as `call.syncUser()` in app routes.
 *
 * A caller signs in either from a device (a login session) or with a personal API token. For a token
 * caller [tokenId] is set and [deviceId] holds the same token id (there is no device).
 */
data class SyncUser(
    val userId: String,
    val username: String,
    val deviceId: String,
    val isAdmin: Boolean,
    val tokenId: String? = null,
) {
    /** True when the caller authenticated with a personal API token instead of a device session. */
    val viaApiToken: Boolean get() = tokenId != null
}

package dev.synckit.server

import java.nio.file.Path
import java.nio.file.Paths

enum class RegistrationMode { INVITE, OPEN }

/** Server configuration, read from environment variables (see README "Configuration"). */
data class Config(
    val databaseUrl: String,
    val databaseUser: String?,
    val databasePassword: String?,
    val jwtSecret: String,
    val publicUrl: String,
    val port: Int = 8080,
    val blobDir: Path = Paths.get("data/blobs"),
    /** Per-file upload limit; overrides the app's `attachments { maxSizeMb }` when set. */
    val maxUploadMb: Long? = null,
    val defaultUserQuotaMb: Long = 1024,
    /** Starting sign-up mode; admins change it at runtime (stored in server_settings). */
    val registration: RegistrationMode = RegistrationMode.INVITE,
    /** Starting value: whether visitors who are not logged in can read public feeds. */
    val publicFeedsAnonymous: Boolean = false,
    val accessTokenTtlSeconds: Long = 15 * 60,
    val tombstoneRetentionDays: Long = 90,
    /** Uploaded blobs that no record references are deleted after this long. */
    val blobGcGraceHours: Long = 24,
    val maxPushBytes: Long = 4L * 1024 * 1024,
    /** Header carrying the client address when behind a reverse proxy (e.g. X-Forwarded-For); null trusts none. */
    val trustedProxyHeader: String? = null,
    val databasePoolSize: Int = 10,
    /** ADMIN_UI: serve the admin web UI; null follows the app's `adminUi { enabled }`. */
    val adminUi: Boolean? = null,
    /** ACCOUNT_UI: serve the account page (/account/) where users manage API tokens; null follows the app's `accountUi { enabled }`. */
    val accountUi: Boolean? = null,
    /** BRAND_NAME: the app name on the web pages; null follows the app's `branding { name }`. */
    val brandName: String? = null,
    /** BRAND_VERSION: the version shown on the web pages; null follows the app's `branding { version }`. */
    val brandVersion: String? = null,
) {
    init {
        require(jwtSecret.length >= 32) { "JWT_SECRET must be at least 32 characters" }
    }

    companion object {
        fun fromEnv(env: Map<String, String> = System.getenv()): Config {
            fun get(key: String) = env[key]?.trim()?.takeIf { it.isNotEmpty() }
            fun need(key: String) = get(key) ?: error("Missing environment variable $key")
            return Config(
                databaseUrl = need("DATABASE_URL").let { if (it.startsWith("postgres")) "jdbc:$it" else it },
                databaseUser = get("DATABASE_USER"),
                databasePassword = get("DATABASE_PASSWORD"),
                jwtSecret = need("JWT_SECRET"),
                publicUrl = get("PUBLIC_URL") ?: "http://localhost:${get("PORT") ?: "8080"}",
                port = get("PORT")?.toInt() ?: 8080,
                blobDir = Paths.get(get("BLOB_DIR") ?: "data/blobs"),
                maxUploadMb = get("MAX_UPLOAD_MB")?.toLong(),
                defaultUserQuotaMb = get("DEFAULT_USER_QUOTA_MB")?.toLong() ?: 1024,
                registration = when (get("REGISTRATION")?.lowercase()) {
                    null, "invite" -> RegistrationMode.INVITE
                    "open" -> RegistrationMode.OPEN
                    else -> error("REGISTRATION must be invite or open")
                },
                publicFeedsAnonymous = get("PUBLIC_FEEDS_ANONYMOUS")?.toBooleanStrict() ?: false,
                accessTokenTtlSeconds = get("ACCESS_TOKEN_TTL_SECONDS")?.toLong() ?: 15 * 60,
                tombstoneRetentionDays = get("TOMBSTONE_RETENTION_DAYS")?.toLong() ?: 90,
                blobGcGraceHours = get("BLOB_GC_GRACE_HOURS")?.toLong() ?: 24,
                maxPushBytes = (get("MAX_PUSH_MB")?.toLong() ?: 4) * 1024 * 1024,
                trustedProxyHeader = get("TRUSTED_PROXY_HEADER"),
                databasePoolSize = get("DATABASE_POOL_SIZE")?.toInt() ?: 10,
                adminUi = get("ADMIN_UI")?.toBooleanStrict(),
                accountUi = get("ACCOUNT_UI")?.toBooleanStrict(),
                brandName = get("BRAND_NAME"),
                brandVersion = get("BRAND_VERSION"),
            )
        }
    }
}

package dev.synckit.server

import dev.synckit.protocol.model.ServerSettings
import dev.synckit.protocol.model.UpdateServerSettingsRequest
import dev.synckit.server.db.Db
import dev.synckit.server.db.exec
import dev.synckit.server.db.query
import java.sql.Connection
import dev.synckit.protocol.model.RegistrationMode as WireRegistration

/**
 * Admin-changeable settings stored in `server_settings`. Environment variables only give the starting
 * values: once stored, a value wins over the environment so an admin's change survives a restart.
 */
class Settings(private val db: Db, private val config: Config) {
    fun seed() = db.tx { c ->
        val defaults = mapOf(
            REGISTRATION to config.registration.name.lowercase(),
            PUBLIC_FEEDS_ANONYMOUS to config.publicFeedsAnonymous.toString(),
            DEFAULT_QUOTA_MB to config.defaultUserQuotaMb.toString(),
            PURGED_SEQ to "0",
        )
        defaults.forEach { (k, v) -> c.exec("INSERT INTO server_settings (key, value) VALUES (?, ?) ON CONFLICT (key) DO NOTHING", k, v) }
    }

    fun get(c: Connection, key: String): String? = c.query("SELECT value FROM server_settings WHERE key = ?", key) { it.getString(1) }.firstOrNull()
    fun set(c: Connection, key: String, value: String) {
        c.exec("INSERT INTO server_settings (key, value) VALUES (?, ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value", key, value)
    }

    fun registration(c: Connection): RegistrationMode =
        if (get(c, REGISTRATION) == "open") RegistrationMode.OPEN else RegistrationMode.INVITE
    fun publicFeedsAnonymous(c: Connection): Boolean = get(c, PUBLIC_FEEDS_ANONYMOUS) == "true"
    fun defaultQuotaBytes(c: Connection): Long = (get(c, DEFAULT_QUOTA_MB)?.toLongOrNull() ?: config.defaultUserQuotaMb) * MB
    fun purgedSeq(c: Connection): Long = get(c, PURGED_SEQ)?.toLongOrNull() ?: 0

    fun publicFeedsAnonymous(): Boolean = db.read { publicFeedsAnonymous(it) }

    fun snapshot(): ServerSettings = db.read { c ->
        ServerSettings(
            registration = if (registration(c) == RegistrationMode.OPEN) WireRegistration.OPEN else WireRegistration.INVITE,
            publicFeedsAnonymous = publicFeedsAnonymous(c),
            defaultQuotaMb = defaultQuotaBytes(c) / MB,
        )
    }

    fun update(req: UpdateServerSettingsRequest): ServerSettings {
        db.tx { c ->
            req.registration?.let { set(c, REGISTRATION, it.value) }
            req.publicFeedsAnonymous?.let { set(c, PUBLIC_FEEDS_ANONYMOUS, it.toString()) }
            req.defaultQuotaMb?.let {
                require(it >= 0) { "defaultQuotaMb must be >= 0" }
                set(c, DEFAULT_QUOTA_MB, it.toString())
            }
        }
        return snapshot()
    }

    companion object {
        const val REGISTRATION = "registration"
        const val PUBLIC_FEEDS_ANONYMOUS = "public_feeds_anonymous"
        const val DEFAULT_QUOTA_MB = "default_quota_mb"
        /** Highest server_seq of a purged tombstone: older cursors must resync. */
        const val PURGED_SEQ = "purged_seq"
        const val MB = 1024L * 1024
    }
}

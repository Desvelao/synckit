package dev.synckit.android

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** Server settings and tokens of the signed-in device. */
data class Session(
    val serverUrl: String,
    val userId: String,
    val username: String,
    val isAdmin: Boolean,
    val deviceId: String,
    val personalSpaceId: String,
    val accessToken: String,
    val accessTokenExpiresAt: Long,
    val refreshToken: String,
)

/** Where the session and server settings live. [EncryptedSessionStore] on devices, in-memory in tests. */
interface SessionStore {
    var serverUrl: String?
    /** PEM of a private CA the self-hosted server's certificate chains to (optional). */
    var customCaPem: String?
    var session: Session?
    /** Upload attachments on unmetered networks only (user setting). */
    var attachmentsUnmeteredOnly: Boolean
}

class InMemorySessionStore : SessionStore {
    override var serverUrl: String? = null
    override var customCaPem: String? = null
    override var session: Session? = null
    override var attachmentsUnmeteredOnly: Boolean = false
}

/** Tokens and settings in EncryptedSharedPreferences (keys in the Android Keystore). */
class EncryptedSessionStore(context: Context, name: String = "synckit_session") : SessionStore {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context, name,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    override var serverUrl: String?
        get() = prefs.getString("server_url", null)
        set(v) = prefs.edit().putString("server_url", v).apply()

    override var customCaPem: String?
        get() = prefs.getString("custom_ca", null)
        set(v) = prefs.edit().putString("custom_ca", v).apply()

    override var attachmentsUnmeteredOnly: Boolean
        get() = prefs.getBoolean("attachments_unmetered", false)
        set(v) = prefs.edit().putBoolean("attachments_unmetered", v).apply()

    override var session: Session?
        get() {
            val user = prefs.getString("user_id", null) ?: return null
            return Session(
                serverUrl = prefs.getString("session_server", null) ?: return null,
                userId = user,
                username = prefs.getString("username", "")!!,
                isAdmin = prefs.getBoolean("is_admin", false),
                deviceId = prefs.getString("device_id", "")!!,
                personalSpaceId = prefs.getString("personal_space", "")!!,
                accessToken = prefs.getString("access_token", "")!!,
                accessTokenExpiresAt = prefs.getLong("access_expires", 0),
                refreshToken = prefs.getString("refresh_token", "")!!,
            )
        }
        set(s) {
            val e = prefs.edit()
            if (s == null) {
                listOf("user_id", "session_server", "username", "is_admin", "device_id", "personal_space", "access_token", "access_expires", "refresh_token")
                    .forEach(e::remove)
            } else {
                e.putString("user_id", s.userId).putString("session_server", s.serverUrl).putString("username", s.username)
                    .putBoolean("is_admin", s.isAdmin).putString("device_id", s.deviceId).putString("personal_space", s.personalSpaceId)
                    .putString("access_token", s.accessToken).putLong("access_expires", s.accessTokenExpiresAt)
                    .putString("refresh_token", s.refreshToken)
            }
            e.commit()
        }
}

package dev.synckit.android

import android.content.Context
import dev.synckit.gateway.SyncOutcome
import java.io.File
import java.io.IOException
import java.util.UUID

/** How the phone talks to one server. */
enum class ConnectionMode {
    /** Signed in with an account: push, pull, spaces, feeds. */
    ACCOUNT,

    /** No account: only follows the server's public feeds (when the server allows anonymous feeds). */
    PUBLIC,
}

/**
 * Which server a sync call is about. [DEFAULT] is the connection every install has (the one a
 * single-server app uses; it inherits the storage of synckit versions before multi-server).
 */
data class ServerRef(val id: String, val mode: ConnectionMode = ConnectionMode.ACCOUNT) {
    companion object {
        const val DEFAULT_ID = "default"
        val DEFAULT = ServerRef(DEFAULT_ID)
    }
}

/** The list of connections (ids and modes), kept outside the app database so it is readable at start-up. */
interface ConnectionRegistry {
    fun load(): List<ServerRef>
    fun save(connections: List<ServerRef>)
}

class InMemoryConnectionRegistry(initial: List<ServerRef> = emptyList()) : ConnectionRegistry {
    private var list = initial
    override fun load() = list
    override fun save(connections: List<ServerRef>) { list = connections }
}

/** Plain SharedPreferences: ids and modes only (URLs and tokens live in each connection's [SessionStore]). */
class PrefsConnectionRegistry(context: Context, name: String = "synckit_connections") : ConnectionRegistry {
    private val prefs = context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun load(): List<ServerRef> =
        prefs.getString("connections", null).orEmpty().split(',').filter { it.isNotBlank() }.mapNotNull { item ->
            val parts = item.split(':', limit = 2)
            runCatching { ServerRef(parts[0], ConnectionMode.valueOf(parts.getOrElse(1) { ConnectionMode.ACCOUNT.name })) }.getOrNull()
        }

    override fun save(connections: List<ServerRef>) {
        prefs.edit().putString("connections", connections.joinToString(",") { "${it.id}:${it.mode.name}" }).apply()
    }
}

/**
 * One server: its session, HTTP client, engine, scheduler, files and settings. Get them from [Synckit]:
 * `Synckit.instance.connections`, `connection(id)`, `addConnection(mode)`; `Synckit.instance.settings` and
 * friends are the [ServerRef.DEFAULT] connection's.
 */
class SyncConnection internal constructor(
    context: Context?,
    val config: SynckitConfig,
    val server: ServerRef,
    val sessions: SessionStore,
    filesDir: File,
    api: SynckitApi? = null,
) {
    val id: String get() = server.id
    val mode: ConnectionMode get() = server.mode

    val api: SynckitApi = api ?: SynckitApi(sessions, config.appSchema)
    val attachments = AttachmentStore(filesDir, config.database, this.api, config.attachmentCacheBytes, server = server.id)
    val engine = SyncEngine(config.database, this.api, config.adapters, sessions, attachments, server = server)
    val scheduler = SyncScheduler(context, sessions, server) { isActive }
    val settings = SyncSettingsController(this)

    /** Signed in (account), or set up and following at least one public feed (public). */
    val isActive: Boolean
        get() = when (mode) {
            ConnectionMode.ACCOUNT -> sessions.session != null
            ConnectionMode.PUBLIC -> sessions.serverUrl != null && engine.followsPublicFeeds()
        }

    suspend fun syncNow(): SyncOutcome = try {
        val r = engine.sync()
        SyncOutcome.Success(r.pushed, r.pulled, r.rejected)
    } catch (e: SyncHttpException) {
        SyncOutcome.Failure(e.error?.message ?: e.message ?: "Sync failed", retryable = e.status >= 500 || e.status == 429)
    } catch (e: IOException) {
        SyncOutcome.Failure(e.message ?: "Network error", retryable = true)
    }

    internal companion object {
        fun newId(): String = UUID.randomUUID().toString()
    }
}

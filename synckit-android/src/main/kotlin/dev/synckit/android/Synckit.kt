package dev.synckit.android

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.synckit.gateway.SyncGateway
import dev.synckit.gateway.SyncOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** What the app provides once, in `Application.onCreate` of the sync flavor. */
class SynckitConfig(
    /** The app's payload schema version (X-App-Schema). */
    val appSchema: Int,
    val adapters: List<EntityAdapter>,
    /** The app's database, e.g. `{ roomDb.openHelper.writableDatabase }`. */
    val database: () -> SupportSQLiteDatabase,
    /** Default server URL to prefill the settings screen. */
    val defaultServerUrl: String? = null,
    val attachmentCacheBytes: Long = 200L * 1024 * 1024,
)

/**
 * The sync flavor's entry point, and the [SyncGateway] the app binds:
 * ```
 * val sync = Synckit.init(this, SynckitConfig(appSchema = 3, adapters = listOf(ProductAdapter(dao)), database = { db.openHelper.writableDatabase }))
 * // bind `sync` (a SyncGateway) in DI; the offline flavor binds NoopSyncGateway
 * ```
 *
 * A phone can talk to several servers at once: each is a [SyncConnection] (an account, or public feeds only),
 * with its own session, outbox, cursor and workers. Every install has the [ServerRef.DEFAULT] connection;
 * [settings], [engine], [api], [attachments], [scheduler] and [sessions] are its, so a single-server app
 * never needs the rest. More: [connections], [connection], [addConnection], [removeConnection].
 */
class Synckit private constructor(
    private val context: Context?,
    val config: SynckitConfig,
    private val registry: ConnectionRegistry,
    private val sessionStoreFor: (ServerRef) -> SessionStore,
    private val filesDir: File,
    private val apiFor: ((ServerRef, SessionStore) -> SynckitApi)? = null,
) : SyncGateway {
    private val _connections = MutableStateFlow<List<SyncConnection>>(emptyList())

    /** Every connection, the default one first. */
    val connectionsFlow: StateFlow<List<SyncConnection>> = _connections.asStateFlow()
    val connections: List<SyncConnection> get() = _connections.value

    init {
        val refs = registry.load().let { saved -> if (saved.any { it.id == ServerRef.DEFAULT_ID }) saved else listOf(ServerRef.DEFAULT) + saved }
        _connections.value = refs.map(::open)
        registry.save(refs)
    }

    private fun open(ref: ServerRef): SyncConnection {
        val sessions = sessionStoreFor(ref)
        return SyncConnection(context, config, ref, sessions, filesDir, apiFor?.invoke(ref, sessions))
    }

    /** The connection every install has. */
    val default: SyncConnection get() = connection(ServerRef.DEFAULT_ID)!!

    fun connection(id: String): SyncConnection? = connections.firstOrNull { it.id == id }

    /** A new, not yet set up connection: then `settings.setServer(url)` and `login`/`register` (account) or `followPublic` (public). */
    @Synchronized
    fun addConnection(mode: ConnectionMode = ConnectionMode.ACCOUNT): SyncConnection {
        val c = open(ServerRef(SyncConnection.newId(), mode))
        _connections.value = connections + c
        registry.save(connections.map { it.server })
        return c
    }

    /**
     * Forgets a connection: signs it out, stops its work and drops its outbox, state and upload records. Rows it
     * synced stay in the app's tables (as after a sign-out), except copies of followed public feeds, which are
     * deleted through the adapters. The default connection cannot be removed (sign it out instead).
     */
    suspend fun removeConnection(id: String) {
        require(id != ServerRef.DEFAULT_ID) { "The default connection cannot be removed; sign it out instead" }
        val c = connection(id) ?: return
        c.scheduler.cancelAll()
        if (c.sessions.session != null) c.api.logout()
        c.engine.forget()
        synchronized(this) {
            _connections.value = connections.filter { it.id != id }
            registry.save(connections.map { it.server })
        }
        c.sessions.serverUrl = null
        c.sessions.customCaPem = null
    }

    // The default connection, for single-server apps (and the API before multi-server).
    val sessions: SessionStore get() = default.sessions
    val api: SynckitApi get() = default.api
    val attachments: AttachmentStore get() = default.attachments
    val engine: SyncEngine get() = default.engine
    val scheduler: SyncScheduler get() = default.scheduler
    val settings: SyncSettingsController get() = default.settings

    override val isAvailable: Boolean = true

    /** Schedules a debounced sync on every active connection (the app's outbox routing decides who has work). */
    override fun notifyChanged(type: String, id: String) = connections.forEach { it.scheduler.onLocalChange() }

    /** Syncs every active connection, one after the other. A failure of one does not stop the others. */
    override suspend fun syncNow(): SyncOutcome {
        val active = connections.filter { it.isActive }
        if (active.isEmpty()) return default.syncNow() // not set up: the same error as before multi-server
        val outcomes = active.map { it.syncNow() }
        val ok = outcomes.filterIsInstance<SyncOutcome.Success>()
        val failed = outcomes.filterIsInstance<SyncOutcome.Failure>()
        return if (failed.isNotEmpty()) {
            SyncOutcome.Failure(failed.joinToString("; ") { it.message }, retryable = failed.all { it.retryable })
        } else {
            SyncOutcome.Success(ok.sumOf { it.pushed }, ok.sumOf { it.pulled }, ok.sumOf { it.rejected })
        }
    }

    companion object {
        @Volatile var instanceOrNull: Synckit? = null
            private set

        val instance: Synckit get() = instanceOrNull ?: error("Call Synckit.init in Application.onCreate")

        /**
         * Starts synckit once per process. [sessions] is the default connection's store (kept for tests and the
         * API before multi-server); other connections get `EncryptedSessionStore("synckit_session_<id>")`.
         */
        @Synchronized
        fun init(
            context: Context,
            config: SynckitConfig,
            sessions: SessionStore = EncryptedSessionStore(context.applicationContext),
            registry: ConnectionRegistry = PrefsConnectionRegistry(context),
        ): Synckit {
            instanceOrNull?.let { return it }
            val app = context.applicationContext
            if (sessions.serverUrl == null) sessions.serverUrl = config.defaultServerUrl
            val stores: (ServerRef) -> SessionStore = { ref ->
                if (ref.id == ServerRef.DEFAULT_ID) sessions else EncryptedSessionStore(app, "synckit_session_${ref.id}")
            }
            return Synckit(app, config, registry, stores, File(app.filesDir, "synckit/files")).also {
                instanceOrNull = it
                it.connections.forEach { c -> c.scheduler.onAppStart() }
            }
        }

        /** A hub without WorkManager or Android storage, for tests: in-memory registry and session stores. */
        fun forTests(
            config: SynckitConfig,
            filesDir: File,
            registry: ConnectionRegistry = InMemoryConnectionRegistry(),
            sessionStoreFor: (ServerRef) -> SessionStore = { InMemorySessionStore() },
            apiFor: ((ServerRef, SessionStore) -> SynckitApi)? = null,
        ): Synckit = Synckit(null, config, registry, sessionStoreFor, filesDir, apiFor)
    }
}

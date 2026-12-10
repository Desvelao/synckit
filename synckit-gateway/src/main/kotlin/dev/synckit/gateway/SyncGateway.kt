package dev.synckit.gateway

/**
 * What app code calls after it changes data. The `offline` flavor binds [NoopSyncGateway]; the `sync`
 * flavor binds the synckit-android implementation. App code never checks the flavor.
 */
interface SyncGateway {
    /** A record of [type] with [id] changed locally (already in the outbox). Schedules a debounced sync. */
    fun notifyChanged(type: String, id: String)

    /** Syncs now (push, then pull) and returns when done. */
    suspend fun syncNow(): SyncOutcome

    /** False in the offline flavor, so UI can hide sync settings. */
    val isAvailable: Boolean
}

sealed interface SyncOutcome {
    data object Disabled : SyncOutcome
    data class Success(val pushed: Int, val pulled: Int, val rejected: Int) : SyncOutcome
    data class Failure(val message: String, val retryable: Boolean) : SyncOutcome
}

/** The offline flavor's implementation: does nothing, never touches the network. */
object NoopSyncGateway : SyncGateway {
    override fun notifyChanged(type: String, id: String) = Unit
    override suspend fun syncNow(): SyncOutcome = SyncOutcome.Disabled
    override val isAvailable: Boolean = false
}

package dev.synckit.android

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * When one connection syncs: on app start, ~10 s after local changes (debounced), every 15 minutes with a
 * network, and on demand. Attachment uploads run in their own job, on unmetered networks if the user asks.
 * Work names carry the connection id (the default connection keeps the names of synckit before
 * multi-server, so work queued by an older version still runs). Without a [Context] (tests) it does nothing.
 */
class SyncScheduler(
    context: Context?,
    private val sessions: SessionStore,
    private val server: ServerRef = ServerRef.DEFAULT,
    private val isActive: () -> Boolean = { sessions.session != null },
) {
    // Lazy: creating a connection never needs WorkManager (tests, and processes where it is set up later).
    private val wm by lazy { context?.let { WorkManager.getInstance(it.applicationContext) } }
    private val connected = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    private val input = workDataOf(KEY_SERVER to server.id)

    private fun name(base: String) = if (server.id == ServerRef.DEFAULT_ID) base else "$base:${server.id}"

    fun onAppStart() {
        val wm = wm ?: return
        if (!isActive()) return
        wm.enqueueUniqueWork(name(NOW), ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<SyncWorker>().setInputData(input).setConstraints(connected).build())
        wm.enqueueUniquePeriodicWork(
            name(PERIODIC), ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setInputData(input).setConstraints(connected).build(),
        )
        scheduleAttachments()
    }

    /** Debounced: each change pushes the start back, so a burst of edits becomes one sync. */
    fun onLocalChange(delaySeconds: Long = 10) {
        val wm = wm ?: return
        if (!isActive()) return
        wm.enqueueUniqueWork(
            name(DEBOUNCED), ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SyncWorker>().setInputData(input).setConstraints(connected).setInitialDelay(delaySeconds, TimeUnit.SECONDS).build(),
        )
    }

    fun scheduleAttachments() {
        val wm = wm ?: return
        if (server.mode == ConnectionMode.PUBLIC) return // nothing to upload without an account
        val net = if (sessions.attachmentsUnmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        wm.enqueueUniqueWork(
            name(ATTACHMENTS), ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<AttachmentWorker>().setInputData(input).setConstraints(Constraints.Builder().setRequiredNetworkType(net).build()).build(),
        )
    }

    /** Cancels this connection's work only. */
    fun cancelAll() {
        val wm = wm ?: return
        listOf(NOW, DEBOUNCED, PERIODIC, ATTACHMENTS).forEach { wm.cancelUniqueWork(name(it)) }
    }

    companion object {
        const val NOW = "synckit-sync"
        const val DEBOUNCED = "synckit-sync-debounced"
        const val PERIODIC = "synckit-sync-periodic"
        const val ATTACHMENTS = "synckit-attachments"
        internal const val KEY_SERVER = "synckit_server"

        /** The connection a worker is for; work queued before multi-server has no id and is the default's. */
        internal fun connectionOf(params: WorkerParameters): SyncConnection? =
            Synckit.instanceOrNull?.connection(params.inputData.getString(KEY_SERVER) ?: ServerRef.DEFAULT_ID)
    }
}

/** Background sync of one connection. Uploads attachments too unless they are restricted to unmetered networks. */
class SyncWorker(context: Context, private val params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = SyncScheduler.connectionOf(params) ?: return Result.success()
        if (!c.isActive) return Result.success()
        return try {
            c.engine.sync(uploadAttachments = !c.sessions.attachmentsUnmeteredOnly)
            Result.success()
        } catch (e: SyncHttpException) {
            if (e.status >= 500 || e.status == 429) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Result.retry()
        }
    }
}

/** Uploads one connection's pending files under the user's network setting, then syncs the records that wait for them. */
class AttachmentWorker(context: Context, private val params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = SyncScheduler.connectionOf(params) ?: return Result.success()
        if (!c.isActive || c.mode == ConnectionMode.PUBLIC) return Result.success()
        return try {
            c.attachments.uploadPending()
            c.engine.sync(uploadAttachments = true)
            Result.success()
        } catch (e: SyncHttpException) {
            if (e.status >= 500 || e.status == 429) Result.retry() else Result.failure()
        } catch (e: IOException) {
            Result.retry()
        }
    }
}

package dev.synckit.server.ops

import dev.synckit.protocol.model.AdminJob
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.server.Config
import dev.synckit.server.blobs.BlobService
import dev.synckit.server.db.Db
import dev.synckit.server.db.exec
import dev.synckit.server.db.longOrNull
import dev.synckit.server.db.query
import dev.synckit.server.db.queryOne
import dev.synckit.server.dsl.AppDefinition
import dev.synckit.server.dsl.JobContext
import dev.synckit.server.dsl.JobDefinition
import dev.synckit.server.http.ApiException
import dev.synckit.server.http.notFound
import dev.synckit.server.records.RecordsEngine
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.sql.Connection

/**
 * Background work: hourly core maintenance (purge old tombstones, garbage-collect unreferenced blobs) and
 * the app's scheduled jobs (`syncServer { jobs { } }`), checked every minute.
 */
class Jobs(
    private val config: Config,
    private val records: RecordsEngine,
    private val blobs: BlobService,
    private val db: Db,
    private val app: AppDefinition,
    private val now: () -> Long,
) {
    private val log = LoggerFactory.getLogger(Jobs::class.java)

    /** Core maintenance, once. */
    fun runOnce() {
        val purged = records.purgeTombstones(config.tombstoneRetentionDays * DAY)
        val deleted = blobs.gc(config.blobGcGraceHours * HOUR)
        if (purged + deleted > 0) log.info("Maintenance: purged $purged tombstones, deleted $deleted unused files")
    }

    fun start(scope: CoroutineScope, intervalMillis: Long = HOUR): Job = scope.launch(Dispatchers.IO) {
        if (app.jobs.isNotEmpty()) {
            launch {
                delay(30_000)
                while (isActive) {
                    runCatching { runDue() }.onFailure { log.error("Scheduled jobs failed", it) }
                    delay(MINUTE)
                }
            }
        }
        delay(60_000)
        while (isActive) {
            runCatching { runOnce() }.onFailure { log.error("Maintenance failed", it) }
            delay(intervalMillis)
        }
    }

    /** Runs every app job that is due; returns the names that ran. */
    fun runDue(): List<String> = app.jobs.filter { run(it, force = false) != Outcome.SKIPPED }.map { it.name }

    /** Runs job [name] now (admin "Run now"), due or not, and returns it with this run. */
    fun runNow(name: String): AdminJob {
        val job = app.jobs.firstOrNull { it.name == name } ?: notFound("No such job")
        if (run(job, force = true) == Outcome.SKIPPED) {
            throw ApiException(HttpStatusCode.Conflict, ErrorCode.CONFLICT, "Job $name is already running")
        }
        return list().first { it.name == name }
    }

    /** The app's jobs with their last runs. */
    fun list(): List<AdminJob> {
        val runs = db.read { c ->
            c.query("SELECT name, last_started_at, last_finished_at, last_error, last_duration_ms FROM job_runs") {
                it.getString(1) to Run(it.getLong(2), it.longOrNull("last_finished_at"), it.getString(4), it.longOrNull("last_duration_ms"))
            }.toMap()
        }
        val t = now()
        return app.jobs.map { j ->
            val r = runs[j.name]
            AdminJob(
                name = j.name,
                schedule = j.schedule.describe(),
                nextRunAt = j.schedule.nextDue(r?.startedAt, t),
                lastStartedAt = r?.startedAt,
                lastFinishedAt = r?.finishedAt,
                lastDurationMs = r?.durationMs,
                lastError = r?.error,
            )
        }
    }

    private data class Run(val startedAt: Long, val finishedAt: Long?, val error: String?, val durationMs: Long?)

    private enum class Outcome { SKIPPED, OK, FAILED }

    /**
     * One run in one transaction. The job's advisory lock (held until commit) keeps a second server
     * instance, or a "Run now" during a scheduled run, from running it twice.
     */
    private fun run(job: JobDefinition, force: Boolean): Outcome {
        val started = now()
        val failure: Throwable = try {
            val ran = db.tx { c ->
                if (!tryLock(c, job.name)) return@tx false
                val last = c.queryOne("SELECT last_started_at FROM job_runs WHERE name = ?", job.name) { it.getLong(1) }
                if (!force && !job.schedule.isDue(last, started)) return@tx false
                job.block(JobContext(records.serverScope(c), started, job.name))
                record(c, job.name, started, error = null)
                true
            }
            if (ran) log.info("Job ${job.name} ran in ${now() - started} ms")
            return if (ran) Outcome.OK else Outcome.SKIPPED
        } catch (e: Throwable) {
            e
        }
        // The run was rolled back; record the failure in its own transaction (it still counts as a run,
        // so a failing job waits for its next slot instead of retrying every minute).
        log.error("Job ${job.name} failed", failure)
        db.tx { c ->
            if (tryLock(c, job.name)) record(c, job.name, started, error = failure.message ?: failure::class.java.simpleName)
        }
        return Outcome.FAILED
    }

    private fun tryLock(c: Connection, name: String): Boolean =
        c.queryOne("SELECT pg_try_advisory_xact_lock(?, ?)", JOB_LOCK_SPACE, name.hashCode()) { it.getBoolean(1) } == true

    private fun record(c: Connection, name: String, started: Long, error: String?) {
        val finished = now()
        c.exec(
            """INSERT INTO job_runs (name, last_started_at, last_finished_at, last_error, last_duration_ms) VALUES (?, ?, ?, ?, ?)
               ON CONFLICT (name) DO UPDATE SET last_started_at = EXCLUDED.last_started_at, last_finished_at = EXCLUDED.last_finished_at,
               last_error = EXCLUDED.last_error, last_duration_ms = EXCLUDED.last_duration_ms""",
            name, started, finished, error?.take(2000), finished - started,
        )
    }

    companion object {
        const val MINUTE = 60_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        private const val JOB_LOCK_SPACE = 7_262_100
    }
}

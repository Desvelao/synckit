package dev.synckit.server.dsl

import dev.synckit.server.records.HookScope
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What a scheduled job gets: [scope] (a transaction, no user), the run's time and the job's name. */
class JobContext internal constructor(
    /** One transaction for the whole run: `find`, `findRecords`, `upsert`, `delete`, `moveRecord`, `connection`. */
    val scope: HookScope,
    /** The run's start, epoch milliseconds (the server clock). */
    val now: Long,
    val name: String,
)

typealias JobBlock = (JobContext) -> Unit

/** When a job is due. */
sealed interface JobSchedule {
    /** Whether a job last started at [lastStarted] (null: never) is due at [now]. */
    fun isDue(lastStarted: Long?, now: Long): Boolean

    /** When it will next be due, for display. */
    fun nextDue(lastStarted: Long?, now: Long): Long

    fun describe(): String

    class Every internal constructor(val interval: Duration) : JobSchedule {
        override fun isDue(lastStarted: Long?, now: Long) = lastStarted == null || now - lastStarted >= interval.inWholeMilliseconds
        override fun nextDue(lastStarted: Long?, now: Long) = if (lastStarted == null) now else maxOf(now, lastStarted + interval.inWholeMilliseconds)
        override fun describe() = "every $interval"
    }

    class Daily internal constructor(val at: LocalTime, val zone: ZoneId) : JobSchedule {
        /** The latest time of day [at] that is not after [now]. */
        private fun lastSlot(now: Long): Long {
            val nowZ = Instant.ofEpochMilli(now).atZone(zone)
            val today = nowZ.toLocalDate().atTime(at).atZone(zone)
            return (if (today.isAfter(nowZ)) today.minusDays(1) else today).toInstant().toEpochMilli()
        }

        override fun isDue(lastStarted: Long?, now: Long) = lastStarted == null || lastStarted < lastSlot(now)
        override fun nextDue(lastStarted: Long?, now: Long): Long =
            if (isDue(lastStarted, now)) now
            else Instant.ofEpochMilli(lastSlot(now)).atZone(zone).plusDays(1).toInstant().toEpochMilli()
        override fun describe() = "daily at $at ($zone)"
    }
}

class JobDefinition internal constructor(val name: String, val schedule: JobSchedule, val block: JobBlock)

/**
 * Scheduled server jobs: reminders, recalculations, clean-ups. Each run is one transaction with a
 * [HookScope] whose writes get new server_seq values (phones pull them). A run that throws is rolled
 * back and its error is shown to admins. Only one server instance runs a job at a time.
 */
@SynckitDsl
class JobsBuilder internal constructor() {
    private val jobs = linkedMapOf<String, JobDefinition>()

    /** Runs [block] every [interval] (at least 1 minute), and soon after the first start. */
    fun every(name: String, interval: Duration, block: JobBlock) {
        require(interval >= 1.minutes) { "Job $name: the interval must be at least 1 minute" }
        add(JobDefinition(name, JobSchedule.Every(interval), block))
    }

    /**
     * Runs [block] once a day at [at] in [zone]. A server that was down at that time runs it once when it
     * comes back the same day.
     */
    fun daily(name: String, at: LocalTime, zone: ZoneId = ZoneId.systemDefault(), block: JobBlock) =
        add(JobDefinition(name, JobSchedule.Daily(at, zone), block))

    private fun add(job: JobDefinition) {
        require(Regex("^[a-z0-9][a-z0-9_.-]{0,63}$").matches(job.name)) { "Bad job name: ${job.name}" }
        require(job.name !in jobs) { "Job ${job.name} registered twice" }
        jobs[job.name] = job
    }

    internal fun build(): List<JobDefinition> = jobs.values.toList()
}

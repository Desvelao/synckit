package dev.synckit.server

import dev.synckit.protocol.model.AdminJob
import dev.synckit.protocol.model.AdminJobList
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.server.db.query
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class JobsTest {
    private val hourly = AtomicInteger()
    private val daily = AtomicInteger()

    /** Space the job writes into: set by the test once a user exists. */
    @Volatile private var target: String? = null

    private fun app() = testApp {
        jobs {
            every("hourly", 1.hours) { job ->
                hourly.incrementAndGet()
                target?.let { space ->
                    job.scope.upsert("note", "job-note", space, buildJsonObject { put("text", JsonPrimitive("run ${hourly.get()} at ${job.now}")) })
                }
            }
            daily("daily", at = LocalTime.of(7, 0), zone = ZoneOffset.UTC) { daily.incrementAndGet() }
            every("broken", 1.hours) { job ->
                target?.let { job.scope.upsert("note", "never-kept", it, buildJsonObject { put("text", JsonPrimitive("x")) }) }
                error("boom")
            }
        }
    }

    @Test
    fun `an every job runs when due and not again within its interval`() = withServer(app()) {
        assertTrue("hourly" in kit.jobs.runDue()) // never ran: due at once
        assertEquals(1, hourly.get())
        clock.advance(30 * 60_000L)
        assertTrue("hourly" !in kit.jobs.runDue())
        clock.advance(31 * 60_000L)
        assertTrue("hourly" in kit.jobs.runDue())
        assertEquals(2, hourly.get())
    }

    @Test
    fun `a daily job runs once per day after its time`() = withServer(app()) {
        // The test clock starts at 08:53 UTC: today's 07:00 has passed without a run.
        kit.jobs.runDue()
        assertEquals(1, daily.get())
        clock.advance(3 * 3_600_000L) // 11:53
        kit.jobs.runDue()
        assertEquals(1, daily.get())
        clock.advance(19 * 3_600_000L) // 06:53 next day
        kit.jobs.runDue()
        assertEquals(1, daily.get())
        clock.advance(10 * 60_000L) // 07:03
        kit.jobs.runDue()
        assertEquals(2, daily.get())
    }

    @Test
    fun `job writes get new server_seq values and devices pull them`() = withServer(app()) {
        val alice = register("alice")
        target = alice.personal
        val cursor = alice.pull().next
        kit.jobs.runNow("hourly")
        val pulled = alice.pullAll(cursor)
        assertEquals(listOf("job-note"), pulled.map { it.id })
        assertTrue(pulled.single().serverSeq > cursor)
        assertTrue(pulled.single().fields["text"]!!.jsonPrimitive.content.startsWith("run 1"))
    }

    @Test
    fun `a failing job is rolled back and its error recorded`() = withServer(app()) {
        val alice = register("alice")
        target = alice.personal
        val job = kit.jobs.runNow("broken")
        assertEquals("boom", job.lastError)
        assertNotNull(job.lastStartedAt)
        assertTrue(alice.pullAll().none { it.id == "never-kept" })
        // It counts as a run: not retried until its next slot.
        assertTrue("broken" !in kit.jobs.runDue())
        // A later success clears the error.
        assertNull(kit.jobs.runNow("hourly").lastError)
    }

    @Test
    fun `a job that another instance is running is skipped`() = withServer(app()) {
        kit.db.tx { c ->
            c.query("SELECT pg_advisory_xact_lock(?, ?)", 7_262_100, "hourly".hashCode()) { }
            assertTrue("hourly" !in kit.jobs.runDue())
            val e = assertFailsWith<dev.synckit.server.http.ApiException> { kit.jobs.runNow("hourly") }
            assertEquals(ErrorCode.CONFLICT, e.code)
        }
        assertEquals(0, hourly.get())
        assertTrue("hourly" in kit.jobs.runDue())
    }

    @Test
    fun `admins list and run jobs over the API`() = withServer(app()) {
        val admin = register("admin")
        val bob = register("bob")
        val before = admin.ok<AdminJobList>(HttpMethod.Get, "/admin/jobs").jobs
        assertEquals(listOf("hourly", "daily", "broken"), before.map { it.name })
        assertEquals("every 1h", before[0].schedule)
        assertEquals("daily at 07:00 (Z)", before[1].schedule)
        assertNull(before[0].lastStartedAt)
        assertEquals(clock.millis, before[0].nextRunAt)

        val ran = admin.ok<AdminJob>(HttpMethod.Post, "/admin/jobs/hourly/run")
        assertEquals(clock.millis, ran.lastStartedAt)
        assertEquals(clock.millis + 3_600_000L, ran.nextRunAt)
        assertEquals(1, hourly.get())

        admin.expectError(HttpMethod.Post, "/admin/jobs/nope/run", status = HttpStatusCode.NotFound)
        bob.expectError(HttpMethod.Get, "/admin/jobs", status = HttpStatusCode.Forbidden)
        bob.expectError(HttpMethod.Post, "/admin/jobs/hourly/run", status = HttpStatusCode.Forbidden)
    }

    @Test
    fun `job definitions are checked`() {
        assertFailsWith<IllegalArgumentException> { testApp { jobs { every("fast", 10.seconds) { } } } }
        assertFailsWith<IllegalArgumentException> { testApp { jobs { every("x", 1.hours) { }; every("x", 2.hours) { } } } }
        assertFailsWith<IllegalArgumentException> { testApp { jobs { every("Bad Name", 1.hours) { } } } }
    }
}

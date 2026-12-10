package dev.synckit.android

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.model.ErrorCode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncEngineTest {
    private val web = MockWebServer()
    private val server = FakeServer()
    private lateinit var db: androidx.sqlite.db.SupportSQLiteDatabase
    private lateinit var sessions: InMemorySessionStore
    private lateinit var engine: SyncEngine

    @Before
    fun setUp() {
        web.dispatcher = server
        web.start()
        db = testDatabase()
        sessions = InMemorySessionStore().apply {
            val t = FakeServer.tokens("token-1")
            session = Session(web.url("/").toString(), t.user.id, t.user.username, false, t.deviceId, t.personalSpaceId, t.accessToken, t.accessTokenExpiresAt, t.refreshToken)
        }
        engine = SyncEngine({ db }, SynckitApi(sessions, appSchema = 3), listOf(NoteAdapter()), sessions, pullPageSize = 2)
    }

    @After
    fun tearDown() = web.close()

    @Test
    fun `owners list and revoke invites`() = runTest {
        val api = SynckitApi(sessions, appSchema = 3)
        server.invites += dev.synckit.protocol.model.SpaceInvite("inv-1", dev.synckit.protocol.model.Role.EDITOR, "alice", 2_000L)
        assertEquals(listOf("inv-1"), api.invites("s1").invites.map { it.id })
        api.revokeInvite("s1", "inv-1")
        assertTrue(server.invites.isEmpty())
        assertEquals("/api/spaces/s1/invites/inv-1", server.requests.last().url.encodedPath)
    }

    @Test
    fun `outbox merges edits and keeps the first base seq`() {
        db.editNote("n1", title = "a")
        db.editNote("n1", body = "b")
        val e = Outbox.get(db, "note", "n1")!!
        assertEquals(setOf("title", "body"), e.fields.keys)
        assertEquals(0, e.baseSeq)
        assertEquals(2, e.version)
        // A change made after the push started is not acked away.
        val sent = e
        db.editNote("n1", title = "c")
        Outbox.ack(db, sent)
        assertEquals(1, Outbox.count(db))
        // Created and deleted before any sync: nothing left to send.
        Outbox.recordDelete(db, "note", "n1", "personal", 0)
        assertEquals(0, Outbox.count(db))
    }

    @Test
    fun `sync pushes the outbox then pulls and stores the cursor`() = runTest {
        server.add("note", "remote", "personal", buildJsonObject { put("title", "from server") })
        db.editNote("n1", title = "local")
        val report = engine.sync()
        assertEquals(1, report.pushed)
        assertEquals(0, Outbox.count(db))
        assertEquals("from server", db.note("remote")!!["title"])
        assertEquals(2L, db.note("n1")!!["seq"]) // our own record came back with its server seq
        assertEquals(2L, SyncState.cursor(db))
        // Every request carried the protocol headers.
        assertTrue(server.requests.all { it.headers[Protocol.HEADER_PROTOCOL] == "1" && it.headers[Protocol.HEADER_APP_SCHEMA] == "3" })
        // Order: push, spaces, pull.
        assertEquals(listOf("/api/sync/push", "/api/sync/spaces", "/api/sync/pull"), server.requests.map { it.url.encodedPath }.distinct())
        assertTrue(engine.status.value.lastSyncAt != null)
    }

    @Test
    fun `pull follows has_more pages`() = runTest {
        repeat(5) { server.add("note", "r$it", "personal", buildJsonObject { put("title", "t$it") }) }
        assertEquals(5, engine.sync().pulled)
        assertEquals(5L, SyncState.cursor(db))
    }

    @Test
    fun `a change waiting for its file stays on top of pulled copies, then pushes after the upload`() = runTest {
        server.add("note", "n1", "personal", buildJsonObject { put("title", "server"); put("body", "b1") })
        engine.sync()
        val files = AttachmentStore(java.io.File(System.getProperty("java.io.tmpdir"), "synckit-test-${System.nanoTime()}"), { db }, SynckitApi(sessions, 3))
        val withFiles = SyncEngine({ db }, SynckitApi(sessions, 3), listOf(NoteAdapter()), sessions, files)
        val ref = files.save("photo bytes".byteInputStream(), "image/jpeg", "photo")
        db.inTransaction {
            execSQL("UPDATE notes SET title = 'mine' WHERE id = 'n1'")
            Outbox.record(this, "note", "n1", "personal", buildJsonObject { put("title", "mine") }, 1, listOf(ref))
        }
        server.add("note", "n1", "personal", buildJsonObject { put("title", "server 2"); put("body", "b2") })

        withFiles.sync(uploadAttachments = false) // e.g. unmetered-only and on mobile data
        assertEquals("mine", db.note("n1")!!["title"]) // the pending edit wins locally
        assertEquals("b2", db.note("n1")!!["body"])    // other fields follow the server
        assertEquals(1, Outbox.count(db))

        val r = withFiles.sync(uploadAttachments = true)
        assertEquals(1, r.uploadedFiles)
        assertEquals(0, Outbox.count(db))
        assertEquals(listOf(ref), server.pushed.last().attachments)
    }

    @Test
    fun `a change refused for the quota stays queued with its local copy until space is freed`() = runTest {
        server.add("note", "n1", "personal", buildJsonObject { put("title", "server") })
        engine.sync()
        server.rejectIds = mapOf("n1" to ErrorCode.QUOTA_EXCEEDED)
        db.editNote("n1", title = "mine")
        db.editNote("n2", title = "other")
        val r = engine.sync()
        assertTrue(server.pushRequests.all { it.retriesQuotaRejections == true })
        assertEquals(1, r.quotaBlocked)
        assertEquals(0, r.rejected)
        assertEquals(1, r.pushed)
        assertEquals("mine", db.note("n1")!!["title"]) // not overwritten by the server copy
        assertEquals(1, Outbox.count(db))
        assertTrue(engine.status.value.quotaExceeded)

        server.rejectIds = emptyMap()
        val again = engine.sync()
        assertEquals(1, again.pushed)
        assertEquals(0, Outbox.count(db))
        assertEquals(false, engine.status.value.quotaExceeded)
    }

    @Test
    fun `a file refused for the quota does not hold back other changes`() = runTest {
        val files = AttachmentStore(java.io.File(System.getProperty("java.io.tmpdir"), "synckit-test-${System.nanoTime()}"), { db }, SynckitApi(sessions, 3))
        val withFiles = SyncEngine({ db }, SynckitApi(sessions, 3), listOf(NoteAdapter()), sessions, files)
        val ref = files.save("photo bytes".byteInputStream(), "image/jpeg", "photo")
        db.inTransaction { Outbox.record(this, "note", "n1", "personal", buildJsonObject { put("title", "with photo") }, 0, listOf(ref)) }
        db.editNote("n2", title = "plain")
        server.storageFull = true

        val r = withFiles.sync()
        assertEquals(0, r.uploadedFiles)
        assertEquals(1, r.quotaBlocked)
        assertEquals(listOf("n2"), server.pushed.map { it.id }) // the record waits for its file
        assertTrue(withFiles.status.value.quotaExceeded)

        server.storageFull = false
        val again = withFiles.sync()
        assertEquals(1, again.uploadedFiles)
        assertEquals(0, Outbox.count(db))
        assertEquals(false, withFiles.status.value.quotaExceeded)
    }

    @Test
    fun `a rejected change is replaced by the server copy`() = runTest {
        server.add("note", "n1", "personal", buildJsonObject { put("title", "server") })
        engine.sync()
        server.rejectIds = mapOf("n1" to ErrorCode.VALIDATION_FAILED)
        db.editNote("n1", title = "")
        val r = engine.sync()
        assertEquals(1, r.rejected)
        assertEquals("server", db.note("n1")!!["title"])
    }

    @Test
    fun `remote deletes remove local rows`() = runTest {
        server.add("note", "n1", "personal", buildJsonObject { put("title", "x") })
        engine.sync()
        server.add("note", "n1", "personal", buildJsonObject {}, deleted = true)
        engine.sync()
        assertNull(db.note("n1"))
    }

    @Test
    fun `an expired access token is refreshed once`() = runTest {
        server.accessToken = "token-2" // the server no longer accepts token-1
        server.refreshes = 1
        db.editNote("n1", title = "a")
        engine.sync()
        assertEquals(2, server.refreshes)
        assertEquals("token-3", sessions.session!!.accessToken)
        assertEquals(0, Outbox.count(db))
    }

    @Test
    fun `new spaces are backfilled and lost spaces dropped`() = runTest {
        server.add("note", "mine", "personal", buildJsonObject { put("title", "m") })
        server.add("note", "old", "shared", buildJsonObject { put("title", "older than my cursor") })
        engine.sync()
        assertNull(db.note("old"))
        server.spaces += "shared" // joined later
        engine.sync()
        assertEquals("shared", db.note("old")!!["space"])
        server.spaces.remove("shared") // left
        engine.sync()
        assertNull(db.note("old"))
        assertEquals("m", db.note("mine")!!["title"])
    }

    @Test
    fun `a moved record is not deleted by the old space's tombstone`() = runTest {
        server.spaces += "shared"
        server.add("note", "n1", "personal", buildJsonObject { put("title", "x") })
        engine.sync()
        server.add("note", "n1", "personal", buildJsonObject {}, deleted = true)
        server.add("note", "n1", "shared", buildJsonObject { put("title", "x") })
        engine.sync()
        assertEquals("shared", db.note("n1")!!["space"])
    }

    @Test
    fun `an outdated cursor triggers a full resync`() = runTest {
        server.add("note", "n1", "personal", buildJsonObject { put("title", "x") })
        engine.sync()
        server.add("note", "n2", "personal", buildJsonObject { put("title", "y") })
        server.resyncBefore = 100
        engine.sync()
        assertEquals("y", db.note("n2")!!["title"])
        assertEquals("x", db.note("n1")!!["title"])
    }

    @Test
    fun `the first sync uploads data created offline`() = runTest {
        db.execSQL("INSERT INTO notes (id, title) VALUES ('offline1', 'made offline')")
        engine.sync()
        assertEquals(listOf("offline1"), server.pushed.map { it.id })
        assertEquals("personal", server.pushed.single().spaceId)
        engine.sync()
        assertEquals(1, server.pushed.size, "only once")
    }

    @Test(expected = SyncHttpException::class)
    fun `signed out devices cannot sync`() = runTest {
        sessions.session = null
        engine.sync()
    }

    @Test
    fun `custom CA text is validated`() {
        val ok = runCatching { TrustConfig.parse("not a certificate") }
        assertTrue(ok.isFailure)
    }

    @Test
    fun `deleting a shared space removes its records on the next sync`() {
        server.spaces += "home"
        server.add("note", "h1", "home", kotlinx.serialization.json.buildJsonObject { put("title", kotlinx.serialization.json.JsonPrimitive("Milk")) })
        kotlinx.coroutines.runBlocking { engine.sync() }
        assertTrue(db.note("h1") != null)
        kotlinx.coroutines.runBlocking {
            SynckitApi(sessions, appSchema = 3).deleteSpace("home")
            engine.sync()
        }
        assertTrue(server.requests.any { it.method == "DELETE" && it.url.encodedPath.endsWith("/spaces/home") })
        assertEquals(null, db.note("h1"))
    }
}

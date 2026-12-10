package dev.synckit.android

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import dev.synckit.gateway.SyncOutcome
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
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One phone, several servers: the default connection (server A) and a second account (server B) or a public one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MultiServerTest {
    private val webA = MockWebServer()
    private val webB = MockWebServer()
    private val a = FakeServer()
    private val b = FakeServer().apply { spaces = mutableListOf("personal-b") }
    private lateinit var db: SupportSQLiteDatabase
    private lateinit var hub: Synckit
    private val stores = mutableMapOf<String, InMemorySessionStore>()

    private fun session(web: MockWebServer, personal: String): Session {
        val t = FakeServer.tokens("token-1")
        return Session(web.url("/").toString(), t.user.id, t.user.username, false, t.deviceId, personal, t.accessToken, t.accessTokenExpiresAt, t.refreshToken)
    }

    @Before
    fun setUp() {
        webA.dispatcher = a; webA.start()
        webB.dispatcher = b; webB.start()
        db = testDatabase()
        val files = File(System.getProperty("java.io.tmpdir"), "synckit-multi-${System.nanoTime()}")
        hub = Synckit.forTests(
            SynckitConfig(appSchema = 3, adapters = listOf(NoteAdapter()), database = { db }),
            files,
            sessionStoreFor = { ref -> stores.getOrPut(ref.id) { InMemorySessionStore() } },
        )
        hub.default.sessions.session = session(webA, "personal")
    }

    @After
    fun tearDown() { webA.close(); webB.close() }

    private fun secondAccount(): SyncConnection = hub.addConnection().also {
        it.sessions.session = session(webB, "personal-b")
        it.engine.refreshSignedIn()
    }

    @Test
    fun `two servers keep separate outboxes, cursors and spaces`() = runTest {
        val second = secondAccount()
        a.add("note", "a1", "personal", buildJsonObject { put("title", "from A") })
        b.add("note", "b1", "personal-b", buildJsonObject { put("title", "from B") })
        b.add("note", "b2", "personal-b", buildJsonObject { put("title", "also B") })
        assertTrue(hub.syncNow() is SyncOutcome.Success)

        db.editNote("na", title = "for A")
        db.inTransaction {
            insert("notes", android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT, values("id" to "nb", "title" to "for B", "space_id" to "personal-b"))
            Outbox.record(this, "note", "nb", "personal-b", buildJsonObject { put("title", "for B") }, 0, server = second.id)
        }
        assertEquals(1, Outbox.count(db))                // the default connection's
        assertEquals(1, Outbox.count(db, second.id))
        assertEquals(2, Outbox.count(db, null))          // every server

        hub.syncNow()
        assertEquals(listOf("na"), a.pushed.map { it.id })
        assertEquals(listOf("nb"), b.pushed.map { it.id })
        assertEquals("from A", db.note("a1")!!["title"])
        assertEquals("from B", db.note("b1")!!["title"])
        assertEquals(2L, SyncState.cursor(db))              // A: a1, na
        assertEquals(3L, SyncState.cursor(db, second.id))   // B: b1, b2, nb

        // Syncing A again never drops B's space (A does not know it).
        hub.default.engine.sync()
        assertNotNull(db.note("b1"))
        assertEquals(setOf("personal-b"), SyncState.knownSpaces(db, second.id))
    }

    @Test
    fun `signing out of one server leaves the other syncing`() = runTest {
        val second = secondAccount()
        hub.syncNow()
        second.settings.logout()
        assertNull(second.sessions.session)
        val before = b.requests.size
        a.add("note", "a2", "personal", buildJsonObject { put("title", "still syncing") })
        assertTrue(hub.syncNow() is SyncOutcome.Success)
        assertEquals("still syncing", db.note("a2")!!["title"])
        assertEquals(before, b.requests.size) // nothing more sent to B
        assertEquals(0L, SyncState.cursor(db, second.id))
        assertTrue(SyncState.cursor(db) > 0)
    }

    @Test
    fun `a public connection follows a feed without an account`() = runTest {
        b.publicFeeds += "feed-1"
        b.add("note", "f1", "feed-1", buildJsonObject { put("title", "public price") })
        b.add("note", "x1", "private", buildJsonObject { put("title", "not public") })
        val pub = hub.addConnection(ConnectionMode.PUBLIC)
        pub.sessions.serverUrl = webB.url("/").toString()
        assertEquals(false, pub.isActive)

        pub.settings.followPublic("feed-1")
        assertTrue(pub.isActive)
        val r = pub.engine.sync()
        assertEquals(1, r.pulled)
        assertEquals("public price", db.note("f1")!!["title"])
        assertNull(db.note("x1"))
        assertTrue(b.requests.all { it.headers["Authorization"] == null }) // anonymous
        assertEquals(1L, SyncState.feedCursor(db, pub.id, "feed-1"))

        // Unfollowing deletes the copies on the next sync.
        pub.settings.unfollowPublic("feed-1")
        pub.engine.sync()
        assertNull(db.note("f1"))
    }

    @Test
    fun `a feed that stops being public is dropped with its copies`() = runTest {
        b.publicFeeds += "feed-1"
        b.add("note", "f1", "feed-1", buildJsonObject { put("title", "public price") })
        val pub = hub.addConnection(ConnectionMode.PUBLIC)
        pub.sessions.serverUrl = webB.url("/").toString()
        pub.settings.followPublic("feed-1")
        pub.engine.sync()
        b.publicFeeds -= "feed-1"
        pub.engine.sync()
        assertNull(db.note("f1"))
        assertEquals(emptySet(), pub.settings.followedPublic())
    }

    @Test
    fun `a file for one server is never uploaded to another`() = runTest {
        val second = secondAccount()
        hub.syncNow()
        val ref = second.attachments.save("household photo".byteInputStream(), "image/jpeg", "photo")
        db.inTransaction {
            insert("notes", android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT, values("id" to "nb", "title" to "with photo", "space_id" to "personal-b"))
            Outbox.record(this, "note", "nb", "personal-b", buildJsonObject { put("title", "with photo") }, 0, listOf(ref), second.id)
        }
        hub.syncNow()
        assertEquals(emptySet(), a.blobs)
        assertEquals(setOf(ref.sha256), b.blobs)
        assertEquals(listOf(ref), b.pushed.single().attachments)
        assertTrue(second.attachments.isUploaded(ref.sha256))
        assertEquals(false, hub.default.attachments.isUploaded(ref.sha256))
    }

    @Test
    fun `connections are remembered, and removing one forgets its outbox and state`() = runTest {
        val registry = InMemoryConnectionRegistry()
        val config = SynckitConfig(appSchema = 3, adapters = listOf(NoteAdapter()), database = { db })
        val files = File(System.getProperty("java.io.tmpdir"), "synckit-multi-${System.nanoTime()}")
        val first = Synckit.forTests(config, files, registry)
        val added = first.addConnection(ConnectionMode.PUBLIC)
        val again = Synckit.forTests(config, files, registry)
        assertEquals(listOf(ServerRef.DEFAULT_ID, added.id), again.connections.map { it.id })
        assertEquals(ConnectionMode.PUBLIC, again.connection(added.id)!!.mode)

        val second = secondAccount()
        db.inTransaction { Outbox.record(this, "note", "nb", "personal-b", buildJsonObject { put("title", "x") }, 0, server = second.id) }
        hub.syncNow()
        hub.removeConnection(second.id)
        assertNull(hub.connection(second.id))
        assertEquals(0, Outbox.count(db, second.id))
        assertEquals(0L, SyncState.cursor(db, second.id))
        assertFailsWith<IllegalArgumentException> { hub.removeConnection(ServerRef.DEFAULT_ID) }
    }

    @Test
    fun `tables of synckit before multi-server move to the default connection`() {
        val old = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(ApplicationProvider.getApplicationContext())
                .name(null)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        // Version 1 of synckit's tables, as installed apps have them.
                        db.execSQL(
                            """CREATE TABLE synckit_outbox (type TEXT NOT NULL, id TEXT NOT NULL, space_id TEXT NOT NULL, base_seq INTEGER NOT NULL,
                               fields TEXT NOT NULL, deleted INTEGER NOT NULL DEFAULT 0, attachments TEXT, version INTEGER NOT NULL DEFAULT 1,
                               PRIMARY KEY (type, id))""",
                        )
                        db.execSQL("CREATE TABLE synckit_state (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
                        db.execSQL("CREATE TABLE synckit_files (sha256 TEXT PRIMARY KEY NOT NULL, size INTEGER NOT NULL, mime_type TEXT NOT NULL, state TEXT NOT NULL, last_access INTEGER NOT NULL)")
                        db.execSQL("INSERT INTO synckit_outbox VALUES ('note', 'n1', 'personal', 4, '{\"title\":\"pending\"}', 0, NULL, 2)")
                        db.execSQL("INSERT INTO synckit_state VALUES ('cursor', '42'), ('initial_upload_done', 'true')")
                        db.execSQL("INSERT INTO synckit_files VALUES ('aa', 3, 'image/jpeg', 'uploaded', 1), ('bb', 3, 'image/jpeg', 'pending', 1)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build(),
        ).writableDatabase

        SynckitSchema.create(old)
        SynckitSchema.create(old) // idempotent

        val e = Outbox.get(old, "note", "n1")!!
        assertEquals(4L, e.baseSeq)
        assertEquals(2L, e.version)
        assertEquals(ServerRef.DEFAULT_ID, e.server)
        assertEquals(42L, SyncState.cursor(old))
        assertTrue(SyncState.initialUploadDone(old))
        val uploaded = old.rows("SELECT server_id, sha256 FROM synckit_file_upload") { it.str("server_id") to it.str("sha256") }
        assertEquals(listOf(ServerRef.DEFAULT_ID to "aa"), uploaded)
    }
}

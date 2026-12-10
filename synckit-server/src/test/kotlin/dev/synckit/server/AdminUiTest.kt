package dev.synckit.server

import dev.synckit.protocol.model.AdminActionRequest
import dev.synckit.protocol.model.AdminActionResult
import dev.synckit.protocol.model.AdminPageKind
import dev.synckit.protocol.model.AdminRecordList
import dev.synckit.protocol.model.AdminStats
import dev.synckit.protocol.model.AdminTable
import dev.synckit.protocol.model.AdminUiInfo
import dev.synckit.protocol.model.AttachmentRef
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.DeviceList
import dev.synckit.protocol.model.User
import dev.synckit.server.dsl.row
import io.ktor.client.request.get
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminUiTest {
    private val recounts = AtomicInteger()

    private fun app(enabled: Boolean = true) = testApp {
        adminUi {
            this.enabled = enabled
            title = "Test admin"
            tablePage(id = "fruit", title = "Fruit") {
                description = "Static rows"
                pageSize = 2
                columns("Name", "Colour")
                rows { _ -> listOf(row("a", "Apple", "red"), row("b", "Banana", "yellow"), row("c", "Cherry", "red")) }
                action("pick", label = "Pick") { _, id -> require(id != "c") { "Cherries cannot be picked" }; "Picked $id" }
                pageAction("recount", label = "Recount", confirm = "Sure?") { _ -> recounts.incrementAndGet(); null }
            }
            scriptPage(id = "custom", title = "Custom", resource = "admin/test-page.js")
            link(title = "Docs", href = "https://example.org")
        }
        adminRoutes {
            get("hello") { call.respond(mapOf("hello" to "admin")) }
        }
    }

    @Test
    fun `the UI is served with strict security headers`() = withServer(app()) {
        val page = http.get("/admin/")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue("<script type=\"module\" src=\"/admin/app.js\">" in page.bodyAsText())
        val csp = page.headers["Content-Security-Policy"]!!
        assertTrue("default-src 'self'" in csp && "frame-ancestors 'none'" in csp, csp)
        assertEquals("nosniff", page.headers["X-Content-Type-Options"])
        assertEquals("no-store", page.headers["Cache-Control"])
        assertEquals(HttpStatusCode.OK, http.get("/admin/pages/users.js").status)
        // The app's script page is served from its classpath as JavaScript.
        val js = http.get("/admin/ext/custom.js")
        assertEquals(HttpStatusCode.OK, js.status)
        assertTrue(js.headers["Content-Type"]!!.startsWith("text/javascript"))
        assertTrue("hello from the test app" in js.bodyAsText())
        assertEquals(HttpStatusCode.NotFound, http.get("/admin/ext/nope.js").status)
    }

    @Test
    fun `the account page is served to everyone, with the shared files and the same headers`() = withServer(app(enabled = false)) {
        // Works with the admin UI turned off.
        val page = http.get("/account/")
        assertEquals(HttpStatusCode.OK, page.status)
        assertTrue("/account/account.js" in page.bodyAsText())
        assertTrue("frame-ancestors 'none'" in page.headers["Content-Security-Policy"]!!)
        for (file in listOf("account.js", "account.css", "api.js", "dom.js", "app.css")) {
            assertEquals(HttpStatusCode.OK, http.get("/account/$file").status, file)
        }
        assertTrue(http.get("/account/api.js").headers["Content-Type"]!!.startsWith("text/javascript"))
        // Only the allow-listed admin files are shared.
        assertEquals(HttpStatusCode.NotFound, http.get("/account/app.js").status)
        assertEquals(HttpStatusCode.NotFound, http.get("/account/pages/users.js").status)
    }

    @Test
    fun `the account page can be switched off by the app or by ACCOUNT_UI`() {
        withServer(testApp { accountUi { enabled = false } }) {
            assertEquals(HttpStatusCode.NotFound, http.get("/account/").status)
        }
        withServer(testApp(), configure = { it.copy(accountUi = false) }) {
            assertEquals(HttpStatusCode.NotFound, http.get("/account/").status)
        }
    }

    @Test
    fun `the UI can be switched off by the app or by ADMIN_UI`() {
        withServer(app(enabled = false)) {
            assertEquals(HttpStatusCode.NotFound, http.get("/admin/").status)
            val admin = register("admin")
            assertEquals(HttpStatusCode.NotFound, admin.call(HttpMethod.Get, "/admin/ui").status)
            admin.ok<AdminStats>(HttpMethod.Get, "/admin/stats") // the JSON admin API stays
        }
        withServer(app(enabled = true), configure = { it.copy(adminUi = false) }) {
            assertEquals(HttpStatusCode.NotFound, http.get("/admin/").status)
        }
        withServer(app(enabled = false), configure = { it.copy(adminUi = true) }) {
            assertEquals(HttpStatusCode.OK, http.get("/admin/").status)
        }
    }

    @Test
    fun `extension pages are listed and only admins use them`() = withServer(app()) {
        val admin = register("admin")
        val bob = register("bob")
        val info = admin.ok<AdminUiInfo>(HttpMethod.Get, "/admin/ui")
        assertEquals("Test admin", info.title)
        assertEquals(listOf(AdminPageKind.TABLE, AdminPageKind.SCRIPT, AdminPageKind.LINK), info.pages.map { it.kind })
        assertEquals("/admin/ext/custom.js", info.pages[1].href)
        bob.expectError(HttpMethod.Get, "/admin/ui", status = HttpStatusCode.Forbidden)
        bob.expectError(HttpMethod.Get, "/admin/ui/pages/fruit", status = HttpStatusCode.Forbidden)
        anonymous().expectError(HttpMethod.Get, "/admin/ui/pages/fruit", status = HttpStatusCode.Unauthorized)
        // App admin routes: same protection.
        assertTrue("admin" in admin.call(HttpMethod.Get, "/admin/app/hello").bodyAsText())
        bob.expectError(HttpMethod.Get, "/admin/app/hello", status = HttpStatusCode.Forbidden)
    }

    @Test
    fun `table pages page, search and run actions`() = withServer(app()) {
        val admin = register("admin")
        val p1 = admin.ok<AdminTable>(HttpMethod.Get, "/admin/ui/pages/fruit")
        assertEquals(listOf("Name", "Colour"), p1.columns)
        assertEquals(3, p1.total)
        assertEquals(listOf("Apple", "Banana"), p1.rows.map { it.cells[0] })
        assertEquals(listOf("Cherry"), admin.ok<AdminTable>(HttpMethod.Get, "/admin/ui/pages/fruit?page=2").rows.map { it.cells[0] })
        val red = admin.ok<AdminTable>(HttpMethod.Get, "/admin/ui/pages/fruit?q=RED")
        assertEquals(listOf("a", "c"), red.rows.map { it.id })
        assertEquals(setOf("pick" to true, "recount" to false), p1.actions.map { it.id to it.perRow }.toSet())

        assertEquals("Picked a", admin.ok<AdminActionResult>(HttpMethod.Post, "/admin/ui/pages/fruit/actions/pick", AdminActionRequest("a")).message)
        val err = admin.expectError(HttpMethod.Post, "/admin/ui/pages/fruit/actions/pick", AdminActionRequest("c"), HttpStatusCode.BadRequest)
        assertEquals("Cherries cannot be picked", err.message)
        admin.ok<AdminActionResult>(HttpMethod.Post, "/admin/ui/pages/fruit/actions/recount", AdminActionRequest())
        assertEquals(1, recounts.get())
        admin.expectError(HttpMethod.Get, "/admin/ui/pages/nope", status = HttpStatusCode.NotFound)
    }

    @Test
    fun `dashboard stats, devices and the records browser`() = withServer(app()) {
        val admin = register("admin")
        val alice = register("alice")
        login("alice", device = "tablet")
        alice.push(*(1..5).map { alice.change("note", "n$it", buildJsonObject { put("title", if (it == 3) "Milk" else "note $it") }) }.toTypedArray())
        alice.push(alice.change("note", "n5", deleted = true))

        val stats = admin.ok<AdminStats>(HttpMethod.Get, "/admin/stats")
        assertEquals(2, stats.users)
        assertEquals(1, stats.admins)
        assertEquals(3, stats.devices)
        assertEquals(2, stats.personalSpaces)
        val notes = stats.types.single { it.type == "note" }
        assertEquals(4L to 1L, notes.live to notes.tombstones)
        assertTrue("shareable" in notes.rules)
        assertTrue(stats.types.single { it.type == "price" }.rules.contains("immutable"))

        // Records: newest first, filters, paging, tombstones on request.
        val all = admin.ok<AdminRecordList>(HttpMethod.Get, "/admin/records?type=note&limit=3")
        assertEquals(listOf("n4", "n3", "n2"), all.records.map { it.record.id })
        val older = admin.ok<AdminRecordList>(HttpMethod.Get, "/admin/records?type=note&limit=3&before=${all.before}")
        assertEquals(listOf("n1"), older.records.map { it.record.id })
        assertEquals(null, older.before)
        assertEquals(listOf("n3"), admin.ok<AdminRecordList>(HttpMethod.Get, "/admin/records?q=milk").records.map { it.record.id })
        assertEquals("alice", admin.ok<AdminRecordList>(HttpMethod.Get, "/admin/records?owner=alice").records.first().owner)
        assertTrue(admin.ok<AdminRecordList>(HttpMethod.Get, "/admin/records?owner=admin").records.isEmpty())
        assertEquals(5, admin.ok<AdminRecordList>(HttpMethod.Get, "/admin/records?deleted=true").records.size)
        alice.expectError(HttpMethod.Get, "/admin/records", status = HttpStatusCode.Forbidden)

        // Devices: list and revoke one.
        val devices = admin.ok<DeviceList>(HttpMethod.Get, "/admin/users/${alice.userId}/devices").devices
        assertEquals(setOf("phone", "tablet"), devices.map { it.name }.toSet())
        assertEquals(HttpStatusCode.NoContent, admin.call(HttpMethod.Delete, "/admin/devices/${alice.tokens!!.deviceId}").status)
        alice.expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        assertEquals(listOf("tablet"), admin.ok<DeviceList>(HttpMethod.Get, "/admin/users/${alice.userId}/devices").devices.map { it.name })
    }

    @Test
    fun `admins can download any attached file`() = withServer(app()) {
        val admin = register("admin")
        val alice = register("alice")
        val bytes = "a private photo".toByteArray()
        val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        alice.call(HttpMethod.Put, "/blobs/$sha") { contentType(ContentType.Image.JPEG); setBody(bytes) }
        alice.push(Change("note", "n1", alice.personal, 0, buildJsonObject { put("title", "x") }, attachments = listOf(AttachmentRef(sha, "photo"))))
        val res = admin.call(HttpMethod.Get, "/blobs/$sha")
        assertEquals(HttpStatusCode.OK, res.status)
        assertContentEquals(bytes, res.bodyAsBytes())
        register("bob").expectError(HttpMethod.Get, "/blobs/$sha", status = HttpStatusCode.NotFound)
        admin.ok<User>(HttpMethod.Get, "/me")
    }
}

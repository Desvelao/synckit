package dev.synckit.server

import dev.synckit.protocol.model.AdminUpdateUserRequest
import dev.synckit.protocol.model.AdminUser
import dev.synckit.protocol.model.AdminUserList
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.RegistrationMode as WireMode
import dev.synckit.protocol.model.ResetPasswordRequest
import dev.synckit.protocol.model.ServerSettings
import dev.synckit.protocol.model.TokenResponse
import dev.synckit.protocol.model.UpdateServerSettingsRequest
import dev.synckit.protocol.model.UserExport
import dev.synckit.server.admin.AdminCli
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminTest {
    @Test
    fun `admins manage users and settings, others cannot`() = withServer {
        val admin = register("admin")
        val bob = register("bob")
        bob.expectError(HttpMethod.Get, "/admin/users", status = HttpStatusCode.Forbidden)
        val users = admin.ok<AdminUserList>(HttpMethod.Get, "/admin/users").users
        assertEquals(listOf("admin", "bob"), users.map { it.username })
        assertEquals(1024L * 1024 * 1024, users.first().quotaBytes)

        // Sign-up mode changes without a redeploy.
        val s = admin.ok<ServerSettings>(HttpMethod.Patch, "/admin/settings", UpdateServerSettingsRequest(registration = WireMode.INVITE, defaultQuotaMb = 10))
        assertEquals(WireMode.INVITE, s.registration)
        anonymous().expectError(HttpMethod.Post, "/auth/register", RegisterRequest("carol", "password-carol", "p"), HttpStatusCode.Forbidden)
        assertEquals(10L * 1024 * 1024, admin.ok<AdminUserList>(HttpMethod.Get, "/admin/users").users.last().quotaBytes)

        // Password reset signs the user out everywhere.
        assertEquals(HttpStatusCode.NoContent, admin.call(HttpMethod.Post, "/admin/users/${bob.userId}/password", ResetPasswordRequest("brand-new-pw")).status)
        bob.expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        anonymous().ok<TokenResponse>(HttpMethod.Post, "/auth/login", LoginRequest("bob", "brand-new-pw", "p"))

        // Disabling a user blocks login.
        admin.ok<AdminUser>(HttpMethod.Patch, "/admin/users/${bob.userId}", AdminUpdateUserRequest(disabled = true))
        anonymous().expectError(HttpMethod.Post, "/auth/login", LoginRequest("bob", "brand-new-pw", "p"), HttpStatusCode.Forbidden)
        admin.expectError(HttpMethod.Patch, "/admin/users/${admin.userId}", AdminUpdateUserRequest(isAdmin = false), HttpStatusCode.BadRequest)
    }

    @Test
    fun `users and admins export data as JSON`() = withServer {
        val admin = register("admin")
        val bob = register("bob")
        bob.push(bob.change("note", "n1", buildJsonObject { put("text", "hello") }))
        bob.push(bob.change("note", "n2", buildJsonObject { put("text", "bye") }))
        bob.push(bob.change("note", "n2", deleted = true))
        val mine = bob.ok<UserExport>(HttpMethod.Get, "/me/export")
        assertEquals(listOf("n1"), mine.records.map { it.id })
        assertEquals(listOf(bob.personal), mine.spaces.map { it.id })
        assertEquals(mine.records, admin.ok<UserExport>(HttpMethod.Get, "/admin/users/${bob.userId}/export").records)
    }

    @Test
    fun `admin CLI`() = withServer {
        val out = mutableListOf<String>()
        val cli = AdminCli(kit) { out += it }
        assertEquals(1, cli.run(listOf("create-invite")).also { out.clear() }) // no admin yet
        register("admin")
        register("bob")
        assertEquals(0, cli.run(listOf("users")))
        assertTrue(out.any { it.startsWith("bob") })
        assertEquals(0, cli.run(listOf("create-invite", "24")))
        val code = out.last().substringAfter(": ").substringBefore(" ")
        assertEquals(0, cli.run(listOf("registration", "invite")))
        register("carol", invite = code)
        assertEquals(0, cli.run(listOf("reset-password", "bob", "cli-password")))
        anonymous().ok<TokenResponse>(HttpMethod.Post, "/auth/login", LoginRequest("bob", "cli-password", "p"))
        assertEquals(0, cli.run(listOf("set-quota", "bob", "5")))
        assertEquals(0, cli.run(listOf("export", "bob")))
        assertTrue(out.last().contains("\"username\":\"bob\""))
        assertEquals(0, cli.run(listOf("maintenance")))
        assertEquals(2, cli.run(listOf("nope")))
        assertEquals(1, cli.run(listOf("reset-password", "nobody", "whatever-pw")))
    }
}

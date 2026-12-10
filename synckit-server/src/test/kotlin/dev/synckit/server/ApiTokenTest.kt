package dev.synckit.server

import dev.synckit.protocol.model.AdminUpdateUserRequest
import dev.synckit.protocol.model.AdminUser
import dev.synckit.protocol.model.ApiTokenList
import dev.synckit.protocol.model.ChangePasswordRequest
import dev.synckit.protocol.model.CreateApiTokenRequest
import dev.synckit.protocol.model.CreatedApiToken
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.User
import dev.synckit.server.http.syncUser
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApiTokenTest {
    private suspend fun Client.createToken(name: String = "script", days: Int? = null): CreatedApiToken =
        ok(HttpMethod.Post, "/me/tokens", CreateApiTokenRequest(name, days))

    /** A client that authenticates with [token] instead of its device session. */
    private fun Client.withApiToken(token: String) = Client(h, tokens!!.copy(accessToken = token))

    @Test
    fun `a token acts as its user on sync endpoints`() = withServer {
        val alice = register("alice")
        val created = alice.createToken("backup script")
        assertTrue(created.token.startsWith("skt_"))
        assertEquals(created.token.take(8), created.info.prefix)

        val script = alice.withApiToken(created.token)
        assertEquals("alice", script.ok<User>(HttpMethod.Get, "/me").username)
        script.push(script.change("note", "n1", buildJsonObject { put("text", JsonPrimitive("from a script")) }))
        assertEquals(listOf("n1"), alice.pullAll().map { it.id })
        assertEquals(listOf(alice.personal), script.spaces().spaces.map { it.id })

        // Listed without the secret; last use recorded.
        val listed = alice.ok<ApiTokenList>(HttpMethod.Get, "/me/tokens").tokens.single()
        assertEquals(created.info.id, listed.id)
        assertEquals("backup script", listed.name)
        assertEquals(clock.millis, listed.lastUsedAt)
        assertFalse(alice.call(HttpMethod.Get, "/me/tokens").bodyAsText().contains(created.token))
    }

    @Test
    fun `app routes under authenticate accept tokens`() = withServer(
        app = testApp {
            routes { authenticate { get("/whoami") { call.respondText("${call.syncUser().username}:${call.syncUser().viaApiToken}") } } }
        },
    ) {
        val alice = register("alice")
        val token = alice.createToken().token
        assertEquals("alice:true", http.get("/whoami") { header("Authorization", "Bearer $token") }.bodyAsText())
        assertEquals("alice:false", http.get("/whoami") { header("Authorization", "Bearer ${alice.tokens!!.accessToken}") }.bodyAsText())
        assertEquals(HttpStatusCode.Unauthorized, http.get("/whoami") { header("Authorization", "Bearer skt_nope") }.status)
        assertEquals(HttpStatusCode.Unauthorized, http.get("/whoami").status)
    }

    @Test
    fun `revoked, expired and disabled-user tokens stop working`() = withServer {
        val admin = register("admin")
        val bob = register("bob")

        val revoked = bob.createToken("revoked")
        bob.call(HttpMethod.Delete, "/me/tokens/${revoked.info.id}").also { assertEquals(HttpStatusCode.NoContent, it.status) }
        val err = bob.withApiToken(revoked.token).expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        assertEquals(ErrorCode.UNAUTHORIZED, err.code)

        val expiring = bob.createToken("short", days = 1)
        bob.withApiToken(expiring.token).ok<User>(HttpMethod.Get, "/me")
        clock.advanceDays(2)
        bob.withApiToken(expiring.token).expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        val bobNow = login("bob") // the first access token expired meanwhile
        assertTrue(bobNow.ok<ApiTokenList>(HttpMethod.Get, "/me/tokens").tokens.none { it.id == expiring.info.id })

        val bobs = bobNow.createToken("kept")
        bob.withApiToken(bobs.token).ok<User>(HttpMethod.Get, "/me")
        login("admin").ok<AdminUser>(HttpMethod.Patch, "/admin/users/${bob.userId}", AdminUpdateUserRequest(disabled = true))
        bob.withApiToken(bobs.token).expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
    }

    @Test
    fun `tokens cannot manage tokens, change the password or log out`() = withServer {
        val alice = register("alice")
        val created = alice.createToken()
        val script = alice.withApiToken(created.token)
        script.expectError(HttpMethod.Get, "/me/tokens", status = HttpStatusCode.Forbidden)
        script.expectError(HttpMethod.Post, "/me/tokens", CreateApiTokenRequest("more"), HttpStatusCode.Forbidden)
        script.expectError(HttpMethod.Delete, "/me/tokens/${created.info.id}", status = HttpStatusCode.Forbidden)
        script.expectError(
            HttpMethod.Post, "/auth/password", ChangePasswordRequest("password-alice", "new-password-1"), HttpStatusCode.Forbidden,
        )
        script.expectError(HttpMethod.Post, "/auth/logout", status = HttpStatusCode.Forbidden)
        script.ok<User>(HttpMethod.Get, "/me") // still works
    }

    @Test
    fun `token input is validated and other users' tokens are not found`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        alice.expectError(HttpMethod.Post, "/me/tokens", CreateApiTokenRequest(" "), HttpStatusCode.BadRequest)
        alice.expectError(HttpMethod.Post, "/me/tokens", CreateApiTokenRequest("x", 0), HttpStatusCode.BadRequest)
        alice.expectError(HttpMethod.Post, "/me/tokens", CreateApiTokenRequest("x", 4000), HttpStatusCode.BadRequest)
        val token = alice.createToken()
        bob.expectError(HttpMethod.Delete, "/me/tokens/${token.info.id}", status = HttpStatusCode.NotFound)
        alice.withApiToken(token.token).ok<User>(HttpMethod.Get, "/me")
    }

    @Test
    fun `admins list and revoke any user's tokens`() = withServer {
        val admin = register("admin")
        val bob = register("bob")
        val token = bob.createToken("bob's script")
        assertEquals(
            listOf("bob's script"),
            admin.ok<ApiTokenList>(HttpMethod.Get, "/admin/users/${bob.userId}/tokens").tokens.map { it.name },
        )
        bob.expectError(HttpMethod.Get, "/admin/users/${bob.userId}/tokens", status = HttpStatusCode.Forbidden)
        assertEquals(HttpStatusCode.NoContent, admin.call(HttpMethod.Delete, "/admin/tokens/${token.info.id}").status)
        bob.withApiToken(token.token).expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        admin.expectError(HttpMethod.Delete, "/admin/tokens/${token.info.id}", status = HttpStatusCode.NotFound)

        // An admin's own token carries admin rights.
        val adminToken = admin.createToken()
        admin.withApiToken(adminToken.token).ok<ApiTokenList>(HttpMethod.Get, "/admin/users/${bob.userId}/tokens")
    }

    @Test
    fun `guessing tokens is rate limited`() = withServer {
        val alice = register("alice")
        val good = alice.createToken().token
        val guesser = alice.withApiToken("skt_wrong")
        repeat(20) { guesser.expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized) }
        // Blocked for this address now, even with a valid token; device sessions are not affected.
        alice.ok<User>(HttpMethod.Get, "/me")
        alice.withApiToken(good).expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        clock.advance(16 * 60_000L)
        alice.withApiToken(good).ok<User>(HttpMethod.Get, "/me")
        login("alice").ok<User>(HttpMethod.Get, "/me")
    }
}

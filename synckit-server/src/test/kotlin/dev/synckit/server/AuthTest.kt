package dev.synckit.server

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.model.ChangePasswordRequest
import dev.synckit.protocol.model.CreateInviteRequest
import dev.synckit.protocol.model.DeviceList
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.RefreshRequest
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.TokenResponse
import dev.synckit.protocol.model.User
import dev.synckit.protocol.model.VersionInfo
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class AuthTest {
    @Test
    fun `first user is admin and gets a personal space`() = withServer {
        val alice = register("alice")
        assertTrue(alice.tokens!!.user.isAdmin)
        val bob = register("bob")
        assertFalse(bob.tokens!!.user.isAdmin)
        val spaces = alice.spaces().spaces
        assertEquals(listOf(alice.personal), spaces.map { it.id })
        assertEquals("alice", alice.ok<User>(HttpMethod.Get, "/me").username)
    }

    @Test
    fun `invite mode needs a one-time admin invite`() = withServer(configure = { it.copy(registration = RegistrationMode.INVITE) }) {
        val admin = register("admin") // the first user never needs one
        val anon = anonymous()
        val closed = anon.expectError(HttpMethod.Post, "/auth/register", RegisterRequest("bob", "password-bob", "p"), HttpStatusCode.Forbidden)
        assertEquals(ErrorCode.REGISTRATION_CLOSED, closed.code)
        val invite = admin.ok<Invite>(HttpMethod.Post, "/admin/invites", CreateInviteRequest())
        register("bob", invite = invite.code.lowercase()) // codes are case-insensitive
        val reused = anon.expectError(HttpMethod.Post, "/auth/register", RegisterRequest("carol", "password-carol", "p", invite.code), HttpStatusCode.BadRequest)
        assertEquals(ErrorCode.INVITE_INVALID, reused.code)
    }

    @Test
    fun `usernames are unique and validated`() = withServer {
        register("alice")
        val anon = anonymous()
        assertEquals(
            ErrorCode.USERNAME_TAKEN,
            anon.expectError(HttpMethod.Post, "/auth/register", RegisterRequest("Alice", "password-x", "p"), HttpStatusCode.Conflict).code,
        )
        anon.expectError(HttpMethod.Post, "/auth/register", RegisterRequest("a b", "password-x", "p"), HttpStatusCode.BadRequest)
        anon.expectError(HttpMethod.Post, "/auth/register", RegisterRequest("short-pw", "x", "p"), HttpStatusCode.BadRequest)
    }

    @Test
    fun `login checks the password and is rate limited`() = withServer {
        register("alice")
        val anon = anonymous()
        repeat(10) {
            val e = anon.expectError(HttpMethod.Post, "/auth/login", LoginRequest("alice", "wrong-password", "p"), HttpStatusCode.Unauthorized)
            assertEquals(ErrorCode.INVALID_CREDENTIALS, e.code)
        }
        val limited = anon.expectError(HttpMethod.Post, "/auth/login", LoginRequest("alice", "password-alice", "p"), HttpStatusCode.TooManyRequests)
        assertEquals(ErrorCode.RATE_LIMITED, limited.code)
    }

    @Test
    fun `refresh rotates the token and revoked devices stop working`() = withServer {
        val phone = register("alice", device = "phone")
        val tablet = login("alice", device = "tablet")
        val old = tablet.tokens!!
        val fresh = anonymous().ok<TokenResponse>(HttpMethod.Post, "/auth/refresh", RefreshRequest(old.refreshToken))
        assertNotEquals(old.refreshToken, fresh.refreshToken)
        anonymous().expectError(HttpMethod.Post, "/auth/refresh", RefreshRequest(old.refreshToken), HttpStatusCode.Unauthorized)

        val devices = phone.ok<DeviceList>(HttpMethod.Get, "/devices").devices
        assertEquals(setOf("phone", "tablet"), devices.map { it.name }.toSet())
        assertTrue(devices.single { it.name == "phone" }.current)
        val res = phone.call(HttpMethod.Delete, "/devices/${tablet.tokens!!.deviceId}")
        assertEquals(HttpStatusCode.NoContent, res.status)
        // The tablet's still-valid JWT is refused at once, and it cannot refresh.
        tablet.withTokens(fresh).expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        anonymous().expectError(HttpMethod.Post, "/auth/refresh", RefreshRequest(fresh.refreshToken), HttpStatusCode.Unauthorized)
        phone.ok<User>(HttpMethod.Get, "/me")
    }

    @Test
    fun `changing the password signs out the other devices`() = withServer {
        val phone = register("alice")
        val tablet = login("alice")
        val res = phone.call(HttpMethod.Post, "/auth/password", ChangePasswordRequest("password-alice", "new-password-1"))
        assertEquals(HttpStatusCode.NoContent, res.status)
        tablet.expectError(HttpMethod.Get, "/me", status = HttpStatusCode.Unauthorized)
        phone.ok<User>(HttpMethod.Get, "/me")
        anonymous().ok<TokenResponse>(HttpMethod.Post, "/auth/login", LoginRequest("alice", "new-password-1", "p"))
    }

    @Test
    fun `protocol and schema headers are enforced`() = withServer {
        val alice = register("alice")
        val noHeader = http.get("/api/me") { headers.append("Authorization", "Bearer ${alice.tokens!!.accessToken}") }
        assertEquals(HttpStatusCode.BadRequest, noHeader.status)
        assertTrue(ErrorCode.PROTOCOL_UNSUPPORTED.value in noHeader.bodyAsText())

        alice.schema = 0 // the oldest upcaster starts at 1
        assertEquals(ErrorCode.CLIENT_TOO_OLD, alice.expectError(HttpMethod.Get, "/me", status = HttpStatusCode.UpgradeRequired).code)
        alice.schema = 1
        alice.ok<User>(HttpMethod.Get, "/me")
        alice.schema = 3
        alice.expectError(HttpMethod.Get, "/me", status = HttpStatusCode.BadRequest)

        val version = SynckitJsonDecode.version(http.get("/api/version").bodyAsText())
        assertEquals(Protocol.VERSION, version.protocol)
        assertEquals("testapp", version.app)
        assertEquals(2, version.appSchema)
        assertEquals(1, version.minAppSchema)
        assertEquals(HttpStatusCode.OK, http.get("/api/health").status)
    }
}

object SynckitJsonDecode {
    fun version(text: String): VersionInfo = dev.synckit.protocol.SynckitJson.decodeFromString(VersionInfo.serializer(), text)
}

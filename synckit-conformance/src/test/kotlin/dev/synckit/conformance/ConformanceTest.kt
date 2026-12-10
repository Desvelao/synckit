package dev.synckit.conformance

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.Health
import dev.synckit.protocol.model.VersionInfo
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.TokenResponse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs every scenario with the reference client against CONFORMANCE_URL. */
class ConformanceTest {
    private val baseUrl = System.getenv("CONFORMANCE_URL") ?: "http://localhost:8080"
    private val type = System.getenv("CONFORMANCE_TYPE") ?: "note"

    private fun get(path: String): HttpResponse<String> = HttpClient.newHttpClient().send(
        HttpRequest.newBuilder(URI.create(baseUrl.trimEnd('/') + Protocol.API_PREFIX + path)).build(), HttpResponse.BodyHandlers.ofString(),
    )

    private val version: VersionInfo by lazy {
        val res = runCatching { get("/version") }.getOrElse { throw AssertionError("No synckit server at $baseUrl (set CONFORMANCE_URL)", it) }
        SynckitJson.decodeFromString(VersionInfo.serializer(), res.body())
    }

    @Test
    fun `server speaks this protocol version and is healthy`() {
        assertEquals(Protocol.VERSION, version.protocol)
        val health = SynckitJson.decodeFromString(Health.serializer(), get("/health").body())
        assertTrue(health.database)
    }

    @Test
    fun `requests without protocol headers are refused`() {
        val res = get("/sync/spaces")
        assertEquals(400, res.statusCode())
        assertTrue(ErrorCode.PROTOCOL_UNSUPPORTED.value in res.body())
    }

    /**
     * An admin session for scenarios that change server settings: CONFORMANCE_ADMIN=user:password, or else
     * a new account, which is the admin only on a fresh server (the first account; `make conformance`).
     */
    private fun adminSession(): Http? = runCatching {
        val http = Http(baseUrl, version.appSchema)
        val given = System.getenv("CONFORMANCE_ADMIN")?.split(":", limit = 2)
        val t = if (given != null) {
            http.json("POST", "/auth/login", LoginRequest.serializer(), LoginRequest(given[0], given[1], "conformance"), TokenResponse.serializer())
        } else {
            val name = "cfadmin_" + kotlin.random.Random.nextInt(0, Int.MAX_VALUE).toString(36)
            http.json(
                "POST", "/auth/register", RegisterRequest.serializer(),
                RegisterRequest(name, ScenarioRunner.PASSWORD, "conformance", System.getenv("CONFORMANCE_INVITE")), TokenResponse.serializer(),
            )
        }
        http.token = t.accessToken
        http.takeIf { t.user.isAdmin }
    }.getOrNull()

    @TestFactory
    fun scenarios(): List<DynamicTest> {
        // Before any scenario registers, so a fresh server makes this account its admin.
        val admin = adminSession()
        return ScenarioRunner.ALL.map { name ->
            DynamicTest.dynamicTest(name) {
                val scenario = ScenarioRunner.load(name)
                assumeTrue(admin != null || !ScenarioRunner.needsAdmin(scenario), "$name needs an admin (CONFORMANCE_ADMIN or a fresh server)")
                ScenarioRunner(baseUrl, version.appSchema, type, admin = admin).run(scenario)
            }
        }
    }
}

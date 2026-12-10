package dev.synckit.server

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.ErrorResponse
import dev.synckit.protocol.model.PullResponse
import dev.synckit.protocol.model.PushRequest
import dev.synckit.protocol.model.PushResponse
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.SpaceList
import dev.synckit.protocol.model.SyncRecord
import dev.synckit.protocol.model.TokenResponse
import dev.synckit.server.auth.Passwords
import dev.synckit.server.dsl.AppDefinition
import dev.synckit.server.dsl.SyncServerBuilder
import dev.synckit.server.dsl.syncApp
import dev.synckit.server.http.synckitModule
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.serializer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.fail

/** A controllable clock for tests. */
class TestClock(var millis: Long = 1_760_000_000_000L) {
    fun advance(ms: Long) { millis += ms }
    fun advanceDays(days: Long) = advance(days * 24 * 3_600_000L)
}

/** Runs [block] against a fresh database and an in-process server for [app]. */
fun withServer(
    app: AppDefinition = testApp(),
    configure: (Config) -> Config = { it },
    block: suspend ServerHarness.() -> Unit,
) {
    TestDatabase.reset()
    val blobDir: Path = Files.createTempDirectory("synckit-blobs")
    val db = TestDatabase.conn
    val config = configure(
        Config(
            databaseUrl = db.url, databaseUser = db.user, databasePassword = db.password,
            jwtSecret = "test-secret-test-secret-test-secret-1234", publicUrl = "http://localhost",
            blobDir = blobDir, registration = RegistrationMode.OPEN,
        )
    )
    val clock = TestClock()
    val kit = Synckit.start(config, app, now = { clock.millis }, passwords = Passwords(memoryKib = 1024, iterations = 1))
    try {
        testApplication {
            application { synckitModule(kit) }
            ServerHarness(this, kit, clock).block()
        }
    } finally {
        (kit.db.dataSource as? AutoCloseable)?.close()
        blobDir.toFile().deleteRecursively()
    }
}

class ServerHarness(val test: ApplicationTestBuilder, val kit: Synckit, val clock: TestClock) {
    val http: HttpClient get() = test.client

    suspend fun register(username: String, invite: String? = null, device: String = "phone"): Client {
        val c = Client(this, null)
        val res = c.call(HttpMethod.Post, "/auth/register", RegisterRequest(username, "password-$username", device, invite))
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        return c.withTokens(SynckitJson.decodeFromString(TokenResponse.serializer(), res.bodyAsText()))
    }

    suspend fun login(username: String, device: String = "second"): Client {
        val c = Client(this, null)
        val res = c.call(HttpMethod.Post, "/auth/login", LoginRequest(username, "password-$username", device))
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        return c.withTokens(SynckitJson.decodeFromString(TokenResponse.serializer(), res.bodyAsText()))
    }

    fun anonymous() = Client(this, null)
}

/** A device talking to the test server. */
class Client(val h: ServerHarness, var tokens: TokenResponse?, var schema: Int = h.kit.app.schemaVersion) {
    val userId get() = tokens!!.user.id
    val personal get() = tokens!!.personalSpaceId

    fun withTokens(t: TokenResponse) = apply { tokens = t }

    suspend fun call(
        method: HttpMethod,
        path: String,
        body: Any? = null,
        extra: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = h.http.request(Protocol.API_PREFIX + path) {
        this.method = method
        header(Protocol.HEADER_PROTOCOL, Protocol.VERSION)
        header(Protocol.HEADER_APP_SCHEMA, schema)
        tokens?.let { header("Authorization", "Bearer ${it.accessToken}") }
        if (body != null) {
            contentType(ContentType.Application.Json)
            @Suppress("UNCHECKED_CAST")
            setBody(SynckitJson.encodeToString(serializer(body::class.java) as KSerializer<Any>, body))
        }
        extra()
    }

    suspend inline fun <reified T> ok(method: HttpMethod, path: String, body: Any? = null): T {
        val res = call(method, path, body)
        if (res.status != HttpStatusCode.OK) fail("$method $path -> ${res.status}: ${res.bodyAsText()}")
        return SynckitJson.decodeFromString(serializer<T>(), res.bodyAsText())
    }

    suspend fun expectError(method: HttpMethod, path: String, body: Any? = null, status: HttpStatusCode): ErrorResponse {
        val res = call(method, path, body)
        assertEquals(status, res.status, res.bodyAsText())
        return SynckitJson.decodeFromString(ErrorResponse.serializer(), res.bodyAsText())
    }

    suspend fun push(vararg changes: Change): PushResponse = ok(HttpMethod.Post, "/sync/push", PushRequest(changes.toList()))

    suspend fun pull(since: Long = 0, limit: Int = 500, space: String? = null): PullResponse =
        ok(HttpMethod.Get, "/sync/pull?since=$since&limit=$limit" + (space?.let { "&space=$it" } ?: ""))

    /** Pulls everything from [since] (following has_more). */
    suspend fun pullAll(since: Long = 0): List<SyncRecord> {
        var cursor = since
        val out = mutableListOf<SyncRecord>()
        while (true) {
            val page = pull(cursor)
            out += page.records
            cursor = page.next
            if (!page.hasMore) return out
        }
    }

    suspend fun spaces(): SpaceList = ok(HttpMethod.Get, "/sync/spaces")

    fun change(type: String, id: String, fields: JsonObject = buildJsonObject {}, baseSeq: Long = 0, space: String = personal, deleted: Boolean = false) =
        Change(type = type, id = id, spaceId = space, baseSeq = baseSeq, fields = fields, deleted = deleted)
}

fun <T> blocking(block: suspend () -> T): T = runBlocking { block() }

/** The app used by most server tests. */
fun testApp(extra: SyncServerBuilder.() -> Unit = {}): AppDefinition = syncApp {
    app(id = "testapp", schemaVersion = 2)
    entity("note") { shareable() }
    entity("product") {
        validate { require(it.string("name").isNotBlank()) { "name must not be blank" } }
    }
    entity("item") {
        shareable()
        mergeField<Boolean>("checked") { current, incoming -> current || incoming }
    }
    entity("price") { immutable() }
    entity("vehicle") { shareable() }
    entity("fuel_entry") { shareable(); immutable() }
    entity("odometer") {
        shareable()
        mergeJson("km", dev.synckit.server.dsl.Merges.max)
    }
    upcaster(from = 1) { rec -> rec.rename("qty", "quantity") }
    hooks {
        // Sharing a vehicle moves its fuel entries along.
        onShare("vehicle") { vehicle, fromSpace ->
            findRecords(fromSpace, "fuel_entry", "vehicle_id", vehicle.id).forEach { moveRecord(it.type, it.id, vehicle.spaceId) }
        }
    }
    attachments {
        maxSizeMb = 1
        allowedTypes("image/*", "application/pdf", "application/octet-stream")
    }
    extra()
}


package dev.synckit.server.http

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.ErrorResponse
import dev.synckit.server.Synckit
import dev.synckit.server.admin.accountUiStatic
import dev.synckit.server.admin.adminUiStatic
import dev.synckit.server.admin.brandingStatic
import dev.synckit.server.auth.ApiTokens
import dev.synckit.server.auth.SyncUser
import dev.synckit.server.auth.Tokens
import dev.synckit.server.dsl.ValidationException
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.authentication
import io.ktor.server.auth.AuthenticationFailedCause
import io.ktor.server.auth.principal
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.origin
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationException
import kotlinx.serialization.serializer
import org.slf4j.LoggerFactory
import org.slf4j.event.Level

private val log = LoggerFactory.getLogger("dev.synckit.server.http")

/** The running synckit services, for app routes: `call.synckit.db`, `call.synckit.records`, ... */
val SynckitKey = AttributeKey<Synckit>("synckit")
val ApplicationCall.synckit: Synckit get() = application.attributes[SynckitKey]

/** The caller, who must be an admin (403 otherwise). */
fun ApplicationCall.requireAdmin(): SyncUser = syncUser().also { if (!it.isAdmin) forbidden("Admins only") }

/**
 * The caller, who must have signed in from a device (403 for a personal API token): for logout, password
 * changes and token management, so a leaked token cannot lock its owner out.
 */
fun ApplicationCall.requireSession(): SyncUser =
    syncUser().also { if (it.viaApiToken) forbidden("Not allowed with an API token; sign in from a device") }

private const val CHALLENGE_KEY = "synckit-bearer"

/** The token of an `Authorization: Bearer <token>` header, or null. */
private fun ApplicationCall.bearerToken(): String? {
    val header = request.header(io.ktor.http.HttpHeaders.Authorization) ?: return null
    val space = header.indexOf(' ')
    if (space <= 0 || !header.substring(0, space).equals("Bearer", ignoreCase = true)) return null
    return header.substring(space + 1).trim().takeIf { it.isNotEmpty() }
}

/** The X-App-Schema the client sent. */
val AppSchemaKey = AttributeKey<Int>("synckit.appSchema")

/** The authenticated caller; throws 401 outside `authenticate { }` or when anonymous. */
fun ApplicationCall.syncUser(): SyncUser = principal<SyncUser>() ?: unauthorized()

fun ApplicationCall.syncUserOrNull(): SyncUser? = principal<SyncUser>()

/** Installs synckit's plugins, core routes and the app's routes. */
fun Application.synckitModule(kit: Synckit) {
    attributes.put(SynckitKey, kit)
    install(ContentNegotiation) { json(SynckitJson) }
    install(CallLogging) {
        level = Level.INFO
        filter { it.request.path() != "${Protocol.API_PREFIX}/health" }
    }
    install(StatusPages) {
        exception<ApiException> { call, e ->
            e.headers.forEach { (k, v) -> call.response.headers.append(k, v) }
            call.respond(e.status, ErrorResponse(e.code, e.message ?: e.code.value))
        }
        exception<ValidationException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(ErrorCode.VALIDATION_FAILED, e.message ?: "Invalid"))
        }
        exception<SerializationException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(ErrorCode.BAD_REQUEST, "Malformed request: ${e.message?.take(200)}"))
        }
        exception<BadRequestException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponse(ErrorCode.BAD_REQUEST, "Malformed request: ${e.message?.take(200)}"))
        }
        exception<Throwable> { call, e ->
            log.error("Unhandled error on ${call.request.path()}", e)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse(ErrorCode.INTERNAL, "Server error"))
        }
    }
    authentication {
        // One default provider for every `authenticate { }` block (core and app routes): a device's JWT
        // access token, or a personal API token (`skt_...`).
        provider {
            authenticate { context ->
                val token = context.call.bearerToken()
                val user = when {
                    token == null -> null
                    token.startsWith(ApiTokens.PREFIX) ->
                        withContext(Dispatchers.IO) { kit.apiTokens.principal(token, context.call.clientIp(kit)) }
                    else -> runCatching { kit.tokens.verifier.verify(token) }.getOrNull()?.let { jwt ->
                        val userId = jwt.subject
                        val deviceId = jwt.getClaim(Tokens.DEVICE_CLAIM).asString()
                        if (userId == null || deviceId == null) null
                        else withContext(Dispatchers.IO) { kit.auth.principal(userId, deviceId) }
                    }
                }
                if (user != null) {
                    context.principal(user)
                } else {
                    val cause = if (token == null) AuthenticationFailedCause.NoCredentials else AuthenticationFailedCause.InvalidCredentials
                    context.challenge(CHALLENGE_KEY, cause) { challenge, call ->
                        call.respond(HttpStatusCode.Unauthorized, ErrorResponse(ErrorCode.UNAUTHORIZED, "Missing, expired or revoked access token"))
                        challenge.complete()
                    }
                }
            }
        }
    }
    routing {
        route(Protocol.API_PREFIX) {
            opsRoutes(kit)
            coreRoutes(kit)
        }
        if (kit.adminUiEnabled) adminUiStatic(kit)
        if (kit.accountUiEnabled) accountUiStatic()
        brandingStatic(kit)
        kit.app.routes.forEach { it(this) }
    }
}

/**
 * Checks X-Synckit-Protocol and X-App-Schema on every core route: a client on an app schema older than
 * the upcasters cover gets 426 and should ask the user to update.
 */
fun protocolHeaders(kit: Synckit) = createRouteScopedPlugin("SynckitProtocolHeaders") {
    onCall { call ->
        val protocol = call.request.header(Protocol.HEADER_PROTOCOL)?.toIntOrNull()
        if (protocol != Protocol.VERSION) {
            throw ApiException(
                HttpStatusCode.BadRequest, ErrorCode.PROTOCOL_UNSUPPORTED,
                "Send ${Protocol.HEADER_PROTOCOL}: ${Protocol.VERSION}",
            )
        }
        val schema = call.request.header(Protocol.HEADER_APP_SCHEMA)?.toIntOrNull()
            ?: badRequest("Send ${Protocol.HEADER_APP_SCHEMA}: <app schema version>")
        if (schema < kit.app.minSchemaVersion) {
            throw ApiException(
                HttpStatusCode.UpgradeRequired, ErrorCode.CLIENT_TOO_OLD,
                "App schema $schema is no longer supported (minimum ${kit.app.minSchemaVersion}); update the app",
            )
        }
        if (schema > kit.app.schemaVersion) {
            badRequest("App schema $schema is newer than the server's ${kit.app.schemaVersion}; update the server")
        }
        call.attributes.put(AppSchemaKey, schema)
    }
}

/** Client address, from the trusted proxy header when configured. */
fun ApplicationCall.clientIp(kit: Synckit): String =
    kit.config.trustedProxyHeader?.let { request.header(it)?.substringBefore(',')?.trim() }?.takeIf { it.isNotEmpty() }
        ?: request.origin.remoteHost

/** Reads and decodes a JSON body of at most [max] bytes (413 beyond). */
suspend fun <T> ApplicationCall.receiveJson(strategy: DeserializationStrategy<T>, max: Long): T {
    request.header("Content-Length")?.toLongOrNull()?.let { if (it > max) payloadTooLarge(max) }
    val bytes = receiveChannel().readBuffer(max + 1).readByteArray()
    if (bytes.size > max) payloadTooLarge(max)
    if (bytes.isEmpty()) badRequest("Missing request body")
    return SynckitJson.decodeFromString(strategy, bytes.decodeToString())
}

suspend inline fun <reified T> ApplicationCall.receiveJson(max: Long = 64 * 1024): T = receiveJson(serializer<T>(), max)

private fun payloadTooLarge(max: Long): Nothing =
    throw ApiException(HttpStatusCode.PayloadTooLarge, ErrorCode.PAYLOAD_TOO_LARGE, "Request body is limited to ${max / 1024} KB")


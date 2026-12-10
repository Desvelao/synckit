package dev.synckit.server.http

import dev.synckit.protocol.model.ErrorCode
import io.ktor.http.HttpStatusCode

/** An error answered to the client as `{code, message}` with [status]. */
open class ApiException(
    val status: HttpStatusCode,
    val code: ErrorCode,
    message: String,
    val headers: Map<String, String> = emptyMap(),
) : RuntimeException(message)

fun badRequest(message: String): Nothing = throw ApiException(HttpStatusCode.BadRequest, ErrorCode.BAD_REQUEST, message)
fun notFound(message: String = "Not found"): Nothing = throw ApiException(HttpStatusCode.NotFound, ErrorCode.NOT_FOUND, message)
fun forbidden(message: String = "Not allowed"): Nothing = throw ApiException(HttpStatusCode.Forbidden, ErrorCode.FORBIDDEN, message)
fun unauthorized(message: String = "Not signed in"): Nothing =
    throw ApiException(HttpStatusCode.Unauthorized, ErrorCode.UNAUTHORIZED, message)

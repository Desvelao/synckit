package dev.synckit.conformance

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.ErrorResponse
import kotlinx.serialization.KSerializer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class HttpError(val status: Int, val error: ErrorResponse?, body: String) : RuntimeException("HTTP $status: $body")

/** Minimal synckit HTTP client on java.net.http: headers, bearer token, JSON via the generated DTOs. */
class Http(val baseUrl: String, val appSchema: Int) {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    var token: String? = null

    fun request(method: String, path: String, body: HttpRequest.BodyPublisher = HttpRequest.BodyPublishers.noBody(), headers: Map<String, String> = emptyMap()): HttpResponse<ByteArray> {
        val b = HttpRequest.newBuilder(URI.create(baseUrl.trimEnd('/') + Protocol.API_PREFIX + path))
            .timeout(Duration.ofSeconds(60))
            .header(Protocol.HEADER_PROTOCOL, Protocol.VERSION.toString())
            .header(Protocol.HEADER_APP_SCHEMA, appSchema.toString())
            .method(method, body)
        token?.let { b.header("Authorization", "Bearer $it") }
        headers.forEach { (k, v) -> b.header(k, v) }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    fun <T> json(method: String, path: String, out: KSerializer<T>, body: String? = null): T {
        val res = request(
            method, path,
            body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody(),
            if (body != null) mapOf("Content-Type" to "application/json") else emptyMap(),
        )
        val text = res.body().decodeToString()
        if (res.statusCode() !in 200..299) throw HttpError(res.statusCode(), runCatching { SynckitJson.decodeFromString(ErrorResponse.serializer(), text) }.getOrNull(), text)
        return SynckitJson.decodeFromString(out, text)
    }

    fun <I, T> json(method: String, path: String, input: KSerializer<I>, value: I, out: KSerializer<T>): T =
        json(method, path, out, SynckitJson.encodeToString(input, value))

    fun noContent(method: String, path: String) {
        val res = request(method, path)
        if (res.statusCode() !in 200..299) throw HttpError(res.statusCode(), null, res.body().decodeToString())
    }
}

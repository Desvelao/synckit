package dev.synckit.protocol

import kotlinx.serialization.json.Json

/**
 * Hand-written protocol constants. The DTOs live in [dev.synckit.protocol.model] and are generated from
 * `openapi.yaml`; change the spec, not the generated code.
 */
object Protocol {
    /** Sent in [HEADER_PROTOCOL] on every request. */
    const val VERSION = 1

    /** Every protocol endpoint lives under this path; the spec's paths are relative to it. */
    const val API_PREFIX = "/api"

    const val HEADER_PROTOCOL = "X-Synckit-Protocol"
    const val HEADER_APP_SCHEMA = "X-App-Schema"
    const val HEADER_UPLOAD_OFFSET = "Upload-Offset"

    const val MAX_CHANGES_PER_PUSH = 500
    const val DEFAULT_PULL_LIMIT = 500
    const val MAX_PULL_LIMIT = 1000

    /** Record and space ids: UUIDv7 in practice, but any short url-safe id is accepted. */
    val ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")
    val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    val TYPE_REGEX = Regex("^[a-z][a-z0-9_]{0,63}$")
}

/**
 * JSON settings for every synckit peer: unknown keys are ignored so newer servers and clients can add
 * optional fields, and defaults are written so other languages see every field.
 */
val SynckitJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    coerceInputValues = true
}

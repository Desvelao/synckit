package dev.synckit.server.dsl

import dev.synckit.server.records.HookScope
import io.ktor.server.routing.Route
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

@DslMarker
annotation class SynckitDsl

/** Resolves one conflicting field: [current] is the server copy, [incoming] the pushed value. */
typealias FieldMerge = (current: JsonElement, incoming: JsonElement) -> JsonElement

/** Context for a record-level merge. */
class MergeContext(
    /** Full stored payload. */
    val current: JsonObject,
    /** The fields the client sent. */
    val incoming: JsonObject,
    /** Fields the server changed after the client's base_seq and the client changed too. */
    val conflicts: Set<String>,
)

/** Returns the complete payload to store. */
typealias RecordMerge = (MergeContext) -> JsonObject

typealias BeforeWriteHook = HookScope.(PendingWrite) -> Unit
typealias AfterWriteHook = HookScope.(StoredRecord) -> Unit
typealias OnShareHook = HookScope.(record: StoredRecord, fromSpaceId: String) -> Unit
typealias OnSpaceUpdateHook = HookScope.(change: SpaceChange) -> Unit
typealias OnSpaceDeleteHook = HookScope.(space: SpaceInfo) -> Unit

/** A space as hooks see it. [kind] is `personal` or `shared`. */
data class SpaceInfo(
    val id: String,
    val kind: String,
    val name: String,
    val ownerId: String,
    val feedVisibility: dev.synckit.protocol.model.FeedVisibility,
)

/** A space before and after an owner's update (rename or feed visibility). */
data class SpaceChange(val before: SpaceInfo, val after: SpaceInfo)

class EntityDefinition(
    val type: String,
    val validators: List<(RecordData) -> Unit>,
    val fieldMerges: Map<String, FieldMerge>,
    val recordMerge: RecordMerge?,
    val immutable: Boolean,
    val immutableAllowsDelete: Boolean,
    val shareable: Boolean,
)

@SynckitDsl
class EntityBuilder internal constructor(private val type: String) {
    private val validators = mutableListOf<(RecordData) -> Unit>()
    private val fieldMerges = mutableMapOf<String, FieldMerge>()
    private var recordMerge: RecordMerge? = null
    private var immutable = false
    private var immutableAllowsDelete = false
    private var shareable = false

    /** Rejects bad payloads on push: throw (e.g. with `require`) to reject. Sees the merged record. */
    fun validate(block: (RecordData) -> Unit) { validators += block }

    /** Custom conflict rule for one field, on raw JSON values. */
    fun mergeJson(field: String, merge: FieldMerge) { fieldMerges[field] = merge }

    /**
     * Custom conflict rule for one field with typed values, e.g.
     * `mergeField<Boolean>("checked") { current, incoming -> current || incoming }`.
     * Runs only when both sides changed the field; otherwise the newer write wins.
     */
    inline fun <reified T> mergeField(field: String, noinline merge: (current: T, incoming: T) -> T) =
        mergeTyped(field, serializer(), merge)

    fun <T> mergeTyped(field: String, serializer: KSerializer<T>, merge: (T, T) -> T) {
        fieldMerges[field] = { current, incoming ->
            Json.encodeToJsonElement(
                serializer,
                merge(Json.decodeFromJsonElement(serializer, current), Json.decodeFromJsonElement(serializer, incoming)),
            )
        }
    }

    /** Custom conflict rule for the whole record. Field merges are not used when this is set. */
    fun merge(block: RecordMerge) { recordMerge = block }

    /** Create-only records (history, logs): updates are rejected; deletes only if [allowDelete]. */
    fun immutable(allowDelete: Boolean = false) {
        immutable = true
        immutableAllowsDelete = allowDelete
    }

    /** The type may live in shared spaces. Otherwise only in personal spaces and feeds. */
    fun shareable() { shareable = true }

    internal fun build() = EntityDefinition(type, validators.toList(), fieldMerges.toMap(), recordMerge, immutable, immutableAllowsDelete, shareable)
}

/** Common field merges. */
object Merges {
    val max: FieldMerge = { a, b -> if (num(b) > num(a)) b else a }
    val min: FieldMerge = { a, b -> if (num(b) < num(a)) b else a }
    val trueWins: FieldMerge = { a, b -> kotlinx.serialization.json.JsonPrimitive(bool(a) || bool(b)) }
    val incomingWins: FieldMerge = { _, b -> b }
    val currentWins: FieldMerge = { a, _ -> a }
    private fun num(e: JsonElement) = (e as? kotlinx.serialization.json.JsonPrimitive)?.content?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY
    private fun bool(e: JsonElement) = (e as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"
}

class Hooks(
    val beforeWrite: Map<String, List<BeforeWriteHook>>,
    val afterWrite: Map<String, List<AfterWriteHook>>,
    val onShare: Map<String, List<OnShareHook>>,
    /** Run in the transaction of a space update (rename, feed visibility); throwing rolls the update back. */
    val spaceUpdate: List<OnSpaceUpdateHook> = emptyList(),
    /** Run in the transaction of a space deletion, before its records go. */
    val spaceDelete: List<OnSpaceDeleteHook> = emptyList(),
) {
    fun before(type: String) = beforeWrite[type].orEmpty() + beforeWrite[ANY].orEmpty()
    fun after(type: String) = afterWrite[type].orEmpty() + afterWrite[ANY].orEmpty()
    fun share(type: String) = onShare[type].orEmpty() + onShare[ANY].orEmpty()

    companion object { const val ANY = "*" }
}

@SynckitDsl
class HooksBuilder internal constructor() {
    private val before = mutableMapOf<String, MutableList<BeforeWriteHook>>()
    private val after = mutableMapOf<String, MutableList<AfterWriteHook>>()
    private val share = mutableMapOf<String, MutableList<OnShareHook>>()
    private val spaceUpdate = mutableListOf<OnSpaceUpdateHook>()
    private val spaceDelete = mutableListOf<OnSpaceDeleteHook>()

    /** Runs in the push transaction before a record of [type] ("*" for all) is written; may change fields or reject. */
    fun beforeWrite(type: String, hook: BeforeWriteHook) { before.getOrPut(type) { mutableListOf() } += hook }

    /** Runs in the push transaction after a record of [type] ("*" for all) is written (app tables, indexes). */
    fun afterWrite(type: String, hook: AfterWriteHook) { after.getOrPut(type) { mutableListOf() } += hook }

    /** Runs when a record of [type] moves into another space (e.g. move child records along). */
    fun onShare(type: String, hook: OnShareHook) { share.getOrPut(type) { mutableListOf() } += hook }

    /**
     * Runs when an owner renames a space or changes its feed visibility (e.g. drop or rebuild what an app publishes
     * there). Runs in the update's transaction; throwing rejects the update (a ValidationException gives 400).
     */
    fun onSpaceUpdate(hook: OnSpaceUpdateHook) { spaceUpdate += hook }

    /** Runs when an owner deletes a shared space, before its records and attachments are deleted. */
    fun onSpaceDelete(hook: OnSpaceDeleteHook) { spaceDelete += hook }

    internal fun build() = Hooks(before, after, share, spaceUpdate.toList(), spaceDelete.toList())
}

/**
 * Optional server-side image reduction (off unless the app declares it). The upload is stored as sent (its hash is its
 * name); a smaller copy is stored under its own hash and replaces the original in the attachment refs of pushed records.
 */
class ImageReduction(
    /** Longest side in pixels; larger images are scaled down (smaller ones are never scaled up). */
    val maxEdgePx: Int,
    /** JPEG quality, 1..100 (PNG is re-encoded losslessly). */
    val jpegQuality: Int,
    /** Which of "image/jpeg" and "image/png" to reduce. */
    val types: Set<String>,
)

class AttachmentRules(
    val maxSizeMb: Long,
    /** MIME patterns like "image/\*" or "application/pdf"; empty allows every type. */
    val allowedTypes: List<String>,
    val imageReduction: ImageReduction? = null,
) {
    fun allows(mime: String): Boolean = allowedTypes.isEmpty() || allowedTypes.any { p ->
        if (p.endsWith("/*")) mime.startsWith(p.dropLast(1)) else mime.equals(p, ignoreCase = true)
    }
}

@SynckitDsl
class AttachmentsBuilder internal constructor() {
    var maxSizeMb: Long = 25
    private val types = mutableListOf<String>()
    fun allowedTypes(vararg patterns: String) { types += patterns }
    private var reduction: ImageReduction? = null

    /**
     * Keep a smaller copy of uploaded images: `reduceImages { maxEdgePx = 1600; jpegQuality = 80 }`. Only JPEG and PNG
     * are reduced; anything undecodable, rotated by EXIF, or not made smaller is kept as uploaded.
     */
    fun reduceImages(block: ImageReductionBuilder.() -> Unit = {}) { reduction = ImageReductionBuilder().apply(block).build() }
    internal fun build() = AttachmentRules(maxSizeMb, types.toList(), reduction)
}

@SynckitDsl
class ImageReductionBuilder internal constructor() {
    var maxEdgePx: Int = 1600
    var jpegQuality: Int = 80
    private var types = setOf("image/jpeg", "image/png")
    fun types(vararg mime: String) { types = mime.map { it.lowercase() }.toSet() }
    internal fun build(): ImageReduction {
        require(maxEdgePx >= 16) { "maxEdgePx must be at least 16" }
        require(jpegQuality in 1..100) { "jpegQuality must be 1..100" }
        return ImageReduction(maxEdgePx, jpegQuality, types)
    }
}

/** Everything an app declares in `syncServer { }`. */
class AppDefinition(
    val id: String,
    val schemaVersion: Int,
    val entities: Map<String, EntityDefinition>,
    val hooks: Hooks,
    val migrationsLocation: String?,
    /** Upcasters keyed by the schema they upgrade from (n -> n+1). */
    val upcasters: Map<Int, (UpcastRecord) -> Unit>,
    val routes: List<Route.() -> Unit>,
    val attachments: AttachmentRules,
    val adminUi: AdminUiDefinition = AdminUiDefinition(true, null, emptyList()),
    /** Admin-only JSON routes under /api/admin/app (for script pages). */
    val adminRoutes: List<AdminRoutes> = emptyList(),
    /** Whether the account page (/account/) is served, unless ACCOUNT_UI overrides it. */
    val accountUiEnabled: Boolean = true,
    /** Scheduled jobs (`jobs { }`). */
    val jobs: List<JobDefinition> = emptyList(),
    /** Name, logo, favicon and version of the web pages (`branding { }`); synckit's defaults when absent. */
    val branding: BrandingDefinition = BrandingDefinition(),
) {
    /** Oldest app schema still accepted: the start of the unbroken upcaster chain ending at [schemaVersion]. */
    val minSchemaVersion: Int = run {
        var v = schemaVersion
        while (upcasters.containsKey(v - 1)) v--
        v
    }
}

@SynckitDsl
class SyncServerBuilder internal constructor() {
    private var appId: String? = null
    private var schemaVersion = 1
    private val entities = linkedMapOf<String, EntityDefinition>()
    private var hooks = HooksBuilder()
    private var migrations: String? = null
    private val upcasters = mutableMapOf<Int, (UpcastRecord) -> Unit>()
    private val routes = mutableListOf<Route.() -> Unit>()
    private var attachments = AttachmentsBuilder()
    private val adminUi = AdminUiBuilder()
    private val adminRoutes = mutableListOf<AdminRoutes>()
    private val accountUi = AccountUiBuilder()
    private val jobs = JobsBuilder()
    private val branding = BrandingBuilder()

    /** The app id (shown on /version) and its current payload schema version (X-App-Schema). */
    fun app(id: String, schemaVersion: Int = 1) {
        require(Regex("^[a-z0-9][a-z0-9_-]{0,63}$").matches(id)) { "Bad app id: $id" }
        require(schemaVersion >= 1) { "schemaVersion starts at 1" }
        appId = id
        this.schemaVersion = schemaVersion
    }

    /** Registers a syncable type. Pushes of unregistered types are rejected. */
    fun entity(type: String, block: EntityBuilder.() -> Unit = {}) {
        require(dev.synckit.protocol.Protocol.TYPE_REGEX.matches(type)) { "Bad entity type: $type" }
        require(type !in entities) { "Entity $type registered twice" }
        entities[type] = EntityBuilder(type).apply(block).build()
    }

    fun hooks(block: HooksBuilder.() -> Unit) { hooks.apply(block) }

    /** Classpath folder (or Flyway location) with the app's own SQL migrations. */
    fun migrations(location: String) { migrations = location }

    /** Upgrades payloads pushed by clients on schema [from] to schema [from] + 1. */
    fun upcaster(from: Int, block: (UpcastRecord) -> Unit) {
        require(from !in upcasters) { "Upcaster from $from registered twice" }
        upcasters[from] = block
    }

    /** Extra Ktor routes. Wrap them in `authenticate { }` to require a synckit login; see `call.syncUser()`. */
    fun routes(block: Route.() -> Unit) { routes += block }

    /** The admin web UI (/admin/): on/off, title and the app's own pages. */
    fun adminUi(block: AdminUiBuilder.() -> Unit) { adminUi.apply(block) }

    /** The account page (/account/), where users create API tokens: on by default. */
    fun accountUi(block: AccountUiBuilder.() -> Unit) { accountUi.apply(block) }

    /**
     * Admin-only JSON routes, mounted at /api/admin/app (e.g. `get("vehicles")` is
     * GET /api/admin/app/vehicles): authenticated, admins only, protocol headers checked.
     */
    fun adminRoutes(block: Route.() -> Unit) { adminRoutes += block }

    /** Scheduled jobs: `every("name", 1.hours) { job -> ... }`, `daily("name", LocalTime.of(7, 0)) { ... }`. */
    fun jobs(block: JobsBuilder.() -> Unit) { jobs.apply(block) }

    /**
     * The web pages' name, logo, favicon and version (admin UI, account page, GET /api/branding for the app's own):
     * `branding { name = "MyApp"; logo = "branding/logo.svg"; showPoweredBy = false }`. Unset values keep synckit's.
     */
    fun branding(block: BrandingBuilder.() -> Unit) { branding.apply(block) }

    /** Size and type limits for attachments. */
    fun attachments(block: AttachmentsBuilder.() -> Unit) { attachments.apply(block) }

    internal fun build(): AppDefinition {
        val id = appId ?: error("Call app(id = ..., schemaVersion = ...) in syncServer { }")
        upcasters.keys.forEach { require(it < schemaVersion) { "Upcaster from $it must be below schemaVersion $schemaVersion" } }
        return AppDefinition(
            id, schemaVersion, entities.toMap(), hooks.build(), migrations, upcasters.toMap(), routes.toList(), attachments.build(),
            adminUi.build(), adminRoutes.toList(), accountUi.enabled, jobs.build(), branding.build(),
        )
    }
}

/** Builds an [AppDefinition] without starting a server (tests, tools). */
fun syncApp(block: SyncServerBuilder.() -> Unit): AppDefinition = SyncServerBuilder().apply(block).build()

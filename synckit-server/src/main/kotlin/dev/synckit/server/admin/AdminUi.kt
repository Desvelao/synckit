package dev.synckit.server.admin

import dev.synckit.protocol.model.AdminActionRequest
import dev.synckit.protocol.model.AdminActionResult
import dev.synckit.protocol.model.AdminPage
import dev.synckit.protocol.model.AdminPageKind
import dev.synckit.protocol.model.AdminTable
import dev.synckit.protocol.model.AdminTableAction
import dev.synckit.protocol.model.AdminTableRow
import dev.synckit.protocol.model.AdminUiInfo
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.server.Synckit
import dev.synckit.server.dsl.BrandingDefinition
import dev.synckit.server.dsl.AdminContext
import dev.synckit.server.dsl.LinkPageDefinition
import dev.synckit.server.dsl.ScriptPageDefinition
import dev.synckit.server.dsl.TablePageDefinition
import dev.synckit.server.dsl.ValidationException
import dev.synckit.server.http.ApiException
import dev.synckit.server.http.notFound
import dev.synckit.server.http.receiveJson
import dev.synckit.server.http.requireAdmin
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.http.content.staticResources
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Headers for the admin and account pages: a strict CSP (no inline scripts, no third-party anything) and no caching. */
private val UiHeaders = createRouteScopedPlugin("SynckitUiHeaders") {
    onCall { call ->
        val h = call.response.headers
        h.append(
            "Content-Security-Policy",
            "default-src 'self'; img-src 'self' blob: data:; style-src 'self'; script-src 'self'; " +
                "connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
        )
        h.append("X-Content-Type-Options", "nosniff")
        h.append("Referrer-Policy", "no-referrer")
        h.append("X-Frame-Options", "DENY")
        h.append("Cache-Control", "no-store")
    }
}

/** The static UI at /admin/ and the app's script modules at /admin/ext/<id>.js. Mounted only when enabled. */
internal fun Route.adminUiStatic(kit: Synckit) {
    get("/admin") { call.respondRedirect("/admin/") }
    route("/admin") {
        install(UiHeaders)
        get("/ext/{file}") {
            val id = call.parameters["file"]?.removeSuffix(".js") ?: notFound()
            val page = kit.app.adminUi.pages.filterIsInstance<ScriptPageDefinition>().firstOrNull { it.id == id } ?: notFound()
            val bytes = withContext(Dispatchers.IO) {
                (Thread.currentThread().contextClassLoader ?: Synckit::class.java.classLoader)
                    .getResourceAsStream(page.resource)?.use { it.readBytes() }
            } ?: notFound("Missing resource ${page.resource}")
            call.respondBytes(bytes, ContentType.Text.JavaScript)
        }
        staticResources("", "synckit-admin")
    }
}

/** Files of the admin UI the account page shares: its API client, DOM helpers and styles. */
private val ACCOUNT_SHARED = setOf("api.js", "dom.js", "app.css", "branding.js")

/**
 * The account page at /account/ (synckit-account/): any user signs in to manage API tokens, devices and
 * their password. Mounted only when enabled; works with the admin UI turned off.
 */
internal fun Route.accountUiStatic() {
    get("/account") { call.respondRedirect("/account/") }
    route("/account") {
        install(UiHeaders)
        get("/{file}") {
            val file = call.parameters["file"]
            call.respondResource(if (file in ACCOUNT_SHARED) "synckit-admin" else "synckit-account", file)
        }
        staticResources("", "synckit-account") // index.html at /account/
    }
}

/** The app's logo and favicon from `branding { }`, at /branding/logo.<ext> and /branding/favicon.<ext> only. */
internal fun Route.brandingStatic(kit: Synckit) {
    val files = kit.app.branding.files
    if (files.isEmpty()) return
    route("/branding") {
        install(UiHeaders)
        get("/{file}") {
            val resource = files[call.parameters["file"]] ?: notFound()
            val bytes = withContext(Dispatchers.IO) {
                (Thread.currentThread().contextClassLoader ?: Synckit::class.java.classLoader).getResourceAsStream(resource)?.use { it.readBytes() }
            } ?: notFound()
            val type = BrandingDefinition.TYPES.getValue(resource.substringAfterLast('.').lowercase())
            call.respondBytes(bytes, ContentType.parse(type))
        }
    }
}

private suspend fun ApplicationCall.respondResource(folder: String, file: String?) {
    if (file == null || !Regex("^[a-z0-9-]+\\.(js|css|html)$").matches(file)) notFound()
    val bytes = withContext(Dispatchers.IO) {
        Synckit::class.java.classLoader.getResourceAsStream("$folder/$file")?.use { it.readBytes() }
    } ?: notFound()
    val type = when (file.substringAfterLast('.')) {
        "js" -> ContentType.Text.JavaScript
        "css" -> ContentType.Text.CSS
        else -> ContentType.Text.Html
    }
    respondBytes(bytes, type)
}

/** JSON for the UI shell and table pages: /api/admin/ui (mounted inside the core /api/admin routes). */
internal fun Route.adminUiApi(kit: Synckit) {
    route("/ui") {
        get {
            call.requireAdmin()
            val pages = kit.app.adminUi.pages.map { p ->
                when (p) {
                    is TablePageDefinition -> AdminPage(p.id, p.title, AdminPageKind.TABLE)
                    is ScriptPageDefinition -> AdminPage(p.id, p.title, AdminPageKind.SCRIPT, "/admin/ext/${p.id}.js")
                    is LinkPageDefinition -> AdminPage(p.id, p.title, AdminPageKind.LINK, p.href)
                }
            }
            val name = kit.branding.name?.takeIf { it.isNotEmpty() } ?: kit.app.id
            call.respond(AdminUiInfo(kit.app.adminUi.title ?: "$name admin", kit.app.id, kit.app.schemaVersion, pages))
        }
        get("/pages/{pageId}") {
            val ctx = context(call, kit)
            val page = tablePage(kit, call)
            val pageNo = (call.request.queryParameters["page"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
            val all = appCode { page.rows(ctx) }
            val q = ctx.query?.lowercase()
            val filtered = if (q == null) all else all.filter { r -> r.cells.any { it?.toString()?.lowercase()?.contains(q) == true } }
            val slice = filtered.drop((pageNo - 1) * page.pageSize).take(page.pageSize)
            call.respond(
                AdminTable(
                    title = page.title,
                    columns = page.columns,
                    rows = slice.map { r -> AdminTableRow(r.id, r.cells.map { it?.toString() ?: "" }) },
                    total = filtered.size,
                    page = pageNo,
                    pageSize = page.pageSize,
                    actions = page.actions.map { AdminTableAction(it.id, it.label, it.perRow, it.confirm) },
                    description = page.description,
                )
            )
        }
        post("/pages/{pageId}/actions/{actionId}") {
            val ctx = context(call, kit)
            val page = tablePage(kit, call)
            val action = page.actions.firstOrNull { it.id == call.parameters["actionId"] } ?: notFound("No such action")
            val req = call.receiveJson<AdminActionRequest>()
            val message = appCode { action.run(ctx, req.rowId) }
            call.respond(AdminActionResult(message))
        }
    }
}

private fun context(call: ApplicationCall, kit: Synckit) =
    AdminContext(call, call.requireAdmin(), kit, call.request.queryParameters["q"]?.trim()?.takeIf { it.isNotEmpty() })

private fun tablePage(kit: Synckit, call: ApplicationCall): TablePageDefinition =
    kit.app.adminUi.pages.filterIsInstance<TablePageDefinition>().firstOrNull { it.id == call.parameters["pageId"] }
        ?: notFound("No such page")

/** App code runs off the event loop; its `require`/validation failures come back as 400s. */
private suspend fun <T> appCode(block: () -> T): T = withContext(Dispatchers.IO) {
    try {
        block()
    } catch (e: ApiException) {
        throw e
    } catch (e: ValidationException) {
        throw ApiException(HttpStatusCode.BadRequest, ErrorCode.VALIDATION_FAILED, e.message ?: "Invalid")
    } catch (e: IllegalArgumentException) {
        throw ApiException(HttpStatusCode.BadRequest, ErrorCode.VALIDATION_FAILED, e.message ?: "Invalid")
    } catch (e: IllegalStateException) {
        throw ApiException(HttpStatusCode.BadRequest, ErrorCode.VALIDATION_FAILED, e.message ?: "Failed")
    }
}

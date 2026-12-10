package dev.synckit.server.dsl

import dev.synckit.server.Synckit
import dev.synckit.server.auth.SyncUser
import dev.synckit.server.db.Db
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route

/** What table-page lambdas and actions get: the admin, the request, and every synckit service. */
class AdminContext(
    val call: ApplicationCall,
    val admin: SyncUser,
    val synckit: Synckit,
    /** The search text typed in the page (already applied by the core, given for big tables). */
    val query: String?,
) {
    val db: Db get() = synckit.db
}

/** One row of a table page. Cells are shown with `toString()` (null as empty). */
class TableRow(val id: String, val cells: List<Any?>)

/** `row(product.id, product.name, product.price)` */
fun row(id: Any, vararg cells: Any?) = TableRow(id.toString(), cells.toList())

class TableActionDefinition(
    val id: String,
    val label: String,
    val confirm: String?,
    /** True: a button on every row (gets its id); false: one button for the whole page. */
    val perRow: Boolean,
    /** Runs the action; return a message to show, or null. Throw (e.g. `require`) to report an error. */
    val run: (ctx: AdminContext, rowId: String?) -> String?,
)

sealed class AdminPageDefinition(val id: String, val title: String)

class TablePageDefinition(
    id: String,
    title: String,
    val description: String?,
    val columns: List<String>,
    val pageSize: Int,
    val rows: (AdminContext) -> List<TableRow>,
    val actions: List<TableActionDefinition>,
) : AdminPageDefinition(id, title)

class ScriptPageDefinition(id: String, title: String, val resource: String) : AdminPageDefinition(id, title)

class LinkPageDefinition(id: String, title: String, val href: String) : AdminPageDefinition(id, title)

/** The account page (/account/): every user signs in there to manage API tokens, devices and their password. */
@SynckitDsl
class AccountUiBuilder internal constructor() {
    /** Whether /account/ is served; ACCOUNT_UI=true|false overrides it. */
    var enabled: Boolean = true
}

class AdminUiDefinition(
    /** The app's default; the ADMIN_UI environment variable overrides it. */
    val enabled: Boolean,
    val title: String?,
    val pages: List<AdminPageDefinition>,
)

private val PAGE_ID = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

@SynckitDsl
class TablePageBuilder internal constructor(private val id: String, private val title: String) {
    var description: String? = null
    var pageSize: Int = 50
    private var columns: List<String> = emptyList()
    private var rows: ((AdminContext) -> List<TableRow>)? = null
    private val actions = mutableListOf<TableActionDefinition>()

    fun columns(vararg names: String) { columns = names.toList() }

    /** Returns every row; the core filters them by the search text and pages them. */
    fun rows(block: (AdminContext) -> List<TableRow>) { rows = block }

    /** A button on each row; the lambda gets the row's id. */
    fun action(id: String, label: String, confirm: String? = null, run: (ctx: AdminContext, rowId: String) -> String?) {
        require(PAGE_ID.matches(id)) { "Bad action id: $id" }
        actions += TableActionDefinition(id, label, confirm, perRow = true) { ctx, rowId -> run(ctx, rowId ?: throw ValidationException("Missing row")) }
    }

    /** One button for the whole page (e.g. "Rebuild index"). */
    fun pageAction(id: String, label: String, confirm: String? = null, run: (ctx: AdminContext) -> String?) {
        require(PAGE_ID.matches(id)) { "Bad action id: $id" }
        actions += TableActionDefinition(id, label, confirm, perRow = false) { ctx, _ -> run(ctx) }
    }

    internal fun build(): TablePageDefinition {
        require(columns.isNotEmpty()) { "Table page $id needs columns(...)" }
        require(pageSize in 1..500) { "pageSize must be 1..500" }
        return TablePageDefinition(id, title, description, columns, pageSize, rows ?: error("Table page $id needs rows { }"), actions.toList())
    }
}

@SynckitDsl
class AdminUiBuilder internal constructor() {
    /** Whether the admin UI is served; ADMIN_UI=true|false overrides it. */
    var enabled: Boolean = true
    /** Header text, e.g. "PriceTracker admin". */
    var title: String? = null
    private val pages = linkedMapOf<String, AdminPageDefinition>()

    /** A page rendered by the core UI from rows computed in Kotlin: no frontend code. */
    fun tablePage(id: String, title: String, block: TablePageBuilder.() -> Unit) =
        add(TablePageBuilder(id, title).apply(block).build())

    /**
     * A page drawn by an ES module from the app's classpath ([resource], e.g. "admin/vehicles.js") that
     * exports `default function render(el, api)`. `api.get/post/patch/delete(path)` call the JSON API
     * (paths under /api) with the admin's session.
     */
    fun scriptPage(id: String, title: String, resource: String) {
        require(resource.endsWith(".js") && ".." !in resource) { "Script pages are .js classpath resources" }
        add(ScriptPageDefinition(id, title, resource.trimStart('/')))
    }

    /** A link in the menu, e.g. to an app route or an external dashboard. */
    fun link(title: String, href: String) = add(LinkPageDefinition("link-${pages.size}", title, href))

    private fun add(p: AdminPageDefinition) {
        require(PAGE_ID.matches(p.id)) { "Bad page id: ${p.id}" }
        require(p.id !in pages) { "Admin page ${p.id} declared twice" }
        pages[p.id] = p
    }

    internal fun build() = AdminUiDefinition(enabled, title, pages.values.toList())
}

/** Routes registered with `adminRoutes { }`: mounted at /api/admin/app, admins only. */
typealias AdminRoutes = Route.() -> Unit

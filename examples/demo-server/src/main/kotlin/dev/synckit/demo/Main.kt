package dev.synckit.demo

import dev.synckit.server.db.exec
import dev.synckit.server.db.query
import dev.synckit.server.dsl.row
import dev.synckit.server.db.queryOne
import dev.synckit.server.http.synckit
import dev.synckit.server.http.syncUser
import dev.synckit.server.syncServer
import io.ktor.server.auth.authenticate
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.hours

@Serializable
data class NoteStats(val notes: Long)

@Serializable
data class NotebookInfo(val id: String, val name: String, val space: String, val sharing: String, val owner: String, val members: Int, val notes: Long)

private fun formatTime(ms: Long): String =
    java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm"))

/** Recomputes one user's note count in the app table. */
private fun recount(db: dev.synckit.server.db.Db, userId: String): Long = db.tx { c ->
    val live = c.queryOne(
        """SELECT COUNT(*) FROM records r JOIN spaces s ON s.id = r.space_id
           WHERE r.type = 'note' AND NOT r.deleted AND s.owner_id = ?""",
        userId,
    ) { it.getLong(1) } ?: 0
    c.exec("INSERT INTO demo_note_counts (user_id, notes) VALUES (?, ?) ON CONFLICT (user_id) DO UPDATE SET notes = EXCLUDED.notes", userId, live)
    live
}

/**
 * Demo app: notebooks that can be shared, notes inside them (with photo/PDF attachments), and an
 * app-owned table + route to show the extension points. Also the target of the conformance suite.
 */
fun main(args: Array<String>) = syncServer(args) {
    app(id = "demo", schemaVersion = 2)

    entity("notebook") {
        shareable()
        validate { require(it.string("name").isNotBlank()) { "name must not be blank" } }
    }
    entity("note") {
        shareable()
        validate { it.string("title") }
        mergeField<Boolean>("pinned") { current, incoming -> current || incoming }
    }
    entity("log_entry") { immutable() }

    // Schema 1 called the note title "name".
    upcaster(from = 1) { rec -> if (rec.type == "note") rec.rename("name", "title") }

    attachments {
        maxSizeMb = 25
        allowedTypes("image/*", "application/pdf")
    }

    // An app table the server queries itself: notes per user.
    migrations("db/demo")
    hooks {
        afterWrite("note") { rec ->
            val owner = connection.queryOne("SELECT owner_id FROM spaces WHERE id = ?", rec.spaceId) { it.getString(1) }
                ?: return@afterWrite
            val live = connection.queryOne(
                """SELECT COUNT(*) FROM records r JOIN spaces s ON s.id = r.space_id
                   WHERE r.type = 'note' AND NOT r.deleted AND s.owner_id = ?""",
                owner,
            ) { it.getLong(1) } ?: 0
            connection.exec(
                """INSERT INTO demo_note_counts (user_id, notes) VALUES (?, ?)
                   ON CONFLICT (user_id) DO UPDATE SET notes = EXCLUDED.notes""",
                owner, live,
            )
        }
    }

    // A scheduled job: rebuild the whole notes-per-user table every hour, in case a hook missed a write
    // (records deleted with a space, for example). Admins see it, and can run it, on the dashboard.
    jobs {
        every("recount-notes", 1.hours) { job ->
            val c = job.scope.connection
            c.exec("DELETE FROM demo_note_counts")
            c.exec(
                """INSERT INTO demo_note_counts (user_id, notes)
                   SELECT s.owner_id, COUNT(*) FROM records r JOIN spaces s ON s.id = r.space_id
                   WHERE r.type = 'note' AND NOT r.deleted GROUP BY s.owner_id""",
            )
        }
    }

    // Admin UI: two pages for this app's domain, next to synckit's own.
    // The web pages' name, logo and favicon (admin, account, GET /api/branding). synckit's version line stays.
    branding {
        name = "Demo notes"
        version = "1.0"
        logo = "branding/demo-logo.svg"
        favicon = "branding/demo-logo.svg"
    }

    adminUi {
        title = "Demo admin"
        tablePage(id = "note-counts", title = "Notes per user") {
            description = "From the app table demo_note_counts, kept current by an afterWrite hook."
            columns("User", "Notes", "Last note")
            rows { ctx ->
                ctx.db.read { c ->
                    c.query(
                        """SELECT u.id, u.username, COALESCE(n.notes, 0),
                                  (SELECT MAX(r.updated_at) FROM records r JOIN spaces s ON s.id = r.space_id
                                   WHERE r.type = 'note' AND NOT r.deleted AND s.owner_id = u.id)
                           FROM users u LEFT JOIN demo_note_counts n ON n.user_id = u.id ORDER BY 3 DESC, u.username""",
                    ) { row(it.getString(1), it.getString(2), it.getLong(3), it.getLong(4).takeIf { v -> v > 0 }?.let(::formatTime) ?: "never") }
                }
            }
            action("recount", label = "Recount") { ctx, userId -> "${recount(ctx.db, userId)} notes" }
            pageAction("recount-all", label = "Recount all", confirm = "Recount the notes of every user?") { ctx ->
                val ids = ctx.db.read { c -> c.query("SELECT id FROM users") { it.getString(1) } }
                ids.forEach { recount(ctx.db, it) }
                "Recounted ${ids.size} users"
            }
        }
        scriptPage(id = "notebooks", title = "Notebooks", resource = "admin/notebooks.js")
        link(title = "Stats API", href = "/stats/notes")
    }

    // JSON for the Notebooks page: GET /api/admin/app/notebooks (admins only).
    adminRoutes {
        get("notebooks") {
            val list = call.synckit.db.read { c ->
                c.query(
                    """SELECT r.id, r.payload ->> 'name', s.name, s.kind, s.feed_visibility, o.username,
                              (SELECT COUNT(*) FROM space_members m WHERE m.space_id = s.id),
                              (SELECT COUNT(*) FROM records n WHERE n.type = 'note' AND NOT n.deleted AND n.payload ->> 'notebook_id' = r.id)
                       FROM records r JOIN spaces s ON s.id = r.space_id JOIN users o ON o.id = s.owner_id
                       WHERE r.type = 'notebook' AND NOT r.deleted ORDER BY r.server_seq DESC LIMIT 500""",
                ) {
                    NotebookInfo(
                        id = it.getString(1), name = it.getString(2) ?: "(unnamed)", space = it.getString(3),
                        sharing = when {
                            it.getString(5) == "public" -> "public feed"
                            it.getString(5) == "members" -> "members feed"
                            it.getString(4) == "shared" -> "shared"
                            else -> "personal"
                        },
                        owner = it.getString(6), members = it.getInt(7), notes = it.getLong(8),
                    )
                }
            }
            call.respond(list)
        }
    }

    routes {
        authenticate {
            get("/stats/notes") {
                val user = call.syncUser()
                val n = call.synckit.db.read { c ->
                    c.queryOne("SELECT notes FROM demo_note_counts WHERE user_id = ?", user.userId) { it.getLong(1) }
                } ?: 0
                call.respond(NoteStats(n))
            }
        }
    }
}

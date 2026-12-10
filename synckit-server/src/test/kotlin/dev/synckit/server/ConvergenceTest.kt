package dev.synckit.server

import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SyncRecord
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A device that follows the client contract with an in-memory store and outbox, to prove that devices
 * converge after offline edits, deletes and conflicts (phase 2's "done when").
 */
class SimDevice(val client: Client) {
    data class Local(val spaceId: String, val fields: Map<String, JsonElement>, val serverSeq: Long)
    data class Pending(val spaceId: String, val fields: Map<String, JsonElement>, val baseSeq: Long, val deleted: Boolean)

    val store = mutableMapOf<Pair<String, String>, Local>()
    private val outbox = mutableMapOf<Pair<String, String>, Pending>()
    private val knownSpaces = mutableSetOf<String>()
    private var cursor = 0L

    fun edit(type: String, id: String, vararg fields: Pair<String, Any>, space: String? = null) {
        val key = type to id
        val values = fields.associate { (k, v) -> k to json(v) }
        val old = store[key]
        val space = space ?: old?.spaceId ?: outbox[key]?.spaceId ?: client.personal
        store[key] = Local(space, (old?.fields ?: emptyMap()) + values, old?.serverSeq ?: 0)
        val prev = outbox[key]
        outbox[key] = Pending(space, (prev?.fields ?: emptyMap()) + values, prev?.baseSeq ?: old?.serverSeq ?: 0, false)
    }

    fun delete(type: String, id: String) {
        val key = type to id
        val old = store.remove(key) ?: return
        outbox[key] = Pending(old.spaceId, emptyMap(), outbox[key]?.baseSeq ?: old.serverSeq, true)
    }

    suspend fun sync() {
        // 1. (no blobs here) 2. push the outbox
        val batch = outbox.toMap()
        if (batch.isNotEmpty()) {
            val res = client.push(*batch.map { (k, p) ->
                Change(k.first, k.second, p.spaceId, p.baseSeq, JsonObject(p.fields), p.deleted)
            }.toTypedArray())
            res.accepted.forEach { a ->
                val key = a.type to a.id
                // Only the outbox is cleared: the pull below brings the stored (possibly merged) version.
                if (outbox[key] == batch[key]) outbox.remove(key)
            }
            res.rejected.forEach { r ->
                val key = r.type to r.id
                outbox.remove(key)
                val cur = r.current
                if (cur == null || cur.deleted) store.remove(key) else store[key] = Local(cur.spaceId, cur.fields, cur.serverSeq)
            }
        }
        // 3. spaces: backfill new ones, drop lost ones
        val spaces = client.spaces().spaces.map { it.id }.toSet()
        (knownSpaces - spaces).forEach { gone -> store.entries.removeIf { it.value.spaceId == gone } }
        (spaces - knownSpaces).forEach { new -> if (cursor > 0) pullLoop(0, new) }
        knownSpaces.clear(); knownSpaces += spaces
        // 4. pull from the cursor
        cursor = pullLoop(cursor, null)
    }

    private suspend fun pullLoop(from: Long, space: String?): Long {
        var c = from
        while (true) {
            val page = client.pull(since = c, space = space)
            page.records.sortedBy { it.serverSeq }.forEach(::apply)
            c = page.next
            if (!page.hasMore) return if (space == null) c else from
        }
    }

    private fun apply(r: SyncRecord) {
        val key = r.type to r.id
        val local = store[key]
        if (local != null && local.serverSeq >= r.serverSeq) return // already have this or newer
        if (r.deleted) {
            // A tombstone in another space than the live copy is a move, not a delete.
            if (local == null || local.spaceId == r.spaceId) store.remove(key)
            return
        }
        // Pending local edits stay on top of the server copy until they are pushed.
        val pending = outbox[key]?.takeIf { !it.deleted }?.fields ?: emptyMap()
        store[key] = Local(r.spaceId, r.fields + pending, r.serverSeq)
    }

    fun view(): Map<Pair<String, String>, Map<String, JsonElement>> = store.mapValues { it.value.fields }

    private fun json(v: Any): JsonElement = when (v) {
        is String -> JsonPrimitive(v)
        is Number -> JsonPrimitive(v)
        is Boolean -> JsonPrimitive(v)
        else -> error("unsupported")
    }
}

class ConvergenceTest {
    private suspend fun ServerHarness.serverView(c: Client) =
        c.pullAll().sortedBy { it.serverSeq }.associateBy { it.type to it.id }.filterValues { !it.deleted }.mapValues { it.value.fields as Map<String, JsonElement> }

    @Test
    fun `two devices converge after offline edits, deletes and conflicts`() = withServer {
        val phone = SimDevice(register("alice", device = "phone"))
        val tablet = SimDevice(login("alice", device = "tablet"))

        phone.edit("product", "p1", "name" to "Milk", "price" to 100)
        phone.edit("product", "p2", "name" to "Bread", "price" to 250)
        phone.edit("note", "n1", "text" to "buy stuff")
        phone.edit("item", "i1", "name" to "Eggs", "checked" to false)
        phone.sync()
        tablet.sync()
        assertEquals(phone.view(), tablet.view())

        // Offline on both devices:
        phone.edit("product", "p1", "price" to 120)          // different fields of p1
        tablet.edit("product", "p1", "name" to "Oat milk")
        phone.edit("product", "p2", "price" to 260)          // same field of p2: last push wins
        tablet.edit("product", "p2", "price" to 199)
        phone.delete("note", "n1")                            // delete vs edit
        tablet.edit("note", "n1", "text" to "edited")
        phone.edit("item", "i1", "checked" to true)          // custom merge: true wins
        tablet.edit("item", "i1", "checked" to false, "name" to "12 eggs")
        phone.edit("note", "n2", "text" to "from phone")     // new records on both
        tablet.edit("note", "n3", "text" to "from tablet")
        tablet.delete("product", "p2")
        tablet.edit("product", "p2", "name" to "Bread", "price" to 199) // re-created? no: same id after delete is an edit

        phone.sync()
        tablet.sync()
        phone.sync()

        val server = serverView(phone.client)
        assertEquals(server, phone.view())
        assertEquals(server, tablet.view())

        assertEquals(JsonPrimitive("Oat milk"), server["product" to "p1"]!!["name"])
        assertEquals(JsonPrimitive(120), server["product" to "p1"]!!["price"])
        assertEquals(JsonPrimitive(true), server["item" to "i1"]!!["checked"])
        assertEquals(JsonPrimitive("12 eggs"), server["item" to "i1"]!!["name"])
        assertTrue(("note" to "n1") !in server, "the delete reached the server first and wins over the stale edit")
        assertTrue(("note" to "n2") in server && ("note" to "n3") in server)
    }

    @Test
    fun `two users converge on a shared list edited offline`() = withServer {
        val alice = SimDevice(register("alice"))
        val bobClient = register("bob")
        val bob = SimDevice(bobClient)
        val list = alice.client.ok<Space>(HttpMethod.Post, "/spaces", CreateSpaceRequest("Groceries"))
        alice.client.ok<dev.synckit.protocol.model.Member>(HttpMethod.Post, "/spaces/${list.id}/members", AddMemberRequest("bob", Role.EDITOR))
        alice.edit("item", "a", "name" to "Apples", "checked" to false, space = list.id)
        alice.edit("item", "b", "name" to "Bananas", "checked" to false, space = list.id)
        bob.sync() // Bob syncs before Alice pushes: his cursor starts at 0
        alice.sync()
        bob.sync()
        assertEquals(alice.view(), bob.view())

        alice.edit("item", "a", "checked" to true)
        bob.edit("item", "a", "name" to "Green apples")
        bob.edit("item", "b", "checked" to true)
        alice.delete("item", "b")
        bob.edit("item", "c", "name" to "Cherries", "checked" to false, space = list.id)
        bob.sync()
        alice.sync()
        bob.sync()

        val server = serverView(alice.client)
        assertEquals(server, alice.view())
        assertEquals(server, bob.view())
        assertEquals(JsonPrimitive("Green apples"), server["item" to "a"]!!["name"])
        assertEquals(JsonPrimitive(true), server["item" to "a"]!!["checked"])
        assertTrue(("item" to "c") in server)
    }
}

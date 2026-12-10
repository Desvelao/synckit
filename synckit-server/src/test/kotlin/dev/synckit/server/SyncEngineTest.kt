package dev.synckit.server

import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.PushRequest
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncEngineTest {
    private fun fields(vararg pairs: Pair<String, Any?>) = buildJsonObject {
        pairs.forEach { (k, v) ->
            when (v) {
                null -> put(k, kotlinx.serialization.json.JsonNull)
                is String -> put(k, v)
                is Number -> put(k, v)
                is Boolean -> put(k, v)
                else -> error("unsupported")
            }
        }
    }

    @Test
    fun `push then pull returns the record with a server seq`() = withServer {
        val a = register("alice")
        val res = a.push(a.change("product", "p1", fields("name" to "Milk", "price" to 129)))
        assertTrue(res.rejected.isEmpty(), res.toString())
        val seq = res.accepted.single().serverSeq
        val pulled = a.pull()
        val rec = pulled.records.single()
        assertEquals(seq, rec.serverSeq)
        assertEquals(JsonPrimitive("Milk"), rec.fields["name"])
        assertEquals("alice", rec.updatedBy)
        assertEquals(seq, pulled.next)
        assertFalse(pulled.hasMore)
        assertTrue(a.pull(since = pulled.next).records.isEmpty())
    }

    @Test
    fun `edits of different fields on two devices both survive`() = withServer {
        val phone = register("alice")
        val tablet = login("alice")
        val seq = phone.push(phone.change("product", "p1", fields("name" to "Milk", "price" to 100))).accepted.single().serverSeq
        // Both edit offline from the same base.
        phone.push(phone.change("product", "p1", fields("price" to 120), baseSeq = seq))
        val r = tablet.push(tablet.change("product", "p1", fields("name" to "Oat milk"), baseSeq = seq))
        assertTrue(r.accepted.single().merged, "the tablet has not seen the new price yet")
        val rec = tablet.pull().records.single()
        assertEquals(JsonPrimitive("Oat milk"), rec.fields["name"])
        assertEquals(JsonPrimitive(120), rec.fields["price"])
    }

    @Test
    fun `the same field changed twice keeps the last write`() = withServer {
        val phone = register("alice")
        val tablet = login("alice")
        val seq = phone.push(phone.change("product", "p1", fields("name" to "Milk", "price" to 100))).accepted.single().serverSeq
        phone.push(phone.change("product", "p1", fields("price" to 120), baseSeq = seq))
        tablet.push(tablet.change("product", "p1", fields("price" to 90), baseSeq = seq))
        assertEquals(JsonPrimitive(90), phone.pull().records.single().fields["price"])
    }

    @Test
    fun `custom field merges resolve conflicts`() = withServer {
        val phone = register("alice")
        val tablet = login("alice")
        val seq = phone.push(phone.change("item", "i1", fields("name" to "Eggs", "checked" to false))).accepted.single().serverSeq
        phone.push(phone.change("item", "i1", fields("checked" to true), baseSeq = seq))
        val r = tablet.push(tablet.change("item", "i1", fields("checked" to false, "name" to "6 eggs"), baseSeq = seq))
        assertTrue(r.accepted.single().merged, "the client's value lost, so it must pull")
        val rec = tablet.pull().records.single()
        assertEquals(JsonPrimitive(true), rec.fields["checked"]) // true wins
        assertEquals(JsonPrimitive("6 eggs"), rec.fields["name"])

        // Odometer: the highest value wins whatever arrives last.
        val o = phone.push(phone.change("odometer", "o1", fields("km" to 1000))).accepted.single().serverSeq
        phone.push(phone.change("odometer", "o1", fields("km" to 1500), baseSeq = o))
        tablet.push(tablet.change("odometer", "o1", fields("km" to 1200), baseSeq = o))
        assertEquals(JsonPrimitive(1500), phone.pull().records.single { it.type == "odometer" }.fields["km"])
    }

    @Test
    fun `no conflict when the client saw the latest version`() = withServer {
        val phone = register("alice")
        val s1 = phone.push(phone.change("item", "i1", fields("checked" to true))).accepted.single().serverSeq
        // The client saw s1 and unchecks: not a conflict, so the custom merge must not run.
        phone.push(phone.change("item", "i1", fields("checked" to false), baseSeq = s1))
        assertEquals(JsonPrimitive(false), phone.pull().records.single().fields["checked"])
    }

    @Test
    fun `deletes become tombstones that other devices pull`() = withServer {
        val phone = register("alice")
        val tablet = login("alice")
        val seq = phone.push(phone.change("note", "n1", fields("text" to "hi"))).accepted.single().serverSeq
        val cursor = tablet.pull().next
        phone.push(phone.change("note", "n1", baseSeq = seq, deleted = true))
        val rec = tablet.pull(since = cursor).records.single()
        assertTrue(rec.deleted)
        assertTrue(rec.fields.isEmpty())
        // Deleting again, or deleting something the server never saw, is harmless.
        assertTrue(phone.push(phone.change("note", "n1", deleted = true)).rejected.isEmpty())
        assertEquals(0, phone.push(phone.change("note", "never-synced", deleted = true)).accepted.single().serverSeq)
    }

    @Test
    fun `an edit of a record deleted elsewhere is rejected with the tombstone`() = withServer {
        val phone = register("alice")
        val tablet = login("alice")
        val seq = phone.push(phone.change("note", "n1", fields("text" to "hi"))).accepted.single().serverSeq
        phone.push(phone.change("note", "n1", baseSeq = seq, deleted = true))
        val r = tablet.push(tablet.change("note", "n1", fields("text" to "edited offline"), baseSeq = seq))
        val reject = r.rejected.single()
        assertEquals(ErrorCode.CONFLICT, reject.code)
        assertTrue(reject.current!!.deleted)
    }

    @Test
    fun `validation failures are rejected per record`() = withServer {
        val a = register("alice")
        val r = a.push(
            a.change("product", "ok", fields("name" to "Bread")),
            a.change("product", "bad", fields("name" to " ")),
            a.change("product", "missing", fields("price" to 1)),
            a.change("unknown_type", "x", fields("a" to 1)),
        )
        assertEquals(listOf("ok"), r.accepted.map { it.id })
        assertEquals(
            mapOf("bad" to ErrorCode.VALIDATION_FAILED, "missing" to ErrorCode.VALIDATION_FAILED, "x" to ErrorCode.UNKNOWN_TYPE),
            r.rejected.associate { it.id to it.code },
        )
        // An invalid edit returns the server copy so the client can restore it.
        val seq = r.accepted.single().serverSeq
        val bad = a.push(a.change("product", "ok", fields("name" to ""), baseSeq = seq)).rejected.single()
        assertEquals(JsonPrimitive("Bread"), bad.current!!.fields["name"])
    }

    @Test
    fun `immutable records cannot change`() = withServer {
        val a = register("alice")
        val seq = a.push(a.change("price", "pr1", fields("cents" to 199))).accepted.single().serverSeq
        // Re-pushing the same create (lost response) is fine.
        assertEquals(seq, a.push(a.change("price", "pr1", fields("cents" to 199))).accepted.single().serverSeq)
        assertEquals(ErrorCode.IMMUTABLE, a.push(a.change("price", "pr1", fields("cents" to 1), baseSeq = seq)).rejected.single().code)
        assertEquals(ErrorCode.IMMUTABLE, a.push(a.change("price", "pr1", baseSeq = seq, deleted = true)).rejected.single().code)
    }

    @Test
    fun `re-pushing an applied change does not create a new version`() = withServer {
        val a = register("alice")
        val s1 = a.push(a.change("note", "n1", fields("text" to "a"))).accepted.single().serverSeq
        val s2 = a.push(a.change("note", "n1", fields("text" to "b"), baseSeq = s1)).accepted.single().serverSeq
        // The response was lost; the client retries the same change with its old base.
        assertEquals(s2, a.push(a.change("note", "n1", fields("text" to "b"), baseSeq = s1)).accepted.single().serverSeq)
        assertEquals(1, a.pull(since = s1).records.size)
    }

    @Test
    fun `old app schemas are upcast`() = withServer {
        val a = register("alice")
        a.schema = 1
        a.push(a.change("note", "n1", fields("qty" to 3)))
        val rec = a.pull().records.single()
        assertEquals(JsonPrimitive(3), rec.fields["quantity"])
        assertNull(rec.fields["qty"])
    }

    @Test
    fun `pull pages with has_more`() = withServer {
        val a = register("alice")
        a.push(*(1..25).map { a.change("note", "n$it", fields("i" to it)) }.toTypedArray())
        val first = a.pull(limit = 10)
        assertEquals(10, first.records.size)
        assertTrue(first.hasMore)
        assertEquals(25, a.pullAll().size)
        val seqs = a.pullAll().map { it.serverSeq }
        assertEquals(seqs.sorted(), seqs)
    }

    @Test
    fun `users never see each other's personal records`() = withServer {
        val a = register("alice")
        val b = register("bob")
        a.push(a.change("note", "secret", fields("text" to "x")))
        assertTrue(b.pull().records.isEmpty())
        // Bob cannot write into Alice's space, nor take over her record id.
        assertEquals(ErrorCode.FORBIDDEN, b.push(b.change("note", "x", space = a.personal)).rejected.single().code)
        val r = b.push(b.change("note", "secret", fields("text" to "mine")))
        assertEquals(ErrorCode.FORBIDDEN, r.rejected.single().code)
        assertNull(r.rejected.single().current, "no leak of Alice's copy")
    }

    @Test
    fun `old cursors must resync after tombstones are purged`() = withServer {
        val a = register("alice")
        val seq = a.push(a.change("note", "n1", fields("text" to "x"))).accepted.single().serverSeq
        a.push(a.change("note", "n1", baseSeq = seq, deleted = true))
        a.push(a.change("note", "n2", fields("text" to "y")))
        clock.advanceDays(91)
        assertEquals(1, kit.records.purgeTombstones(90L * 24 * 3_600_000))
        val later = login("alice") // the old access token has expired meanwhile
        assertEquals(ErrorCode.RESYNC_REQUIRED, later.expectError(HttpMethod.Get, "/sync/pull?since=$seq", status = HttpStatusCode.Gone).code)
        assertEquals(listOf("n2"), later.pullAll(0).map { it.id })
    }

    @Test
    fun `oversized pushes are refused`() = withServer {
        val a = register("alice")
        val changes = (1..501).map { a.change("note", "n$it") }
        a.expectError(HttpMethod.Post, "/sync/push", PushRequest(changes), HttpStatusCode.PayloadTooLarge)
        val big = Change("note", "big", a.personal, 0, buildJsonObject { put("text", "x".repeat(5 * 1024 * 1024)) })
        a.expectError(HttpMethod.Post, "/sync/push", PushRequest(listOf(big)), HttpStatusCode.PayloadTooLarge)
    }
}

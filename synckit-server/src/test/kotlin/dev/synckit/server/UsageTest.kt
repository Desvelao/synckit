package dev.synckit.server

import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.AdminStats
import dev.synckit.protocol.model.AdminUserList
import dev.synckit.protocol.model.AttachmentRef
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.PushRequest
import dev.synckit.protocol.model.PushResponse
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.StorageUsage
import dev.synckit.protocol.model.UploadStatus
import dev.synckit.server.db.exec
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UsageTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private suspend fun Client.upload(bytes: ByteArray): String {
        val h = sha(bytes)
        val res = call(HttpMethod.Put, "/blobs/$h") { contentType(ContentType.Image.JPEG); setBody(bytes) }
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        assertTrue(SynckitJson.decodeFromString(UploadStatus.serializer(), res.bodyAsText()).complete)
        return h
    }

    private suspend fun Client.usage(): StorageUsage = ok(HttpMethod.Get, "/me/usage")

    /** A push from a client that keeps QUOTA_EXCEEDED rejections (synckit-android does). */
    private suspend fun Client.pushQ(vararg changes: Change): PushResponse =
        ok(HttpMethod.Post, "/sync/push", PushRequest(changes.toList(), retriesQuotaRejections = true))

    private fun Client.note(id: String, chars: Int, space: String = personal, baseSeq: Long = 0, files: List<AttachmentRef>? = null) =
        Change(type = "note", id = id, spaceId = space, baseSeq = baseSeq, fields = buildJsonObject { put("text", "x".repeat(chars)) }, attachments = files)

    private fun ServerHarness.setQuota(user: Client, bytes: Long) =
        kit.db.tx { c -> c.exec("UPDATE users SET quota_bytes = ? WHERE id = ?", bytes, user.userId) }

    private suspend fun Client.household(name: String, member: String, role: Role = Role.EDITOR): Space {
        val space = ok<Space>(HttpMethod.Post, "/spaces", CreateSpaceRequest(name))
        ok<Member>(HttpMethod.Post, "/spaces/${space.id}/members", AddMemberRequest(member, role))
        return space
    }

    @Test
    fun `records and files of a household count against its owner`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val home = alice.household("Home", "bob")
        assertEquals(0L, alice.usage().usedBytes)

        val file = bob.upload(Random.nextBytes(5000))
        assertEquals(5000L, bob.usage().fileBytes) // uploaded, not attached yet: the uploader's
        val r = bob.push(bob.note("n1", 2000, space = home.id, files = listOf(AttachmentRef(file, "photo"))))
        assertTrue(r.rejected.isEmpty(), r.toString())

        val a = alice.usage()
        assertEquals(1L, a.recordCount)
        assertTrue(a.recordBytes in 2000L..2200L, a.toString())
        assertEquals(1L, a.fileCount)
        assertEquals(5000L, a.fileBytes)
        assertEquals(a.recordBytes + a.fileBytes, a.usedBytes)
        assertEquals(1024L * 1024 * 1024, a.quotaBytes)
        assertEquals(0L, bob.usage().usedBytes)

        // A delete frees the record and the file (tombstones are not counted).
        bob.push(bob.note("n1", 0, space = home.id, baseSeq = r.accepted.single().serverSeq).copy(deleted = true))
        assertEquals(0L, alice.usage().usedBytes)
    }

    @Test
    fun `a file attached by two owners counts for both`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val bytes = Random.nextBytes(3000)
        val file = alice.upload(bytes)
        bob.upload(bytes) // already stored: skipped, nothing charged
        assertEquals(3000L, alice.usage().fileBytes)
        assertEquals(0L, bob.usage().fileBytes)
        alice.push(alice.note("a1", 10, files = listOf(AttachmentRef(file, "photo"))))
        bob.push(bob.note("b1", 10, files = listOf(AttachmentRef(file, "photo"))))
        alice.push(alice.note("a2", 10, files = listOf(AttachmentRef(file, "copy"))))
        assertEquals(3000L, alice.usage().fileBytes) // counted once per owner
        assertEquals(1L, alice.usage().fileCount)
        assertEquals(3000L, bob.usage().fileBytes)
    }

    @Test
    fun `pushes over the quota are refused while deletes and shrinking edits pass`() = withServer {
        val alice = register("alice")
        setQuota(alice, 3000)
        val first = alice.pushQ(alice.note("n1", 1500))
        assertTrue(first.rejected.isEmpty(), first.toString())

        // n2 does not fit while n1 exists; the delete of n1 in the same batch still goes through.
        val n1Seq = first.accepted.single().serverSeq
        val res = alice.pushQ(alice.note("n2", 2000), alice.note("n1", 0, baseSeq = n1Seq).copy(deleted = true))
        assertEquals(ErrorCode.QUOTA_EXCEEDED, res.rejected.single().code)
        assertEquals("n2", res.rejected.single().id)
        assertEquals(listOf("n1"), res.accepted.map { it.id })

        // Space is free now: the retry is accepted.
        val retry = alice.pushQ(alice.note("n2", 2000))
        assertTrue(retry.rejected.isEmpty(), retry.toString())

        // Over a lowered quota: growing is refused, shrinking is not.
        setQuota(alice, 100)
        val seq = retry.accepted.single().serverSeq
        assertEquals(ErrorCode.QUOTA_EXCEEDED, alice.pushQ(alice.note("n2", 2500, baseSeq = seq)).rejected.single().code)
        val shrink = alice.pushQ(alice.note("n2", 500, baseSeq = seq))
        assertTrue(shrink.rejected.isEmpty(), shrink.toString())
        assertTrue(alice.usage().recordBytes < 1000)
    }

    @Test
    fun `clients that do not retry quota rejections are not refused`() = withServer {
        val alice = register("alice")
        setQuota(alice, 100)
        val res = alice.push(alice.note("n1", 2000))
        assertTrue(res.rejected.isEmpty(), res.toString())
        assertTrue(alice.usage().usedBytes > alice.usage().quotaBytes)
    }

    @Test
    fun `moving a record into a household needs room in its owner's quota`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val home = alice.household("Home", "bob")
        val seq = bob.pushQ(bob.note("n1", 2000)).accepted.single().serverSeq
        assertTrue(bob.usage().recordBytes >= 2000)

        setQuota(alice, 500)
        val refused = bob.pushQ(bob.note("n1", 2000, space = home.id, baseSeq = seq)).rejected.single()
        assertEquals(ErrorCode.QUOTA_EXCEEDED, refused.code)
        assertTrue("owner" in refused.message, refused.message)

        setQuota(alice, 1024L * 1024)
        val moved = bob.pushQ(bob.note("n1", 2000, space = home.id, baseSeq = seq))
        assertTrue(moved.rejected.isEmpty(), moved.toString())
        assertEquals(0L, bob.usage().recordBytes)
        assertTrue(alice.usage().recordBytes >= 2000)
    }

    @Test
    fun `records written by hooks count against the change that caused them`() = withServer(
        app = testApp {
            hooks {
                afterWrite("note") { rec ->
                    if (rec.deleted) delete("item", "copy-${rec.id}") else upsert("item", "copy-${rec.id}", rec.spaceId, rec.fields)
                }
            }
        },
    ) {
        val alice = register("alice")
        setQuota(alice, 3000) // one 2000-byte note fits, its copy does not
        val res = alice.pushQ(alice.note("n1", 2000))
        assertEquals(ErrorCode.QUOTA_EXCEEDED, res.rejected.single().code)
        assertEquals(0L, alice.usage().recordCount) // the copy was rolled back with the note
        assertTrue(alice.pushQ(alice.note("n1", 1000)).rejected.isEmpty())
        assertEquals(2L, alice.usage().recordCount)
    }

    @Test
    fun `uploads count records too`() = withServer {
        val alice = register("alice")
        setQuota(alice, 3000)
        alice.push(alice.note("n1", 2000))
        val bytes = Random.nextBytes(1500)
        val res = alice.call(HttpMethod.Put, "/blobs/${sha(bytes)}") { contentType(ContentType.Image.JPEG); setBody(bytes) }
        assertEquals(HttpStatusCode.InsufficientStorage, res.status)
        assertTrue(ErrorCode.QUOTA_EXCEEDED.value in res.bodyAsText())
    }

    @Test
    fun `admins see the breakdown per user and the server's record bytes`() = withServer {
        val admin = register("admin")
        val bob = register("bob")
        bob.push(bob.note("n1", 2000))
        bob.push(bob.note("n2", 10, files = listOf(AttachmentRef(bob.upload(Random.nextBytes(4000)), "photo"))))
        val row = admin.ok<AdminUserList>(HttpMethod.Get, "/admin/users").users.single { it.username == "bob" }
        assertEquals(4000L, row.fileBytes)
        assertTrue(row.recordBytes!! >= 2010)
        assertEquals(row.recordBytes!! + row.fileBytes!!, row.storageUsedBytes)
        assertEquals(row.recordBytes, admin.ok<AdminStats>(HttpMethod.Get, "/admin/stats").recordBytes)
    }
}

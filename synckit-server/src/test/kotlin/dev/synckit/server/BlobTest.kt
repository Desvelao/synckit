package dev.synckit.server

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.AdminUpdateUserRequest
import dev.synckit.protocol.model.AttachmentRef
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.UploadStatus
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BlobTest {
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private suspend fun Client.put(hash: String, bytes: ByteArray, range: String? = null, type: ContentType = ContentType.Image.JPEG): HttpResponse =
        call(HttpMethod.Put, "/blobs/$hash") {
            contentType(type)
            range?.let { header(HttpHeaders.ContentRange, it) }
            setBody(bytes)
        }

    private suspend fun Client.upload(bytes: ByteArray, type: ContentType = ContentType.Image.JPEG): String {
        val h = sha(bytes)
        val res = put(h, bytes, type = type)
        assertEquals(HttpStatusCode.OK, res.status, res.bodyAsText())
        assertTrue(SynckitJson.decodeFromString(UploadStatus.serializer(), res.bodyAsText()).complete)
        return h
    }

    private fun Client.attach(type: String, id: String, refs: List<AttachmentRef>, space: String = personal, baseSeq: Long = 0) =
        Change(type = type, id = id, spaceId = space, baseSeq = baseSeq, fields = buildJsonObject { put("name", "x") }, attachments = refs)

    @Test
    fun `upload, check and download a file`() = withServer {
        val a = register("alice")
        val bytes = Random.nextBytes(5000)
        val h = sha(bytes)
        assertEquals(HttpStatusCode.NotFound, a.call(HttpMethod.Head, "/blobs/$h").status)
        a.upload(bytes)
        assertEquals(HttpStatusCode.OK, a.call(HttpMethod.Head, "/blobs/$h").status)
        val get = a.call(HttpMethod.Get, "/blobs/$h")
        assertEquals(HttpStatusCode.OK, get.status)
        assertContentEquals(bytes, get.bodyAsBytes())
        assertEquals("image/jpeg", get.headers[HttpHeaders.ContentType])
        // Uploading the same file again is skipped.
        val again = SynckitJson.decodeFromString(UploadStatus.serializer(), a.put(h, ByteArray(0)).bodyAsText())
        assertTrue(again.complete)
    }

    @Test
    fun `chunked uploads resume at the server's offset`() = withServer {
        val a = register("alice")
        val bytes = Random.nextBytes(300_000)
        val h = sha(bytes)
        val first = a.put(h, bytes.copyOfRange(0, 100_000), "bytes 0-99999/300000")
        assertFalse(SynckitJson.decodeFromString(UploadStatus.serializer(), first.bodyAsText()).complete)
        // The connection dropped; the client asks where to resume.
        val head = a.call(HttpMethod.Head, "/blobs/$h")
        assertEquals("100000", head.headers[Protocol.HEADER_UPLOAD_OFFSET])
        // A chunk at the wrong offset is refused with the right one.
        val wrong = a.put(h, bytes.copyOfRange(200_000, 300_000), "bytes 200000-299999/300000")
        assertEquals(HttpStatusCode.Conflict, wrong.status)
        assertEquals("100000", wrong.headers[Protocol.HEADER_UPLOAD_OFFSET])
        a.put(h, bytes.copyOfRange(100_000, 200_000), "bytes 100000-199999/300000")
        val last = a.put(h, bytes.copyOfRange(200_000, 300_000), "bytes 200000-299999/300000")
        assertTrue(SynckitJson.decodeFromString(UploadStatus.serializer(), last.bodyAsText()).complete)
        assertContentEquals(bytes, a.call(HttpMethod.Get, "/blobs/$h").bodyAsBytes())
    }

    @Test
    fun `content must match its hash and the limits`() = withServer {
        val a = register("alice")
        val bytes = Random.nextBytes(100)
        val bad = a.put(sha(Random.nextBytes(100)), bytes)
        assertEquals(HttpStatusCode.UnprocessableEntity, bad.status)
        assertTrue(ErrorCode.HASH_MISMATCH.value in bad.bodyAsText())
        assertEquals(HttpStatusCode.UnsupportedMediaType, a.put(sha(bytes), bytes, type = ContentType.Text.Html).status)
        val big = Random.nextBytes(1024 * 1024 + 1) // the test app allows 1 MB
        assertEquals(HttpStatusCode.PayloadTooLarge, a.put(sha(big), big).status)
        a.expectError(HttpMethod.Get, "/blobs/not-a-hash", status = HttpStatusCode.BadRequest)
    }

    @Test
    fun `storage quota is enforced per user`() = withServer {
        val admin = register("admin")
        val bob = register("bob")
        admin.ok<dev.synckit.protocol.model.AdminUser>(HttpMethod.Patch, "/admin/users/${bob.userId}", AdminUpdateUserRequest(quotaMb = 1))
        bob.upload(Random.nextBytes(700_000))
        val res = bob.put(sha(Random.nextBytes(1)), Random.nextBytes(400_000))
        assertEquals(HttpStatusCode.InsufficientStorage, res.status)
        assertTrue(ErrorCode.QUOTA_EXCEEDED.value in res.bodyAsText())
    }

    @Test
    fun `files follow the permissions of the records that attach them`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val h = alice.upload(Random.nextBytes(1000))
        bob.expectError(HttpMethod.Get, "/blobs/$h", status = HttpStatusCode.NotFound)

        val list = alice.ok<Space>(HttpMethod.Post, "/spaces", CreateSpaceRequest("Shared"))
        alice.ok<dev.synckit.protocol.model.Member>(HttpMethod.Post, "/spaces/${list.id}/members", AddMemberRequest("bob", Role.VIEWER))
        val r = alice.push(alice.attach("note", "n1", listOf(AttachmentRef(h, "photo")), space = list.id))
        assertTrue(r.rejected.isEmpty(), r.toString())
        val rec = bob.pullAll().single()
        assertEquals(listOf(h), rec.attachments!!.map { it.sha256 })
        assertEquals(1000L, rec.attachments!!.single().size)
        assertEquals(HttpStatusCode.OK, bob.call(HttpMethod.Get, "/blobs/$h").status)

        // Removing the attachment takes the access away again.
        alice.push(alice.attach("note", "n1", emptyList(), space = list.id, baseSeq = r.accepted.single().serverSeq))
        bob.expectError(HttpMethod.Get, "/blobs/$h", status = HttpStatusCode.NotFound)
    }

    @Test
    fun `records can only attach uploaded files`() = withServer {
        val a = register("alice")
        val missing = sha(byteArrayOf(1, 2, 3))
        assertEquals(ErrorCode.BLOB_MISSING, a.push(a.attach("note", "n1", listOf(AttachmentRef(missing, "photo")))).rejected.single().code)
    }

    @Test
    fun `unreferenced files are garbage collected after a grace period`() = withServer {
        val a = register("alice")
        val kept = a.upload(Random.nextBytes(100))
        val orphan = a.upload(Random.nextBytes(100))
        val seq = a.push(a.attach("note", "n1", listOf(AttachmentRef(kept, "photo")))).accepted.single().serverSeq
        assertEquals(0, kit.blobs.gc(graceMillis = 60_000))
        clock.advance(2 * 60_000)
        assertEquals(1, kit.blobs.gc(graceMillis = 60_000))
        a.expectError(HttpMethod.Get, "/blobs/$orphan", status = HttpStatusCode.NotFound)
        // Deleting the last record that uses a file frees it.
        a.push(a.change("note", "n1", baseSeq = seq, deleted = true))
        clock.advance(2 * 60_000)
        assertEquals(1, kit.blobs.gc(graceMillis = 60_000))
        assertEquals(0L, kit.blobs.totalBytes())
    }

    private fun jpeg(w: Int, h: Int): ByteArray {
        val img = java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val rnd = Random(1)
        for (x in 0 until w) for (y in 0 until h) img.setRGB(x, y, (x * 3 + y * 5 + rnd.nextInt(40)) and 0xFFFFFF)
        val out = java.io.ByteArrayOutputStream()
        javax.imageio.ImageIO.write(img, "jpeg", out)
        return out.toByteArray()
    }

    private fun reducing() = testApp { attachments { reduceImages { maxEdgePx = 400; jpegQuality = 70 } } }

    @Test
    fun `a reduced copy replaces the upload in the pushed record`() = withServer(reducing()) {
        val a = register("alice")
        val b = register("bob")
        val big = jpeg(1200, 800)
        val h = a.upload(big)
        val r = a.push(a.attach("note", "n1", listOf(AttachmentRef(h, "photo"))))
        assertTrue(r.rejected.isEmpty(), r.toString())
        val ref = a.pullAll().single().attachments!!.single()
        assertTrue(ref.sha256 != h)
        assertTrue(ref.size!! < big.size)
        val bytes = a.call(HttpMethod.Get, "/blobs/${ref.sha256}").bodyAsBytes()
        assertEquals(ref.sha256, sha(bytes))
        val img = javax.imageio.ImageIO.read(bytes.inputStream())
        assertEquals(400, img.width)
        assertEquals(266, img.height)
        // The original is still served to its uploader until it is collected.
        assertContentEquals(big, a.call(HttpMethod.Get, "/blobs/$h").bodyAsBytes())
        assertEquals(HttpStatusCode.NotFound, b.call(HttpMethod.Get, "/blobs/$h").status)
    }

    @Test
    fun `files that are not reduced are attached as uploaded`() = withServer(reducing()) {
        val a = register("alice")
        val small = jpeg(100, 100)          // already below the edge: recompression must make it smaller, else kept
        val junk = Random.nextBytes(3000)   // not an image
        val hs = a.upload(small)
        val hj = a.upload(junk)
        a.push(a.attach("note", "n1", listOf(AttachmentRef(hj, "doc"))))
        a.push(a.attach("note", "n2", listOf(AttachmentRef(hs, "photo"))))
        val refs = a.pullAll().associate { it.id to it.attachments!!.single() }
        assertEquals(hj, refs["n1"]!!.sha256)
        // Either form is acceptable for the small image, but it must be downloadable.
        assertEquals(HttpStatusCode.OK, a.call(HttpMethod.Get, "/blobs/${refs["n2"]!!.sha256}").status)
    }

    @Test
    fun `reduction is off unless the app asks for it`() = withServer {
        val a = register("alice")
        val h = a.upload(jpeg(1200, 800))
        a.push(a.attach("note", "n1", listOf(AttachmentRef(h, "photo"))))
        assertEquals(h, a.pullAll().single().attachments!!.single().sha256)
    }

    @Test
    fun `an image with an EXIF rotation is not reduced`() {
        val dir = java.nio.file.Files.createTempDirectory("exif")
        val plain = jpeg(800, 600)
        // Insert an APP1 Exif segment with Orientation = 6 right after SOI.
        val tiff = byteArrayOf(
            'M'.code.toByte(), 'M'.code.toByte(), 0, 42, 0, 0, 0, 8, 0, 1,
            0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0,
        )
        val body = "Exif".toByteArray() + byteArrayOf(0, 0) + tiff
        val len = body.size + 2
        val rotated = plain.copyOfRange(0, 2) + byteArrayOf(0xFF.toByte(), 0xE1.toByte(), (len shr 8).toByte(), len.toByte()) + body + plain.copyOfRange(2, plain.size)
        val f = dir.resolve("a.jpg").also { java.nio.file.Files.write(it, rotated) }
        val cfg = dev.synckit.server.dsl.ImageReduction(400, 70, setOf("image/jpeg"))
        assertEquals(null, dev.synckit.server.blobs.ImageReducer.reduce(f, "image/jpeg", cfg))
        val g = dir.resolve("b.jpg").also { java.nio.file.Files.write(it, plain) }
        assertTrue(dev.synckit.server.blobs.ImageReducer.reduce(g, "image/jpeg", cfg) != null)
        dir.toFile().deleteRecursively()
    }
}

package dev.synckit.protocol

import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.ErrorResponse
import dev.synckit.protocol.model.PullResponse
import dev.synckit.protocol.model.PushRequest
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceKind
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.SyncRecord
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProtocolTest {
    @Test
    fun `push request round-trips with free-form fields`() {
        val req = PushRequest(
            listOf(
                Change(
                    type = "product", id = "0193f2aa-0000-7000-8000-000000000001", spaceId = "s1", baseSeq = 0,
                    fields = buildJsonObject { put("name", "Milk"); put("price", 129) },
                )
            )
        )
        val text = SynckitJson.encodeToString(PushRequest.serializer(), req)
        assertEquals(req, SynckitJson.decodeFromString(PushRequest.serializer(), text))
        val change = SynckitJson.parseToJsonElement(text).jsonObject["changes"].toString()
        assertTrue("\"name\":\"Milk\"" in change, change)
    }

    @Test
    fun `enums use the spec's wire values`() {
        val space = Space("s", SpaceKind.SHARED, "List", FeedVisibility.PUBLIC, "bob", false, Role.EDITOR)
        val text = SynckitJson.encodeToString(Space.serializer(), space)
        assertTrue("\"kind\":\"shared\"" in text && "\"role\":\"editor\"" in text && "\"public\"" in text, text)
        val err = SynckitJson.decodeFromString(ErrorResponse.serializer(), """{"code":"RESYNC_REQUIRED","message":"x"}""")
        assertEquals(ErrorCode.RESYNC_REQUIRED, err.code)
    }

    @Test
    fun `unknown keys from newer peers are ignored`() {
        val text = """{"records":[{"type":"t","id":"i","spaceId":"s","serverSeq":3,"deleted":false,
            "fields":{"a":1},"updatedAt":5,"futureField":true}],"next":3,"hasMore":false,"extra":1}"""
        val res = SynckitJson.decodeFromString(PullResponse.serializer(), text)
        val rec: SyncRecord = res.records.single()
        assertEquals(JsonPrimitive(1), rec.fields["a"])
        assertEquals(3, res.next)
    }
}

package dev.synckit.server

import dev.synckit.protocol.model.AcceptInviteRequest
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.CreateInviteRequest
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.FeedList
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.MemberList
import dev.synckit.protocol.model.PullResponse
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.UpdateMemberRequest
import dev.synckit.protocol.model.UpdateServerSettingsRequest
import dev.synckit.protocol.model.UpdateSpaceRequest
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SharingTest {
    private suspend fun Client.createSpace(name: String) = ok<Space>(HttpMethod.Post, "/spaces", CreateSpaceRequest(name))

    @Test
    fun `members of a shared space edit the same records`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val list = alice.createSpace("Groceries")
        assertEquals(Role.OWNER, list.role)
        alice.ok<dev.synckit.protocol.model.Member>(HttpMethod.Post, "/spaces/${list.id}/members", AddMemberRequest("bob", Role.EDITOR))
        assertEquals(setOf("alice", "bob"), alice.ok<MemberList>(HttpMethod.Get, "/spaces/${list.id}/members").members.map { it.username }.toSet())

        val seq = alice.push(alice.change("item", "i1", buildJsonObject { put("name", "Eggs") }, space = list.id)).accepted.single().serverSeq
        val bobSees = bob.pullAll()
        assertEquals(listOf("i1"), bobSees.map { it.id })
        bob.push(bob.change("item", "i1", buildJsonObject { put("checked", true) }, baseSeq = seq, space = list.id))
        assertEquals(JsonPrimitive(true), alice.pullAll().single().fields["checked"])
        assertEquals("bob", alice.pullAll().single().updatedBy)
        assertEquals(setOf(alice.personal, list.id), alice.spaces().spaces.map { it.id }.toSet())
    }

    @Test
    fun `viewers can read but not write`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val list = alice.createSpace("List")
        alice.ok<dev.synckit.protocol.model.Member>(HttpMethod.Post, "/spaces/${list.id}/members", AddMemberRequest("bob", Role.VIEWER))
        alice.push(alice.change("item", "i1", buildJsonObject { put("name", "Eggs") }, space = list.id))
        assertEquals(1, bob.pullAll().size)
        assertEquals(ErrorCode.FORBIDDEN, bob.push(bob.change("item", "i2", space = list.id)).rejected.single().code)
        // Promoted to editor, Bob can write.
        alice.ok<dev.synckit.protocol.model.Member>(HttpMethod.Patch, "/spaces/${list.id}/members/${bob.userId}", UpdateMemberRequest(Role.EDITOR))
        assertTrue(bob.push(bob.change("item", "i2", space = list.id)).rejected.isEmpty())
        // Only the owner manages members.
        bob.expectError(HttpMethod.Post, "/spaces/${list.id}/members", AddMemberRequest("alice", Role.VIEWER), HttpStatusCode.Forbidden)
    }

    @Test
    fun `joining by invite code and backfilling the new space`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val list = alice.createSpace("List")
        alice.push(*(1..3).map { alice.change("item", "i$it", space = list.id) }.toTypedArray())
        bob.push(bob.change("note", "mine"))
        val cursor = bob.pull().next // Bob is up to date before joining

        val invite = alice.ok<Invite>(HttpMethod.Post, "/spaces/${list.id}/invites", CreateInviteRequest(role = Role.EDITOR))
        val joined = bob.ok<Space>(HttpMethod.Post, "/invites/accept", AcceptInviteRequest(invite.code))
        assertEquals(Role.EDITOR, joined.role)
        // A one-time code.
        register("carol").expectError(HttpMethod.Post, "/invites/accept", AcceptInviteRequest(invite.code), HttpStatusCode.NotFound)

        // The global cursor is past the list's old records; the client backfills the new space.
        assertTrue(bob.pull(since = cursor).records.isEmpty())
        val backfill = bob.pull(since = 0, space = list.id)
        assertEquals(setOf("i1", "i2", "i3"), backfill.records.map { it.id }.toSet())
        // A space the caller cannot read is not backfilled.
        register("dave").expectError(HttpMethod.Get, "/sync/pull?since=0&space=${list.id}", status = HttpStatusCode.NotFound)
    }

    @Test
    fun `leaving or being removed drops the space from sync`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val list = alice.createSpace("List")
        alice.ok<dev.synckit.protocol.model.Member>(HttpMethod.Post, "/spaces/${list.id}/members", AddMemberRequest("bob", Role.EDITOR))
        alice.push(alice.change("item", "i1", space = list.id))
        assertEquals(2, bob.spaces().spaces.size)
        assertEquals(HttpStatusCode.NoContent, bob.call(HttpMethod.Post, "/spaces/${list.id}/leave").status)
        assertEquals(listOf(bob.personal), bob.spaces().spaces.map { it.id })
        assertTrue(bob.pullAll().isEmpty())
        alice.expectError(HttpMethod.Post, "/spaces/${list.id}/leave", status = HttpStatusCode.BadRequest) // owner cannot leave
        assertEquals(HttpStatusCode.NoContent, alice.call(HttpMethod.Delete, "/spaces/${list.id}").status)
        alice.expectError(HttpMethod.Delete, "/spaces/${alice.personal}", status = HttpStatusCode.BadRequest)
    }

    @Test
    fun `types that are not shareable stay out of shared spaces`() = withServer {
        val alice = register("alice")
        val list = alice.createSpace("List")
        val r = alice.push(alice.change("product", "p1", buildJsonObject { put("name", "Milk") }, space = list.id))
        assertEquals(ErrorCode.NOT_SHAREABLE, r.rejected.single().code)
    }

    @Test
    fun `sharing a vehicle moves its entries with it`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val v = alice.push(
            alice.change("vehicle", "v1", buildJsonObject { put("name", "Van") }),
            alice.change("fuel_entry", "f1", buildJsonObject { put("vehicle_id", "v1"); put("litres", 40) }),
            alice.change("fuel_entry", "f2", buildJsonObject { put("vehicle_id", "v1"); put("litres", 35) }),
            alice.change("fuel_entry", "other", buildJsonObject { put("vehicle_id", "v2"); put("litres", 1) }),
        ).accepted.first().serverSeq
        val family = alice.createSpace("Family")
        alice.ok<dev.synckit.protocol.model.Member>(HttpMethod.Post, "/spaces/${family.id}/members", AddMemberRequest("bob", Role.EDITOR))
        val cursor = alice.pull().next

        // Moving = pushing the record with a new spaceId.
        val moved = alice.push(alice.change("vehicle", "v1", buildJsonObject {}, baseSeq = v, space = family.id))
        assertTrue(moved.rejected.isEmpty(), moved.toString())

        assertEquals(setOf("v1", "f1", "f2"), bob.pullAll().map { it.id }.toSet())
        // Alice's devices see tombstones in the personal space and live copies in the family space.
        val changes = alice.pull(since = cursor).records
        assertEquals(setOf("v1", "f1", "f2"), changes.filter { it.deleted }.map { it.id }.toSet())
        assertTrue(changes.filter { it.deleted }.all { it.spaceId == alice.personal })
        assertEquals(setOf("v1", "f1", "f2"), changes.filter { !it.deleted }.map { it.id }.toSet())
        assertTrue(changes.filter { !it.deleted }.all { it.spaceId == family.id })
        // Applying by serverSeq leaves each record live exactly once.
        val final = changes.sortedBy { it.serverSeq }.associateBy { it.type to it.id }
        assertTrue(final.values.none { it.deleted })
    }

    @Test
    fun `public feeds are followed, read-only, and can be withdrawn`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val feed = alice.createSpace("Alice's prices")
        // price is not shareable(): it may live in a feed but not in a plain shared space.
        assertEquals(ErrorCode.NOT_SHAREABLE, alice.push(alice.change("price", "pr1", space = feed.id)).rejected.single().code)
        // Not published yet: invisible.
        assertTrue(bob.ok<FeedList>(HttpMethod.Get, "/feeds").feeds.isEmpty())
        bob.expectError(HttpMethod.Post, "/feeds/${feed.id}/subscribe", status = HttpStatusCode.NotFound)

        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.PUBLIC))
        assertTrue(alice.push(alice.change("price", "pr1", buildJsonObject { put("cents", 199) }, space = feed.id)).rejected.isEmpty())
        val listed = bob.ok<FeedList>(HttpMethod.Get, "/feeds?visibility=public").feeds.single()
        assertEquals("alice", listed.owner)
        assertTrue(bob.pullAll().isEmpty(), "following is opt-in")
        val sub = bob.ok<Space>(HttpMethod.Post, "/feeds/${feed.id}/subscribe")
        assertTrue(sub.subscribed)
        assertEquals(listOf("pr1"), bob.pull(space = feed.id).records.map { it.id })
        assertEquals(listOf("pr1"), bob.pullAll().map { it.id })
        assertEquals(ErrorCode.FORBIDDEN, bob.push(bob.change("price", "x", space = feed.id)).rejected.single().code)

        // Stop sharing: followers lose the space.
        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.NONE))
        assertEquals(listOf(bob.personal), bob.spaces().spaces.map { it.id })
        assertTrue(bob.pullAll().isEmpty())
    }

    @Test
    fun `members feeds are visible only to the users the owner picked`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val carol = register("carol")
        val feed = alice.createSpace("Prices")
        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.MEMBERS))
        alice.ok<dev.synckit.protocol.model.Member>(HttpMethod.Post, "/spaces/${feed.id}/members", AddMemberRequest("bob", Role.VIEWER))
        alice.push(alice.change("price", "pr1", space = feed.id))
        assertTrue(carol.ok<FeedList>(HttpMethod.Get, "/feeds").feeds.isEmpty())
        carol.expectError(HttpMethod.Post, "/feeds/${feed.id}/subscribe", status = HttpStatusCode.NotFound)
        assertEquals(1, bob.ok<FeedList>(HttpMethod.Get, "/feeds").feeds.size)
        assertTrue(bob.pullAll().isEmpty(), "picked viewers still opt in")
        bob.ok<Space>(HttpMethod.Post, "/feeds/${feed.id}/subscribe")
        assertEquals(1, bob.pullAll().size)
        // Personal spaces can never be published.
        alice.expectError(HttpMethod.Patch, "/spaces/${alice.personal}", UpdateSpaceRequest(feedVisibility = FeedVisibility.PUBLIC), HttpStatusCode.BadRequest)
    }

    @Test
    fun `anonymous visitors read public feeds only when the server allows it`() = withServer {
        val alice = register("alice")
        val feed = alice.createSpace("Prices")
        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.PUBLIC))
        assertTrue(alice.push(alice.change("price", "pr1", space = feed.id)).rejected.isEmpty())
        val anon = anonymous()
        anon.expectError(HttpMethod.Get, "/feeds", status = HttpStatusCode.Unauthorized)
        alice.ok<dev.synckit.protocol.model.ServerSettings>(HttpMethod.Patch, "/admin/settings", UpdateServerSettingsRequest(publicFeedsAnonymous = true))
        assertEquals(1, anon.ok<FeedList>(HttpMethod.Get, "/feeds").feeds.size)
        assertEquals(listOf("pr1"), anon.ok<PullResponse>(HttpMethod.Get, "/feeds/${feed.id}/records").records.map { it.id })
        anon.expectError(HttpMethod.Get, "/feeds/${alice.personal}/records", status = HttpStatusCode.NotFound)
    }
}

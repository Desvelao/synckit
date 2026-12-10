package dev.synckit.server

import dev.synckit.protocol.model.AcceptInviteRequest
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.CreateInviteRequest
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.FeedList
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.MemberList
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceInviteList
import dev.synckit.protocol.model.UpdateSpaceRequest
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What owners and followers can see about a space: invites, join times, followers and feed sizes. */
class SpaceInfoTest {
    private suspend fun Client.createSpace(name: String) = ok<Space>(HttpMethod.Post, "/spaces", CreateSpaceRequest(name))

    @Test
    fun `members carry the time they joined`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val carol = register("carol")
        val space = alice.createSpace("Home")
        val created = clock.millis
        clock.advance(1_000)
        val added = alice.ok<Member>(HttpMethod.Post, "/spaces/${space.id}/members", AddMemberRequest("bob", Role.EDITOR))
        assertEquals(clock.millis, added.joinedAt)
        clock.advance(1_000)
        val code = alice.ok<Invite>(HttpMethod.Post, "/spaces/${space.id}/invites", CreateInviteRequest(role = Role.VIEWER)).code
        carol.ok<Space>(HttpMethod.Post, "/invites/accept", AcceptInviteRequest(code))
        val carolJoined = clock.millis
        clock.advance(1_000)
        // Added again (a role change through add): keeps the first join time.
        alice.ok<Member>(HttpMethod.Post, "/spaces/${space.id}/members", AddMemberRequest("bob", Role.VIEWER))
        val members = bob.ok<MemberList>(HttpMethod.Get, "/spaces/${space.id}/members").members.associateBy { it.username }
        assertEquals(created, members.getValue("alice").joinedAt)
        assertEquals(added.joinedAt, members.getValue("bob").joinedAt)
        assertEquals(carolJoined, members.getValue("carol").joinedAt)
    }

    @Test
    fun `owners list and revoke invites without seeing codes`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val carol = register("carol")
        val space = alice.createSpace("Home")
        val first = alice.ok<Invite>(HttpMethod.Post, "/spaces/${space.id}/invites", CreateInviteRequest(role = Role.EDITOR))
        val second = alice.ok<Invite>(HttpMethod.Post, "/spaces/${space.id}/invites", CreateInviteRequest(role = Role.VIEWER, expiresInHours = 1))
        bob.ok<Space>(HttpMethod.Post, "/invites/accept", AcceptInviteRequest(first.code))

        val res = alice.call(HttpMethod.Get, "/spaces/${space.id}/invites")
        assertFalse(first.code in res.bodyAsText() || second.code in res.bodyAsText(), "codes must never be listed")
        val list = alice.ok<SpaceInviteList>(HttpMethod.Get, "/spaces/${space.id}/invites").invites.associateBy { it.id }
        assertEquals(setOf(first.id, second.id), list.keys)
        assertEquals("bob", list.getValue(first.id!!).usedBy)
        assertEquals(Role.VIEWER, list.getValue(second.id!!).role)
        assertEquals("alice", list.getValue(second.id!!).createdBy)
        assertNull(list.getValue(second.id!!).usedAt)

        // Only the owner sees or revokes them.
        bob.expectError(HttpMethod.Get, "/spaces/${space.id}/invites", status = HttpStatusCode.Forbidden)
        bob.expectError(HttpMethod.Delete, "/spaces/${space.id}/invites/${second.id}", status = HttpStatusCode.Forbidden)
        // A used invite stays; an open one goes, and its code stops working.
        alice.expectError(HttpMethod.Delete, "/spaces/${space.id}/invites/${first.id}", status = HttpStatusCode.Conflict)
        assertEquals(HttpStatusCode.NoContent, alice.call(HttpMethod.Delete, "/spaces/${space.id}/invites/${second.id}").status)
        alice.expectError(HttpMethod.Delete, "/spaces/${space.id}/invites/${second.id}", status = HttpStatusCode.NotFound)
        carol.expectError(HttpMethod.Post, "/invites/accept", AcceptInviteRequest(second.code), HttpStatusCode.NotFound)
        assertEquals(listOf(first.id), alice.ok<SpaceInviteList>(HttpMethod.Get, "/spaces/${space.id}/invites").invites.map { it.id })
        // Expired invites drop out of the list.
        clock.advanceDays(8)
        assertTrue(login("alice").ok<SpaceInviteList>(HttpMethod.Get, "/spaces/${space.id}/invites").invites.isEmpty())
    }

    @Test
    fun `feeds report followers and their size`() = withServer {
        val alice = register("alice")
        val bob = register("bob")
        val carol = register("carol")
        val feed = alice.createSpace("Alice's prices")
        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.PUBLIC))
        val empty = bob.ok<FeedList>(HttpMethod.Get, "/feeds").feeds.single()
        assertEquals(0, empty.followers)
        assertEquals(0L, empty.recordCount)
        assertNull(empty.updatedAt)

        alice.push(
            alice.change("note", "n1", buildJsonObject { put("text", "a") }, space = feed.id),
            alice.change("note", "n2", buildJsonObject { put("text", "b") }, space = feed.id),
            alice.change("item", "i1", buildJsonObject { put("name", "c") }, space = feed.id),
        )
        alice.push(alice.change("item", "i2", space = feed.id))
        val seq = alice.pullAll().first { it.id == "i2" }.serverSeq
        alice.push(alice.change("item", "i2", baseSeq = seq, space = feed.id, deleted = true)) // deleted: not counted
        bob.ok<Space>(HttpMethod.Post, "/feeds/${feed.id}/subscribe")
        carol.ok<Space>(HttpMethod.Post, "/feeds/${feed.id}/subscribe")

        val listed = bob.ok<FeedList>(HttpMethod.Get, "/feeds").feeds.single()
        assertEquals(2, listed.followers)
        assertEquals(3L, listed.recordCount)
        assertEquals(mapOf("note" to 2L, "item" to 1L), listed.typeCounts)
        assertEquals(clock.millis, listed.updatedAt)

        // The owner sees the follower count on the space; followers do not.
        assertEquals(2, alice.spaces().spaces.first { it.id == feed.id }.followers)
        assertNull(bob.spaces().spaces.first { it.id == feed.id }.followers)
        assertNull(alice.spaces().spaces.first { it.id == alice.personal }.followers)
    }
}

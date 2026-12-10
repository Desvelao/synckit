package dev.synckit.server

import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.UpdateSpaceRequest
import dev.synckit.server.dsl.SpaceChange
import dev.synckit.server.dsl.SpaceInfo
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** onSpaceUpdate / onSpaceDelete: app hooks that react to an owner changing or deleting a space. */
class SpaceHooksTest {
    private val updates = mutableListOf<SpaceChange>()
    private val deletes = mutableListOf<Pair<SpaceInfo, Int>>()

    private val app = testApp {
        hooks {
            onSpaceUpdate { change ->
                updates += change
                if (change.after.name == "forbidden") throw dev.synckit.server.dsl.ValidationException("not that name")
                // Unpublishing a feed drops its notes (what an app would do with published copies).
                if (change.before.feedVisibility != FeedVisibility.NONE && change.after.feedVisibility == FeedVisibility.NONE) {
                    findRecords(change.after.id, "note").forEach { delete(it.type, it.id) }
                }
            }
            onSpaceDelete { space -> deletes += space to findRecords(space.id, "note").size }
        }
    }

    private suspend fun Client.createSpace(name: String) = ok<Space>(HttpMethod.Post, "/spaces", CreateSpaceRequest(name))

    @Test
    fun updateHooksSeeTheChangeAndCanChangeRecordsInTheSameTransaction() = withServer(app) {
        val alice = register("alice")
        val feed = alice.createSpace("Feed")
        alice.push(alice.change("note", "n1", buildJsonObject { put("title", "x") }, space = feed.id))
        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.PUBLIC))
        assertEquals(FeedVisibility.NONE to FeedVisibility.PUBLIC, updates.single().before.feedVisibility to updates.single().after.feedVisibility)
        assertEquals("shared", updates.single().after.kind)
        assertEquals(alice.userId, updates.single().after.ownerId)

        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.NONE))
        assertTrue(alice.pullAll().single { it.id == "n1" }.deleted)

        // An update that changes nothing runs no hook.
        alice.ok<Space>(HttpMethod.Patch, "/spaces/${feed.id}", UpdateSpaceRequest(feedVisibility = FeedVisibility.NONE))
        assertEquals(2, updates.size)
    }

    @Test
    fun aThrowingUpdateHookRollsTheUpdateBack() = withServer(app) {
        val alice = register("alice")
        val space = alice.createSpace("Home")
        alice.expectError(HttpMethod.Patch, "/spaces/${space.id}", UpdateSpaceRequest(name = "forbidden"), HttpStatusCode.BadRequest)
        assertEquals("Home", alice.ok<dev.synckit.protocol.model.SpaceList>(HttpMethod.Get, "/sync/spaces").spaces.single { it.id == space.id }.name)
    }

    @Test
    fun deleteHooksRunWhileTheRecordsStillExist() = withServer(app) {
        val alice = register("alice")
        val space = alice.createSpace("Home")
        alice.push(alice.change("note", "n1", buildJsonObject { put("title", "x") }, space = space.id))
        alice.call(HttpMethod.Delete, "/spaces/${space.id}")
        assertEquals(space.id to 1, deletes.single().let { it.first.id to it.second })
    }
}

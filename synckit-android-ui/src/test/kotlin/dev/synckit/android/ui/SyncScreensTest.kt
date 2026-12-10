package dev.synckit.android.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.synckit.android.SyncHttpException
import dev.synckit.android.SyncStatus
import dev.synckit.protocol.model.Device
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.ErrorResponse
import dev.synckit.protocol.model.Feed
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceKind
import dev.synckit.protocol.model.StorageUsage
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** An in-memory account: what the screens do shows up in its lists. */
class FakeAccount : SyncAccount {
    override val status = MutableStateFlow(SyncStatus())
    override var username: String? = null
    override var serverUrl: String? = null
    var unmetered = false
    override val attachmentsUnmeteredOnly get() = unmetered
    val spaces = mutableListOf(Space("p", SpaceKind.PERSONAL, "Personal", FeedVisibility.NONE, "alice", false, Role.OWNER))
    val members = mutableMapOf<String, MutableList<Member>>()
    val feeds = mutableListOf<Feed>()
    val devices = mutableListOf(Device("d1", "This phone", 0, 0, true), Device("d2", "Old phone", 0, 0, false))
    val joined = mutableListOf<String>()
    var failNext: Exception? = null
    var syncs = 0

    private fun maybeFail() { failNext?.let { failNext = null; throw it } }

    override suspend fun signIn(serverUrl: String, customCaPem: String?, username: String, password: String, deviceName: String, register: Boolean, inviteCode: String?) {
        maybeFail()
        this.serverUrl = serverUrl
        this.username = username
        status.value = SyncStatus(signedIn = true)
    }
    override suspend fun signOut() { status.value = SyncStatus() }
    override suspend fun syncNow() { syncs++ }
    override fun setAttachmentsUnmeteredOnly(value: Boolean) { unmetered = value }
    override suspend fun usage() =
        StorageUsage(recordCount = 3, recordBytes = 300, fileCount = 1, fileBytes = 1000, usedBytes = 1300, quotaBytes = 1L shl 20)
    override suspend fun spaces() = spaces.toList()
    override suspend fun createSpace(name: String): Space {
        maybeFail()
        return Space("s${spaces.size}", SpaceKind.SHARED, name, FeedVisibility.NONE, "alice", false, Role.OWNER).also {
            spaces += it
            members[it.id] = mutableListOf(Member("u1", "alice", Role.OWNER))
        }
    }
    override suspend fun renameSpace(spaceId: String, name: String): Space {
        val i = spaces.indexOfFirst { it.id == spaceId }
        spaces[i] = spaces[i].copy(name = name)
        return spaces[i]
    }
    override suspend fun deleteSpace(spaceId: String) { spaces.removeAll { it.id == spaceId } }
    override suspend fun members(spaceId: String) = members[spaceId].orEmpty().toList()
    override suspend fun addMember(spaceId: String, username: String, role: Role) =
        Member("u-$username", username, role).also { members.getOrPut(spaceId) { mutableListOf() } += it }
    override suspend fun removeMember(spaceId: String, userId: String) { members[spaceId]?.removeAll { it.userId == userId } }
    override suspend fun invite(spaceId: String, role: Role) = Invite(code = "ABCDEFGHJK", expiresAt = 1_000_000, spaceId = spaceId, role = role)
    override suspend fun join(code: String): Space {
        joined += code
        return Space("j", SpaceKind.SHARED, "Family", FeedVisibility.NONE, "bob", false, Role.EDITOR).also { spaces += it }
    }
    override suspend fun leave(spaceId: String) { spaces.removeAll { it.id == spaceId } }
    override suspend fun publishFeed(spaceId: String, visibility: FeedVisibility): Space {
        val i = spaces.indexOfFirst { it.id == spaceId }
        spaces[i] = spaces[i].copy(feedVisibility = visibility)
        return spaces[i]
    }
    override suspend fun feeds() = feeds.toList()
    override suspend fun follow(spaceId: String) { feeds.replaceAll { if (it.spaceId == spaceId) it.copy(subscribed = true) else it } }
    override suspend fun unfollow(spaceId: String) { feeds.replaceAll { if (it.spaceId == spaceId) it.copy(subscribed = false) else it } }
    override suspend fun devices() = devices.toList()
    override suspend fun revokeDevice(deviceId: String) { devices.removeAll { it.id == deviceId } }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncScreensTest {
    @get:Rule val compose = createComposeRule()
    private val account = FakeAccount()

    @Test
    fun `signing in shows the account and the sync rows`() {
        compose.setContent { SyncSettingsSection(account, onOpenSpaces = {}, onOpenDevices = {}, deviceName = "Test phone") }
        compose.onNodeWithText("Set up sync").performClick()
        compose.onNodeWithTag("server").performTextInput("https://sync.example.org")
        compose.onNodeWithTag("username").performTextInput("alice")
        compose.onNodeWithTag("password").performTextInput("secret-password")
        compose.onNodeWithText("Sign in").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("alice · sync.example.org").assertIsDisplayed()
        compose.onNodeWithText("Sync now").performClick()
        compose.waitForIdle()
        assertEquals(1, account.syncs)
        compose.onNodeWithText("Shared spaces").assertIsDisplayed()
        compose.onNodeWithText("Records ", substring = true).assertIsDisplayed()
    }

    @Test
    fun `a failed sign-in shows the server's message in the dialog`() {
        account.failNext = SyncHttpException(401, ErrorResponse(code = ErrorCode.INVALID_CREDENTIALS, message = "Wrong username or password"))
        compose.setContent { SyncSettingsSection(account, onOpenSpaces = {}, onOpenDevices = {}) }
        compose.onNodeWithText("Set up sync").performClick()
        compose.onNodeWithTag("server").performTextInput("https://sync.example.org")
        compose.onNodeWithTag("username").performTextInput("alice")
        compose.onNodeWithTag("password").performTextInput("nope-nope")
        compose.onNodeWithText("Sign in").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Wrong username or password").assertIsDisplayed()
    }

    @Test
    fun `quota and update warnings show in the status`() {
        account.username = "alice"
        account.status.value = SyncStatus(signedIn = true, quotaExceeded = true)
        compose.setContent { SyncSettingsSection(account, onOpenSpaces = {}, onOpenDevices = {}) }
        compose.onNodeWithText("Storage full", substring = true).assertIsDisplayed()
        account.status.value = SyncStatus(signedIn = true, updateRequired = true)
        compose.waitForIdle()
        compose.onNodeWithText("Update the app to keep syncing.", substring = true).assertIsDisplayed()
    }

    @Test
    fun `create a space, add a member and show an invite code`() {
        account.username = "alice"
        compose.setContent { SpacesScreen(account, onBack = {}) }
        compose.onNodeWithText("No shared spaces", substring = true).assertIsDisplayed()
        compose.onNodeWithText("New space").performClick()
        compose.onNodeWithTag("dialog-field").performTextInput("Household")
        compose.onNodeWithText("OK").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Household").assertIsDisplayed()
        assertTrue(account.spaces.none { it.kind == SpaceKind.PERSONAL && it.name == "Household" })

        compose.onNodeWithText("Members").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Add member").performClick()
        compose.onNodeWithTag("dialog-field").performTextInput("Bob")
        compose.onNodeWithText("viewer").performClick()
        compose.onNodeWithText("OK").performClick()
        compose.waitForIdle()
        assertEquals(Member("u-bob", "bob", Role.VIEWER), account.members.getValue("s1").last())

        compose.onNodeWithText("OK").performClick() // close the members dialog
        compose.onNodeWithText("Invite").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("invite-code").assertIsDisplayed()
        compose.onNodeWithText("ABCD-EFGH-JK").assertIsDisplayed()
    }

    @Test
    fun `join a space with a code`() {
        compose.setContent { SpacesScreen(account, onBack = {}) }
        compose.onNodeWithText("Join with code").performClick()
        compose.onNodeWithTag("dialog-field").performTextInput("ABCD-EFGH-JK")
        compose.onNodeWithText("OK").performClick()
        compose.waitForIdle()
        assertEquals(listOf("ABCD-EFGH-JK"), account.joined)
        compose.onNodeWithText("Family").assertIsDisplayed()
        compose.onNodeWithText("Leave").assertIsDisplayed() // not the owner
    }

    @Test
    fun `server errors are shown`() {
        account.failNext = SyncHttpException(403, ErrorResponse(code = ErrorCode.FORBIDDEN, message = "Too many spaces"))
        compose.setContent { SpacesScreen(account, onBack = {}) }
        compose.onNodeWithText("New space").performClick()
        compose.onNodeWithTag("dialog-field").performTextInput("One more")
        compose.onNodeWithText("OK").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Too many spaces").assertIsDisplayed()
    }

    @Test
    fun `follow a feed and publish an own space`() {
        account.username = "alice"
        account.spaces += Space("s9", SpaceKind.SHARED, "My prices", FeedVisibility.NONE, "alice", false, Role.OWNER)
        account.feeds += Feed("f1", "Bob's prices", "bob", FeedVisibility.PUBLIC, false)
        account.feeds += Feed("s9x", "Mine", "alice", FeedVisibility.PUBLIC, false) // own feeds are not offered
        compose.setContent { FeedsScreen(account, onBack = {}) }
        compose.onNodeWithText("Mine").assertDoesNotExist()
        compose.onNodeWithTag("follow-f1").performClick()
        compose.waitForIdle()
        assertTrue(account.feeds.first { it.spaceId == "f1" }.subscribed)

        compose.onNodeWithText("Everyone on the server, read-only").performClick()
        compose.waitForIdle()
        assertEquals(FeedVisibility.PUBLIC, account.spaces.first { it.id == "s9" }.feedVisibility)
    }

    @Test
    fun `sign out another device`() {
        compose.setContent { DevicesScreen(account, onBack = {}) }
        compose.onNodeWithText("This device").assertIsDisplayed()
        compose.onNodeWithText("Sign out").performClick() // only the other device has the button
        compose.onNodeWithText("Sign out Old phone?").assertIsDisplayed()
        compose.onNodeWithTag("confirm").performClick()
        compose.waitForIdle()
        assertEquals(listOf("d1"), account.devices.map { it.id })
    }
}

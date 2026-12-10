package dev.synckit.android.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.synckit.protocol.model.Device
import dev.synckit.protocol.model.Feed
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceKind
import dev.synckit.protocol.model.StorageUsage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Runs actions one at a time with a busy flag; a failure lands in [error] for the screen to show. */
abstract class SyncActionsViewModel : ViewModel() {
    val busy = MutableStateFlow(false)
    val error = MutableStateFlow<Throwable?>(null)

    protected fun run(block: suspend () -> Unit) {
        viewModelScope.launch {
            busy.value = true
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                error.value = e
            } finally {
                busy.value = false
            }
        }
    }
}

class SyncSettingsViewModel(val account: SyncAccount) : SyncActionsViewModel() {
    val usage = MutableStateFlow<StorageUsage?>(null)
    val unmeteredOnly = MutableStateFlow(account.attachmentsUnmeteredOnly)
    /** Set while the sign-in dialog is open; holds the last sign-in error. */
    val signInError = MutableStateFlow<Throwable?>(null)

    fun signIn(server: String, ca: String?, user: String, password: String, deviceName: String, register: Boolean, invite: String?, onDone: () -> Unit) =
        run {
            signInError.value = null
            try {
                account.signIn(server, ca, user, password, deviceName, register, invite)
                onDone()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                signInError.value = e
            }
        }

    fun signOut() = run { account.signOut(); usage.value = null }
    fun syncNow() = run { account.syncNow() }
    fun loadUsage() = viewModelScope.launch { runCatching { account.usage() }.onSuccess { usage.value = it } }
    fun setUnmeteredOnly(value: Boolean) { account.setAttachmentsUnmeteredOnly(value); unmeteredOnly.value = value }
}

class SpacesViewModel(private val account: SyncAccount) : SyncActionsViewModel() {
    /** Shared spaces the user is a member of (not the personal space, not followed feeds). */
    val spaces = MutableStateFlow<List<Space>?>(null)
    val members = MutableStateFlow<Pair<Space, List<Member>>?>(null)
    val invite = MutableStateFlow<Pair<Space, Invite>?>(null)

    init { load() }

    private suspend fun reload() {
        spaces.value = account.spaces().filter { it.kind == SpaceKind.SHARED && it.role != null }
    }

    fun load() = run { reload() }
    fun create(name: String) = run { account.createSpace(name.trim()); reload() }
    fun rename(space: Space, name: String) = run { account.renameSpace(space.id, name.trim()); reload() }
    fun delete(space: Space) = run { account.deleteSpace(space.id); reload() }
    fun join(code: String) = run { account.join(code.trim()); reload() }
    fun leave(space: Space) = run { account.leave(space.id); reload() }
    fun openMembers(space: Space) = run { members.value = space to account.members(space.id) }
    fun closeMembers() { members.value = null }
    fun addMember(space: Space, username: String, role: Role) = run {
        account.addMember(space.id, username.trim().lowercase(), role)
        members.value = space to account.members(space.id)
    }
    fun removeMember(space: Space, member: Member) = run {
        account.removeMember(space.id, member.userId)
        members.value = space to account.members(space.id)
    }
    fun createInvite(space: Space, role: Role) = run { invite.value = space to account.invite(space.id, role) }
    fun closeInvite() { invite.value = null }
}

class FeedsViewModel(private val account: SyncAccount) : SyncActionsViewModel() {
    /** Shared spaces the user owns: each can be published as a feed. */
    val mine = MutableStateFlow<List<Space>?>(null)
    /** Feeds of other users the user can follow. */
    val available = MutableStateFlow<List<Feed>?>(null)

    init { load() }

    private suspend fun reload() {
        val me = account.username
        mine.value = account.spaces().filter { it.kind == SpaceKind.SHARED && it.role == Role.OWNER }
        available.value = account.feeds().filter { it.owner != me }
    }

    fun load() = run { reload() }
    fun publish(space: Space, visibility: FeedVisibility) = run { account.publishFeed(space.id, visibility); reload() }
    fun follow(feed: Feed, on: Boolean) = run { if (on) account.follow(feed.spaceId) else account.unfollow(feed.spaceId); reload() }
}

class DevicesViewModel(private val account: SyncAccount) : SyncActionsViewModel() {
    val devices = MutableStateFlow<List<Device>?>(null)

    init { load() }

    fun load() = run { devices.value = account.devices() }
    fun revoke(device: Device) = run { account.revokeDevice(device.id); devices.value = account.devices() }
}

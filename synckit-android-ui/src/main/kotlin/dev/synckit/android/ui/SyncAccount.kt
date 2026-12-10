package dev.synckit.android.ui

import dev.synckit.android.SyncSettingsController
import dev.synckit.android.SyncStatus
import dev.synckit.protocol.model.Device
import dev.synckit.protocol.model.Feed
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.StorageUsage
import kotlinx.coroutines.flow.StateFlow

/**
 * What the screens need from synckit: a thin seam over [SyncSettingsController] (use [asSyncAccount]) so
 * screens can be previewed and tested with a fake.
 */
interface SyncAccount {
    val status: StateFlow<SyncStatus>
    val username: String?
    val serverUrl: String?
    val attachmentsUnmeteredOnly: Boolean

    /** Checks and saves [serverUrl] (and its custom CA), then signs in, or registers when [register]. */
    suspend fun signIn(serverUrl: String, customCaPem: String?, username: String, password: String, deviceName: String, register: Boolean, inviteCode: String?)
    suspend fun signOut()
    suspend fun syncNow()
    fun setAttachmentsUnmeteredOnly(value: Boolean)
    suspend fun usage(): StorageUsage

    suspend fun spaces(): List<Space>
    suspend fun createSpace(name: String): Space
    suspend fun renameSpace(spaceId: String, name: String): Space
    suspend fun deleteSpace(spaceId: String)
    suspend fun members(spaceId: String): List<Member>
    suspend fun addMember(spaceId: String, username: String, role: Role): Member
    suspend fun removeMember(spaceId: String, userId: String)
    suspend fun invite(spaceId: String, role: Role): Invite
    suspend fun join(code: String): Space
    suspend fun leave(spaceId: String)

    suspend fun publishFeed(spaceId: String, visibility: FeedVisibility): Space
    suspend fun feeds(): List<Feed>
    suspend fun follow(spaceId: String)
    suspend fun unfollow(spaceId: String)

    suspend fun devices(): List<Device>
    suspend fun revokeDevice(deviceId: String)
}

/** The [SyncAccount] of this controller, for the screens of synckit-android-ui. */
fun SyncSettingsController.asSyncAccount(): SyncAccount = ControllerAccount(this)

private class ControllerAccount(private val c: SyncSettingsController) : SyncAccount {
    override val status get() = c.status
    override val username get() = c.session?.username
    override val serverUrl get() = c.serverUrl
    override val attachmentsUnmeteredOnly get() = c.attachmentsUnmeteredOnly

    override suspend fun signIn(serverUrl: String, customCaPem: String?, username: String, password: String, deviceName: String, register: Boolean, inviteCode: String?) {
        c.setServer(serverUrl, customCaPem)
        if (register) c.register(username.trim(), password, deviceName, inviteCode?.takeIf { it.isNotBlank() })
        else c.login(username.trim(), password, deviceName)
    }

    override suspend fun signOut() = c.logout()
    override suspend fun syncNow() { c.syncNow() }
    override fun setAttachmentsUnmeteredOnly(value: Boolean) = c.setAttachmentsUnmeteredOnly(value)
    override suspend fun usage() = c.usage()
    override suspend fun spaces() = c.spaces()
    override suspend fun createSpace(name: String) = c.createSpace(name)
    override suspend fun renameSpace(spaceId: String, name: String) = c.renameSpace(spaceId, name)
    override suspend fun deleteSpace(spaceId: String) = c.deleteSpace(spaceId)
    override suspend fun members(spaceId: String) = c.members(spaceId)
    override suspend fun addMember(spaceId: String, username: String, role: Role) = c.addMember(spaceId, username, role)
    override suspend fun removeMember(spaceId: String, userId: String) = c.removeMember(spaceId, userId)
    override suspend fun invite(spaceId: String, role: Role) = c.invite(spaceId, role)
    override suspend fun join(code: String) = c.join(code)
    override suspend fun leave(spaceId: String) = c.leave(spaceId)
    override suspend fun publishFeed(spaceId: String, visibility: FeedVisibility) = c.publishFeed(spaceId, visibility)
    override suspend fun feeds() = c.feeds()
    override suspend fun follow(spaceId: String) { c.follow(spaceId) }
    override suspend fun unfollow(spaceId: String) = c.unfollow(spaceId)
    override suspend fun devices() = c.devices()
    override suspend fun revokeDevice(deviceId: String) = c.revokeDevice(deviceId)
}

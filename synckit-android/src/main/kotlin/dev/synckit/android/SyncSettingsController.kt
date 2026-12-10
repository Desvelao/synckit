package dev.synckit.android

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.model.Device
import dev.synckit.protocol.model.Feed
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceInvite
import dev.synckit.protocol.model.StorageUsage
import kotlinx.coroutines.flow.StateFlow

/**
 * Everything a settings screen needs for one connection ([SyncConnection]), without UI: each app draws its
 * own (server URL, login/register, device name, last sync and errors, spaces and members, invite/join,
 * feeds). `Synckit.instance.settings` is the default connection's; `connection.settings` any other's.
 */
class SyncSettingsController(private val kit: SyncConnection) {
    /** The connection's id ([ServerRef.DEFAULT_ID] for the default one) and mode. */
    val connectionId: String get() = kit.id
    val mode: ConnectionMode get() = kit.mode

    val status: StateFlow<SyncStatus> get() = kit.engine.status
    val session: Session? get() = kit.sessions.session
    val serverUrl: String? get() = kit.sessions.serverUrl

    /** Checks that [url] runs a compatible synckit server for this app, then saves it (and the CA). */
    suspend fun setServer(url: String, customCaPem: String? = null) {
        val clean = url.trim().trimEnd('/')
        require(clean.startsWith("https://") || clean.startsWith("http://")) { "The URL must start with https://" }
        customCaPem?.takeIf { it.isNotBlank() }?.let { TrustConfig.parse(it) }
        val previousCa = kit.sessions.customCaPem
        kit.sessions.customCaPem = customCaPem?.takeIf { it.isNotBlank() }
        try {
            val v = kit.api.version(clean)
            require(v.protocol == Protocol.VERSION) { "The server speaks protocol ${v.protocol}, this app ${Protocol.VERSION}" }
            require(kit.config.appSchema >= v.minAppSchema) { "The server needs a newer version of this app" }
        } catch (e: Exception) {
            kit.sessions.customCaPem = previousCa
            throw e
        }
        kit.sessions.serverUrl = clean
    }

    suspend fun register(username: String, password: String, deviceName: String, inviteCode: String? = null) {
        kit.api.register(username, password, deviceName, inviteCode)
        signedIn()
    }

    suspend fun login(username: String, password: String, deviceName: String) {
        kit.api.login(username, password, deviceName)
        signedIn()
    }

    /** Signs this device out. Local data stays on the phone. */
    suspend fun logout() {
        kit.scheduler.cancelAll()
        kit.api.logout()
        kit.config.database().inTransaction { SyncState.reset(this, kit.id) }
        kit.engine.refreshSignedIn()
    }

    private fun signedIn() {
        kit.engine.refreshSignedIn()
        kit.scheduler.onAppStart()
    }

    /** Whether files upload and download only on unmetered networks (Wi-Fi). */
    val attachmentsUnmeteredOnly: Boolean get() = kit.sessions.attachmentsUnmeteredOnly

    /** Syncs this connection now (the "Sync now" button); [Synckit.syncNow] syncs every connection. */
    suspend fun syncNow(): dev.synckit.gateway.SyncOutcome = kit.syncNow()

    fun setAttachmentsUnmeteredOnly(value: Boolean) {
        kit.sessions.attachmentsUnmeteredOnly = value
        kit.scheduler.scheduleAttachments()
    }

    /**
     * Storage used by the signed-in user against their quota: records and files of every space they own
     * (a shared space counts against its owner). [SyncStatus.quotaExceeded] says when a sync was held back.
     */
    suspend fun usage(): StorageUsage = kit.api.usage()

    suspend fun spaces(): List<Space> = kit.api.spaces().spaces
    suspend fun createSpace(name: String): Space = kit.api.createSpace(name)
    suspend fun renameSpace(spaceId: String, name: String): Space = kit.api.updateSpace(spaceId, name = name)
    suspend fun members(spaceId: String): List<Member> = kit.api.members(spaceId).members
    suspend fun addMember(spaceId: String, username: String, role: Role = Role.EDITOR): Member = kit.api.addMember(spaceId, username, role)
    suspend fun removeMember(spaceId: String, userId: String) = kit.api.removeMember(spaceId, userId)
    suspend fun invite(spaceId: String, role: Role = Role.EDITOR): Invite = kit.api.createInvite(spaceId, role)
    /** Open and used invites of a space that have not expired, without codes (owner only). */
    suspend fun invites(spaceId: String): List<SpaceInvite> = kit.api.invites(spaceId).invites
    suspend fun revokeInvite(spaceId: String, inviteId: String) = kit.api.revokeInvite(spaceId, inviteId)
    suspend fun join(code: String): Space = kit.api.acceptInvite(code).also { kit.scheduler.onLocalChange(0) }
    suspend fun leave(spaceId: String) = kit.api.leave(spaceId).also { kit.scheduler.onLocalChange(0) }

    /**
     * Deletes a shared space and all its records on the server (owner only; the personal space cannot be deleted).
     * The next sync removes its data from this phone through the adapters' `deleteSpace`, as when leaving; members'
     * phones do the same.
     */
    suspend fun deleteSpace(spaceId: String) = kit.api.deleteSpace(spaceId).also { kit.scheduler.onLocalChange(0) }

    suspend fun publishFeed(spaceId: String, visibility: FeedVisibility): Space = kit.api.updateSpace(spaceId, feedVisibility = visibility)
    suspend fun feeds(visibility: FeedVisibility? = null): List<Feed> = kit.api.feeds(visibility).feeds
    suspend fun follow(spaceId: String): Space = kit.api.subscribe(spaceId).also { kit.scheduler.onLocalChange(0) }
    suspend fun unfollow(spaceId: String) = kit.api.unsubscribe(spaceId).also { kit.scheduler.onLocalChange(0) }

    /**
     * Public connection ([ConnectionMode.PUBLIC]): follows a public feed without an account. The list lives on the
     * phone; the next sync pulls the feed, and unfollowing deletes its copies through the adapters' `deleteSpace`.
     */
    fun followPublic(spaceId: String) {
        kit.engine.setPublicFeedFollowed(spaceId, true)
        kit.scheduler.onAppStart()
        kit.scheduler.onLocalChange(0)
    }

    fun unfollowPublic(spaceId: String) {
        kit.engine.setPublicFeedFollowed(spaceId, false)
        kit.scheduler.onLocalChange(0)
    }

    /** Public feeds this connection follows without an account. */
    fun followedPublic(): Set<String> = kit.engine.publicFeedsFollowed()

    suspend fun devices(): List<Device> = kit.api.devices().devices
    suspend fun revokeDevice(deviceId: String) = kit.api.revokeDevice(deviceId)
}

package dev.synckit.server.spaces

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.CreateInviteRequest
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.Feed
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceInvite
import dev.synckit.protocol.model.SpaceKind
import dev.synckit.protocol.model.UpdateSpaceRequest
import dev.synckit.server.Ids
import dev.synckit.server.auth.SyncUser
import dev.synckit.server.db.Db
import dev.synckit.server.db.exec
import dev.synckit.server.db.query
import dev.synckit.server.db.queryOne
import dev.synckit.server.http.ApiException
import dev.synckit.server.http.badRequest
import dev.synckit.server.http.forbidden
import dev.synckit.server.http.notFound
import io.ktor.http.HttpStatusCode
import java.sql.Connection
import java.sql.ResultSet

/**
 * Spaces, members, invites and feeds.
 *
 * Read access to a space ([readableSpaceIds]):
 * - owners and editors always;
 * - viewers of a plain space (feed visibility `none`);
 * - for a feed (`members` or `public`): viewers the owner picked, and for a `public` feed any user, once
 *   they subscribe. Following is opt-in, so a feed never fills someone's phone unasked.
 * Write access: owners and editors.
 */
/** Notified inside the transaction of space updates and deletions (the app's space hooks). */
interface SpaceListener {
    fun updated(c: Connection, userId: String, change: dev.synckit.server.dsl.SpaceChange)
    fun deleting(c: Connection, userId: String, space: dev.synckit.server.dsl.SpaceInfo)
}

class SpaceService(private val db: Db, private val now: () -> Long) {
    /** Set by [dev.synckit.server.Synckit] to run the app's hooks. */
    var listener: SpaceListener? = null

    private fun info(c: Connection, spaceId: String): dev.synckit.server.dsl.SpaceInfo? =
        c.queryOne("SELECT id, kind, name, owner_id, feed_visibility FROM spaces WHERE id = ?", spaceId) {
            dev.synckit.server.dsl.SpaceInfo(
                it.getString(1), it.getString(2), it.getString(3), it.getString(4),
                FeedVisibility.decode(it.getString(5)) ?: FeedVisibility.NONE,
            )
        }

    // ---- access checks (used by sync and blobs) ----

    fun roleOf(c: Connection, spaceId: String, userId: String): Role? =
        c.queryOne("SELECT role FROM space_members WHERE space_id = ? AND user_id = ?", spaceId, userId) { role(it.getString(1)) }

    fun requireWrite(c: Connection, spaceId: String, userId: String) {
        val role = roleOf(c, spaceId, userId)
        if (role != Role.OWNER && role != Role.EDITOR) forbidden("No write access to space $spaceId")
    }

    fun readableSpaceIds(c: Connection, userId: String): List<String> = c.query(
        """SELECT s.id FROM spaces s JOIN space_members m ON m.space_id = s.id AND m.user_id = ?
           WHERE m.role IN ('owner', 'editor') OR s.feed_visibility = 'none'
              OR EXISTS (SELECT 1 FROM feed_subscriptions f WHERE f.space_id = s.id AND f.user_id = m.user_id)
           UNION
           SELECT s.id FROM spaces s JOIN feed_subscriptions f ON f.space_id = s.id AND f.user_id = ?
           WHERE s.feed_visibility = 'public'""",
        userId, userId,
    ) { it.getString(1) }

    fun canRead(c: Connection, spaceId: String, userId: String): Boolean = spaceId in readableSpaceIds(c, userId)

    fun isPublicFeed(c: Connection, spaceId: String): Boolean =
        c.queryOne("SELECT feed_visibility FROM spaces WHERE id = ?", spaceId) { it.getString(1) } == "public"

    fun isPersonal(c: Connection, spaceId: String): Boolean =
        c.queryOne("SELECT kind FROM spaces WHERE id = ?", spaceId) { it.getString(1) } == "personal"

    fun feedVisibility(c: Connection, spaceId: String): FeedVisibility? =
        c.queryOne("SELECT feed_visibility FROM spaces WHERE id = ?", spaceId) { visibility(it.getString(1)) }

    // ---- spaces ----

    /** The caller's readable spaces, for GET /sync/spaces. */
    fun listReadable(user: SyncUser): List<Space> = db.read { c ->
        val ids = readableSpaceIds(c, user.userId)
        if (ids.isEmpty()) emptyList() else c.query("$SPACE_SELECT WHERE s.id = ANY(?) ORDER BY s.kind DESC, s.created_at", user.userId, user.userId, user.userId, ids) { space(it) }
    }

    fun get(c: Connection, spaceId: String, userId: String): Space =
        c.queryOne("$SPACE_SELECT WHERE s.id = ?", userId, userId, userId, spaceId) { space(it) } ?: notFound("No such space")

    fun create(user: SyncUser, req: CreateSpaceRequest): Space {
        val name = req.name.trim().ifEmpty { badRequest("Name is required") }.take(200)
        val id = req.id?.also { if (!Protocol.ID_REGEX.matches(it)) badRequest("Bad space id") } ?: Ids.uuid7(now())
        return db.tx { c ->
            // A client may retry the creation of a space it made offline: same id and owner is fine.
            val existingOwner = c.queryOne("SELECT owner_id FROM spaces WHERE id = ?", id) { it.getString(1) }
            if (existingOwner != null) {
                if (existingOwner != user.userId) throw ApiException(HttpStatusCode.Conflict, ErrorCode.CONFLICT, "Space id taken")
                return@tx get(c, id, user.userId)
            }
            c.exec("INSERT INTO spaces (id, kind, name, owner_id, created_at) VALUES (?, 'shared', ?, ?, ?)", id, name, user.userId, now())
            c.exec("INSERT INTO space_members (space_id, user_id, role, joined_at) VALUES (?, ?, 'owner', ?)", id, user.userId, now())
            get(c, id, user.userId)
        }
    }

    fun update(user: SyncUser, spaceId: String, req: UpdateSpaceRequest): Space = db.tx { c ->
        requireOwner(c, spaceId, user)
        val before = info(c, spaceId)
        req.name?.let { n ->
            c.exec("UPDATE spaces SET name = ? WHERE id = ?", n.trim().ifEmpty { badRequest("Name is required") }.take(200), spaceId)
        }
        req.feedVisibility?.let { v ->
            if (v != FeedVisibility.NONE && isPersonal(c, spaceId)) badRequest("A personal space cannot be published; publish a shared space")
            c.exec("UPDATE spaces SET feed_visibility = ? WHERE id = ?", v.value, spaceId)
            // Followers who can no longer see the feed lose it (stop sharing at any time).
            when (v) {
                FeedVisibility.NONE -> c.exec("DELETE FROM feed_subscriptions WHERE space_id = ?", spaceId)
                FeedVisibility.MEMBERS -> c.exec(
                    "DELETE FROM feed_subscriptions f WHERE f.space_id = ? AND NOT EXISTS (SELECT 1 FROM space_members m WHERE m.space_id = f.space_id AND m.user_id = f.user_id)",
                    spaceId,
                )
                FeedVisibility.PUBLIC -> Unit
            }
        }
        val after = info(c, spaceId)
        if (before != null && after != null && before != after) {
            listener?.updated(c, user.userId, dev.synckit.server.dsl.SpaceChange(before, after))
        }
        get(c, spaceId, user.userId)
    }

    fun delete(user: SyncUser, spaceId: String) = db.tx { c ->
        requireOwner(c, spaceId, user)
        if (isPersonal(c, spaceId)) badRequest("The personal space cannot be deleted")
        info(c, spaceId)?.let { listener?.deleting(c, user.userId, it) }
        c.exec("DELETE FROM spaces WHERE id = ?", spaceId)
    }

    // ---- members ----

    fun members(user: SyncUser, spaceId: String): List<Member> = db.read { c ->
        roleOf(c, spaceId, user.userId) ?: notFound("No such space")
        c.query(
            "SELECT u.id, u.username, m.role, m.joined_at FROM space_members m JOIN users u ON u.id = m.user_id WHERE m.space_id = ? ORDER BY m.role, u.username",
            spaceId,
        ) { Member(it.getString(1), it.getString(2), role(it.getString(3)), it.getLong(4).takeUnless { _ -> it.wasNull() }) }
    }

    fun addMember(user: SyncUser, spaceId: String, req: AddMemberRequest): Member = db.tx { c ->
        requireOwner(c, spaceId, user)
        if (isPersonal(c, spaceId)) badRequest("Personal spaces cannot be shared; create a shared space")
        if (req.role == Role.OWNER) badRequest("A space has one owner")
        val (id, name) = c.queryOne("SELECT id, username FROM users WHERE username = ? AND NOT disabled", req.username.trim().lowercase()) {
            it.getString(1) to it.getString(2)
        } ?: notFound("No such user")
        if (id == user.userId) badRequest("You already own this space")
        // A member added again keeps the time they first joined.
        val joined = c.queryOne(
            """INSERT INTO space_members (space_id, user_id, role, joined_at) VALUES (?, ?, ?, ?)
               ON CONFLICT (space_id, user_id) DO UPDATE SET role = EXCLUDED.role RETURNING joined_at""",
            spaceId, id, req.role.value, now(),
        ) { r -> r.getLong(1).takeUnless { r.wasNull() } }
        Member(id, name, req.role, joined)
    }

    fun updateMember(user: SyncUser, spaceId: String, memberId: String, role: Role): Member = db.tx { c ->
        requireOwner(c, spaceId, user)
        if (role == Role.OWNER || memberId == user.userId) badRequest("The owner's role cannot change")
        if (c.exec("UPDATE space_members SET role = ? WHERE space_id = ? AND user_id = ?", role.value, spaceId, memberId) == 0) notFound("Not a member")
        c.queryOne(
            "SELECT u.username, m.joined_at FROM users u JOIN space_members m ON m.user_id = u.id AND m.space_id = ? WHERE u.id = ?",
            spaceId, memberId,
        ) { Member(memberId, it.getString(1), role, it.getLong(2).takeUnless { _ -> it.wasNull() }) }!!
    }

    fun removeMember(user: SyncUser, spaceId: String, memberId: String) = db.tx { c ->
        requireOwner(c, spaceId, user)
        if (memberId == user.userId) badRequest("The owner cannot be removed; delete the space instead")
        c.exec("DELETE FROM space_members WHERE space_id = ? AND user_id = ?", spaceId, memberId)
        c.exec("DELETE FROM feed_subscriptions WHERE space_id = ? AND user_id = ? AND (SELECT feed_visibility FROM spaces WHERE id = ?) <> 'public'", spaceId, memberId, spaceId)
    }

    fun leave(user: SyncUser, spaceId: String) = db.tx { c ->
        val role = roleOf(c, spaceId, user.userId) ?: notFound("Not a member")
        if (role == Role.OWNER) badRequest("The owner cannot leave; delete the space instead")
        c.exec("DELETE FROM space_members WHERE space_id = ? AND user_id = ?", spaceId, user.userId)
        c.exec("DELETE FROM feed_subscriptions WHERE space_id = ? AND user_id = ?", spaceId, user.userId)
    }

    // ---- invites ----

    fun createInvite(user: SyncUser, spaceId: String, req: CreateInviteRequest): Invite = db.tx { c ->
        requireOwner(c, spaceId, user)
        if (isPersonal(c, spaceId)) badRequest("Personal spaces cannot be shared; create a shared space")
        val role = req.role ?: Role.EDITOR
        if (role == Role.OWNER) badRequest("Invites grant editor or viewer")
        insertInvite(c, user.userId, spaceId, role, req.expiresInHours ?: 168)
    }

    /** One-time sign-up invite (admin). */
    fun createSignupInvite(createdBy: String, hours: Int): Invite = db.tx { c -> insertInvite(c, createdBy, null, null, hours) }

    private fun insertInvite(c: Connection, createdBy: String, spaceId: String?, role: Role?, hours: Int): Invite {
        if (hours !in 1..24 * 365) badRequest("expiresInHours must be 1..8760")
        val code = Ids.inviteCode()
        val id = Ids.uuid7(now())
        val expiresAt = now() + hours * 3_600_000L
        c.exec(
            "INSERT INTO invites (id, code_hash, space_id, role, created_by, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)",
            id, Ids.sha256(code), spaceId, role?.value, createdBy, now(), expiresAt,
        )
        return Invite(code, expiresAt, if (spaceId != null) id else null, spaceId, role)
    }

    /** The space's invites that have not expired, open or used, newest first (owner only). Never their codes. */
    fun listInvites(user: SyncUser, spaceId: String): List<SpaceInvite> = db.read { c ->
        requireOwner(c, spaceId, user)
        c.query(
            """SELECT i.id, i.role, cb.username, i.created_at, i.expires_at, ub.username, i.used_at
               FROM invites i JOIN users cb ON cb.id = i.created_by LEFT JOIN users ub ON ub.id = i.used_by
               WHERE i.space_id = ? AND i.expires_at > ?
               ORDER BY i.created_at DESC NULLS LAST, i.expires_at DESC""",
            spaceId, now(),
        ) {
            SpaceInvite(
                id = it.getString(1), role = role(it.getString(2)), createdBy = it.getString(3), expiresAt = it.getLong(5),
                createdAt = it.getLong(4).takeUnless { _ -> it.wasNull() }, usedBy = it.getString(6),
                usedAt = it.getLong(7).takeUnless { _ -> it.wasNull() },
            )
        }
    }

    /** Deletes an unused invite of the space (owner only); a used one stays (409). */
    fun revokeInvite(user: SyncUser, spaceId: String, inviteId: String) = db.tx { c ->
        requireOwner(c, spaceId, user)
        val used = c.queryOne("SELECT used_at IS NOT NULL FROM invites WHERE id = ? AND space_id = ?", inviteId, spaceId) { it.getBoolean(1) }
            ?: notFound("No such invite")
        if (used) throw ApiException(HttpStatusCode.Conflict, ErrorCode.CONFLICT, "This invite was already used; remove the member instead")
        c.exec("DELETE FROM invites WHERE id = ? AND space_id = ?", inviteId, spaceId)
    }

    fun acceptInvite(user: SyncUser, code: String): Space = db.tx { c ->
        val hash = Ids.sha256(Ids.normalizeCode(code))
        val (spaceId, role) = c.queryOne(
            "SELECT space_id, role FROM invites WHERE code_hash = ? AND space_id IS NOT NULL AND used_at IS NULL AND expires_at > ? FOR UPDATE",
            hash, now(),
        ) { it.getString(1) to role(it.getString(2)) }
            ?: throw ApiException(HttpStatusCode.NotFound, ErrorCode.INVITE_INVALID, "Invalid or expired invite code")
        c.exec("UPDATE invites SET used_by = ?, used_at = ? WHERE code_hash = ?", user.userId, now(), hash)
        if (roleOf(c, spaceId, user.userId) == null) {
            c.exec("INSERT INTO space_members (space_id, user_id, role, joined_at) VALUES (?, ?, ?, ?)", spaceId, user.userId, role.value, now())
        }
        get(c, spaceId, user.userId)
    }

    // ---- feeds ----

    /** Feeds the caller may follow; [user] null lists public feeds for anonymous visitors. */
    fun feeds(user: SyncUser?, visibility: FeedVisibility?): List<Feed> = db.read { c ->
        val uid = user?.userId ?: ""
        c.query(
            """SELECT s.id, s.name, o.username, s.feed_visibility,
                      EXISTS (SELECT 1 FROM feed_subscriptions f WHERE f.space_id = s.id AND f.user_id = ?)
               FROM spaces s JOIN users o ON o.id = s.owner_id
               WHERE (s.feed_visibility = 'public'
                      OR (s.feed_visibility = 'members' AND EXISTS (SELECT 1 FROM space_members m WHERE m.space_id = s.id AND m.user_id = ?)))
                 AND (?::text IS NULL OR s.feed_visibility = ?)
               ORDER BY o.username, s.name""",
            uid, uid, visibility?.value, visibility?.value,
        ) { Feed(it.getString(1), it.getString(2), it.getString(3), visibility(it.getString(4)), it.getBoolean(5)) }
            .filter { user != null || it.visibility == FeedVisibility.PUBLIC }
            .let { withSizes(c, it) }
    }

    /** Followers, live records per type and the last change of each feed, in two grouped queries. */
    private fun withSizes(c: Connection, feeds: List<Feed>): List<Feed> {
        if (feeds.isEmpty()) return feeds
        val ids = feeds.map { it.spaceId }
        val followers = c.query("SELECT space_id, COUNT(*) FROM feed_subscriptions WHERE space_id = ANY(?) GROUP BY space_id", ids) {
            it.getString(1) to it.getInt(2)
        }.toMap()
        data class Group(val space: String, val type: String, val count: Long, val updated: Long)
        val groups = c.query(
            "SELECT space_id, type, COUNT(*), MAX(updated_at) FROM records WHERE space_id = ANY(?) AND NOT deleted GROUP BY space_id, type",
            ids,
        ) { Group(it.getString(1), it.getString(2), it.getLong(3), it.getLong(4)) }.groupBy { it.space }
        return feeds.map { f ->
            val g = groups[f.spaceId].orEmpty()
            f.copy(
                followers = followers[f.spaceId] ?: 0,
                recordCount = g.sumOf { it.count },
                typeCounts = g.associate { it.type to it.count },
                updatedAt = g.maxOfOrNull { it.updated },
            )
        }
    }

    fun subscribe(user: SyncUser, spaceId: String): Space = db.tx { c ->
        val vis = feedVisibility(c, spaceId) ?: notFound("No such feed")
        val allowed = vis == FeedVisibility.PUBLIC || (vis == FeedVisibility.MEMBERS && roleOf(c, spaceId, user.userId) != null)
        if (!allowed) notFound("No such feed")
        c.exec("INSERT INTO feed_subscriptions (space_id, user_id, created_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", spaceId, user.userId, now())
        get(c, spaceId, user.userId)
    }

    fun unsubscribe(user: SyncUser, spaceId: String) = db.tx { c ->
        c.exec("DELETE FROM feed_subscriptions WHERE space_id = ? AND user_id = ?", spaceId, user.userId)
    }

    private fun requireOwner(c: Connection, spaceId: String, user: SyncUser) {
        when (roleOf(c, spaceId, user.userId)) {
            Role.OWNER -> Unit
            null -> notFound("No such space")
            else -> forbidden("Only the owner can do this")
        }
    }

    companion object {
        /** Columns for [space]; parameters: caller id (role), caller id (subscribed), caller id (followers, owner only). */
        private const val SPACE_SELECT = """
            SELECT s.id, s.kind, s.name, s.feed_visibility, o.username,
                   (SELECT role FROM space_members m WHERE m.space_id = s.id AND m.user_id = ?) AS role,
                   EXISTS (SELECT 1 FROM feed_subscriptions f WHERE f.space_id = s.id AND f.user_id = ?) AS subscribed,
                   CASE WHEN s.kind = 'shared' AND s.owner_id = ? THEN (SELECT COUNT(*) FROM feed_subscriptions f WHERE f.space_id = s.id) END
            FROM spaces s JOIN users o ON o.id = s.owner_id"""

        private fun space(rs: ResultSet) = Space(
            id = rs.getString(1),
            kind = if (rs.getString(2) == "personal") SpaceKind.PERSONAL else SpaceKind.SHARED,
            name = rs.getString(3),
            feedVisibility = visibility(rs.getString(4)),
            owner = rs.getString(5),
            subscribed = rs.getBoolean(7),
            role = rs.getString(6)?.let(::role),
            followers = rs.getInt(8).takeUnless { rs.wasNull() },
        )

        fun role(s: String): Role = Role.entries.first { it.value == s }
        fun visibility(s: String): FeedVisibility = FeedVisibility.entries.first { it.value == s }
    }
}

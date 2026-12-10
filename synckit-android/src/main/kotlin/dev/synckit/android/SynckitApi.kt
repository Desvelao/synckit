package dev.synckit.android

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.AcceptInviteRequest
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.Change
import dev.synckit.protocol.model.StorageUsage
import dev.synckit.protocol.model.CreateInviteRequest
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.DeviceList
import dev.synckit.protocol.model.ErrorCode
import dev.synckit.protocol.model.ErrorResponse
import dev.synckit.protocol.model.FeedList
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Invite
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.MemberList
import dev.synckit.protocol.model.PullResponse
import dev.synckit.protocol.model.PushRequest
import dev.synckit.protocol.model.PushResponse
import dev.synckit.protocol.model.RefreshRequest
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import dev.synckit.protocol.model.SpaceInviteList
import dev.synckit.protocol.model.SpaceList
import dev.synckit.protocol.model.TokenResponse
import dev.synckit.protocol.model.UpdateSpaceRequest
import dev.synckit.protocol.model.UploadStatus
import dev.synckit.protocol.model.VersionInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** A server answer that is not 2xx. [error] is the decoded `{code, message}` when there is one. */
class SyncHttpException(val status: Int, val error: ErrorResponse?) :
    IOException("HTTP $status ${error?.code?.value ?: ""}: ${error?.message ?: ""}") {
    val code: ErrorCode? get() = error?.code
    /** 401 after a failed refresh: the device must sign in again. */
    val signedOut get() = status == 401
    val clientTooOld get() = status == 426
}

/**
 * HTTP client for the synckit protocol: protocol headers on every call, bearer token, and one token
 * refresh (serialized by a mutex) when the access token is rejected.
 */
class SynckitApi(
    private val sessions: SessionStore,
    private val appSchema: Int,
    clientBuilder: OkHttpClient.Builder = OkHttpClient.Builder(),
) {
    private val baseClient = clientBuilder.connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    @Volatile private var client: OkHttpClient = baseClient
    @Volatile private var clientCa: String? = null
    private val refreshLock = Mutex()
    private val json = "application/json".toMediaType()

    private fun http(): OkHttpClient {
        val ca = sessions.customCaPem
        if (ca != clientCa) {
            client = TrustConfig.apply(baseClient.newBuilder(), ca).build()
            clientCa = ca
        }
        return client
    }

    /** The server's root URL as the user entered it; API calls go to [base] (root + /api). */
    private fun root(): String = (sessions.session?.serverUrl ?: sessions.serverUrl ?: error("No server URL set")).trimEnd('/')
    private fun base(): String = root() + Protocol.API_PREFIX

    // ---------------------------------------------------------------- auth

    suspend fun version(serverUrl: String = base()): VersionInfo =
        call(Request.Builder().url(serverUrl.trimEnd('/') + Protocol.API_PREFIX + "/version").get(), VersionInfo.serializer(), auth = false)

    suspend fun register(username: String, password: String, deviceName: String, inviteCode: String?): TokenResponse =
        post("/auth/register", RegisterRequest.serializer(), RegisterRequest(username, password, deviceName, inviteCode), TokenResponse.serializer(), auth = false)
            .also { store(it) }

    suspend fun login(username: String, password: String, deviceName: String): TokenResponse =
        post("/auth/login", LoginRequest.serializer(), LoginRequest(username, password, deviceName), TokenResponse.serializer(), auth = false)
            .also { store(it) }

    suspend fun logout() {
        runCatching { send(Request.Builder().url(base() + "/auth/logout").post(ByteArray(0).toRequestBody()), auth = true).close() }
        sessions.session = null
    }

    private fun store(t: TokenResponse) {
        sessions.session = Session(
            root(), t.user.id, t.user.username, t.user.isAdmin, t.deviceId, t.personalSpaceId,
            t.accessToken, t.accessTokenExpiresAt, t.refreshToken,
        )
    }

    private suspend fun refresh(rejectedToken: String) = refreshLock.withLock {
        val s = sessions.session ?: throw SyncHttpException(401, null)
        if (s.accessToken != rejectedToken) return@withLock // another call refreshed already
        try {
            val t = post("/auth/refresh", RefreshRequest.serializer(), RefreshRequest(s.refreshToken), TokenResponse.serializer(), auth = false)
            store(t)
        } catch (e: SyncHttpException) {
            if (e.status == 401) sessions.session = null // revoked: sign in again
            throw e
        }
    }

    // ---------------------------------------------------------------- sync

    suspend fun push(changes: List<Change>): PushResponse =
        post("/sync/push", PushRequest.serializer(), PushRequest(changes, retriesQuotaRejections = true), PushResponse.serializer())

    suspend fun pull(since: Long, limit: Int = Protocol.DEFAULT_PULL_LIMIT, space: String? = null): PullResponse =
        get("/sync/pull?since=$since&limit=$limit" + (space?.let { "&space=" + enc(it) } ?: ""), PullResponse.serializer())

    suspend fun spaces(): SpaceList = get("/sync/spaces", SpaceList.serializer())

    // ---------------------------------------------------------------- sharing

    suspend fun createSpace(name: String, id: String? = null): Space =
        post("/spaces", CreateSpaceRequest.serializer(), CreateSpaceRequest(name, id), Space.serializer())
    suspend fun updateSpace(spaceId: String, name: String? = null, feedVisibility: FeedVisibility? = null): Space =
        send("PATCH", "/spaces/${enc(spaceId)}", UpdateSpaceRequest.serializer(), UpdateSpaceRequest(name, feedVisibility), Space.serializer())
    suspend fun members(spaceId: String): MemberList = get("/spaces/${enc(spaceId)}/members", MemberList.serializer())
    suspend fun addMember(spaceId: String, username: String, role: Role): Member =
        post("/spaces/${enc(spaceId)}/members", AddMemberRequest.serializer(), AddMemberRequest(username, role), Member.serializer())
    suspend fun removeMember(spaceId: String, userId: String) = noContent("DELETE", "/spaces/${enc(spaceId)}/members/${enc(userId)}")
    suspend fun leave(spaceId: String) = noContent("POST", "/spaces/${enc(spaceId)}/leave")
    /** Deletes a shared space and its records (owner only). */
    suspend fun deleteSpace(spaceId: String) = noContent("DELETE", "/spaces/${enc(spaceId)}")
    suspend fun createInvite(spaceId: String, role: Role = Role.EDITOR, hours: Int = 168): Invite =
        post("/spaces/${enc(spaceId)}/invites", CreateInviteRequest.serializer(), CreateInviteRequest(role, hours), Invite.serializer())
    /** The space's invites that have not expired, without their codes (owner only). */
    suspend fun invites(spaceId: String): SpaceInviteList = get("/spaces/${enc(spaceId)}/invites", SpaceInviteList.serializer())
    /** Revokes an unused invite (owner only). */
    suspend fun revokeInvite(spaceId: String, inviteId: String) = noContent("DELETE", "/spaces/${enc(spaceId)}/invites/${enc(inviteId)}")
    suspend fun acceptInvite(code: String): Space = post("/invites/accept", AcceptInviteRequest.serializer(), AcceptInviteRequest(code), Space.serializer())
    /** Feeds the caller may follow; without a session (public connection) only public feeds, when the server allows it. */
    suspend fun feeds(visibility: FeedVisibility? = null): FeedList =
        call(
            Request.Builder().url(base() + "/feeds" + (visibility?.let { "?visibility=${it.value}" } ?: "")).get(),
            FeedList.serializer(), auth = sessions.session != null,
        )

    /** Records of a public feed after [since], without following it (anonymous when there is no session). */
    suspend fun feedRecords(spaceId: String, since: Long, limit: Int = Protocol.DEFAULT_PULL_LIMIT): PullResponse =
        call(
            Request.Builder().url(base() + "/feeds/${enc(spaceId)}/records?since=$since&limit=$limit").get(),
            PullResponse.serializer(), auth = sessions.session != null,
        )
    suspend fun subscribe(spaceId: String): Space =
        call(Request.Builder().url(base() + "/feeds/${enc(spaceId)}/subscribe").post(ByteArray(0).toRequestBody(json)), Space.serializer())
    suspend fun unsubscribe(spaceId: String) = noContent("DELETE", "/feeds/${enc(spaceId)}/subscribe")
    suspend fun devices(): DeviceList = get("/devices", DeviceList.serializer())
    /** Storage the signed-in user occupies (records and files of the spaces they own) and their quota. */
    suspend fun usage(): StorageUsage = get("/me/usage", StorageUsage.serializer())
    suspend fun revokeDevice(deviceId: String) = noContent("DELETE", "/devices/${enc(deviceId)}")

    // ---------------------------------------------------------------- blobs

    /** Null when the server stores the file; otherwise the offset an interrupted upload reached. */
    suspend fun blobOffset(sha: String): Long? {
        send(Request.Builder().url(base() + "/blobs/$sha").head(), auth = true, allowStatus = setOf(404)).use { r ->
            return if (r.code == 200) null else r.header(Protocol.HEADER_UPLOAD_OFFSET)?.toLongOrNull() ?: 0
        }
    }

    /** Uploads [file] from [offset] in chunks of [chunkSize], resuming at the server's offset on 409. */
    suspend fun uploadBlob(sha: String, file: File, mime: String, offset: Long, chunkSize: Int = 512 * 1024): UploadStatus {
        var pos = offset
        val total = file.length()
        var last: UploadStatus? = null
        while (pos < total || last == null) {
            val len = minOf(chunkSize.toLong(), total - pos).toInt()
            val bytes = ByteArray(len)
            java.io.RandomAccessFile(file, "r").use { it.seek(pos); it.readFully(bytes) }
            val req = Request.Builder().url(base() + "/blobs/$sha")
                .put(bytes.toRequestBody(mime.toMediaType()))
                .header("Content-Range", "bytes $pos-${pos + len - 1}/$total")
            send(req, auth = true, allowStatus = setOf(409)).use { r ->
                if (r.code == 409) {
                    pos = r.header(Protocol.HEADER_UPLOAD_OFFSET)?.toLongOrNull() ?: throw SyncHttpException(409, null)
                } else {
                    last = SynckitJson.decodeFromString(UploadStatus.serializer(), r.body.string())
                    pos = if (last!!.complete) total else last!!.offset
                }
            }
            if (last?.complete == true) break
        }
        return last!!
    }

    suspend fun downloadBlob(sha: String, into: File) {
        send(Request.Builder().url(base() + "/blobs/$sha").get(), auth = true).use { r ->
            withContext(Dispatchers.IO) { into.outputStream().use { out -> r.body.byteStream().copyTo(out) } }
        }
    }

    // ---------------------------------------------------------------- plumbing

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private suspend fun <T> get(path: String, out: KSerializer<T>): T = call(Request.Builder().url(base() + path).get(), out)

    private suspend fun <I, T> post(path: String, inS: KSerializer<I>, value: I, out: KSerializer<T>, auth: Boolean = true): T =
        call(Request.Builder().url(base() + path).post(body(inS, value)), out, auth)

    private suspend fun <I, T> send(method: String, path: String, inS: KSerializer<I>, value: I, out: KSerializer<T>): T =
        call(Request.Builder().url(base() + path).method(method, body(inS, value)), out)

    private suspend fun noContent(method: String, path: String) {
        send(Request.Builder().url(base() + path).method(method, if (method == "DELETE") null else ByteArray(0).toRequestBody(json)), auth = true).close()
    }

    private fun <I> body(s: KSerializer<I>, v: I): RequestBody = SynckitJson.encodeToString(s, v).toRequestBody(json)

    private suspend fun <T> call(req: Request.Builder, out: KSerializer<T>, auth: Boolean = true): T =
        send(req, auth).use { r -> SynckitJson.decodeFromString(out, r.body.string()) }

    /** Sends with protocol headers; on 401 refreshes the token once and retries. */
    private suspend fun send(req: Request.Builder, auth: Boolean, allowStatus: Set<Int> = emptySet()): Response = withContext(Dispatchers.IO) {
        req.header(Protocol.HEADER_PROTOCOL, Protocol.VERSION.toString()).header(Protocol.HEADER_APP_SCHEMA, appSchema.toString())
        val token = if (auth) sessions.session?.accessToken ?: throw SyncHttpException(401, null) else null
        token?.let { req.header("Authorization", "Bearer $it") }
        var res = http().newCall(req.build()).execute()
        if (res.code == 401 && token != null) {
            res.close()
            refresh(token)
            req.header("Authorization", "Bearer ${sessions.session!!.accessToken}")
            res = http().newCall(req.build()).execute()
        }
        if (!res.isSuccessful && res.code !in allowStatus) {
            val text = res.body.string()
            res.close()
            throw SyncHttpException(res.code, runCatching { SynckitJson.decodeFromString(ErrorResponse.serializer(), text) }.getOrNull())
        }
        res
    }
}

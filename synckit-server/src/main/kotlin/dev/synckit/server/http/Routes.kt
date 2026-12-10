package dev.synckit.server.http

import dev.synckit.protocol.Protocol
import dev.synckit.protocol.model.AcceptInviteRequest
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.SpaceInviteList
import dev.synckit.protocol.model.AdminJobList
import dev.synckit.protocol.model.AdminUpdateUserRequest
import dev.synckit.protocol.model.ApiTokenList
import dev.synckit.protocol.model.ChangePasswordRequest
import dev.synckit.protocol.model.CreateApiTokenRequest
import dev.synckit.protocol.model.CreateInviteRequest
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.DeviceList
import dev.synckit.protocol.model.FeedList
import dev.synckit.protocol.model.FeedVisibility
import dev.synckit.protocol.model.Health
import dev.synckit.protocol.model.LoginRequest
import dev.synckit.protocol.model.MemberList
import dev.synckit.protocol.model.PushRequest
import dev.synckit.protocol.model.RefreshRequest
import dev.synckit.protocol.model.RegisterRequest
import dev.synckit.protocol.model.ResetPasswordRequest
import dev.synckit.protocol.model.SpaceList
import dev.synckit.protocol.model.UpdateMemberRequest
import dev.synckit.protocol.model.UpdateServerSettingsRequest
import dev.synckit.protocol.model.UpdateSpaceRequest
import dev.synckit.protocol.model.AdminUserList
import dev.synckit.protocol.model.VersionInfo
import dev.synckit.server.Synckit
import dev.synckit.server.admin.adminUiApi
import dev.synckit.server.auth.SyncUser
import dev.synckit.server.db.queryOne
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.http.content.LocalPathContent
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RouteSelectorEvaluation
import io.ktor.server.routing.RoutingResolveContext
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files

/** Admins only, checked once authentication ran (for routes apps add with `adminRoutes { }`). */
private val requireAdminPlugin = io.ktor.server.application.createRouteScopedPlugin("SynckitRequireAdmin") {
    on(io.ktor.server.auth.AuthenticationChecked) { call -> call.requireAdmin() }
}

/** Runs blocking JDBC work off the event loop. */
private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

private fun ApplicationCall.path(name: String): String = parameters[name] ?: badRequest("Missing $name")

internal fun Route.opsRoutes(kit: Synckit) {
    get("/health") {
        val dbOk = io { runCatching { kit.db.read { c -> c.queryOne("SELECT 1") { 1 } } }.isSuccess }
        val store = io { runCatching { Files.getFileStore(kit.config.blobDir) }.getOrNull() }
        val health = Health(
            status = if (dbOk) Health.Status.OK else Health.Status.DEGRADED,
            database = dbOk,
            diskFreeBytes = store?.usableSpace,
            diskTotalBytes = store?.totalSpace,
            blobBytes = if (dbOk) io { kit.blobs.totalBytes() } else null,
        )
        call.respond(if (dbOk) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable, health)
    }
    get("/version") {
        call.respond(VersionInfo(Synckit.VERSION, Protocol.VERSION, kit.app.id, kit.app.schemaVersion, kit.app.minSchemaVersion))
    }
    get("/branding") { call.respond(kit.branding) }
}

/** Groups the core routes so the protocol-header plugin does not apply to /health, /version or app routes. */
private object CoreRoutesSelector : RouteSelector() {
    override suspend fun evaluate(context: RoutingResolveContext, segmentIndex: Int) = RouteSelectorEvaluation.Transparent
    override fun toString() = "(synckit core)"
}

internal fun Route.coreRoutes(kit: Synckit) {
    createChild(CoreRoutesSelector).apply {
        install(protocolHeaders(kit))

        // ---- auth (public) ----
        post("/auth/register") {
            val req = call.receiveJson<RegisterRequest>()
            call.respond(io { kit.auth.register(req, call.clientIp(kit)) })
        }
        post("/auth/login") {
            val req = call.receiveJson<LoginRequest>()
            call.respond(io { kit.auth.login(req, call.clientIp(kit)) })
        }
        post("/auth/refresh") {
            val req = call.receiveJson<RefreshRequest>()
            call.respond(io { kit.auth.refresh(req.refreshToken, call.clientIp(kit)) })
        }

        // ---- public feeds: anonymous when the server allows it ----
        authenticate(optional = true) {
            get("/feeds") {
                val user = call.syncUserOrNull() ?: anonymousOrFail(kit)
                val vis = call.request.queryParameters["visibility"]?.let { v ->
                    FeedVisibility.entries.firstOrNull { it.value == v } ?: badRequest("Bad visibility")
                }
                call.respond(FeedList(io { kit.spaces.feeds(user, vis) }))
            }
            get("/feeds/{spaceId}/records") {
                val user = call.syncUserOrNull() ?: anonymousOrFail(kit)
                val space = call.path("spaceId")
                val since = call.request.queryParameters["since"]?.toLongOrNull() ?: 0
                val limit = call.request.queryParameters["limit"]?.toIntOrNull() ?: Protocol.DEFAULT_PULL_LIMIT
                val readable = user != null && io { kit.db.read { c -> kit.spaces.canRead(c, space, user.userId) } }
                val isPublic = io { kit.db.read { c -> kit.spaces.isPublicFeed(c, space) } }
                if (!readable && !isPublic) notFound("No such feed")
                call.respond(io { kit.records.pull(if (readable) user.userId else null, since, limit, space) })
            }
            get("/blobs/{sha256}") {
                val user = call.syncUserOrNull()
                val d = io { kit.blobs.download(user?.userId, call.path("sha256"), isAdmin = user?.isAdmin == true) }
                call.response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
                call.response.header(HttpHeaders.ETag, "\"${call.path("sha256")}\"")
                call.respond(LocalPathContent(d.path, ContentType.parse(d.mime)))
            }
        }

        authenticate {
            // ---- account & devices ----
            post("/auth/logout") {
                io { kit.auth.logout(call.requireSession()) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/auth/password") {
                val req = call.receiveJson<ChangePasswordRequest>()
                io { kit.auth.changePassword(call.requireSession(), req) }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/me") { call.respond(kit.auth.me(call.syncUser())) }
            get("/me/usage") { call.respond(io { kit.usage.usage(call.syncUser().userId) }) }
            get("/me/export") { call.respond(io { kit.admin.export(call.syncUser().userId, kit.now()) }) }
            get("/me/tokens") {
                val user = call.requireSession()
                call.respond(ApiTokenList(io { kit.apiTokens.list(user.userId) }))
            }
            post("/me/tokens") {
                val user = call.requireSession()
                val req = call.receiveJson<CreateApiTokenRequest>()
                call.respond(io { kit.apiTokens.create(user, req) })
            }
            delete("/me/tokens/{tokenId}") {
                val user = call.requireSession()
                io { kit.apiTokens.revoke(call.path("tokenId"), user.userId) }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/devices") { call.respond(DeviceList(io { kit.auth.devices(call.syncUser()) })) }
            delete("/devices/{deviceId}") {
                io { kit.auth.revokeDevice(call.syncUser(), call.path("deviceId")) }
                call.respond(HttpStatusCode.NoContent)
            }

            // ---- sync ----
            post("/sync/push") {
                val req = call.receiveJson(PushRequest.serializer(), kit.config.maxPushBytes)
                val schema = call.attributes[AppSchemaKey]
                call.respond(io { kit.records.push(call.syncUser().userId, schema, req.changes, enforceQuota = req.retriesQuotaRejections == true) })
            }
            get("/sync/pull") {
                val q = call.request.queryParameters
                val since = q["since"]?.let { it.toLongOrNull() ?: badRequest("Bad since") } ?: 0
                val limit = q["limit"]?.let { it.toIntOrNull() ?: badRequest("Bad limit") } ?: Protocol.DEFAULT_PULL_LIMIT
                call.respond(io { kit.records.pull(call.syncUser().userId, since, limit, q["space"]) })
            }
            get("/sync/spaces") {
                val user = call.syncUser()
                // Read the cursor first: records committed in between are pulled anyway.
                val cursor = io { kit.records.currentSeq() }
                call.respond(SpaceList(io { kit.spaces.listReadable(user) }, cursor))
            }

            // ---- spaces & sharing ----
            post("/spaces") {
                val req = call.receiveJson<CreateSpaceRequest>()
                call.respond(io { kit.spaces.create(call.syncUser(), req) })
            }
            patch("/spaces/{spaceId}") {
                val req = call.receiveJson<UpdateSpaceRequest>()
                call.respond(io { kit.spaces.update(call.syncUser(), call.path("spaceId"), req) })
            }
            delete("/spaces/{spaceId}") {
                io { kit.spaces.delete(call.syncUser(), call.path("spaceId")) }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/spaces/{spaceId}/members") {
                call.respond(MemberList(io { kit.spaces.members(call.syncUser(), call.path("spaceId")) }))
            }
            post("/spaces/{spaceId}/members") {
                val req = call.receiveJson<AddMemberRequest>()
                call.respond(io { kit.spaces.addMember(call.syncUser(), call.path("spaceId"), req) })
            }
            patch("/spaces/{spaceId}/members/{userId}") {
                val req = call.receiveJson<UpdateMemberRequest>()
                call.respond(io { kit.spaces.updateMember(call.syncUser(), call.path("spaceId"), call.path("userId"), req.role) })
            }
            delete("/spaces/{spaceId}/members/{userId}") {
                io { kit.spaces.removeMember(call.syncUser(), call.path("spaceId"), call.path("userId")) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/spaces/{spaceId}/leave") {
                io { kit.spaces.leave(call.syncUser(), call.path("spaceId")) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/spaces/{spaceId}/invites") {
                val req = call.receiveJson<CreateInviteRequest>()
                call.respond(io { kit.spaces.createInvite(call.syncUser(), call.path("spaceId"), req) })
            }
            get("/spaces/{spaceId}/invites") {
                call.respond(SpaceInviteList(io { kit.spaces.listInvites(call.syncUser(), call.path("spaceId")) }))
            }
            delete("/spaces/{spaceId}/invites/{inviteId}") {
                io { kit.spaces.revokeInvite(call.syncUser(), call.path("spaceId"), call.path("inviteId")) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/invites/accept") {
                val req = call.receiveJson<AcceptInviteRequest>()
                call.respond(io { kit.spaces.acceptInvite(call.syncUser(), req.code) })
            }

            // ---- feeds ----
            post("/feeds/{spaceId}/subscribe") {
                call.respond(io { kit.spaces.subscribe(call.syncUser(), call.path("spaceId")) })
            }
            delete("/feeds/{spaceId}/subscribe") {
                io { kit.spaces.unsubscribe(call.syncUser(), call.path("spaceId")) }
                call.respond(HttpStatusCode.NoContent)
            }

            // ---- blobs ----
            head("/blobs/{sha256}") {
                val h = io { kit.blobs.head(call.syncUser().userId, call.path("sha256")) }
                if (h.stored) {
                    call.respond(HttpStatusCode.OK)
                } else {
                    call.response.header(Protocol.HEADER_UPLOAD_OFFSET, h.offset.toString())
                    call.respond(HttpStatusCode.NotFound)
                }
            }
            put("/blobs/{sha256}") {
                val status = kit.blobs.upload(
                    userId = call.syncUser().userId,
                    sha = call.path("sha256"),
                    contentRange = call.request.header(HttpHeaders.ContentRange),
                    contentType = call.request.header(HttpHeaders.ContentType),
                    contentLength = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull(),
                    body = call.receiveChannel(),
                )
                call.respond(status)
            }

            // ---- admin ----
            route("/admin") {
                get("/users") { call.requireAdmin(); call.respond(AdminUserList(io { kit.admin.users() })) }
                patch("/users/{userId}") {
                    val admin = call.requireAdmin()
                    val req = call.receiveJson<AdminUpdateUserRequest>()
                    call.respond(io { kit.admin.update(admin.userId, call.path("userId"), req) })
                }
                post("/users/{userId}/password") {
                    call.requireAdmin()
                    val req = call.receiveJson<ResetPasswordRequest>()
                    io { kit.admin.resetPassword(call.path("userId"), req.newPassword) }
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/users/{userId}/export") {
                    call.requireAdmin()
                    call.respond(io { kit.admin.export(call.path("userId"), kit.now()) })
                }
                post("/invites") {
                    val admin = call.requireAdmin()
                    val req = call.receiveJson<CreateInviteRequest>()
                    call.respond(io { kit.spaces.createSignupInvite(admin.userId, req.expiresInHours ?: 168) })
                }
                get("/settings") { call.requireAdmin(); call.respond(io { kit.settings.snapshot() }) }
                get("/stats") {
                    call.requireAdmin()
                    val rules = kit.app.entities.mapValues { (_, e) ->
                        buildList {
                            if (e.shareable) add("shareable")
                            if (e.immutable) add(if (e.immutableAllowsDelete) "immutable (deletable)" else "immutable")
                            if (e.validators.isNotEmpty()) add("validated")
                            e.fieldMerges.keys.sorted().forEach { add("merge $it") }
                            if (e.recordMerge != null) add("record merge")
                        }
                    }
                    call.respond(io { kit.admin.stats(kit.now(), rules) })
                }
                get("/users/{userId}/devices") {
                    call.requireAdmin()
                    call.respond(DeviceList(io { kit.admin.devices(call.path("userId")) }))
                }
                delete("/devices/{deviceId}") {
                    call.requireAdmin()
                    io { kit.admin.revokeDevice(call.path("deviceId")) }
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/users/{userId}/tokens") {
                    call.requireAdmin()
                    call.respond(ApiTokenList(io { kit.apiTokens.list(call.path("userId")) }))
                }
                delete("/tokens/{tokenId}") {
                    call.requireAdmin()
                    io { kit.apiTokens.revoke(call.path("tokenId")) }
                    call.respond(HttpStatusCode.NoContent)
                }
                get("/jobs") { call.requireAdmin(); call.respond(AdminJobList(io { kit.jobs.list() })) }
                post("/jobs/{name}/run") {
                    call.requireAdmin()
                    call.respond(io { kit.jobs.runNow(call.path("name")) })
                }
                get("/records") {
                    call.requireAdmin()
                    val q = call.request.queryParameters
                    fun opt(k: String) = q[k]?.trim()?.takeIf { it.isNotEmpty() }
                    call.respond(io {
                        kit.records.adminBrowse(
                            type = opt("type"), space = opt("space"), owner = opt("owner"), text = opt("q"),
                            includeDeleted = q["deleted"] == "true",
                            before = opt("before")?.let { it.toLongOrNull() ?: badRequest("Bad before") },
                            limit = opt("limit")?.toIntOrNull() ?: 50,
                        )
                    })
                }
                if (kit.adminUiEnabled) adminUiApi(kit)
                // The app's own admin JSON routes (for its script pages).
                if (kit.app.adminRoutes.isNotEmpty()) {
                    route("/app") {
                        install(requireAdminPlugin)
                        kit.app.adminRoutes.forEach { it(this) }
                    }
                }
                patch("/settings") {
                    call.requireAdmin()
                    val req = call.receiveJson<UpdateServerSettingsRequest>()
                    call.respond(io { kit.settings.update(req) })
                }
            }
        }
    }
}

/** Anonymous access to public feeds is a server setting; otherwise sign in. */
private suspend fun anonymousOrFail(kit: Synckit): SyncUser? {
    if (!io { kit.settings.publicFeedsAnonymous() }) unauthorized("Sign in to see feeds")
    return null
}

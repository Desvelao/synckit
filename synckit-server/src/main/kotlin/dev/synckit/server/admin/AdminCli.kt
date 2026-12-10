package dev.synckit.server.admin

import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.AdminUpdateUserRequest
import dev.synckit.protocol.model.RegistrationMode
import dev.synckit.protocol.model.UpdateServerSettingsRequest
import dev.synckit.protocol.model.UserExport
import dev.synckit.server.Synckit
import dev.synckit.server.db.queryOne
import dev.synckit.server.http.ApiException
import java.io.File

/**
 * `<server> admin <command>`: maintenance from a shell on the server (docker compose exec ...), for when
 * no admin can log in. Returns the process exit code.
 */
class AdminCli(private val kit: Synckit, private val out: (String) -> Unit = ::println) {
    fun run(args: List<String>): Int = try {
        when (args.firstOrNull()) {
            "users" -> {
                out("%-24s %-6s %-8s %-8s %s".format("USERNAME", "ADMIN", "DISABLED", "DEVICES", "STORAGE"))
                kit.admin.users().forEach {
                    out("%-24s %-6s %-8s %-8d %d/%d MB".format(it.username, it.isAdmin, it.disabled, it.devices, it.storageUsedBytes shr 20, it.quotaBytes shr 20))
                }
                0
            }
            "create-invite" -> {
                val hours = args.getOrNull(1)?.toInt() ?: 168
                val creator = kit.db.read { c -> c.queryOne("SELECT id FROM users WHERE is_admin ORDER BY created_at LIMIT 1") { it.getString(1) } }
                    ?: return fail("Register the first user (the admin) before creating invites")
                val invite = kit.spaces.createSignupInvite(creator, hours)
                out("Sign-up invite: ${invite.code} (valid $hours h)")
                0
            }
            "reset-password" -> {
                val (user, password) = args.drop(1).takeIf { it.size == 2 } ?: return usage()
                kit.admin.resetPassword(kit.admin.userIdByName(user), password)
                out("Password reset; all of $user's devices were signed out")
                0
            }
            "set-admin" -> {
                val user = args.getOrNull(1) ?: return usage()
                val value = args.getOrNull(2)?.toBooleanStrict() ?: true
                kit.admin.update(null, kit.admin.userIdByName(user), AdminUpdateUserRequest(isAdmin = value))
                out("$user admin=$value")
                0
            }
            "set-quota" -> {
                val user = args.getOrNull(1) ?: return usage()
                val mb = args.getOrNull(2)?.toLong() ?: return usage()
                kit.admin.update(null, kit.admin.userIdByName(user), AdminUpdateUserRequest(quotaMb = mb))
                out("$user quota=${if (mb < 0) "default" else "$mb MB"}")
                0
            }
            "registration" -> {
                val mode = when (args.getOrNull(1)) {
                    "open" -> RegistrationMode.OPEN
                    "invite" -> RegistrationMode.INVITE
                    null -> null
                    else -> return usage()
                }
                val s = if (mode == null) kit.settings.snapshot() else kit.settings.update(UpdateServerSettingsRequest(registration = mode))
                out("registration=${s.registration.value} publicFeedsAnonymous=${s.publicFeedsAnonymous} defaultQuotaMb=${s.defaultQuotaMb}")
                0
            }
            "export" -> {
                val user = args.getOrNull(1) ?: return usage()
                val json = SynckitJson.encodeToString(UserExport.serializer(), kit.admin.export(kit.admin.userIdByName(user), kit.now()))
                val file = args.getOrNull(2)
                if (file == null) out(json) else File(file).writeText(json).also { out("Exported $user to $file") }
                0
            }
            "tokens" -> {
                val user = args.getOrNull(1) ?: return usage()
                out("%-36s %-24s %-12s %s".format("ID", "NAME", "PREFIX", "EXPIRES"))
                kit.apiTokens.list(kit.admin.userIdByName(user)).forEach {
                    out("%-36s %-24s %-12s %s".format(it.id, it.name, it.prefix, it.expiresAt?.let { e -> java.time.Instant.ofEpochMilli(e) } ?: "never"))
                }
                0
            }
            "revoke-token" -> {
                val id = args.getOrNull(1) ?: return usage()
                kit.apiTokens.revoke(id)
                out("Token $id revoked")
                0
            }
            "jobs" -> {
                out("%-24s %-32s %-26s %s".format("JOB", "SCHEDULE", "LAST RUN", "RESULT"))
                kit.jobs.list().forEach {
                    val last = it.lastStartedAt?.let { t -> java.time.Instant.ofEpochMilli(t).toString() } ?: "never"
                    val result = when {
                        it.lastStartedAt == null -> "-"
                        it.lastError != null -> "failed: ${it.lastError}"
                        else -> "ok (${it.lastDurationMs} ms)"
                    }
                    out("%-24s %-32s %-26s %s".format(it.name, it.schedule, last, result))
                }
                0
            }
            "run-job" -> {
                val name = args.getOrNull(1) ?: return usage()
                val job = kit.jobs.runNow(name)
                if (job.lastError != null) return fail("Job $name failed: ${job.lastError}")
                out("Job $name ran in ${job.lastDurationMs} ms")
                0
            }
            "maintenance" -> {
                kit.jobs.runOnce()
                out("Maintenance done")
                0
            }
            else -> usage()
        }
    } catch (e: ApiException) {
        fail(e.message ?: e.code.value)
    }

    private fun fail(message: String): Int {
        System.err.println("error: $message")
        return 1
    }

    private fun usage(): Int {
        out(
            """
            usage: admin <command>
              users                              list users, devices and storage
              create-invite [hours]              one-time sign-up invite code (default 168 h)
              reset-password <user> <password>   set a password and sign out all devices
              set-admin <user> [true|false]      grant or remove admin
              set-quota <user> <mb|-1>           storage quota (-1 = server default)
              registration [open|invite]         show or change the sign-up mode
              export <user> [file]               all of a user's data as JSON
              tokens <user>                      list a user's active API tokens
              revoke-token <id>                  revoke an API token
              jobs                               list the app's scheduled jobs and their last runs
              run-job <name>                     run a scheduled job now
              maintenance                        purge old tombstones and unused files now
            """.trimIndent()
        )
        return 2
    }
}

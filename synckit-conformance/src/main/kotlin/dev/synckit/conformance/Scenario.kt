package dev.synckit.conformance

import dev.synckit.protocol.SynckitJson
import dev.synckit.protocol.model.AddMemberRequest
import dev.synckit.protocol.model.AdminUpdateUserRequest
import dev.synckit.protocol.model.AdminUser
import dev.synckit.protocol.model.AdminUserList
import dev.synckit.protocol.model.CreateSpaceRequest
import dev.synckit.protocol.model.Member
import dev.synckit.protocol.model.Role
import dev.synckit.protocol.model.Space
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.random.Random

/**
 * A language-neutral conformance scenario (src/main/resources/scenarios/<name>.json).
 *
 * Ops: register, login, edit, delete, attach, sync, createSpace, addMember, setQuota,
 * expectSame, expectField, expectMissing, expectCount, expectAttachment.
 * `edit` with `bytes` sets "title" to that many characters. `setQuota` sets `user`'s quota to `count` MB and
 * needs an admin session ([admin]); scenarios using it are skipped without one ([needsAdmin]).
 * Record ids, usernames and space names are aliases; the runner maps them to unique values per run.
 * `type` defaults to the server's conformance type (CONFORMANCE_TYPE, default "note"), which must be a
 * shareable() entity accepting a string field "title".
 */
@Serializable
data class Scenario(val name: String, val description: String = "", val steps: List<Step>)

@Serializable
data class Step(
    val op: String,
    val device: String? = null,
    val devices: List<String> = emptyList(),
    val user: String? = null,
    val type: String? = null,
    val id: String? = null,
    val fields: JsonObject? = null,
    val space: String? = null,
    val role: String? = null,
    val field: String? = null,
    val value: JsonElement? = null,
    val count: Int? = null,
    val name: String? = null,
    val bytes: Int? = null,
    val times: Int = 1,
)

class ScenarioRunner(
    private val baseUrl: String,
    private val appSchema: Int,
    private val defaultType: String,
    private val newClient: () -> ClientAdapter = { ReferenceClient(baseUrl, appSchema) },
    /** An admin session (bearer token set), for setQuota. */
    private val admin: Http? = null,
) {
    private val run = Random.nextInt(0, Int.MAX_VALUE).toString(36)
    private val devices = mutableMapOf<String, ClientAdapter>()
    private val userOf = mutableMapOf<String, String>()
    private val ids = mutableMapOf<String, String>()
    private val spaces = mutableMapOf<String, String>()
    private val files = mutableMapOf<String, ByteArray>()

    fun run(s: Scenario) = s.steps.forEachIndexed { i, step ->
        try {
            repeat(step.times) { k -> exec(step, k) }
        } catch (e: Throwable) {
            throw AssertionError("${s.name}, step ${i + 1} (${step.op} ${step.device ?: step.devices}): ${e.message}", e)
        }
    }

    private fun exec(st: Step, k: Int) {
        val type = st.type ?: defaultType
        when (st.op) {
            "register" -> newClient().also {
                it.register(username(st.user!!), PASSWORD, st.device!!, System.getenv("CONFORMANCE_INVITE"))
                devices[st.device] = it; userOf[st.device] = st.user
            }
            "login" -> newClient().also { it.login(username(st.user!!), PASSWORD, st.device!!); devices[st.device] = it; userOf[st.device] = st.user }
            "edit" -> {
                val fields = st.bytes?.let { JsonObject(mapOf("title" to str("x".repeat(it)))) } ?: st.fields ?: JsonObject(emptyMap())
                dev(st).edit(type, id(st.id!!, k), fields, st.space?.let(::space))
            }
            "setQuota" -> {
                val a = admin ?: error("setQuota needs an admin session")
                val name = username(st.user!!)
                val user = a.json("GET", "/admin/users", AdminUserList.serializer()).users.first { it.username == name }
                a.json("PATCH", "/admin/users/${user.id}", AdminUpdateUserRequest.serializer(), AdminUpdateUserRequest(quotaMb = st.count!!.toLong()), AdminUser.serializer())
            }
            "delete" -> dev(st).delete(type, id(st.id!!, k))
            "attach" -> {
                val bytes = files.getOrPut(st.name!!) { Random.nextBytes(st.bytes ?: 1000) }
                dev(st).attach(type, id(st.id!!, k), st.name, bytes, "image/jpeg")
            }
            "sync" -> dev(st).sync()
            "createSpace" -> {
                val d = dev(st)
                val s = Http(baseUrl, appSchema).apply { token = d.accessToken }
                    .json("POST", "/spaces", CreateSpaceRequest.serializer(), CreateSpaceRequest("${st.space} $run"), Space.serializer())
                spaces[st.space!!] = s.id
            }
            "addMember" -> {
                val d = dev(st)
                val role = Role.entries.first { it.value == (st.role ?: "editor") }
                Http(baseUrl, appSchema).apply { token = d.accessToken }.json(
                    "POST", "/spaces/${space(st.space!!)}/members", AddMemberRequest.serializer(),
                    AddMemberRequest(username(st.user!!), role), Member.serializer(),
                )
            }
            "expectSame" -> {
                val views = st.devices.map { it to devices.getValue(it).records() }
                views.zipWithNext().forEach { (a, b) -> check(a.second == b.second) { "${a.first} and ${b.first} differ:\n${a.second}\n${b.second}" } }
            }
            "expectField" -> {
                val rec = dev(st).records()[type to id(st.id!!, k)] ?: error("record ${st.id} missing on ${st.device}")
                check(rec[st.field!!] == st.value) { "${st.id}.${st.field} = ${rec[st.field]}, expected ${st.value}" }
            }
            "expectMissing" -> check((type to id(st.id!!, k)) !in dev(st).records()) { "${st.id} should be gone on ${st.device}" }
            "expectCount" -> dev(st).records().keys.count { it.first == type }.let { n -> check(n == st.count) { "$n records of $type on ${st.device}, expected ${st.count}" } }
            "expectAttachment" -> {
                val got = dev(st).attachment(type, id(st.id!!, k), st.name!!) ?: error("no attachment ${st.name} on ${st.id}")
                check(got.contentEquals(files.getValue(st.name))) { "attachment ${st.name} differs" }
            }
            else -> error("unknown op ${st.op}")
        }
    }

    private fun dev(st: Step) = devices[st.device] ?: error("unknown device ${st.device}")
    private fun username(alias: String) = "${alias}_$run".take(32)
    private fun space(alias: String) = if (alias == "personal") error("use no space for personal") else spaces[alias] ?: error("unknown space $alias")

    /** Aliases like "n{i}" expand with the repeat index. */
    private fun id(alias: String, k: Int): String = ids.getOrPut(alias.replace("{i}", k.toString())) { uuid7() }

    companion object {
        const val PASSWORD = "conformance-password"

        fun load(name: String): Scenario = SynckitJson.decodeFromString(
            Scenario.serializer(),
            ScenarioRunner::class.java.getResource("/scenarios/$name.json")!!.readText(),
        )

        val ALL = listOf("roundtrip", "field-merge", "delete-wins", "offline-queue", "shared-space", "attachments", "quota")

        fun needsAdmin(s: Scenario) = s.steps.any { it.op == "setQuota" }

        fun uuid7(): String {
            val b = Random.nextBytes(16)
            val now = System.currentTimeMillis()
            for (i in 0 until 6) b[i] = (now ushr (40 - 8 * i)).toByte()
            b[6] = ((b[6].toInt() and 0x0f) or 0x70).toByte()
            b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
            val h = b.joinToString("") { "%02x".format(it) }
            return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
        }
    }
}

internal fun str(s: String) = JsonPrimitive(s)

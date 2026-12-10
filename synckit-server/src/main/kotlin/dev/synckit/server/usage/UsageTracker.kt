package dev.synckit.server.usage

import java.sql.Connection

/**
 * Follows how one push changes the storage of the owners it writes to, so a change that would grow an
 * owner's usage past their quota can be rejected while deletes and shrinking edits always pass.
 *
 * Every write of the engine calls [touch] *before* it changes the database (so the owner's baseline is
 * read first), then reports record size changes with [recordDelta] and attachment changes with
 * [filesChanged]. After each change the engine calls [overQuota], then [commit] or [discard].
 */
internal class UsageTracker(private val usage: UsageService, private val c: Connection) {
    private class Owner(val quota: Long, var records: Long, var files: Long) {
        var pendingRecords = 0L
        var filesDirty = false
        var filesNow = 0L
    }

    private val ownerBySpace = mutableMapOf<String, String?>()
    private val owners = mutableMapOf<String, Owner>()

    private fun owner(spaceId: String): Owner? {
        val id = ownerBySpace.getOrPut(spaceId) { usage.ownerOf(c, spaceId) } ?: return null
        return owners.getOrPut(id) {
            Owner(usage.quotaBytes(c, id), usage.records(c, id).second, usage.files(c, id).second)
        }
    }

    fun touch(spaceId: String) {
        owner(spaceId)
    }

    fun recordDelta(spaceId: String, delta: Long) {
        if (delta != 0L) owner(spaceId)?.let { it.pendingRecords += delta }
    }

    fun filesChanged(spaceId: String) {
        owner(spaceId)?.filesDirty = true
    }

    /** The id of an owner whose usage the current change grows past their quota, or null. */
    fun overQuota(): String? {
        for ((id, o) in owners) {
            if (o.pendingRecords == 0L && !o.filesDirty) continue
            o.filesNow = if (o.filesDirty) usage.files(c, id).second else o.files
            val files = o.filesNow
            val before = o.records + o.files
            val after = o.records + o.pendingRecords + files
            if (after > before && after > o.quota) return id
        }
        return null
    }

    /** Call after [overQuota] returned null: the change stays. */
    fun commit() {
        for (o in owners.values) {
            o.records += o.pendingRecords
            if (o.filesDirty) o.files = o.filesNow
            o.pendingRecords = 0
            o.filesDirty = false
        }
    }

    fun discard() {
        owners.values.forEach { it.pendingRecords = 0; it.filesDirty = false }
    }
}

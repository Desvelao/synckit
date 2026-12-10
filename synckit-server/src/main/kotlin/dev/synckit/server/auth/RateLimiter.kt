package dev.synckit.server.auth

/**
 * Counts failures per key within a time window (failed logins per username+address, sign-ups per address)
 * so passwords and invite codes cannot be guessed at full speed. Expired entries are purged when the
 * table grows, so random keys cannot fill memory.
 */
class RateLimiter(
    private val now: () -> Long,
    private val maxFailures: Int = 10,
    private val windowMillis: Long = 15 * 60_000L,
) {
    private val failures = HashMap<String, MutableList<Long>>()

    @Synchronized
    fun blocked(key: String): Boolean {
        if (failures.size > PURGE_ABOVE) purgeExpired()
        val list = failures[key] ?: return false
        list.removeAll { it < now() - windowMillis }
        if (list.isEmpty()) failures.remove(key)
        return list.size >= maxFailures
    }

    @Synchronized
    fun fail(key: String) {
        failures.getOrPut(key) { mutableListOf() }.add(now())
    }

    @Synchronized
    fun succeed(key: String) {
        failures.remove(key)
    }

    private fun purgeExpired() {
        val cutoff = now() - windowMillis
        failures.values.removeAll { list -> list.removeAll { it < cutoff }; list.isEmpty() }
    }

    private companion object {
        const val PURGE_ABOVE = 1_000
    }
}

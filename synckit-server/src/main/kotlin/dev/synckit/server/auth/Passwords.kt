package dev.synckit.server.auth

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Semaphore

/**
 * Argon2id password hashes in PHC string format (`$argon2id$v=19$m=19456,t=2,p=1$<salt>$<hash>`),
 * with the OWASP-recommended minimum parameters by default.
 */
class Passwords(
    private val memoryKib: Int = 19_456,
    private val iterations: Int = 2,
    private val parallelism: Int = 1,
    maxConcurrent: Int = 4,
) {
    private val random = SecureRandom()
    private val b64e = Base64.getEncoder().withoutPadding()
    private val b64d = Base64.getDecoder()

    /** Hashing is slow and memory hungry: a burst of logins queues instead of exhausting the heap. */
    private val permits = Semaphore(maxConcurrent)

    fun hash(password: String): String {
        val salt = ByteArray(16).also(random::nextBytes)
        val out = derive(password, salt, memoryKib, iterations, parallelism, 32)
        return "\$argon2id\$v=19\$m=$memoryKib,t=$iterations,p=$parallelism\$${b64e.encodeToString(salt)}\$${b64e.encodeToString(out)}"
    }

    fun verify(password: String, stored: String): Boolean {
        val parts = stored.split('$')
        if (parts.size != 6 || parts[1] != "argon2id") return false
        val params = parts[3].split(',').associate { it.substringBefore('=') to it.substringAfter('=').toIntOrNull() }
        val m = params["m"] ?: return false
        val t = params["t"] ?: return false
        val p = params["p"] ?: return false
        val salt = runCatching { b64d.decode(parts[4]) }.getOrNull() ?: return false
        val expected = runCatching { b64d.decode(parts[5]) }.getOrNull() ?: return false
        return MessageDigest.isEqual(derive(password, salt, m, t, p, expected.size), expected)
    }

    /** A valid hash of a random password, verified for unknown users so timing does not reveal them. */
    val dummyHash: String by lazy { hash("dummy-" + random.nextLong()) }

    private fun derive(password: String, salt: ByteArray, m: Int, t: Int, p: Int, length: Int): ByteArray {
        permits.acquire()
        try {
            val gen = Argon2BytesGenerator()
            gen.init(
                Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withMemoryAsKB(m).withIterations(t).withParallelism(p).withSalt(salt)
                    .build()
            )
            return ByteArray(length).also { gen.generateBytes(password.toByteArray(Charsets.UTF_8), it) }
        } finally {
            permits.release()
        }
    }
}

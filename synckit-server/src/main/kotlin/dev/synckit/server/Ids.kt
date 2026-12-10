package dev.synckit.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object Ids {
    private val random = SecureRandom()

    /** UUIDv7: time-ordered, so ids created on the server sort like the ones phones create. */
    fun uuid7(now: Long = System.currentTimeMillis()): String {
        val b = ByteArray(16).also(random::nextBytes)
        for (i in 0 until 6) b[i] = (now ushr (40 - 8 * i)).toByte()
        b[6] = ((b[6].toInt() and 0x0f) or 0x70).toByte()
        b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
        val hex = b.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    fun token(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    // No look-alike characters (0/O, 1/I/L) so a code can be read aloud or typed from a screen.
    private const val CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    fun inviteCode(): String = (1..10).map { CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)] }.joinToString("")

    /** Tokens and codes are random, so a fast hash keeps them unusable if the database leaks. */
    fun sha256(text: String): String = hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun normalizeCode(code: String): String = code.trim().uppercase().replace("-", "").replace(" ", "")
}

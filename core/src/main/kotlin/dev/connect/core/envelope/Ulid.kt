package dev.connect.core.envelope

import dev.connect.core.time.WallClock
import java.security.SecureRandom

/**
 * ULID — 26 chars, Crockford base32, sortable by creation time (message-envelope.md "id").
 * Monotonic within the same millisecond, and across a wall clock that steps backwards.
 */
object Ulid {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private val random = SecureRandom()
    private var lastMs = -1L
    private val lastRand = ByteArray(10)

    @Synchronized
    fun next(wallMs: Long = WallClock.nowMs()): String {
        // A wall clock that steps back must not make newer ids sort first: hold the last timestamp until it catches up.
        val nowMs = maxOf(wallMs, lastMs)
        if (nowMs == lastMs) {
            // increment the 80-bit random part for monotonicity
            var i = 9
            while (i >= 0) {
                val b = (lastRand[i].toInt() and 0xff) + 1
                lastRand[i] = b.toByte()
                if (b <= 0xff) break
                i--
            }
        } else {
            random.nextBytes(lastRand)
            lastMs = nowMs
        }
        val out = CharArray(26)
        var t = nowMs
        for (i in 9 downTo 0) { out[i] = ALPHABET[(t and 31).toInt()]; t = t ushr 5 }
        // 80 bits of randomness -> 16 chars
        var bitBuf = 0L
        var bits = 0
        var o = 10
        for (b in lastRand) {
            bitBuf = (bitBuf shl 8) or (b.toLong() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out[o++] = ALPHABET[((bitBuf ushr bits) and 31).toInt()]
            }
        }
        return String(out)
    }

    fun timestampMs(ulid: String): Long {
        var t = 0L
        for (i in 0 until 10) t = (t shl 5) or ALPHABET.indexOf(ulid[i]).toLong()
        return t
    }
}

/** Lowercase RFC 4648 base32 without padding — used for node ids. */
object Base32 {
    private const val ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"

    fun encode(data: ByteArray): String {
        val sb = StringBuilder((data.size * 8 + 4) / 5)
        var buf = 0
        var bits = 0
        for (b in data) {
            buf = (buf shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                sb.append(ALPHABET[(buf ushr bits) and 31])
            }
        }
        if (bits > 0) sb.append(ALPHABET[(buf shl (5 - bits)) and 31])
        return sb.toString()
    }
}

object Hex {
    fun encode(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    fun decode(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

package dev.connect.ui.android

import kotlin.math.roundToLong

/** Number formatting for the screens. Pure, unit-tested. */
object Format {
    fun bytes(n: Long): String {
        if (n < 1024) return "$n B"
        val units = listOf("KB", "MB", "GB", "TB")
        var v = n.toDouble() / 1024
        var i = 0
        while (v >= 1024 && i < units.lastIndex) { v /= 1024; i++ }
        return (if (v >= 100) "${v.roundToLong()}" else "%.1f".format(v)) + " " + units[i]
    }

    fun rate(bps: Long): String = if (bps <= 0) "" else bytes(bps) + "/s"

    /** Microseconds → "2.4 ms" / "180 µs". */
    fun micros(us: Long): String = when {
        us <= 0 -> "—"
        us < 1_000 -> "$us µs"
        us < 100_000 -> "%.1f ms".format(us / 1000.0)
        else -> "${us / 1000} ms"
    }

    /** "482913" → "482 913": six digits read as two groups, the way they are compared aloud. */
    fun sas(code: String): String = if (code.length == 6 && code.all { it.isDigit() }) code.substring(0, 3) + " " + code.substring(3) else code

    fun percent(bytes: Long, size: Long): Float = if (size <= 0) 0f else (bytes.toDouble() / size).toFloat().coerceIn(0f, 1f)

    /** "192.168.1.20" → "192.168.1.20:47700"; keeps an explicit port and bracketed IPv6. */
    fun address(input: String, defaultPort: Int = DEFAULT_PORT): String? {
        val s = input.trim()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        if (s.startsWith("[")) return if ("]:" in s) s else "$s:$defaultPort"
        val colons = s.count { it == ':' }
        return when {
            colons == 0 -> "$s:$defaultPort"
            colons == 1 -> s.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 }?.let { s }
            else -> "[$s]:$defaultPort" // bare IPv6
        }
    }

    const val DEFAULT_PORT = 47700
}

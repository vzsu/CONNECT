package dev.connect.core.config

/**
 * Edits one value in config.toml text without reformatting it: the file is the owner's (FR-10.4), so their comments,
 * order and spacing survive a change made from a settings screen. Only plain `key = value` lines in a `[table]` are
 * touched; a missing key is added under its table, a missing table is appended.
 */
object ConfigEdit {
    fun set(text: String, table: String, key: String, value: Any): String {
        val lines = text.lines().toMutableList()
        val header = lines.indexOfFirst { it.trim() == "[$table]" }
        val literal = toml(value)
        if (header < 0) {
            val sep = if (text.isEmpty() || text.endsWith("\n")) "" else "\n"
            return "$text$sep\n[$table]\n$key = $literal\n"
        }
        val end = (header + 1 until lines.size).firstOrNull { lines[it].trimStart().startsWith("[") } ?: lines.size
        val pattern = Regex("""^(\s*${Regex.escape(key)}\s*=\s*)("(?:[^"\\]|\\.)*"|[^\s#]+)(.*)$""")
        val at = (header + 1 until end).firstOrNull { pattern.matches(lines[it]) }
        if (at == null) {
            lines.add(header + 1, "$key = $literal")
        } else {
            val (lead, _, tail) = pattern.matchEntire(lines[at])!!.destructured
            lines[at] = lead + literal + tail
        }
        return lines.joinToString("\n")
    }

    fun toml(value: Any): String = when (value) {
        is String -> "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        is Boolean, is Int, is Long -> value.toString()
        else -> throw IllegalArgumentException("unsupported config value ${value::class.simpleName}")
    }
}

package dev.connect.core.config

import org.tomlj.Toml
import org.tomlj.TomlArray
import org.tomlj.TomlTable
import java.nio.file.Files
import java.nio.file.Path

/** One table of `config.toml`. Read-only view; the program never rewrites the user's file (overview.md). */
class ConfigSection(private val values: Map<String, Any?>) {
    fun string(key: String, default: String) = values[key] as? String ?: default
    fun stringOrNull(key: String) = values[key] as? String
    fun long(key: String, default: Long) = (values[key] as? Number)?.toLong() ?: default
    fun int(key: String, default: Int) = (values[key] as? Number)?.toInt() ?: default
    fun double(key: String, default: Double) = (values[key] as? Number)?.toDouble() ?: default
    fun bool(key: String, default: Boolean) = values[key] as? Boolean ?: default
    @Suppress("UNCHECKED_CAST")
    fun strings(key: String): List<String> = (values[key] as? List<Any?>)?.filterIsInstance<String>() ?: emptyList()
    @Suppress("UNCHECKED_CAST")
    fun tables(key: String): List<ConfigSection> =
        (values[key] as? List<Any?>)?.filterIsInstance<Map<String, Any?>>()?.map(::ConfigSection) ?: emptyList()
    @Suppress("UNCHECKED_CAST")
    fun section(key: String): ConfigSection = ConfigSection(values[key] as? Map<String, Any?> ?: emptyMap())
    fun raw(): Map<String, Any?> = values

    companion object { val EMPTY = ConfigSection(emptyMap()) }
}

/**
 * User-editable settings in plain TOML at `~/.connect/config.toml` (FR-10.4). Diffable, git-trackable.
 * Things the program manages (grants, manifests, history, audit) live in SQLite instead.
 */
class Config(val path: Path?, private val root: Map<String, Any?>) {
    val node: ConfigSection get() = section("node")
    fun section(name: String) = ConfigSection(@Suppress("UNCHECKED_CAST") (root[name] as? Map<String, Any?>) ?: emptyMap())
    fun plugin(id: String) = ConfigSection(
        @Suppress("UNCHECKED_CAST") ((root["plugins"] as? Map<String, Any?>)?.get(id) as? Map<String, Any?>) ?: emptyMap(),
    )

    companion object {
        fun load(path: Path): Config {
            if (!Files.exists(path)) return Config(path, emptyMap())
            val result = Toml.parse(path)
            if (result.hasErrors()) {
                throw IllegalArgumentException("config.toml: " + result.errors().joinToString { "${it.position()}: ${it.message}" })
            }
            return Config(path, toMap(result))
        }

        fun parse(text: String): Config {
            val result = Toml.parse(text)
            require(!result.hasErrors()) { result.errors().joinToString { it.toString() } }
            return Config(null, toMap(result))
        }

        val EMPTY = Config(null, emptyMap())

        private fun toMap(t: TomlTable): Map<String, Any?> = t.keySet().associateWith { k -> conv(t.get(listOf(k))) }
        private fun conv(v: Any?): Any? = when (v) {
            is TomlTable -> toMap(v)
            is TomlArray -> (0 until v.size()).map { conv(v.get(it)) }
            else -> v
        }

        /** Written once on first run, never rewritten afterwards. */
        fun defaultText(displayName: String, admin: Boolean) = """
            |# CONNECT configuration — plain TOML, safe to edit and to keep in git (FR-10.4).
            |# Grants, transfer manifests, clipboard history and the audit log are NOT here: they live in SQLite.
            |
            |[node]
            |display_name = "${displayName.replace("\"", "")}"
            |role = "${if (admin) "admin" else "member"}"     # admin issues capability grants for the fleet
            |port = 47700                 # LAN transport (TCP control/bulk + UDP realtime)
            |api_port = 47600             # local API, loopback only
            |
            |[discovery]
            |mdns = true
            |manual = []                  # e.g. ["192.168.1.42:47700"] — always available escape hatch
            |
            |[plugins.files]
            |auto_accept = true           # FR-5.4: false = receiver is asked before every transfer
            |destination = ""             # empty = ~/Downloads/CONNECT
            |
            |[plugins.clipboard]
            |history_size = 100
            |
            |# Screen layout for edge crossing (FR-3.2). Rectangles in one shared virtual space.
            |# [[plugins.input.layout]]
            |# node = "<node id>"
            |# x = 0
            |# y = 0
            |# w = 1920
            |# h = 1080
            |""".trimMargin()
    }
}

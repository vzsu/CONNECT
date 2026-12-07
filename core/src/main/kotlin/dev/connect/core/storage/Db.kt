package dev.connect.core.storage

import app.cash.sqldelight.TransacterImpl
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import java.nio.file.Path

/**
 * Opens SQLite databases. One driver interface, two implementations — `JdbcSqliteDriver` on the desktop,
 * `AndroidSqliteDriver` on Android (kotlin-setup-and-storage.md "Database"). The schema below is shared verbatim.
 */
fun interface SqlDriverFactory {
    fun open(name: String): SqlDriver
}

/** Row accessor that hides SQLDelight's 0-based cursor API. */
class Row(private val c: SqlCursor) {
    fun str(i: Int): String? = c.getString(i)
    fun long(i: Int): Long? = c.getLong(i)
    fun bytes(i: Int): ByteArray? = c.getBytes(i)
    fun dbl(i: Int): Double? = c.getDouble(i)
}

/**
 * Thin, thread-safe wrapper over [SqlDriver] with named, versioned migrations. A migration that cannot run leaves
 * the data untouched and throws — callers report unhealthy rather than deleting the user's data to recover.
 */
class Db(val driver: SqlDriver) {
    private val lock = Any()
    private val transacter = object : TransacterImpl(driver) {}

    init {
        exec("CREATE TABLE IF NOT EXISTS schema_version (name TEXT PRIMARY KEY, version INTEGER NOT NULL)")
    }

    fun exec(sql: String, vararg args: Any?): Long = synchronized(lock) {
        driver.execute(null, sql, args.size) { bindAll(args) }.value
    }

    fun <T> query(sql: String, vararg args: Any?, map: (Row) -> T): List<T> = synchronized(lock) {
        driver.executeQuery(null, sql, { cursor ->
            val out = ArrayList<T>()
            val row = Row(cursor)
            while (cursor.next().value) out += map(row)
            QueryResult.Value(out)
        }, args.size) { bindAll(args) }.value
    }

    fun <T> one(sql: String, vararg args: Any?, map: (Row) -> T): T? = query(sql, *args, map = map).firstOrNull()

    fun <T> transaction(block: () -> T): T = synchronized(lock) {
        var result: T? = null
        transacter.transaction { result = block() }
        @Suppress("UNCHECKED_CAST")
        result as T
    }

    /** Applies `migrations[i]` for every i >= the stored version of [name]. */
    fun migrate(name: String, migrations: List<List<String>>) = synchronized(lock) {
        val current = one("SELECT version FROM schema_version WHERE name = ?", name) { it.long(0) }?.toInt() ?: 0
        for (v in current until migrations.size) {
            transaction {
                migrations[v].forEach { exec(it) }
                exec("INSERT OR REPLACE INTO schema_version(name, version) VALUES (?, ?)", name, v + 1)
            }
        }
    }

    private fun SqlPreparedStatement.bindAll(args: Array<out Any?>) {
        args.forEachIndexed { i, a ->
            when (a) {
                null -> bindString(i, null)
                is String -> bindString(i, a)
                is Long -> bindLong(i, a)
                is Int -> bindLong(i, a.toLong())
                is Boolean -> bindLong(i, if (a) 1 else 0)
                is Double -> bindDouble(i, a)
                is ByteArray -> bindBytes(i, a)
                is Enum<*> -> bindString(i, a.name)
                else -> bindString(i, a.toString())
            }
        }
    }

    fun close() = driver.close()
}

/** The core schema: peers, grants, audit. Program-managed state lives in SQLite; user-edited state lives in TOML. */
object CoreSchema {
    val migrations: List<List<String>> = listOf(
        listOf(
            """CREATE TABLE peers (
                node_id TEXT PRIMARY KEY, static_key BLOB NOT NULL, display_name TEXT NOT NULL, platform TEXT NOT NULL,
                admin_key BLOB, is_admin INTEGER NOT NULL DEFAULT 0, last_address TEXT, last_port INTEGER,
                mac TEXT, paired_at INTEGER NOT NULL, last_seen INTEGER, needs_repair INTEGER NOT NULL DEFAULT 0
            )""",
            """CREATE TABLE caps (
                id TEXT PRIMARY KEY, subject TEXT NOT NULL, object TEXT NOT NULL, cap TEXT NOT NULL, mode TEXT NOT NULL,
                issued_at INTEGER NOT NULL, expires_at INTEGER, issued_by TEXT NOT NULL, signature BLOB NOT NULL
            )""",
            "CREATE UNIQUE INDEX caps_triple ON caps(subject, object, cap)",
            """CREATE TABLE audit (
                rowid INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, peer TEXT NOT NULL, type TEXT NOT NULL,
                cap TEXT NOT NULL, decision TEXT NOT NULL, detail TEXT, count INTEGER NOT NULL DEFAULT 1
            )""",
            "CREATE INDEX audit_ts ON audit(ts)",
            "CREATE TABLE kv (k TEXT PRIMARY KEY, v BLOB)",
        ),
    )
}

/** Files on disk for a plugin: namespaced directory. */
fun Path.child(name: String): Path = resolve(name)

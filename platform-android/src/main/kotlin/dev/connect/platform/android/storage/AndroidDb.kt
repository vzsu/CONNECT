package dev.connect.platform.android.storage

import android.content.Context
import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import dev.connect.core.storage.SqlDriverFactory

/**
 * The same databases the desktop daemon keeps, on `AndroidSqliteDriver`. Core runs its own versioned migrations
 * (table `schema_version`, per plugin) on whichever driver it is given, so the open-helper schema here is empty —
 * one migration path for both platforms, which is the point of sharing the schema.
 */
class AndroidDbFactory(private val context: Context) : SqlDriverFactory {
    override fun open(name: String): SqlDriver = AndroidSqliteDriver(CoreManaged, context.applicationContext, "$name.db")

    private object CoreManaged : SqlSchema<QueryResult.Value<Unit>> {
        override val version: Long = 1
        override fun create(driver: SqlDriver) = QueryResult.Unit
        override fun migrate(driver: SqlDriver, oldVersion: Long, newVersion: Long, vararg callbacks: AfterVersion) = QueryResult.Unit
    }
}

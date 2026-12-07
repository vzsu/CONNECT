package dev.connect.core

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import dev.connect.core.session.caps.AdminKeyResolver
import dev.connect.core.session.caps.AuditLog
import dev.connect.core.session.caps.Decision
import dev.connect.core.session.caps.Grant
import dev.connect.core.session.caps.GrantChecker
import dev.connect.core.session.caps.GrantMode
import dev.connect.core.session.caps.GrantStore
import dev.connect.core.session.crypto.SigningKey
import dev.connect.core.storage.CoreSchema
import dev.connect.core.storage.Db
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CapsTest {
    private fun db() = Db(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)).also { it.migrate("core", CoreSchema.migrations) }

    @Test fun `grants are directional, signed, rotatable and expire at use time`() {
        val db = db()
        val store = GrantStore(db)
        var admin = SigningKey.generate()
        var now = 1_000_000L
        val checker = GrantChecker(store, AdminKeyResolver { admin.publicKey }, nowMs = { now })

        store.put(Grant.issue("phone", "pc", "clip.write", GrantMode.PERSISTENT, "pc", admin))
        assertIs<Decision.Allow>(checker.check("phone", "pc", "clip.write"))
        // Direction matters: phone→pc does not imply pc→phone.
        assertIs<Decision.Deny>(checker.check("pc", "phone", "clip.write"))
        assertIs<Decision.Deny>(checker.check("phone", "pc", "no.such.cap"))

        // A grant signed by someone else's key does not verify.
        store.put(Grant.issue("phone", "pc", "file.send", GrantMode.PERSISTENT, "pc", SigningKey.generate()))
        assertEquals(Decision.Deny("bad signature"), checker.check("phone", "pc", "file.send"))

        // Guest access: expires at the moment of use, not when a sweeper gets round to it.
        store.put(Grant.issue("guest", "pc", "file.send", GrantMode.PERSISTENT, "pc", admin, nowMs = now, ttlMs = 60_000))
        assertIs<Decision.Allow>(checker.check("guest", "pc", "file.send"))
        now += 60_001
        assertEquals(Decision.Deny("expired"), checker.check("guest", "pc", "file.send"))

        // Panic: rotate the admin key and every old grant stops verifying at once.
        admin = SigningKey.generate(); checker.invalidateCache()
        assertEquals(Decision.Deny("bad signature"), checker.check("phone", "pc", "clip.write"))

        // Per-session grants ask the user instead of allowing silently.
        store.put(Grant.issue("phone", "pc", "clip.history", GrantMode.PER_SESSION, "pc", admin))
        assertIs<Decision.NeedPrompt>(checker.check("phone", "pc", "clip.history"))
    }

    @Test fun `realtime audit aggregates to one row per peer, cap and minute`() {
        val db = db()
        var now = 60_000L * 1000
        val audit = AuditLog(db, nowMs = { now })
        repeat(5000) { audit.record("phone", "input.motion", "input.inject", "ALLOW", realtime = true); now += 5 }
        audit.record("phone", "file.offer", "file.send", "ALLOW")
        audit.flushAggregates()
        val rows = audit.recent()
        println("audit rows after 5000 realtime + 1 control: ${audit.rowCount()}")
        assertTrue(audit.rowCount() <= 3, "rows ${audit.rowCount()}")
        assertEquals(5000, rows.filter { it.cap == "input.inject" }.sumOf { it.count })
    }
}

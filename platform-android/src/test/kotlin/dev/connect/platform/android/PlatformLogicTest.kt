package dev.connect.platform.android

import dev.connect.core.discovery.Announcement
import dev.connect.core.envelope.Platform
import dev.connect.platform.android.crypto.SecretNames
import dev.connect.platform.android.discovery.NsdTxt
import dev.connect.platform.android.discovery.ResolveQueue
import dev.connect.platform.android.service.LockPlan
import dev.connect.platform.android.service.LockPolicy
import dev.connect.platform.android.service.OemBatteryGuide
import dev.connect.platform.android.storage.SequentialReader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlatformLogicTest {

    // --- ResolveQueue: the pre-Android-14 one-resolve-at-a-time rule ---------------------------------------------

    @Test fun `three services found at once are all resolved, never concurrently`() = runTest {
        val inFlight = AtomicInteger(0)
        var maxInFlight = 0
        val resolved = Collections.synchronizedList(mutableListOf<String>())
        val done = CompletableDeferred<Unit>()
        val q = ResolveQueue<String>(backgroundScope, key = { it }, resolve = { name ->
            maxInFlight = maxOf(maxInFlight, inFlight.incrementAndGet())
            delay(50)
            inFlight.decrementAndGet()
            resolved += name
            if (resolved.size == 3) done.complete(Unit)
            ResolveQueue.Outcome.RESOLVED
        })
        q.start()
        listOf("CONNECT-A", "CONNECT-B", "CONNECT-C").forEach { q.submit(it) }
        withTimeout(5_000) { done.await() }
        assertEquals(listOf("CONNECT-A", "CONNECT-B", "CONNECT-C"), resolved.toList())
        assertEquals(1, maxInFlight)
    }

    @Test fun `FAILURE_ALREADY_ACTIVE is retried instead of losing the device`() = runTest {
        val attempts = AtomicInteger(0)
        val done = CompletableDeferred<Int>()
        val q = ResolveQueue<String>(backgroundScope, key = { it }, resolve = {
            if (attempts.incrementAndGet() < 3) ResolveQueue.Outcome.BUSY
            else ResolveQueue.Outcome.RESOLVED.also { done.complete(attempts.get()) }
        })
        q.start()
        q.submit("CONNECT-A")
        assertEquals(3, withTimeout(5_000) { done.await() })
    }

    @Test fun `a resolve that never calls back times out and the queue moves on`() = runTest {
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val done = CompletableDeferred<Unit>()
        val q = ResolveQueue<String>(backgroundScope, key = { it }, timeoutMs = 100, maxAttempts = 1, resolve = { name ->
            seen += name
            if (name == "stuck") delay(Long.MAX_VALUE)
            done.complete(Unit)
            ResolveQueue.Outcome.RESOLVED
        })
        q.start()
        q.submit("stuck"); q.submit("next")
        withTimeout(5_000) { done.await() }
        assertEquals(listOf("stuck", "next"), seen.toList())
    }

    @Test fun `lost before resolving and duplicate finds collapse`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val seen = Collections.synchronizedList(mutableListOf<String>())
        val done = CompletableDeferred<Unit>()
        val q = ResolveQueue<String>(backgroundScope, key = { it.substringBefore('#') }, resolve = { item ->
            seen += item
            if (item == "first") gate.await()
            if (item.startsWith("C")) done.complete(Unit)
            ResolveQueue.Outcome.RESOLVED
        })
        q.start()
        q.submit("first")
        delay(10)                       // "first" is now resolving; the rest queue behind it
        q.submit("B#1"); q.submit("B#2") // same service found twice → one resolve, newest record
        q.submit("X"); q.cancel("X")     // lost before we got to it
        q.submit("C")
        gate.complete(Unit)
        withTimeout(5_000) { done.await() }
        assertEquals(listOf("first", "B#2", "C"), seen.toList())
    }

    // --- Locks ------------------------------------------------------------------------------------------------

    @Test fun `lock plan follows sessions and transfers`() {
        assertEquals(LockPlan(wifiLowLatency = false, wakeLock = false, dataSyncType = false), LockPolicy.plan(0, 0))
        assertEquals(LockPlan(wifiLowLatency = true, wakeLock = false, dataSyncType = false), LockPolicy.plan(2, 0))
        assertEquals(LockPlan(wifiLowLatency = true, wakeLock = true, dataSyncType = true), LockPolicy.plan(1, 1))
        assertEquals(LockPlan(wifiLowLatency = true, wakeLock = true, dataSyncType = false), LockPolicy.plan(1, 0, injecting = true))
        assertEquals(LockPlan(wifiLowLatency = false, wakeLock = false, dataSyncType = false), LockPolicy.plan(3, 2, paused = true))
    }

    // --- TXT record interop with the desktop's jmdns ----------------------------------------------------------

    @Test fun `TXT announced by the desktop decodes to the same peer on Android`() {
        val a = Announcement("ABCDEFGHIJKLMNOP", "Work Laptop", Platform.WINDOWS, 47700, "1f")
        val asNsd = a.txt().mapValues { it.value.toByteArray() } + ("junk" to null)
        val peer = Announcement.parseTxt(NsdTxt.decode(asNsd), "192.168.1.20")
        assertNotNull(peer)
        assertEquals("ABCDEFGHIJKLMNOP", peer.nodeId)
        assertEquals("Work Laptop", peer.displayName)
        assertEquals(Platform.WINDOWS, peer.platform)
        assertEquals(47700, peer.address.port)
        assertEquals("192.168.1.20", peer.address.host)
    }

    @Test fun `TXT carries nothing secret`() {
        val txt = Announcement("ABCDEFGHIJKLMNOP", "Pixel 6a", Platform.ANDROID, 47700, "0").txt()
        assertEquals(setOf("v", "id", "n", "p", "port", "f"), txt.keys)
    }

    @Test fun `IPv4 preferred, link-local IPv6 skipped`() {
        val v6ll = InetAddress.getByName("fe80::1")
        val v6 = InetAddress.getByName("2001:db8::5")
        val v4 = InetAddress.getByName("192.168.1.7")
        assertEquals("192.168.1.7", NsdTxt.pickAddress(listOf(v6ll, v6, v4)))
        assertEquals(v6.hostAddress, NsdTxt.pickAddress(listOf(v6ll, v6)))
        assertNull(NsdTxt.pickAddress(listOf(v6ll)))
        assertNull(NsdTxt.pickAddress(listOf(InetAddress.getByName("127.0.0.1"))))
    }

    // --- Storage ----------------------------------------------------------------------------------------------

    @Test fun `sequential reader serves random reads over a forward-only stream`() {
        val data = ByteArray(10_000) { (it % 251).toByte() }
        var opens = 0
        val r = SequentialReader { opens++; ByteArrayInputStream(data) }
        val buf = ByteArray(100)
        assertEquals(100, r.read(5_000, buf, 0, 100)); assertEquals(data[5_000], buf[0])
        assertEquals(100, r.read(9_000, buf, 0, 100)); assertEquals(data[9_000], buf[0])
        assertEquals(1, opens)
        assertEquals(100, r.read(10, buf, 0, 100)); assertEquals(data[10], buf[0]) // backwards → reopen
        assertEquals(2, opens)
        assertEquals(-1, r.read(20_000, buf, 0, 100))
        r.close()
    }

    @Test fun `secret names become safe file names`() {
        assertEquals("identity.ed25519.sec", SecretNames.fileName("identity.ed25519"))
        assertEquals("a%2fb.sec", SecretNames.fileName("a/b"))
        assertTrue(SecretNames.fileName("..").startsWith("_"))
    }

    // --- OEM guide --------------------------------------------------------------------------------------------

    @Test fun `OEM guide covers every vendor the spec names, with written steps`() {
        listOf("Xiaomi", "Redmi", "POCO", "realme", "OPPO", "OnePlus", "vivo", "HUAWEI", "HONOR", "samsung").forEach { m ->
            val g = OemBatteryGuide.forManufacturer(m, context = null)
            assertNotNull(g, m)
            assertTrue(g.steps.size >= 2, "$m needs written fallback steps")
            assertNull(g.intent, "no context → no deep link, steps only")
        }
        assertNull(OemBatteryGuide.forManufacturer("Google", context = null))
    }
}

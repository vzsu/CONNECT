package dev.connect.platform.windows

import dev.connect.core.time.TimerResolution
import org.junit.Assume.assumeTrue
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertTrue

class WindowsTimerResolutionTest {
    @Test fun `a 2 ms wait takes about 2 ms, not one 15 ms Windows tick`() {
        assumeTrue("Windows only", System.getProperty("os.name").lowercase().contains("win"))
        val how = TimerResolution.request()
        val waits = LongArray(200) { val t = System.nanoTime(); LockSupport.parkNanos(2_000_000); System.nanoTime() - t }.sorted()
        val p50 = waits[100] / 1e6
        val p95 = waits[190] / 1e6
        println("timer: $how; parkNanos(2 ms) p50 %.2f ms p95 %.2f ms".format(p50, p95))
        // Before the fix: p50 15.5 ms. After, on the dev PC: p50 2.2 ms, p99 4.1 ms.
        assertTrue(p50 < 5.0, "parkNanos(2 ms) p50 $p50 ms: timer resolution request had no effect ($how)")
    }
}

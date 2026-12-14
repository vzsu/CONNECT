package dev.connect.platform.windows

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import dev.connect.core.time.TimerResolutionProvider

/**
 * 1 ms timers for the daemon (see [dev.connect.core.time.TimerResolution] for the measurement).
 *
 * `timeBeginPeriod(1)` alone does nothing for a windowless process on Windows 11: it is power-throttled, and its
 * timer request is ignored. So first opt out of that one throttle with
 * `SetProcessInformation(ProcessPowerThrottling, ControlMask = IGNORE_TIMER_RESOLUTION, StateMask = 0)`.
 * Other throttling (EcoQoS for CPU) stays as Windows decides.
 *
 * Measured on this PC (Windows 11 26300, JDK 21): `parkNanos(2 ms)` p50 15.52 ms before, 2.18 ms after (p99 4.07 ms).
 * Costs some idle power. It lasts only while the daemon runs, and Windows clears it when the process exits.
 */
class WindowsTimerResolution : TimerResolutionProvider {
    // JNA binds by method name, so these must be the exact Win32 export names.
    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    private interface Kernel32 : Library {
        fun GetCurrentProcess(): Pointer
        fun SetProcessInformation(process: Pointer, infoClass: Int, info: Pointer, size: Int): Boolean
    }

    @Suppress("FunctionNaming", "ktlint:standard:function-naming")
    private interface WinMM : Library {
        fun timeBeginPeriod(periodMs: Int): Int
    }

    override fun available() = System.getProperty("os.name").lowercase().contains("win")

    override fun request(): String {
        val k32 = Native.load("kernel32", Kernel32::class.java)
        // PROCESS_POWER_THROTTLING_STATE { ULONG Version = 1; ULONG ControlMask; ULONG StateMask; }
        val state = Memory(STATE_SIZE.toLong()).apply {
            setInt(VERSION_OFFSET, THROTTLING_VERSION); setInt(CONTROL_MASK_OFFSET, IGNORE_TIMER_RESOLUTION); setInt(STATE_MASK_OFFSET, 0)
        }
        val unthrottled = k32.SetProcessInformation(k32.GetCurrentProcess(), PROCESS_POWER_THROTTLING, state, STATE_SIZE)
        val rc = Native.load("winmm", WinMM::class.java).timeBeginPeriod(1)
        return "Windows 1 ms (timeBeginPeriod=${if (rc == 0) "ok" else "error $rc"}, timer throttling opt-out=$unthrottled)"
    }

    private companion object {
        const val PROCESS_POWER_THROTTLING = 4 // ProcessPowerThrottling in PROCESS_INFORMATION_CLASS
        const val IGNORE_TIMER_RESOLUTION = 0x4 // PROCESS_POWER_THROTTLING_IGNORE_TIMER_RESOLUTION
        const val THROTTLING_VERSION = 1 // PROCESS_POWER_THROTTLING_CURRENT_VERSION
        const val VERSION_OFFSET = 0L
        const val CONTROL_MASK_OFFSET = 4L
        const val STATE_MASK_OFFSET = 8L
        const val STATE_SIZE = 12 // three ULONGs
    }
}

# Privilege Provider (Android)

**Implements:** ADR-002
**Addresses:** Wall 2
**Phase:** 2
**Lives in:** `platform-android/privilege/`

The abstraction that lets the whole app work without privileges and work better with them.

---

## The interface

```kotlin
enum class Privilege { NONE, SHIZUKU, ROOT }   // ordered: ROOT ⊇ SHIZUKU ⊇ NONE

interface PrivilegeProvider {
    val level: Privilege
    val state: StateFlow<PrivilegeState>

    // Input injection — SHIZUKU+
    suspend fun injectMotion(x: Int, y: Int, action: MotionAction): Result<Unit>
    suspend fun injectKey(code: Int, down: Boolean, meta: Int): Result<Unit>
    suspend fun injectScroll(dx: Float, dy: Float): Result<Unit>

    // Clipboard — SHIZUKU+ for background read
    suspend fun readClipboardBackground(): Result<ClipItem?>
    fun observeClipboard(): Flow<ClipItem>

    // Info — SHIZUKU+
    suspend fun currentForegroundPackage(): Result<String>
    suspend fun displayInfo(): Result<DisplayInfo>

    suspend fun refresh()
}

sealed class PrivilegeState {
    object None : PrivilegeState()                             // nothing available
    object Available : PrivilegeState()                        // installed, not connected
    object Connected : PrivilegeState()                        // working
    data class Lost(val reason: String) : PrivilegeState()     // was working, died
    data class Error(val message: String) : PrivilegeState()
}
```

Every method returns `Result`. A `Failure` from a privileged call is **normal**, not exceptional — Shizuku dies on reboot, and code that treats that as an exception will litter the logs and eventually crash something.

---

## Three implementations

### `NoneProvider`
Every privileged method returns `Result.failure(PrivilegeUnavailable)`. This is not a stub to be filled in later; it is a real, shipped, tested implementation.

### `ShizukuProvider`
```kotlin
class ShizukuProvider : PrivilegeProvider {
    override val level = Privilege.SHIZUKU

    private val deathRecipient = IBinder.DeathRecipient {
        _state.value = PrivilegeState.Lost("Shizuku service died")
        // Plugins observing `state` degrade themselves. Do not try to reconnect
        // in a loop — Shizuku is gone until the user restarts it.
    }

    override suspend fun injectMotion(x: Int, y: Int, action: MotionAction): Result<Unit> =
        runCatching {
            val ev = MotionEvent.obtain(downTime, eventTime, action.toAndroid(),
                                        x.toFloat(), y.toFloat(), 0)
            try { inputManager.injectInputEvent(ev, INJECT_INPUT_EVENT_MODE_ASYNC) }
            finally { ev.recycle() }   // MotionEvent is pooled; leaking it leaks native memory
        }
}
```

Key points:
- Register an `IBinder.DeathRecipient`. Shizuku dying silently while the app believes it has privileges is the worst state.
- `MotionEvent.obtain()`/`recycle()` are a pool. On the input hot path, failing to recycle leaks native memory steadily until the app is killed.
- `INJECT_INPUT_EVENT_MODE_ASYNC` — do not wait for the event to be processed. Waiting adds a round trip to the latency budget for no benefit.

### `RootProvider`
Same interface, via `su`. Can additionally write directly to `/dev/uinput` for the lowest-latency injection path. Available on no device in the reference fleet, so implement the interface and leave the uinput path 🔭 untested-but-written, clearly marked as such.

---

## Detection and selection

```kotlin
object PrivilegeDetector {
    suspend fun detect(ctx: Context): PrivilegeProvider = when {
        rootAvailable()    -> RootProvider()
        shizukuAvailable() -> ShizukuProvider().also { it.requestPermission() }
        else               -> NoneProvider()
    }
}
```

Runs at startup and on resume. The result drives which plugins activate.

---

## How features consume it

```kotlin
class InputPlugin(private val priv: PrivilegeProvider) : Plugin {
    override val decl = PluginDecl(
        id = "input", version = 1,
        sends = listOf(...), receives = listOf(...),
        requiresPrivilege = Privilege.SHIZUKU      // declared, so the UI can explain
    )

    override suspend fun onStart(ctx: PluginContext) {
        ctx.scope.launch {
            priv.state.collect { st ->
                when (st) {
                    is PrivilegeState.Connected -> ctx.events.emit("input.ready", ...)
                    is PrivilegeState.Lost -> {
                        restoreCursorToSource()        // the critical bit
                        ctx.events.emit("input.unavailable", mapOf("reason" to st.reason))
                    }
                    else -> { }
                }
            }
        }
    }
}
```

⚠️ **Losing privilege mid-operation must be handled, not just detected.** If Shizuku dies while the cursor is on the phone, the cursor must come home. See the failure table in `04-features/input-edge-crossing.md`.

---

## The reboot problem — design for it, don't apologise for it

On most devices Shizuku must be restarted after each reboot via wireless-ADB pairing. This is the main cost of ADR-002 and it recurs.

**Make it a designed state, not an error:**

| Element | Behaviour |
|---|---|
| Island indicator | A small, calm "limited" badge on affected devices. Not red, not an alert. |
| Tap action | Opens a short, illustrated restore guide with a deep link straight into Shizuku |
| Frequency | **Shown once per boot.** Never a repeating toast or a notification that returns. |
| Affected features | Appear as "needs Shizuku" affordances in place, not as greyed-out broken buttons |
| Everything else | Continues working with zero interruption |

> **Why the tone matters.** A nagging error state about a condition the user already knows about trains them to ignore your UI. A calm, informative badge that offers a one-tap fix respects them. This is the difference between a tool people keep using and one they uninstall.

**Reduce the frequency where possible:** on Android 11+, wireless debugging can persist across reboots on some devices, and Shizuku can be started by an automation app or from a Tasker task on boot. Document these in the onboarding guide; they do not work everywhere, so do not depend on them.

---

## The hard rule for every Android feature

**Implement and verify the `NONE` path before writing any `SHIZUKU` code.**

Not as a nicety — as the build order. If the privileged path is written first, the unprivileged path becomes an afterthought that is never properly tested, and the app becomes unusable for the ~40% of its life when Shizuku is not running.

Feature matrix by level:

| Feature | NONE | SHIZUKU | ROOT |
|---|---|---|---|
| File transfer | ✅ full | ✅ | ✅ |
| Notifications, media, calls | ✅ full | ✅ | ✅ |
| Fleet, handoff, rules | ✅ full | ✅ | ✅ |
| Sensors, MIDI, serial | ✅ full | ✅ | ✅ |
| Camera as webcam | ✅ full | ✅ | ✅ |
| Clipboard | ◐ edge-cross only | ✅ always-on | ✅ |
| Screen mirror (view) | ◐ consent each session | ◐ consent still required | ✅ |
| Input injection into other apps | ✗ | ✅ | ✅ |

**Most of the product works at `NONE`.** That is the design working.

---

## Security notes

- ⚠️ Shizuku runs as the shell UID. An app abusing it can do considerable damage. CONNECT must only request the specific APIs it needs, never a generic "run this command" surface.
- **Never expose privileged operations over the network transport without a capability check.** The capability check happens in the plugin host before the plugin is reached, which is exactly why that enforcement point is centralised.
- Never shell out to `sh -c` with any string derived from a network message. There is no safe way to do this.
- Install Shizuku from its official source only; document this.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| App functions at NONE | integration | **With Shizuku uninstalled**, not simulated: pair, transfer, notifications, media all work |
| Detection | unit | Correct provider chosen for each of the three environments |
| Death recipient | chaos | Force-stop Shizuku mid-session; state → `Lost` within 1 s |
| **Cursor returns on privilege loss** | chaos | Kill Shizuku while the cursor is on the phone; cursor returns to PC |
| No reconnect loop | unit | After `Lost`, no repeated connection attempts in logs over 5 min |
| MotionEvent recycling | perf | 60 s of continuous injection; native memory flat |
| Injection latency | perf | 🔬 Binder round trip measured and reported (stage 8 of the latency budget) |
| Restore prompt once per boot | manual | Shown once; not repeated after dismissal |
| Permission revoked in Shizuku | chaos | Degrades to NONE cleanly |

---

## Agent instructions

**Task:** implement `PrivilegeProvider` with all three implementations and `PrivilegeDetector`.

**Acceptance criteria:**
- [ ] All nine tests pass.
- [ ] The NONE test is run with Shizuku genuinely **uninstalled** from the device. State this explicitly in your report.
- [ ] Death recipient registered; `Lost` state reached within 1 s of Shizuku stopping.
- [ ] Every privileged method returns `Result`; no privileged call throws into plugin code.
- [ ] `MotionEvent` recycling verified by native memory profiling over 60 s of injection.
- [ ] Binder injection latency measured and reported.
- [ ] The restore-prompt UI is calm, once-per-boot, and deep-links to Shizuku.

**Do not:**
- Write any `SHIZUKU` path before the corresponding `NONE` path is working and tested.
- Expose a generic command-execution method on the interface.
- Retry a dead Shizuku connection in a loop.
- Let a privileged failure throw.
- Leave the cursor on a device whose privilege was just lost.

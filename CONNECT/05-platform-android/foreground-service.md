# Android Foreground Service and Background Survival

**Addresses:** Wall 6
**Satisfies:** FR-5.2, FR-9.6
**Phase:** 1
**Lives in:** `platform-android/service/`

Getting this wrong means the app silently stops working when the screen turns off, which users experience as "it's unreliable" and never report precisely.

---

## One service, not six

```kotlin
class ConnectService : Service() {
    private lateinit var daemon: Daemon   // the entire core runs inside this

    override fun onCreate() {
        startForeground(
            NOTIF_ID,
            buildNotification(),
            FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        daemon = Daemon(applicationContext).also { it.start() }
    }
}
```

One long-lived foreground service of type `connectedDevice` hosts the daemon and every plugin. Six services means six notifications, six battery-optimisation targets, and six chances for an OEM to kill one.

The `mediaProjection` type is the exception — Android requires it specifically for screen capture, so the mirror plugin **adds** that type to the running service while mirroring and removes it afterwards, via `ServiceCompat.startForeground` with the combined type set.

---

## Manifest

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.INTERNET" />
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
<uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
<uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
<uses-permission android:name="android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" />
<uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
<uses-permission android:name="android.permission.SYSTEM_ALERT_WINDOW" />

<service
    android:name=".ConnectService"
    android:exported="false"
    android:foregroundServiceType="connectedDevice|dataSync|mediaProjection" />
```

---

## The locks — all three are required

```kotlin
private fun acquireLocks() {
    multicastLock = wifiManager.createMulticastLock("connect-mdns").apply {
        setReferenceCounted(false); acquire()
    }

    wifiLock = wifiManager.createWifiLock(
        if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
        "connect-wifi"
    ).apply { acquire() }

    // Partial wake lock ONLY while an active session needs sub-50ms response.
    // Not held permanently — that is a battery disaster.
}
```

| Lock | Without it |
|---|---|
| **MulticastLock** | mDNS packets are filtered when the screen is off. Devices silently stop discovering each other. This one costs people days of debugging. |
| **WifiLock (LOW_LATENCY)** | The Wi-Fi radio enters power-save between packets, adding 50–200 ms of unpredictable latency. NFR-1 is unachievable without it. |
| **Partial wake lock** | The CPU sleeps between packets. Hold it only while actively transferring or while input is being injected, and release immediately after. |

> **`WIFI_MODE_FULL_LOW_LATENCY` (API 29+) is the single highest-value line in this file for the latency targets.** It asks the Wi-Fi subsystem to disable power-save and prioritise latency. It costs battery, which is why it is tied to having an active session rather than being held permanently.

---

## Battery optimisation

```kotlin
fun requestBatteryExemption(ctx: Context) {
    val pm = ctx.getSystemService(PowerManager::class.java)
    if (!pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
        ctx.startActivity(Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${ctx.packageName}")
        ))
    }
}
```

Explain *why* before showing this dialog. A permission request with no stated reason gets denied.

---

## ⚠️ OEM-specific killing — the part that actually decides whether this works

Two of the three Android devices in the reference fleet run skins that kill foreground services regardless of AOSP rules: the Redmi Pad (HyperOS/MIUI) and the Realme Narzo (Realme UI). The standard AOSP measures above are necessary and **not sufficient** on these.

Each vendor has its own autostart / background / battery screen, in a different place, with a different name.

```kotlin
object OemBatteryGuide {
    data class Guide(val brand: String, val steps: List<String>, val intent: Intent?)

    fun forDevice(): Guide? = when (Build.MANUFACTURER.lowercase()) {
        "xiaomi", "redmi", "poco" -> Guide(
            brand = "Xiaomi / Redmi",
            steps = listOf(
                "Settings → Apps → Manage apps → CONNECT",
                "Turn on Autostart",
                "Battery saver → set to No restrictions",
                "Recents screen → long-press CONNECT → tap the lock icon"
            ),
            intent = tryIntent("com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity")
        )
        "oppo", "realme", "oneplus" -> Guide(
            brand = "Realme / Oppo",
            steps = listOf(
                "Settings → Battery → App battery management → CONNECT",
                "Allow background activity + Allow auto-launch",
                "Recents → lock CONNECT"
            ),
            intent = tryIntent("com.coloros.safecenter",
                "com.coloros.safecenter.permission.startup.StartupAppListActivity")
        )
        "vivo", "huawei", "samsung" -> /* ... */ null
        else -> null
    }
}
```

**Treat this as a first-class onboarding step**, shown once on first run on an affected device, with a checklist the user can tick off and re-open later from settings. The deep-link intents change between vendor OS versions, so always wrap them in `tryIntent` and **fall back to written steps** when the activity does not resolve. A crash because a Xiaomi activity name changed is worse than plain instructions.

> **Why spend an afternoon on this.** On a Redmi Pad without these settings, CONNECT stops working within minutes of the screen going off. The user concludes the app is broken. No amount of elegant QUIC engineering survives that. The onboarding screen is, in practice, more load-bearing than most of the code.

---

## Restart and boot

```kotlin
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action in setOf(ACTION_BOOT_COMPLETED, ACTION_MY_PACKAGE_REPLACED)) {
            if (prefs.startOnBoot) ContextCompat.startForegroundService(ctx, serviceIntent(ctx))
        }
    }
}
```

- `onStartCommand` returns `START_STICKY`.
- Also schedule a periodic `WorkManager` job (15 min) as a watchdog that restarts the service if it is not running. This is belt-and-braces against OEM killing; it is not a substitute for the settings above.

⚠️ Shizuku does **not** survive reboot on most devices, so after a boot the app starts at `NONE` and shows the restore affordance (`privilege-provider.md`).

---

## The notification

Required and permanent. Make it useful rather than apologetic:

```
CONNECT
3 devices connected · Pixel 6a, Redmi Pad, Narzo
[Pause]  [Open]
```

When transferring, show progress. Low importance, silent, no vibration. Never "CONNECT is running in the background" — that wastes the one permanent slot you have in the user's shade.

---

## Battery budget

**NFR-8: 🔬 ≤2% per 8 h idle-connected.**

| Consumer | Mitigation |
|---|---|
| Wi-Fi lock | The main cost. Release when no peer is connected. |
| Keepalives | QUIC keepalive at 25 s, not 5 s. Long enough to be cheap, short enough to beat typical NAT/AP timeouts. |
| mDNS re-announce | Every 60 s, not continuously |
| Clock sync | Every 60 s, 4 samples |
| Fleet state | On change only, never polled |
| Wake lock | Only during active transfer or input |

Measure with Battery Historian over a real 8-hour overnight run, screen off. Not an estimate.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| **Screen off 30 min** | integration | Still discoverable and connected. Fails without MulticastLock. |
| Screen off 8 h | soak | Still connected; battery ≤2% (NFR-8) |
| **Redmi Pad, screen off 2 h, after OEM onboarding** | manual | Still connected |
| Redmi Pad, screen off 2 h, **without** OEM onboarding | manual | Document what actually happens — this is the evidence that onboarding matters |
| Transfer with screen off | integration | Completes at full rate |
| Reboot | manual | Service restarts; Shizuku shows restore prompt |
| Force-stop then watchdog | integration | WorkManager restarts within 15 min |
| App update | manual | Service restarts via `ACTION_MY_PACKAGE_REPLACED` |
| Latency with and without WifiLock | perf | Quantify the difference; expect it to be large |
| OEM deep-link intents | manual | Resolve on the real Redmi and Realme devices, or fall back cleanly |

---

## Agent instructions

**Task:** implement `ConnectService`, lock management, battery-exemption request, `OemBatteryGuide` with the onboarding UI, `BootReceiver` and the WorkManager watchdog.

**Acceptance criteria:**
- [ ] All ten tests pass, including the two Redmi Pad tests.
- [ ] Exactly **one** foreground service exists; `mediaProjection` is added and removed dynamically.
- [ ] All three locks acquired and released at the right times, verified by log inspection.
- [ ] The screen-off discovery test is run early — it is the one that proves `MulticastLock`.
- [ ] 8-hour Battery Historian trace captured and the result reported against NFR-8.
- [ ] OEM guide covers Xiaomi/Redmi/Poco, Realme/Oppo/OnePlus, Vivo, Huawei and Samsung, with written fallback steps for each.
- [ ] Every OEM deep-link intent is wrapped so an unresolvable activity shows instructions instead of crashing.
- [ ] Latency measured with and without `WIFI_MODE_FULL_LOW_LATENCY`, both figures reported.

**Do not:**
- Create more than one foreground service.
- Hold a partial wake lock permanently.
- Launch an OEM settings activity without a resolve check.
- Skip the OEM onboarding because it works fine on the Pixel.
- Estimate the battery figure.

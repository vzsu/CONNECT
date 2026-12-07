# Device Matrix and Manual Test Checklist

Real-hardware tests cannot run in CI. This is the checklist that runs before each merge to `main` and before each release.

---

## The fleet

| Device | OS | Role in testing | Known hazard |
|---|---|---|---|
| Windows 11 laptop | Win 11 | Admin node, primary | Multi-monitor coordinate bugs; UIPI |
| Pixel 6a | Android | Primary Android target | The easy case — passing here proves little about the others |
| **Redmi Pad** | HyperOS/MIUI | **The hard case** | Aggressive foreground-service killing, autostart restrictions |
| Realme Narzo | Realme UI | Second hard case | Same class of problem, different settings screens |

> **The Pixel is not a sufficient test device.** It behaves close to AOSP. Two of the three Android devices do not. A feature verified only on the Pixel has been verified on the minority case.

---

## Per-merge checklist (anything touching background behaviour, input, or transport)

Copy this into the pull request and tick with evidence.

```
### Hardware verification — <date>, build <sha>

PC ↔ Pixel 6a
[ ] Pairs; SAS matched
[ ] 1 GB transfer completes, hash verified
[ ] Transfer resumes after Wi-Fi drop
[ ] Cursor crossing works; p99 recorded: ____ ms
[ ] Clipboard syncs on cross
[ ] Still connected after 30 min screen off

PC ↔ Redmi Pad          ← the one that matters
[ ] OEM onboarding completed on the device
[ ] Still connected after 2 h screen off
[ ] Transfer completes with screen off
[ ] Battery used over 2 h idle: ____ %

Conditions
Band: 2.4 / 5 GHz     RSSI: ____ dBm     Distance: same room / through wall
Phone: charging / battery          Other network traffic: none / streaming
```

---

## Pre-release checklist

Everything above, plus:

```
[ ] All three Android devices connected simultaneously, mesh works
[ ] Phone ↔ phone transfer (no PC involved)
[ ] USB path: latency ____ ms, throughput ____ Mbit/s
[ ] 8 h overnight soak, each Android device: still connected, battery ____ %
[ ] Reboot each device: service restarts, Shizuku restore prompt appears once
[ ] 2.4 GHz and 5 GHz both tested
[ ] Through-a-wall test
[ ] Fresh install on a clean Windows profile, no admin
[ ] Panic revoke, then re-pair everything
[ ] THE headline test: cursor p99 under saturating transfer, all three pairs
```

---

## OEM settings reference

Needed before the Redmi and Narzo can pass anything. Deep-link intents change between vendor OS versions — always verify the written steps still match what is on the device, and update them here when they drift.

### Xiaomi / Redmi / Poco (HyperOS, MIUI)
1. Settings → Apps → Manage apps → CONNECT
2. **Autostart: ON**
3. Battery saver → **No restrictions**
4. Other permissions → Display pop-up windows while running in background: ON
5. Recents screen → long-press CONNECT → **lock icon**

### Realme / Oppo / OnePlus (Realme UI, ColorOS)
1. Settings → Battery → App battery management → CONNECT
2. **Allow background activity: ON**
3. **Allow auto-launch: ON**
4. Recents → **lock** CONNECT

### Samsung (One UI)
1. Settings → Battery → Background usage limits
2. Ensure CONNECT is **not** in "Sleeping apps" or "Deep sleeping apps"
3. Settings → Apps → CONNECT → Battery → **Unrestricted**

### Vivo (Funtouch / OriginOS)
1. i Manager → App manager → Autostart → CONNECT: ON
2. Battery → High background power consumption → allow CONNECT

### Huawei (EMUI)
1. Settings → Apps → CONNECT → Battery → **App launch → Manage manually**
2. Enable auto-launch, secondary launch and run in background

---

## Recording results

Every hardware run gets a dated entry in `docs/test-results/`. Not a pass/fail — the numbers.

```
2026-12-04-hardware.md
  build: a3f29e1
  PC↔Pixel: cursor p99 idle 22ms / bulk 34ms (1.55×) PASS
  PC↔Redmi: 2h screen off — survived, 1.4% battery
  PC↔Narzo: 2h screen off — DIED at 47min. Autostart was off. Re-ran after
            enabling: survived. ← evidence that OEM onboarding is load-bearing
```

The Narzo line above is the kind of entry that is worth more than a green tick. It records *why* a thing is needed, which is what stops someone removing it later.

---

## Agent instructions

**Task:** create the manual checklist files in the repo and the `docs/test-results/` directory with a template.

**Acceptance criteria:**
- [ ] The per-merge and pre-release checklists exist as copyable markdown in the repo.
- [ ] The PR template includes the per-merge checklist.
- [ ] A results template exists and a first entry is created once Phase 0 hardware testing runs.
- [ ] OEM settings instructions are verified against the actual Redmi Pad and Realme Narzo, and corrected here if they differ.

**Do not:**
- Tick a hardware box for a device you did not run on.
- Record pass/fail without the numbers.
- Treat a Pixel result as covering the Redmi or Narzo.

# Handoff — where the build stands

Branch `ccr-7ce02bb4-fhyu2x`. Spec: `CONNECT/` (the roadmap in `CONNECT/10-roadmap/phases.md` is binding: no phase
starts until the previous phase's exit criteria are met **with evidence**).

**Status:** Phase 0 and Phase 1 software is complete and green on the simulated link (`LoopbackTransport`) and on real
loopback sockets, on Linux CI **and now on a real Windows 11 PC** (see "Windows session" below). **The hardware exit
criteria are not met**: no Android device has been connected yet. Phase 2 (clipboard, input, Shizuku) must not start
until they are.

## Windows session (2026-12-07, on the owner's PC)

PC: Windows 11 Home 10.0.26300, AMD Ryzen 3 7320U (4 cores / 8 threads, 15 W), Wi-Fi 192.168.31.x, JDK 21.0.13
(Temurin), Android SDK at `C:\Users\Chaitanya\agentShellEnv\android_sdk`. First time the suite ran on Windows. Six
real bugs found and fixed, each measured:

| Bug | Symptom on Windows | Fix | Evidence |
|---|---|---|---|
| `checkMotion` path compare | build failed: 3 springs "not in" Motion.kt | `invariantSeparatorsPath` | build green |
| `~` expansion in files destination | `C:\Users\CHAITA~1\…` (8.3 temp dir) became `C:/Users/CHAITAC:\Users\…1/…`; every received file failed | expand only a leading `~` | `ExpandHomeTest`; cli/daemon/android-app tests green |
| Send failure on link loss | receiver-kill test ended FAILED (never resumes) | `PeerUnavailable`/no session → WAITING | `FilesPluginTest` green |
| OS timer granularity | every 0.5–2 ms wait took **15.5 ms p50** (windowless process is power-throttled; `timeBeginPeriod` ignored) | `WindowsTimerResolution`: opt out of timer throttling + `timeBeginPeriod(1)`, via a core SPI | `parkNanos(2 ms)` p50 **2.1 ms**, p95 3.0 ms (`WindowsTimerResolutionTest`) |
| Realtime receive path | realtime reached the plugin **80 ms** after a 5 ms link (transport arrival 5–12 ms) | priority lane on its own max-priority thread; `PeerHandle` cap sets cached by grant generation (was ~30 grant checks per message, 24–176 ms under load) | REORDER age p50 **10 ms**; `QosTest` realtime p99 under bulk 9.1 ms |
| Clock-sync stamps | t2/t4 taken when the node got to the message: session-start backlog (30–240 ms) skewed every initial sample | stamp on transport arrival (clock-sync.md "on receive") | ASYMMETRIC 2/40 ms: off by 18–19 ms (theory 19; was 26–35); CLOCK_JUMP drift 0.08–0.3 ms (was 3 ms) |

**Still open on this PC (not fixed, numbers recorded):**
- **Pacer reads host delay as queue on a loaded 4-core laptop.** In 1 of 4 isolated drop runs and 2 of 3 full-suite
  runs, LONG_DROP's setup timed out at "a third of the way": pacer at **5 Mbit/s on an 80 Mbit/s link**, probe RTT
  42 ms vs 16 ms baseline while the simulated queue was near empty, 9.6 MB of the 10.5 MB needed in 30 s. Same family
  as the original jitter collapse; the existing noise defences don't trigger because the rate is above minimum.
  Needs a measured fix (pacer sim with injected host delay), not a threshold change.
- SLOW_LINK once showed progress flat for ~5 s (`209811` × 5 samples) in a full-suite run; passed in the others.
- DISK_FULL once re-sent 16.2 MB of a 14.7 MB file under full-suite load (bulk still in flight when the receiver
  failed, plus a 6-chunk top-up); passed 2/2 in isolation.
- `CliTest > watch --json` timed out once in the full run; 3/3 green alone.
All four are load-dependent on this machine (two full nodes, crypto and hashing in one JVM on 4 cores).

## Commands

```bash
export ANDROID_HOME=/path/to/android-sdk          # without it, only the JVM modules build
./gradlew assemble installDesktop :android-app:assembleDebug   # build (CI job "build")
./gradlew test -Pconnect.excludeChaos             # unit + integration tests (CI job "unit-tests")
./gradlew :plugins:files:test --tests '*ChaosTest*' -Pconnect.showTestOutput   # chaos suite (CI job "chaos-tests")
./gradlew checkModuleBoundaries checkWallClock checkAndroidApi                 # CI job "module-boundaries"
./gradlew ktlintCheck detekt checkDesignTokens checkMotion :android-app:lintDebug :ui-android:lintDebug  # CI "lint"
./gradlew ktlintFormat                            # auto-fix style
# Full 120 s LONG_DROP (CI runs it compressed to 30 s):
./gradlew :plugins:files:test --tests '*ChaosTest*LONG_DROP*' -Dconnect.chaos.longDropMs=120000 --rerun
```

`--rerun` forces a test task that Gradle considers up to date. Test tasks across modules run one at a time (a shared
build service), because the latency assertions time real threads.

## What exists

- **Core:** envelope, CBOR, framing, `LoopbackTransport` (named link profiles, jitter, loss, reorder, partitions),
  `NetTransport` (TCP control + paced TCP bulk + UDP realtime, see ADR-004), Noise XX pairing with a 6-digit SAS and
  IK reconnect, signed capability grants with a cached `GrantStore`, plugin host, clock sync, `WallClock` seam.
- **Plugins:** files (FastCDC, BLAKE3, receiver-authoritative resume, dedup, adaptive piece size), ping, fleet.
- **Desktop:** daemon + local API on 127.0.0.1:47600 (token file, events WebSocket, generated OpenAPI), CLI.
- **Android:** `platform-android` (foreground service, SAF storage, NSD discovery, Keystore secrets), `ui-android`
  screens rendered in both themes (`docs/screens/`), `android-app` (launcher, share target). Debug APK builds.
- **Design system:** `ui-tokens` with the exact tokens, three springs, ten shared components (+ `NowPlayingRow`).
- **Media + Island:** see "Now playing / media" below.

## Chaos suite (`plugins/files/src/test/.../ChaosTest.kt`) — all green

Two consecutive full runs plus a third full run, all on a 4-core container:

| Scenario | Result |
|---|---|
| FLAKY_WIFI (`BAD_WIFI`) | transfer completes; control p95 ≈ 77 ms; realtime 25–68 % delivered (newest-wins under 5 % loss + jitter) |
| BRIEF_DROP (5 s) | reconnect + resume |
| LONG_DROP (30 s in CI; 120 s run manually) | 120 s: reconnect **42 ms** after the link returns, 10 MB held, 21 of 31 MB re-sent, one session-up per side |
| SLOW_LINK (`CONGESTED`, 1 Mbit/s, ±60 ms, 8 % loss) | 1.2 MB in 23–31 s, progress every second, control max 267–702 ms |
| ASYMMETRIC | clock-error bound always ≥ the real offset error |
| REORDER (10 %) | 34–42 of 400 realtime messages dropped (out-of-order/stale); bulk reassembles, hash ok |
| CAP_REVOKED | clean stop "Permission removed", state kept, re-grant resumes |
| DISK_FULL | FAILED "Not enough space — N needed" on both sides, `.part` kept, `resume` works after space is freed |
| CLOCK_JUMP (+1 h, −2 h) | hash ok, 50 + 50 realtime ticks, offset drift ≈ 2 ms (within the reported error bounds), no reconnect |

SENDER_DEATH and RECEIVER_DEATH are in `FilesPluginTest` (kill mid-transfer, resume, hash matches). PRIVILEGE_LOST needs
Shizuku and arrives with Phase 2.

Other measured numbers (simulated link): NFR-2 realtime p99 under a saturating transfer ≈ 10.7 ms (budget 40 ms,
`core` `QosTest`); bulk with the pacer 63–73 % of unpaced (spec expects 80–90 %); `PacerSimTest` seven link profiles,
utilisation 69–84 %, p95 queue 2.5–66 ms, all within thresholds.

## What fixed the chaos suite (this session)

- **Realtime dispatch took 10–32 ms**: every message did ~30 SQLite grant lookups behind the DB lock. `GrantStore`
  now has a write-invalidated read cache with a generation counter (`core/.../session/caps/Caps.kt`).
- **Bulk pacer** (`core/.../transport/qos/Qos.kt`, `BulkPacer.onLatencySample`) — LEDBAT-style, with three defences
  against reading link noise as its own queue:
  1. steers on *roughness* (RFC 3550 estimator on second differences) instead of first-difference jitter, which
     excited itself;
  2. a noisy mode (window 10, smoothed queue, quarter gains) when roughness × 1.5 exceeds the base target;
  3. a non-responsive-queue rebase: a queue that stays over target for 1 s at minimum rate, and does not move,
     is path delay rather than ours — it is added to a decaying noise floor (cap 150 ms, τ = 30 s).
  Plus: slow start from 1 Mbit/s on quiet paths (capped at ln 2 × dt / RTT), RTT-scaled growth, and filter restarts
  judged by the probe *send* time (`env.ts`) so bunched replies behind a deep queue don't reset it.
  Known trade-off: like LEDBAT++, the rebase accepts another flow's standing queue as path delay.
- **Files:** progress counts the in-flight chunk (`progressBytes()`); pieces are sized to ⅛ s of the link
  (16–256 KB), so a 1 Mbit/s link reports progress every second; `file.done` carries the byte count and the receiver
  waits for it, because DONE (CONTROL) can overtake the last chunks (BULK).
- **Inbound lanes** (`InboundLanes`): bulk frames are consumed on their own coroutine so chunk writes and fsync never
  delay realtime or control.
- Fleet throttling and the API idempotency cache use `System.nanoTime()` (they used the wall clock).

## Phase 0 leftovers — done this session

- **CI** `.github/workflows/ci.yml`: the five jobs from `08-dev-process` (build, unit-tests, module-boundaries, lint,
  chaos-tests) on push and pull request, JDK 21, the runners' Android SDK, debug APK uploaded as an artifact.
  First run on GitHub (commit 3643a36): **all five jobs green**, about 5 minutes each, including the timed chaos
  scenarios on GitHub's runners.
- **ktlint 1.8.0 + detekt 1.23.8**, run as CLIs from Gradle (`ktlintCheck`, `ktlintFormat`, `detekt`). Both pass.
  - ktlint (`.editorconfig`): `intellij_idea` style (the repo's `kotlin.code.style=official`), 160 columns. The
    wrapping/blank-line layout rules are disabled, with the reason in the file: they encode a different layout
    than this codebase's (several short statements per line, aligned continuations). Imports, indentation, spacing,
    naming, keyword placement and line length are enforced; existing violations were fixed.
  - detekt (`config/detekt/detekt.yml`): default rules plus documented deviations. **328 pre-existing findings are
    in `config/detekt/baseline.xml`** (171 MagicNumber, mostly byte-level codec code; 42 ReturnCount; complexity and
    exception-handling style). Any new finding fails CI. Shrink the baseline as code is touched.
- **PR template** `.github/pull_request_template.md`: definition of done + the per-merge hardware checklist.
- **ADR-004** `CONNECT/02-architecture/adr/ADR-004-tcp-udp-transport.md`: TCP + UDP + Noise instead of QUIC
  (provisional; supersedes ADR-001 in part), vendored noise-kotlin.
- `docs/test-results/TEMPLATE.md` for dated hardware runs.
- Fixed while wiring CI: `checkWallClock` declared plugin build outputs as inputs (Gradle validation failure);
  `ui-android` release unit tests could not start the Compose test activity (the test manifest was debug-only, which
  also put a test activity into the debug APK).

## Now playing / media — built ahead of the roadmap at the owner's request

Phase 3 work (media plugin + now playing in the Island) was built before the Phase 0/1 hardware exit criteria have evidence, because the
owner asked for it explicitly. It does not change those criteria: they still gate Phase 2.

- **`plugins/media`**: `media.state` / `media.command` / `media.sync` / `media.artReq` / `media.art` on CONTROL.
  Playhead sent as one (position, synced-clock time) pair and extrapolated locally — measured 3 ms error after 60 s,
  worst 128 ms over 200 random clock scenarios (`PlayheadTest`). Sends only on material change (track, flags,
  sessions, >1 s drift); art crosses once per image by SHA-256 hash, ≤ 64 KB, LRU `ImageCache`.
- **Windows source**: `platform-windows` SMTC bridge — a PowerShell 5.1 script over stdio, supervised with backoff.
  Picks up Spotify, browsers, any app that registers with Windows media controls. **Untested on Windows.**
- **Android source**: `MediaListenerService` (notification access) + `MediaSessionManager`, event-driven.
  Robolectric-tested only. **Untested on a phone.**
- **Island**: music is a second thing that makes the existing Island (`ui-desktop/.../island/`) Active. A transfer
  in flight still comes first. Active shows the shared now-playing row (art, title, artist, app · device, live
  playhead, prev / play-pause / next). Expanded adds that row, up to two other players, and a one-tap
  "Show what's playing on <device>" (admin only). Paused music folds away after 5 min. Media follows the
  `media.changed` event stream (`IslandMedia.kt`), not the 1 s fleet poll, so the playhead never waits on a poll.
  Renders: `docs/screens/island-now-playing-*.png` (`IslandMediaTest`).
- **Phone**: "Now playing" card on Home with controls; an "Allow notification access" banner when Android blocks us.
- **Shared**: `NowPlayingRow`, `GlyphButton`, glyphs NEXT/PREV/MUSIC in `ui-tokens`; `MediaView`/`NowPlaying` in
  `api-model`; `media()`, `mediaControl()`, `mediaArt()`, `mediaAccess()` in `api-client`
  (`MediaApiContractTest` pins plugin JSON ↔ API types through a real daemon).
- **Capabilities**: `media.read` / `media.control` are **off by default** (spec "Shared concerns"). One tap on the PC's
  Island grants both directions. To make it on by default instead: `defaultOn = true` for both in
  `core/.../session/caps/Caps.kt`.
- **Core changes**: `Plugin.reportTypes` (for report types the *receiver* must hold the cap over the sender — also
  fixes the direction of `fleet.state`), `PluginContext.reportHealth` (Degraded when notification access is off).
- **Privacy**: titles and payloads are never logged — grep of a full test run's logs and audit rows: 0 matches.

Hardware checks to add to the list below: Spotify on the PC shows in the Island within ~1 s and the playhead stays
within 1 s of Spotify's for 5 min; phone music shows on the PC after one tap; prev/play/next work both ways; turning
notification access off shows the banner and turning it on clears it without restarting the app.

## Deviations from the spec (decide or accept)

1. **Transport is TCP + UDP + Noise, not QUIC** — ADR-004. No connection migration (NFR-7): network change = reconnect
   (one IK round trip) + resume.
2. Bulk throughput with the pacer is 63–73 % of unpaced on the simulated link; the spec expects 80–90 %.
3. SQLDelight runtime/drivers are used without `.sq` files (hand-written SQL through a small `Db` wrapper).
4. `connect pull` and the `rules` commands are not implemented.
5. The Android foreground service uses type `dataSync` only while a transfer runs.
6. No Material 3: `05-platform-android/kotlin-setup-and-storage.md` lists "Compose + Material 3, with CONNECT tokens
   overriding the theme"; the app uses Compose foundation with `ui-tokens` components only, no Material dependency.
7. Release build is not minified (no R8 rules yet).
8. `LoopbackTransport` jitter is uniform ±j; `09-testing/network-chaos.md` specifies a normal distribution.
9. Fonts (Doto, Space Grotesk, JetBrains Mono): all OFL — verify the bundled files and licence texts before release.
10. Session churn: when both sides dial at once after a resume, logs can show more than one "session up" before the
    tie-break settles (functionally harmless; seen in earlier runs, not in the last 120 s LONG_DROP).
11. detekt runs with a baseline of 328 pre-existing findings (above).
12. **`connect pull` needs a spec decision**, not just code: `02-architecture/capability-model.md` has no capability
    for a device reading another device's storage (only `file.send`/`file.recv`). Pull lets the PC read the phone's
    files, so it needs a new capability (risk level, default, prompt mode) before it can be built. `rules` is Phase 4
    (`fleet-handoff-rules.md`).
13. The daemon keeps a 1 ms timer and opts out of Windows timer throttling while it runs (`WindowsTimerResolution`):
    needed for NFR-1/2 on Windows, costs some idle power. Measure on battery as part of NFR-8.
14. Node consumes REALTIME + CONTROL on one dedicated max-priority thread (`connect-priority-<name>`). A plugin
    `handle()` that blocks on that path now blocks the lane, as it did before on the pool. Keep handlers short.
15. **The Island (Phase 3) was started before Phases 0–2 met their exit criteria**, on the owner's explicit request
    (2026-12-08: "first i want that notch in my laptop screen"). `ui-desktop/` has all four states, device dots,
    live transfer progress, `WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW` (verified: exstyle `0x8000080`), click-through
    outside the capsule, follow-the-cursor monitor placement and fullscreen hiding, through `api-client` only.
    Since added: drag-and-drop to send (verified, 5 MB to the Redmi, hash matches), pairing from the Island (NEARBY →
    PAIR, the SAS card takes over the expanded state; the Pixel 6a was paired this way), the shared `ConnectedLink`
    moment on both the Island and the phone, and a CONNECT window from the Island's gear (`ui-desktop/.../app/`):
    devices with unpair and the capability matrix, nearby + pairing, and owner settings through a new
    `GET/PUT /v1/settings` that edits config.toml in place (comments kept; applies on the next start, flagged by
    `restartNeeded`). No spec covers a desktop main window: it mirrors the Android Settings/Device screens, and its
    layout pieces are copies of ui-android `Parts.kt` (follow-up: move them into ui-tokens).
    Not done from `island-window.md`: a "start the daemon" action (it says how
    instead), Esc/click-outside (it collapses after 2 s away, since the Island never takes focus), `WM_DPICHANGED`
    relayout, and the mixed-DPI / multi-monitor / z-order tests (one 1536×864 screen only). Run
    `./gradlew :ui-desktop:createDistributable`, then `ui-desktop/build/compose/binaries/main/app/ui-desktop/ui-desktop.exe`
    (`CONNECT_HOME` picks the daemon).
16. **App shell, Controls (mouse/keyboard to a PC), Files and Apps pulled forward** on the owner's request
    (2026-12-08). Spec first: `CONNECT/07-design-system/app-shell.md` and `CONNECT/04-features/apps-matrix.md`.
    The owner chose the lowest-memory PC UI, so it stays Compose, borderless. Android input injection: Shizuku first,
    then Accessibility as the fallback. Gamepads come later. Built: the dock on phones and the sidebar on tablets,
    the Transfer Island on every device (`FROM › TO` breadcrumb), Files as a gallery of the transfer history with
    on-device thumbnails, and Controls → PC → Mouse/Keys over the new `plugins/input`: moves on REALTIME latest-wins
    with a per-peer seq, keys/clicks/text on CONTROL, held keys released when the pipe closes. Target side is
    `WindowsInputInjector` (SendInput); the pipe is `/v1/input/stream`. Verified on hardware: a swipe on the Redmi's
    trackpad moved the PC cursor 400,400 → 818,609 and back, 103 applied, 0 dropped. Not done: phone as a target
    (Shizuku), screen mirror (Phase 5), the PC's borderless main window with sidebar and Admin, gamepads.
    Same deviation, later on 2026-12-08:
    - **PC window:** borderless, with a sidebar, Files as the default view, and Admin.
    - **Explorer menu:** right-click → CONNECT → two named devices, or "Choose device…". Verified sending to the
      Redmi.
    - **Video player:** a libVLC/JNA player. Not verified, because VLC is not installed here.
    - **Phones as control targets:** through the CONNECT control Accessibility service, driven from a phone's
      Mouse/Keys tiles or from the PC pad window. Not verified on hardware yet: the owner has to turn the service on.
    - **Fix:** the settings routes no longer use Java 11 file APIs, which `checkAndroidApi` caught.
17. Media: `artworkPng` is replaced by `artworkHash` + `media.artReq`/`media.art`; added `appName`, `rate`,
    `canPlayPause`, `canSetVolume`. No ~10 s periodic refresh (the Do-not list forbids timer pushes) — drift-triggered
    instead. SMTC has no volume control. The Windows bridge polls the OS locally every 500 ms (never the network).

## Hardware exit criteria — needs a real Windows PC + Android phone on one Wi-Fi

Cannot be done in a container. Use the PR template's checklist and record numbers in `docs/test-results/`.

State on 2026-12-07: the owner's PC has adb 1.0.41 and scrcpy under `C:\Users\Chaitanya\agentShellEnv\`. The Redmi Pad
answered on Wi-Fi at 192.168.31.94 with wireless-debugging ports open, but this PC's adb key is not paired with it
(`adb connect` gives `offline`). Next step: on the tablet, Developer options → Wireless debugging → "Pair device with
pairing code", then `adb pair <ip>:<port> <code>` and `adb connect <ip>:<connect-port>`.

Update 2026-12-08: the Redmi Pad (now 192.168.31.135) is authorised over USB and on wireless adb (`adb tcpip 5555`).
Done: `docs/phase0-results.md` and `docs/test-results/2026-12-08-hardware.md` — discovery, SAS pairing, transfers both
ways incl. the share sheet, 1 GB with resume after a Wi-Fi drop, forced Doze, idle and loaded latency. Still open
below: the Pixel 6a entirely, Redmi OEM onboarding, 2 h screen-off (a run was in progress), battery, iperf3,
AP-isolation fallback, Keystore, 60 fps. From Git Bash, prefix adb with `MSYS_NO_PATHCONV=1`.

- Phase 0 latency numbers: realtime p99 idle (NFR-1 ≤ 25 ms) and under bulk (NFR-2 ≤ 40 ms, ≤ 1.6× idle);
  bulk vs `iperf3`.
- Real NSD discovery both ways; manual address fallback on an AP-isolated network.
- Pair (SAS matches), 1 GB transfer both ways with hash check, resume after a Wi-Fi drop.
- Pixel 6a: connected after 30 min screen off. **Redmi Pad: OEM onboarding, 2 h screen off, transfer with screen
  off, battery over 2 h idle.** Narzo: 2 h screen off.
- Hardware-backed Keystore on each device; 60 fps UI.

## Next session — prompt

```
Read HANDOFF.md, then CONNECT/00-START-HERE.md, CONNECT/10-roadmap/phases.md and
CONNECT/09-testing/device-matrix.md. Branch ccr-7ce02bb4-fhyu2x.

Run the Phase 0/1 hardware exit criteria on my PC and phone. Build the desktop distribution
(./gradlew installDesktop) and the debug APK (./gradlew :android-app:assembleDebug), install both,
then walk me through each item in HANDOFF.md "Hardware exit criteria", measuring rather than asserting.
Record every result with numbers in docs/test-results/<date>-hardware.md using the template.
Fix what fails, with a test that reproduces it on LoopbackTransport where possible.
Do not start Phase 2 until every exit criterion has evidence.
```

Rules: commit only to this branch; no PRs unless asked; no secrets, keystores, `api.token` or `local.properties` in
git.

# Handoff — where the build stands

Branch `ccr-7ce02bb4-fhyu2x`. Spec: `CONNECT/` (the roadmap in `CONNECT/10-roadmap/phases.md` is binding: no phase
starts until the previous phase's exit criteria are met **with evidence**).

**Status:** Phase 0 and Phase 1 software is complete and green on the simulated link (`LoopbackTransport`) and on real
loopback sockets. **The hardware exit criteria are not met**: nothing has run on a real Windows PC and Android phone
yet. Phase 2 (clipboard, input, Shizuku) must not start until they are.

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

Phase 3 work (media plugin + Island) was built before the Phase 0/1 hardware exit criteria have evidence, because the
owner asked for it explicitly. It does not change those criteria: they still gate Phase 2.

- **`plugins/media`**: `media.state` / `media.command` / `media.sync` / `media.artReq` / `media.art` on CONTROL.
  Playhead sent as one (position, synced-clock time) pair and extrapolated locally — measured 3 ms error after 60 s,
  worst 128 ms over 200 random clock scenarios (`PlayheadTest`). Sends only on material change (track, flags,
  sessions, >1 s drift); art crosses once per image by SHA-256 hash, ≤ 64 KB, LRU `ImageCache`.
- **Windows source**: `platform-windows` SMTC bridge — a PowerShell 5.1 script over stdio, supervised with backoff.
  Picks up Spotify, browsers, any app that registers with Windows media controls. **Untested on Windows.**
- **Android source**: `MediaListenerService` (notification access) + `MediaSessionManager`, event-driven.
  Robolectric-tested only. **Untested on a phone.**
- **Island** (`ui-desktop`, new): stub / idle / active (now playing: art, title, artist, app·device, live playhead,
  prev/play-pause/next) / expanded (other sessions, one-tap "Show what's playing on <device>", fleet).
  Renders in `ui-desktop/build/island/*.png` (`IslandRenderTest`). Window flags (always-on-top, non-focusable,
  transparent) **untested on Windows**; WS_EX_NOACTIVATE is approximated with a non-focusable AWT window.
  Run: `./gradlew :ui-desktop:run` with the daemon running.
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
12. Media: `artworkPng` is replaced by `artworkHash` + `media.artReq`/`media.art`; added `appName`, `rate`,
    `canPlayPause`, `canSetVolume`. No ~10 s periodic refresh (the Do-not list forbids timer pushes) — drift-triggered
    instead. SMTC has no volume control. The Windows bridge polls the OS locally every 500 ms (never the network).

## Hardware exit criteria — needs a real Windows PC + Android phone on one Wi-Fi

Cannot be done in a container. Use the PR template's checklist and record numbers in `docs/test-results/`.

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

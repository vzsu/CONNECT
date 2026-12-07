# Handoff — where the build stands

Branch `ccr-7ce02bb4-fhyu2x`. Spec: `CONNECT/` (46 docs; the roadmap in `CONNECT/10-roadmap/phases.md` is binding:
no phase starts until the previous phase's exit criteria are met **with evidence**).

## Done and passing

- Phase 0/1 code: envelope/CBOR/framing, loopback + TCP/UDP transport with QoS pacer, Noise pairing (SAS), signed
  capability grants, plugin host, files plugin (FastCDC, resume, dedup), daemon + local API (127.0.0.1:47600), CLI,
  Android service (`platform-android`), Android UI (`ui-android`), app (`android-app`), design tokens (`ui-tokens`).
- `./gradlew test` for core, daemon, cli, ui-tokens, platform-android, ui-android, android-app, and
  `FilesPluginTest`: green. `verifyArchitecture` (module boundaries, design tokens, motion, wall clock, Android API 26
  floor): green. Android Lint: 0 issues. Debug APK: `./gradlew :android-app:assembleDebug`.
- Phone ↔ PC end to end under Robolectric (`android-app/src/test/.../PhoneToPcTest.kt`): pairing with matching SAS,
  FGS type, Keystore-encrypted secrets, both-direction transfers via the real share Intent, locks, pause/resume.
- Screens rendered in both themes: `docs/screens/`.

## This session (last commit)

- `WallClock` seam (`core/.../time/WallClock.kt`); every interval now uses `System.nanoTime()`; `checkWallClock`
  forbids direct wall-clock reads; ULIDs stay sortable across a backwards clock step.
- `Plugin.onCapsChanged` hook: a revoked grant stops a transfer cleanly ("Permission removed", manifest kept) and a
  re-grant resumes it. Disk full → `FAILED` "Not enough space — N needed" on both sides, `.part` kept; `resume` now
  retries a FAILED send from the kept `.part`. A re-offer of an ACTIVE transfer resumes instead of being rejected.
- Loopback link: named profiles (`LinkProfiles`), bulk reorder modelled as TCP head-of-line delay (it used to corrupt
  the byte stream), jitter keeps FIFO order.
- Pacer (`core/.../transport/qos/Qos.kt` `BulkPacer.onLatencySample`): jitter-aware (RFC 3550 jitter, wider
  current-delay filter, target 1.5× jitter). **Not yet enough** — see below.
- `plugins/files/src/test/.../ChaosTest.kt`: the twelve chaos scenarios.

## Open — ChaosTest results (3 pass, 6 fail; these are real bugs, not flaky tests)

| Scenario | Status | Diagnosis so far |
|---|---|---|
| CAP_REVOKED | pass | |
| ASYMMETRIC | pass | error bound never exceeded (22 ms reported vs 17–20 ms actual offset error) |
| DISK_FULL | pass | |
| FLAKY_WIFI | **fail** | bulk stalls ACTIVE on `LinkProfiles.BAD_WIFI` |
| BRIEF_DROP / LONG_DROP | **fail** | bulk too slow on TYPICAL_WIFI (±8 ms jitter); LONG_DROP once stuck OFFERED after reconnect |
| SLOW_LINK | **fail** | 1.2 MB at 1 Mbit/s CONGESTED (±60 ms jitter, 8% loss) > 60 s |
| REORDER | **fail** | 269/400 realtime dropped at 10% reorder; expected ≲ 15% |
| CLOCK_JUMP | **fail** | only assertion failing: 43/50 realtime ticks during the bulk transfer (threshold 45) |

Root cause of the bulk stalls: `BulkPacer` is LEDBAT-style (delay-based). On jittery links it reads jitter as its
own queue and drives `bandwidthEstimate` to `minBps` (256 kbit/s). Next steps:
1. Unit-test `BulkPacer` alone with synthetic jittery RTT samples (no queue) and assert the rate does not collapse;
   log `bandwidthEstimate`, `headroomFraction`, `jitterMicros` per sample in a ChaosTest run
   (`transport.stats().peers[..].pacerRateBps/pacerHeadroom`).
2. Consider: probe samples lost at 5–8% loss → fewer samples; `GAIN_DOWN` vs `GAIN_UP` asymmetry under noise;
   whether the headroom rule (×1.5 to 0.80) fires on noise.
3. REORDER: find whether realtime drops are DROP_OUT_OF_ORDER, DROP_STALE (50 ms budget) or sender-side slot
   overwrites (`realtimeOverwritten`); with 3 ms spacing and 5 ms latency only ~10% should be late.
4. LONG_DROP "stuck OFFERED": the sender's `awaitReply(ACCEPT_TIMEOUT_MS = 120 s)` after reconnect — check the offer
   isn't lost when the session flaps right after reconnect.
5. CLOCK_JUMP: attribute the 7 lost ticks (likely bulk load, not the jump); fix or set the threshold from evidence.

Run: `export ANDROID_HOME=/opt/android-sdk && ./gradlew :plugins:files:test --tests '*ChaosTest*' -i | grep CHAOS`
Full 120 s LONG_DROP: add `-Dconnect.chaos.longDropMs=120000` (needs `systemProperty` passthrough in
`plugins/files/build.gradle.kts`, not yet wired).

## Still to do after the chaos suite is green

- Phase 0 leftovers: `.github/workflows` CI (JDK 21, `./gradlew verifyArchitecture test`, Android lint + assemble),
  PR template with the definition of done, ADR-004 (TCP+UDP instead of QUIC; vendored noise-kotlin).
- Final status report with deviations: TCP+UDP not QUIC; SQLDelight runtime without `.sq` files; bulk throughput
  66–72% of unpaced; `connect pull` and `rules` not implemented; FGS `dataSync` only during transfers; no Material 3;
  release build unminified (no R8 rules yet); LONG_DROP compressed; session churn (3× "session up") after resume
  when both sides dial; font licence audit (Doto, Space Grotesk, JetBrains Mono — all OFL, verify files).
- **Hardware exit criteria (cannot be done in a container — needs a real Windows PC + Android phone on one Wi-Fi):**
  Phase 0 latency numbers, real NSD discovery, Doze/OEM background killing (Xiaomi/Realme/etc.), 2 h screen-off
  survival, hardware Keystore, 60 fps UI. Phase 2 (clipboard, input, Shizuku) and Phase 3 must not start before these.

Rules: commit only to this branch; no PRs unless asked; no secrets/keystores/`api.token`/`local.properties` in git.

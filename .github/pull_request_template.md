## What and why

<!-- One spec document per PR (08-dev-process "One document, one task"). -->
Implements: `CONNECT/…`
Satisfies: FR-…, NFR-…

## Acceptance criteria — with evidence

<!--
Copy the "Acceptance criteria" list from the spec document. Every tick needs evidence: a test name, a measured
number with its conditions, or a log excerpt. "Implemented and working" is not evidence.
-->

- [ ] … — evidence:

## Conflicts with the spec

<!-- Where reality diverged from the document: what you found, what was decided, and which doc/ADR was updated. -->

None / …

## Not tested, and why

<!-- e.g. "needs the Redmi Pad", "needs two Wi-Fi networks". Never tick a hardware box for a device you did not run on. -->

## Definition of done (08-dev-process/environment-and-workflow.md)

- [ ] Acceptance criteria from the spec document are checked off **with evidence**, not assertions
- [ ] Unit tests pass (`./gradlew test`)
- [ ] Integration tests pass on `LoopbackTransport` (including the chaos suite: `:plugins:files:test --tests '*ChaosTest*'`)
- [ ] Verified on **real hardware**: PC + Pixel 6a minimum, **plus the Redmi Pad for anything touching background behaviour**
- [ ] Any performance claim is measured, with conditions recorded
- [ ] Failure modes from the spec are implemented and at least spot-tested
- [ ] No new hardcoded design values, no new spring parameters (`./gradlew verifyArchitecture` is green)
- [ ] Spec updated if reality diverged from it
- [ ] Review: any change to `02-architecture/message-envelope.md` read line by line; realtime path checked for allocations; capability changes checked for direction

## Hardware verification (09-testing/device-matrix.md)

<!-- Required for anything touching background behaviour, input, or transport. Record numbers, not just ticks. -->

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

Results entry: `docs/test-results/<date>-hardware.md`

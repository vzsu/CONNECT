# Development Environment and Workflow

**Phase:** 0
**Read before the first commit.**

---

## Machine setup

| Tool | Version | Note |
|---|---|---|
| JDK | 21 LTS (Temurin) | ZGC generational needs 21+ |
| Android Studio | Latest stable | |
| Android SDK | compileSdk latest, platform-tools | |
| Gradle | Wrapper, committed | Never a globally installed Gradle |
| Kotlin | Latest stable | |
| Visual Studio Build Tools + Windows SDK + WDK | For the native camera component | Phase 5 only |
| CMake | 3.25+ | Phase 5 only |
| `iperf3` | | **Required** — the latency baseline depends on it |
| Wireshark | With QUIC dissection | Protocol debugging |
| Shizuku | On each Android test device | From its official source only |
| `scrcpy` | | Useful for driving test devices without touching them |

---

## Repository layout

```
connect/
├── CONNECT/            ← these specification documents, in the repo
├── core/ plugins/ daemon/ platform-*/ ui-*/ cli/
├── native/             ← C++ (Phase 5)
├── tools/
│   ├── chaos/          network impairment helpers
│   └── bench/          latency harness
├── gradle/libs.versions.toml
└── .github/workflows/
```

**The specs live in the repo.** A spec in a folder on someone's desktop goes stale within a week. In the repo it is versioned with the code, diffable, and reviewable in the same pull request as the change it describes.

---

## Git

### Branches
```
main              always green, always runnable
feat/<name>       one feature doc = one branch
fix/<name>
spike/<name>      throwaway experiments, never merged
```

### Commits
```
<area>: <imperative summary>

Implements: 04-features/file-transfer.md
Satisfies: FR-5.3, FR-5.6
Measured: resume verified by hash over 12 kill/restart cycles
```

Referencing the spec document and the FR IDs in the commit is what makes traceability work later, when you are trying to remember why something is the way it is.

### Pull requests
Even working alone. A PR is where the acceptance-criteria checklist gets filled in with evidence, and it is a record you can read in six months. Self-merge is fine; skipping the checklist is not.

---

## Definition of done

A task is done when **all** of these are true:

- [ ] Acceptance criteria from the spec document are checked off **with evidence**, not assertions
- [ ] Unit tests pass
- [ ] Integration tests pass on `LoopbackTransport`
- [ ] Verified on **real hardware**: PC + Pixel 6a minimum, **plus the Redmi Pad for anything touching background behaviour**
- [ ] Any performance claim is measured, with conditions recorded
- [ ] Failure modes from the spec are implemented and at least spot-tested
- [ ] No new hardcoded design values, no new spring parameters
- [ ] Spec updated if reality diverged from it

> **"Verified on real hardware" is not negotiable, and the Redmi Pad clause is not pedantry.** Two of three Android devices in the fleet run OEM skins that kill background services. A feature that works on a Pixel and dies on a Redmi is not done, and you will not find out from a test suite.

---

## Working with a coding agent

The whole document set is shaped for this. The procedure:

### 1. Context
Give the agent, as permanent context:
- `00-START-HERE.md`
- `02-architecture/overview.md`
- `02-architecture/message-envelope.md`
- `01-vision/platform-walls.md`

### 2. One document, one task
Hand over exactly one feature or component document. Not two. Not the folder.

> **Why one at a time:** an agent given five documents will interleave them, make cross-cutting decisions that were never specified, and produce something where no single part can be reviewed against a single spec. One document means the acceptance criteria are the review.

### 3. Require the checklist back
The agent's output must include the acceptance-criteria list with evidence per item: the test name, the measured number, the log excerpt. "Implemented and working" is not evidence.

### 4. Review the diff yourself
Especially:
- `02-architecture/message-envelope.md` — **never** accept an agent change here without reading every line
- Anything on the realtime path — check for allocations
- Anything touching capabilities — check direction
- Anything native — check the FFI surface stayed thin

### 5. When the agent disagrees with the spec
It is sometimes right. The spec was written before the code existed. The rule is: **the agent reports the conflict, you decide, and the spec is updated.** What must not happen is the agent silently implementing something different, because then the spec becomes fiction and the next task is built on a false map.

### Prompt template

```
Read these as context: 00-START-HERE.md, 02-architecture/overview.md,
02-architecture/message-envelope.md, 01-vision/platform-walls.md

Your task is the "Agent instructions" section of:
  04-features/file-transfer.md

Follow that document exactly. Where it conflicts with your instinct,
follow the document and note the conflict in your report.

Output:
1. The code
2. The acceptance-criteria checklist, each item with evidence
3. Any conflicts you found between the spec and reality
4. Anything you could not test, and why
```

---

## CI

```yaml
on: [push, pull_request]
jobs:
  build:            # all modules compile
  unit-tests:       # core + plugins, LoopbackTransport
  module-boundaries:# the dependency rules from overview.md
  lint:             # ktlint, detekt, the design-token rule
  chaos-tests:      # loopback with injected loss/jitter/reorder
```

🔭 Real-hardware tests cannot run in CI. Keep a manual checklist per release and run it on the three devices. Write down the date and the result.

---

## Debugging

| Problem | Tool |
|---|---|
| Protocol | Wireshark with QUIC dissection; `qlog` output behind a flag |
| Latency | The HUD; `connect latency --peer x` |
| Reproduce without devices | The protocol replay log (`09-testing/`) |
| Android background death | `adb shell dumpsys activity services`, Battery Historian |
| Android logs | `adb logcat -s CONNECT:*` |
| JVM | JFR, async-profiler, `-Xlog:gc*` for pause correlation |
| Native | Visual Studio debugger attached to the JVM |

**Enable `qlog` from the first commit**, behind a flag. Adding it later, during an incident, is miserable.

---

## Agent instructions

**Task:** set up the repository, Gradle wrapper, version catalog, CI workflows, lint configuration and the module-boundary check.

**Acceptance criteria:**
- [ ] `./gradlew build` works from a clean clone with only a JDK installed.
- [ ] The module-boundary check fails the build on a deliberate violation — demonstrate it by adding one, showing the failure, and removing it.
- [ ] ktlint and detekt configured and passing.
- [ ] A lint rule rejects hardcoded colours and dimensions in UI modules.
- [ ] CI runs all five jobs on push.
- [ ] The `CONNECT/` spec folder is committed to the repository.
- [ ] A PR template containing the definition-of-done checklist exists.

**Do not:**
- Commit secrets, keystores or the API token.
- Add a global Gradle dependency.
- Skip the module-boundary check because it is "obvious".

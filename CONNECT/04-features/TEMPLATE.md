# Feature Document Template

Copy this file when adding a new feature. Every section is mandatory. A feature document with "TBD" in a section is not ready to hand to an agent.

> **Why a rigid template:** inconsistent specs force the reader (human or agent) to hunt for information in a different place every time. A fixed shape means you can jump straight to "Failure modes" on any feature and know it's there.

---

# <Feature name>

**Plugin id:** `<id>`
**Satisfies:** FR-x.x, FR-y.y
**Minimum privilege:** `NONE` | `SHIZUKU` | `ROOT`
**Phase:** 0–5
**Depends on:** other plugin or core component

---

## What the user sees

Two or three sentences, written from outside the system. No implementation words. If you cannot describe it without saying "the daemon", you do not yet understand the feature.

---

## Capabilities used

| Capability | Direction | Mode |
|---|---|---|
| `x.y` | what this device may do to the peer / vice versa | persistent / per-session / ask-once |

---

## Message types

| Type | Class | Direction | Payload | Purpose |
|---|---|---|---|---|
| `id.action` | REALTIME/CONTROL/BULK | A→B | field list | one line |

---

## Data structures

```kotlin
// Wire payloads and persisted state. Actual Kotlin, not pseudocode.
```

---

## Algorithm

Numbered steps or a state machine. Enough detail that two engineers implementing from it independently would produce compatible code.

---

## Persistence

What is stored, where, and what survives a restart versus what is rebuilt.

---

## Failure modes

**Mandatory section. A feature spec without this is incomplete.**

| What goes wrong | Detection | Behaviour | User sees |
|---|---|---|---|

Include at minimum: peer disappears mid-operation, capability revoked mid-operation, privilege lost mid-operation, resource exhausted (disk/memory), and the OS-level wall this feature touches.

---

## Latency / resource budget

Which NFR applies and what this feature's share of it is. If the feature is not latency-sensitive, say so explicitly rather than omitting the section.

---

## Platform notes

| Platform | Notes |
|---|---|
| Windows | |
| Android | which wall from `platform-walls.md`, and the workaround |

---

## Degraded behaviour

What happens at a lower privilege level, or when a dependency is unavailable. **Every feature must define a degraded mode or explicitly state that it is unavailable, and the UI must say which.**

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| | unit / integration / chaos / manual | |

---

## Agent instructions

**Task:** one sentence.

**Acceptance criteria:**
- [ ] Specific, checkable, with numbers where numbers apply.

**Do not:**
- The specific wrong turns available in this feature.

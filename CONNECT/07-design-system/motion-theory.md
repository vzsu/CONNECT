# Motion Theory — Why Apple's Animations Feel Right

**Satisfies:** the "Apple-like smooth, butter animations" requirement
**Phase:** 3
**Primary source:** "Designing Fluid Interfaces," WWDC 2018 — Chan Karunamuni and Marcos Alonso, Apple

---

## The point of this document

You can copy an animation's duration and easing curve and still produce something that feels wrong. The quality people describe as "buttery" comes from four specific properties, none of which is about how pretty the motion is. This document is those four properties.

---

## Property 1 — Interruptibility

**The single most important one.**

Most animation code runs to completion. You start a 300 ms expansion and for 300 ms the UI is not listening. Tap again during it and your input is queued, ignored, or worse, applied after the animation finishes.

A fluid interface is **interruptible at every frame**. Grab something mid-animation and it comes with you, from exactly where it is, carrying the velocity it had.

```kotlin
// WRONG — not interruptible. A new target restarts from the beginning.
animate(from = 0f, to = 1f, duration = 300)

// RIGHT — the spring retargets from current position AND current velocity.
val progress = remember { Animatable(0f) }
LaunchedEffect(target) {
    progress.animateTo(target, spring(dampingRatio = 0.8f, stiffness = 380f))
}
```

Compose's `Animatable` does this correctly when you retarget it. A duration-based `tween` does not, regardless of its easing curve.

**Test for it:** click expand and collapse rapidly. Correct behaviour is the panel smoothly reversing from wherever it is. Wrong behaviour is snapping, queueing, or a visible restart.

> **Why this is the one that matters.** Users do not consciously notice interruptibility. They notice its absence as the interface feeling "stuck" or "laggy" even when it is fast. A 400 ms interruptible animation feels more responsive than a 150 ms uninterruptible one, because responsiveness is about whether the interface is listening, not about how quickly it finishes.

---

## Property 2 — Springs, not curves

A duration-and-easing animation is a recording: it plays the same way regardless of what caused it. A spring is a simulation: it responds to the forces applied to it.

| Parameter | Meaning | Effect |
|---|---|---|
| `stiffness` | How hard it pulls to target | Higher = faster, snappier |
| `dampingRatio` | How much it resists oscillation | 1.0 = no overshoot; below 1.0 = bounce |

Springs have **no duration**. They arrive when the physics says so, and if you retarget them halfway they simply continue from their current state — which is what makes Property 1 possible. Springs and interruptibility are the same idea seen twice.

### CONNECT's spring set

Three, used everywhere. More than three and the interface loses coherence.

```kotlin
object Motion {
    // Default. Most state changes. Settles crisply with no visible bounce.
    val standard = spring<Float>(dampingRatio = 0.85f, stiffness = 380f)

    // Larger surfaces: Island expansion, panels. Slightly softer.
    val emphasis = spring<Float>(dampingRatio = 0.80f, stiffness = 250f)

    // Direct manipulation: cursor crossing, drag release. Fast, no overshoot.
    val snappy   = spring<Float>(dampingRatio = 1.0f,  stiffness = 700f)
}
```

**Never introduce a fourth without a reason written down.**

---

## Property 3 — Velocity handoff

When a gesture ends, the animation should continue from the gesture's velocity, not start from zero. Flick a panel and it carries momentum; drag it slowly and release and it settles gently. Same code path, different feel, because the input differed.

```kotlin
val velocity = dragTracker.calculateVelocity()
state.animateTo(
    targetValue = if (velocity > FLING_THRESHOLD) Expanded else current.nearestAnchor(),
    animationSpec = Motion.standard,
    initialVelocity = velocity      // ← this line is the entire effect
)
```

Forgetting `initialVelocity` is the most common way an otherwise-correct animation feels dead. The user's finger was moving at 2000 px/s; the animation starts at 0; the visible discontinuity reads as the interface not having noticed them.

---

## Property 4 — Spatial consistency

Things come from somewhere and return there. The Island expanding grows **from the stub**, and collapsing shrinks **back into the stub** — it does not fade in from nowhere and fade out to nowhere.

This gives the user a mental model of where things live. It is also why the collapsed stub must be in the same place the expanded Island was: moving it breaks the spatial story.

Practically: shared-element transitions, scale and position anchored to the origin point, and the same path reversed on the way back.

---

## Applying this to CONNECT

### Edge crossing (the hardest case)

From `03-transport/latency-budget.md`: the crossing takes ~40 ms of real work, and a cursor that vanishes and reappears feels broken no matter how fast it is.

```
t=0     Edge touched. Departure animation starts IMMEDIATELY —
        before the handshake completes. The cursor compresses toward
        the edge, using Motion.snappy.
t=0     Handshake fires in parallel.
t=~40   Ack. Target's cursor expands into view from its entry edge.
t=~80   Complete. The user perceived one continuous motion.

FAIL    No ack by 150 ms → the compression reverses with the same
        spring. The cursor returns home. Never nowhere.
```

**The animation is not decoration over the latency. It converts latency into a sense of motion.** That is the central idea of the WWDC talk applied to a networked system.

### Island state changes
All four states connect via `Motion.emphasis`, anchored at the stub, fully interruptible (`06-platform-windows/island-window.md`).

### Transfer progress
Progress bars should **not** be springy — a bouncing progress bar misrepresents data. Use linear interpolation between received progress events, with the interval matched to the event rate (4/s, so 250 ms). Springs are for interface state, not for data.

### Device connect/disconnect
A device chip appearing uses `Motion.standard` with a scale-and-fade from its position in the row. Disconnecting reverses it. Never a layout jump.

---

## Rules

| Rule | Reason |
|---|---|
| Every animation uses one of the three springs | Coherence |
| Every animation is interruptible | Property 1 |
| Every gesture-driven animation passes `initialVelocity` | Property 3 |
| Nothing animates longer than ~400 ms perceived | Beyond that it is a wait, not a transition |
| Progress and data visualisations are linear, not springy | Honesty |
| Respect the OS reduced-motion setting | Accessibility. Fall back to a 100 ms cross-fade. |
| Never animate during the realtime input path | A frame spent animating is a frame not spent on latency |

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Rapid expand/collapse | manual | Smooth reversal, no snap, no queue |
| Velocity handoff | manual | Fast flick travels further than a slow drag |
| Spatial anchoring | manual | Expansion visibly originates at the stub |
| Edge-crossing animation | manual | Feels continuous; failure path returns the cursor |
| Reduced motion | manual | Cross-fades only |
| Three springs only | code review | No ad-hoc spring parameters anywhere |
| Progress bar not springy | manual | Monotonic, no overshoot |
| Frame rate during animation | perf | 60 fps sustained on the Redmi Pad, the weakest target |

---

## Agent instructions

**Task:** implement `Motion` in `ui-tokens` and apply it throughout both UIs.

**Acceptance criteria:**
- [ ] All eight tests pass.
- [ ] Exactly three spring specs exist in the codebase; a grep for `spring(` finds no other parameterisations.
- [ ] Every animation uses `Animatable`/spring, not `tween`. A grep for `tween(` finds only the reduced-motion fallback.
- [ ] Every gesture-driven animation passes `initialVelocity`.
- [ ] The edge-crossing failure path is animated, not instant.
- [ ] 60 fps verified on the Redmi Pad.

**Do not:**
- Use duration-based `tween` for interface state.
- Add a fourth spring without recording the reason.
- Make progress bars springy.
- Animate anything on the realtime input path.
- Ignore the OS reduced-motion setting.

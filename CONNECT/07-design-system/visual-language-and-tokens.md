# Visual Language and Design Tokens

**Satisfies:** the "Nothing OS components and design concepts" requirement
**Phase:** 3
**Lives in:** `ui-tokens/`

---

## The core tension, resolved

You asked for Apple's motion and Nothing's components. These two design languages genuinely conflict:

| | Apple | Nothing |
|---|---|---|
| Surfaces | Soft, layered, translucent, depth via blur and shadow | Flat, hard-edged, matte |
| Colour | Rich, semantic, many accents | Monochrome with **one** accent (red) |
| Typography | Humanist, variable optical sizes | Dot-matrix / industrial, fixed |
| Shape | Continuous corner curvature | Geometric radii, pill shapes |
| Density | Generous | Grid-locked, information-dense |
| Feel | Organic | Mechanical |

**Resolution: Apple physics, Nothing pixels.**

| Layer | Source |
|---|---|
| Motion, gesture handling, interruptibility, spatial model | Apple (`motion-theory.md`) |
| Typography, colour, grid, iconography, component shape | Nothing |

**Never mix the aesthetics inside a single component.** A soft translucent card with dot-matrix text is neither. Pick the Nothing surface, then move it with Apple physics.

---

## The Nothing grammar, as extracted from the references

| Principle | Rule for CONNECT |
|---|---|
| **Monochrome base** | Near-black, near-white, and a grey ramp. Nothing else. |
| **One accent, used sparingly** | Red. **Only** for alerts, errors, recording, and destructive actions. Never decorative, never for "primary button". |
| **Numerals are the hero** | Battery percentage, transfer percentage, time remaining — set large, set confidently. The number is the content; the label is secondary. |
| **Dot-matrix as texture, not as body text** | Dot-matrix for display numerals and glyphs. Body text and labels stay in a clean grotesque, or it becomes unreadable. |
| **No gradients** | Flat fills. The only exception is a subtle one on a progress indicator if it genuinely aids legibility. |
| **No drop shadows for decoration** | Shadow only to separate a floating layer (the Island) from content behind it. |
| **Pill and rounded-rect vocabulary** | Two shapes. Capsules for status and controls, rounded rectangles for containers. |
| **Strict grid** | Everything on an 8 px grid. Misalignment is the main thing that makes a layout look amateur. |

---

## Tokens

```kotlin
object ConnectTokens {

    object Color {
        // Base ramp — dark theme is primary; light is derived.
        val ink          = Color(0xFF0A0A0A)   // near-black, backgrounds
        val surface      = Color(0xFF151515)   // raised surfaces
        val surfaceHigh  = Color(0xFF202020)   // controls
        val stroke       = Color(0xFF2E2E2E)   // hairlines
        val textPrimary  = Color(0xFFF2F2F2)
        val textSecondary= Color(0xFF8A8A8A)
        val textTertiary = Color(0xFF555555)

        // The one accent. Discipline here is the whole visual identity.
        val accent       = Color(0xFFD71921)   // alerts, errors, recording, destructive

        // Functional status — deliberately muted so red stays loud.
        val ok           = Color(0xFF7A7A7A)   // connected: grey, not green
        val warn         = Color(0xFFB0B0B0)
    }

    object Type {
        // Display numerals and glyphs — the dot-matrix voice.
        val displayLarge = TextStyle(fontFamily = DotMatrix, fontSize = 48.sp, letterSpacing = 0.02.em)
        val displayMed   = TextStyle(fontFamily = DotMatrix, fontSize = 28.sp)

        // Everything readable — a clean grotesque.
        val title        = TextStyle(fontFamily = Grotesque, fontSize = 16.sp, fontWeight = Medium)
        val body         = TextStyle(fontFamily = Grotesque, fontSize = 14.sp)
        val label        = TextStyle(fontFamily = Grotesque, fontSize = 11.sp, letterSpacing = 0.08.em)  // ALL CAPS
        val mono         = TextStyle(fontFamily = Mono, fontSize = 12.sp)  // ids, paths, logs
    }

    object Space {  // 8px grid
        val xs = 4.dp; val s = 8.dp; val m = 16.dp; val l = 24.dp; val xl = 40.dp
    }

    object Radius {
        val pill = 999.dp
        val card = 16.dp
        val tile = 12.dp
        val tight = 6.dp
    }

    object Stroke { val hairline = 1.dp; val emphasis = 2.dp }
}
```

### ⚠️ On fonts

Nothing's Ndot typeface is **their proprietary brand asset**. Do not ship it.

Use an open dot-matrix or pixel font with a licence that permits redistribution (there are several on Google Fonts and the Open Font Library), or generate the dot-matrix effect programmatically from a geometric font. For the grotesque, Inter, Space Grotesk or similar open faces work.

The grammar — dot-matrix numerals, monochrome, single red accent, strict grid — is a design approach and is yours to use. The specific typeface is not.

---

## Component set

Build these once in `ui-tokens`; both UIs use them. This is the "dynamic and reusable, don't rebuild from scratch" requirement made concrete.

| Component | Purpose | Notes |
|---|---|---|
| `IslandCapsule` | The Island shell, all four states | Owns its own spring transitions |
| `DeviceChip` | One device: name, battery, link | Compact and expanded variants |
| `DeviceDot` | A single device's state in the stub | 6 px; filled / hollow / accent |
| `ProgressPill` | Transfer or task progress | Linear, never springy |
| `StatBlock` | A big numeral with a small label | The Nothing numerals-as-hero pattern |
| `GridTile` | Square tile for the dashboard | Dot-matrix glyph + numeral |
| `CapMatrixCell` | One cell of the capability matrix | Four states, tap to cycle |
| `DotGlyph` | Dot-matrix icon renderer | Takes a bitmap pattern, renders as dots |
| `HairlineDivider` | 1 px separator | |
| `ActionPill` | Button | Default, and a destructive variant in accent |

### `DotGlyph` — the component that carries the identity

Rather than importing an icon set, render icons from small bitmap patterns as dot grids. A handful of 8×8 or 16×16 patterns gives a coherent icon language that is unmistakably one system, costs almost nothing in assets, and scales cleanly.

```kotlin
@Composable
fun DotGlyph(pattern: BooleanArray, size: Int, dotSize: Dp, color: Color)
```

---

## Light theme

Dark is primary. Light is derived by inverting the ramp, **keeping the accent identical**. Verify contrast in both — a grey that reads well on near-black is often illegible on near-white.

Minimum contrast: 4.5:1 for body text, 3:1 for large text and UI components.

---

## Layout rules

1. Everything on the 8 px grid.
2. Maximum two type sizes per component.
3. Status is communicated by **shape and position** first, colour second — this is what makes the interface readable for colour-blind users and what keeps red meaningful.
4. Information density high, but one idea per row.
5. Numbers right-aligned in any column of numbers.

---

## What to avoid

| Avoid | Why |
|---|---|
| Green for "connected" | Spends a colour on the normal state. Grey means fine; red means look at me. |
| Decorative gradients | Not the language |
| More than one accent | The moment there are two, neither means anything |
| Dot-matrix for body text | Illegible below display sizes |
| Icon sets from elsewhere | Breaks the visual coherence instantly |
| Translucency and blur | Apple's surface language, not Nothing's. We took Apple's motion, not its materials. |

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Token usage | code review | No hardcoded colour, size or radius anywhere in UI code |
| Accent discipline | code review | `accent` appears only on alerts, errors, recording, destructive |
| Contrast, dark | automated | ≥4.5:1 body, ≥3:1 large |
| Contrast, light | automated | Same |
| Grid alignment | visual | All spacing from `Space` |
| Components shared | code review | Both UIs import from `ui-tokens`; no duplicated component |
| No proprietary fonts | licence audit | Every bundled font's licence permits redistribution |
| Colour-blind legibility | manual | Status readable with colour removed |

---

## Agent instructions

**Task:** implement `ui-tokens` — the token objects and all ten components, with Compose Multiplatform so both UIs share them.

**Acceptance criteria:**
- [ ] All eight tests pass.
- [ ] Every component renders correctly in both themes, shown in a preview gallery.
- [ ] A licence audit of bundled fonts is included in the report.
- [ ] `DotGlyph` renders a set of at least 12 patterns covering the app's icon needs.
- [ ] No hardcoded design values outside `ui-tokens` — verified by a lint rule, not by inspection.
- [ ] Components are used by both `ui-android` and `ui-desktop` with no duplication.

**Do not:**
- Ship Ndot or any other proprietary typeface.
- Introduce a second accent colour.
- Use green for connected status.
- Use dot-matrix for body text.
- Add translucency or blur.
- Hardcode a colour or spacing value in a UI module.

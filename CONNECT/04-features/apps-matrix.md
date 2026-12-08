# Apps — what works on which device

**Status:** owner-requested 2026-12-08, written now and to be implemented later. The **Apps** destination
(`07-design-system/app-shell.md`) renders this table live from `/v1/plugins` and `/v1/caps`. Until then, this
document is the source.

Legend: **✓** works today (verified on hardware 2026-12-08) · **◐** built, not yet verified on hardware · **○** planned (phase) ·
**—** not applicable.

| Feature | PC (Windows 11) | Android phone (Pixel 6a) | Android tablet (Redmi Pad SE) | Needs |
|---|---|---|---|---|
| Discovery + pairing (SAS) | ✓ | ✓ | ✓ | — |
| Send files | ✓ CLI, Island drop, window | ✓ share sheet | ✓ share sheet | `file.recv` on the receiver |
| Receive files | ✓ | ◐ | ✓ | receive folder |
| Resume after Wi-Fi drop | ✓ | ◐ | ✓ | — |
| Transfer Island | ✓ | ◐ | ◐ | — |
| Clipboard sync | ○ Phase 2 | ○ Phase 2 | ○ Phase 2 | Shizuku for background read on Android |
| Control a PC (mouse, keyboard) | — target | ○ Phase 2 (phone as trackpad) | ○ Phase 2 | `input.inject` on the PC |
| Control a phone from a PC | ◐ pad window (mouse + keys); edge crossing later | — target | — target | CONNECT control (Accessibility) on the target; Shizuku later |
| Control a phone from a phone | — | ◐ cursor + keys now; Phase 5 mirror + touch | ◐ same | CONNECT control on the target; screen capture consent for mirroring |
| Screen mirror | ○ Phase 5 viewer | ○ Phase 5 source + viewer | ○ Phase 5 | MediaProjection consent per session |
| Gamepad: controller on target | — | ○ later | ○ later | — |
| Gamepad: physical pad passthrough | ○ later (ViGEmBus) | ○ later | ○ later | ViGEmBus on a PC target |
| Gamepad: phone as on-screen pad | ○ later (ViGEmBus) | ○ later | ○ later | ViGEmBus on a PC target |
| Notifications mirror | ○ Phase 4 | ○ Phase 4 source | ○ Phase 4 source | notification access |
| Find my device (ring) | ✓ API | ✓ | ✓ | `device.ring` |
| Local API + CLI | ✓ | ✓ API only (on-device) | ✓ API only (on-device) | — |

## Notes

- Phase numbers are from `10-roadmap/phases.md`. Features that the owner pulled forward are listed in HANDOFF's
  deviations.
- **Android input injection.** Shizuku comes first: it gives full touch and key injection at the lowest latency.
  When Shizuku is not running (after a reboot, until it is started again), an Accessibility service takes over for
  taps and gestures, with limited text entry. The Apps screen shows which path a phone is using.

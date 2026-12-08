# App Shell — one CONNECT on phone, tablet and PC

**Status:** owner-requested 2026-12-08 (HANDOFF deviation 16). Extends `visual-language-and-tokens.md` and
`motion-theory.md`; every value below is a token that already exists or is added to `ConnectTokens`/`Glyphs`.
**Lives in:** `ui-tokens/` (shared pieces), `ui-android/` (phone and tablet), `ui-desktop/` (PC).

## The rule: same destinations, same pieces, everywhere

The owner wants the PC, the tablet and the phone to read as one product. That holds by construction, not by care:

1. **One component library.** Every surface is built from `ui-tokens` (Compose Multiplatform). The PC does not get a
   second UI stack. The owner asked for the lowest-memory option, and Compose was chosen (2026-12-08) because the
   window lives in the Island's process, which already runs, so no browser engine or extra runtime is loaded.
2. **One navigation model.** Four destinations, in this order, with these glyphs:

   | # | Destination | Glyph | What it is |
   |---|---|---|---|
   | 1 | **Home** | `HOME` | Devices, what is moving, things to act on (today's Home screen) |
   | 2 | **Controls** | `CURSOR` | Drive another device: its screen, its mouse and keyboard |
   | 3 | **Apps** | `GRID` | Which features work on which device (see `04-features/apps-matrix.md`) |
   | 4 | **Files** | `FILE` | Everything received and sent, as a gallery |

   The PC adds **Settings** and **Admin** below a hairline at the bottom of its sidebar; on the phone and tablet the
   gear in Home's header opens Settings.
3. **Adaptive container, identical contents.** Width decides the container, never the content:
   - under 600 dp (phone): the **dock**, a bottom bar;
   - 600 dp and over (tablet, PC): the **sidebar**, a vertical rail on the left.

   The screens inside are the same composables on all three.

## The dock (phone)

- Height `Size.control + 2 × Space.s`, on `palette.surface` with a `Stroke.hairline` top edge. No shadow.
- Four equal slots. Each slot holds a `DotGlyph` at `glyphDotLarge` above its `Label`. The selected slot is drawn in
  `textPrimary`, the others in `textSecondary`. The only animation is a `Motion.snappy` colour change; nothing slides
  or bounces.
- The dock never covers controls. A Controls session that is full screen (a mirrored screen or the trackpad) hides
  the dock and shows a `CHEVRON_UP` handle instead; swiping up from the bottom edge or tapping the handle brings it
  back. This is the "no conflicts of buttons" rule: at any moment, each region of the screen has exactly one owner.
- Pairing and the connected moment stay modal above everything, dock included.

## The sidebar (tablet, PC)

- Width `Size.sidebar` (168 dp, 21 × 8 px: the longest label, "Controls", fits at body size). Each item has a glyph and a label on one row.
- The selected item gets a `palette.surfaceHigh` pill (`Radius.pill`).
- Top of the sidebar: this device's glyph and name. Bottom: Settings and, on the admin device, Admin.

### The PC window: borderless, dark, seamless

- **Undecorated.** There is no Windows title bar and no white caption. The window draws everything itself on
  `palette.ink`.
- **A drag strip** `Size.control` high runs across the top of the content area; dragging it moves the window, and
  double-clicking it maximises.
- **Three window controls** sit at the right of the strip as `DotGlyph`s: minimise (`MINUS`), maximise (`SQUARE`) and
  close (`CROSS`). They are `textSecondary`; close turns `accent` on hover. They behave like Windows (close hides to
  the Island; the daemon keeps running).
- The edges resize. Snap layouts keep working because the window is a normal top-level window, not a layered one.
- **Default destination: Files, in gallery view.** The owner opens the PC app mostly to see what arrived.
- **Admin** (admin device only): the fleet's capability matrix for every pair of devices, grant history (audit), and
  "Panic: revoke everything" (`POST /v1/caps/panic`, destructive pill, confirm with a second click).

## The Transfer Island (every device)

The PC's Island is one surface; phones and tablets get the same capsule while a transfer runs.

- **Content** (`TransferCrumb`, shared): a breadcrumb `FROM › TO` in `type.label` (sender name, `CHEVRON_RIGHT`,
  receiver name; "This phone" / "This PC" for the local end), the file name in `type.body`, then
  `pct% · MB/s` and a `ProgressPill`. If several transfers run at once, it shows the first and a `+N` count.
- **On the PC:** inside the Island's ACTIVE state (unchanged sizes).
- **On the phone and tablet:** an `IslandCapsule` in the ACTIVE state, top-centre inside the safe area, width
  `min(islandWidth, screen − 2 × Space.m)`. It enters with `Motion.emphasis` from a stub at the top edge and leaves
  the same way 1.5 s after the last transfer ends, showing `CHECK` or, on failure, `ALERT` in `accent`. Tapping it
  opens Files. It is drawn above the dock and below modal pairing.
- **Phone ↔ phone and PC ↔ phone** use the same capsule. Each device shows the transfers its own daemon knows about:
  the sender and the receiver both see it; a third device does not.

## Controls

```
Controls
 └─ pick a device (connected devices only, glyph + name + latency)
     ├─ a phone or tablet → its screen, mirrored, full bleed (04-features/screen-mirror.md)
     │      tap/drag on the image = touch on that device
     │      bottom-right floating buttons: KEYBOARD (opens this phone's keyboard, keys go there),
     │                                     CURSOR (switches to trackpad mode over the same image)
     └─ a PC → two choices, as two GridTiles: MOUSE and KEYBOARD
            MOUSE: the whole screen is a trackpad (one finger moves, tap = click, two-finger tap = right click,
                   two-finger drag = scroll); a slim bar of L / R buttons sits above the dock handle
            KEYBOARD: this phone's keyboard, plus a row of Esc, Tab, Ctrl, Alt, Win, arrows
```

- Only one input mode is live at a time: trackpad, keyboard or touch-on-image. Switching modes is a single tap on a
  floating button and never leaves a half-pressed modifier behind (every held key is released on switch).
- A session shows its round-trip latency in the corner in `type.mono` (`7 ms`), in `accent` above the NFR-1 budget.
- **The other direction (owner request):** Settings → "Control phones from this PC" lets the PC's own mouse,
  trackpad and keyboard drive a phone. Pushing the cursor off the configured screen edge crosses onto the phone
  (`04-features/input-edge-crossing.md`), or the PC's Controls view opens the phone's screen in a window.
### Controls → a phone (built 2026-12-08, before mirroring)

Until mirroring lands, a phone target offers the same **MOUSE** and **KEYBOARD** tiles as a PC. The phone draws a
cursor, and the person driving it looks at the phone itself. The phone acts through **CONNECT control**, an
Accessibility service the owner turns on once: Controls → "Allow control of this phone" → system Accessibility
settings.

The service reads no screen content and keeps no event stream. Inputs map like this:

| Input from the source | What the phone does |
| --- | --- |
| Motion | Moves a dot drawn in an accessibility overlay. The overlay is never touchable and hides after 3 s idle. |
| Left down…up | A tap, or a drag from the press point to the release point if the cursor moved |
| Right click, or Esc | Back |
| Win, or Home | Home |
| Alt+Tab | Recents |
| Wheel | A short swipe under the cursor |
| Typed text, Backspace | Rewrites the focused field (`ACTION_SET_TEXT`) |
| Enter | The IME action (Android 11+) |

While the service is off, the injector does nothing. Shizuku can replace it later for pixel-exact pointer events and
real key events.

### Controls → from the PC

The PC's Controls page lists connected devices, each with "Use this PC's mouse and keyboard". That opens a small
borderless pad window:

1. Click the pad to capture. The cursor hides and is pinned to the window centre with `Robot`, so every motion becomes
   a relative delta.
2. Keys that produce characters go as text, which keeps the layout correct. Other keys go as HID codes.
3. Ctrl+Esc, or switching to another window, releases, and every key the PC still holds down is released on the
   target.

The whole session uses one local WebSocket.

- **Gamepads: later, by owner decision (2026-12-08).** Planned in this order: a controller connected to the target
  phone keeps working while it is mirrored; a physical pad on the controlling phone passes through to the target;
  the phone screen becomes an on-screen gamepad (a PC target shows an Xbox controller via ViGEmBus).

## Files

- **Gallery first.** Images and videos are a grid of square thumbnails (`Size.tile`, `Radius.tight`), newest
  first. Under each one is its title (one line, ellipsised) and `date · size` in `type.label`. Videos carry a `PLAY`
  glyph and their duration.
- **Documents and other files** are a list below the grid. Each row shows a type glyph (`FILE`), the name, and
  `date · size` right-aligned (layout rule 5).
- **Filter pills at the top:** All · Photos · Videos · Documents · Other. The filter is a view, not a fetch.
- Each item records which device it came from, as a `DeviceDot` and name. Tap opens it; long-press offers "Send to…",
  which lists connected devices.
- **Sources:** the phone reads its receive folder (SAF tree) and MediaStore for what it sent. The PC reads its receive
  folder. Thumbnails are generated on the device that holds the file, at `Size.tile` × density, and cached; nothing
  crosses the network to draw the gallery.

## Viewer (every device)

Photos and videos open in CONNECT, not in another app. Documents and other files still go to their default app.

**Phone and tablet:** a full-bleed pager.
- Swipe moves one item at a time.
- Pinch or double-tap zooms. Panning works only while zoomed, so at 1× the swipe always moves the pager.
- Photos are decoded at screen size with the aspect kept and EXIF rotation applied, using `ImageDecoder` and never
  the square-cropped system thumbnail.
- Videos play in place, with play/pause and a seek bar.
- The top bar shows name · date · size · position, plus "Open with". Tap to hide it.

**PC:** a borderless window.
- ← → step through photos, the wheel zooms, drag pans, double-click fits, F fills the screen, Esc closes.
- Photos are decoded subsampled to 1600 px on the short side, uncached (the LRU is for tiles only).

## Video (PC)

Clicking a video in Files plays it in a borderless dark window.

- **Decoding:** libVLC 3.x from the user's own VLC install, located through the registry key
  `HKLM\SOFTWARE\VideoLAN\VLC\InstallDir` or Program Files.
- **Codecs:** whatever VLC plays, CONNECT plays. Hardware decoding is used where the GPU offers it.
- **Binding:** JNA directly, not vlcj (which is GPL). Nothing native ships with CONNECT.
- **Rendering:** VLC draws straight into a heavyweight canvas through its HWND, so frames never pass through the JVM
  heap.

Controls:

| Input | Action |
| --- | --- |
| Click, or Space | Play or pause |
| Double-click, or F | Full screen |
| ← / → | Jump 10 s |
| Click on the bar | Seek |
| Esc | Close |

Without VLC, videos open in the system player instead.

## Send from Explorer (PC)

Right-clicking any file shows a **CONNECT** submenu with three entries:

1. **Send to ‹device›**: the first of the two most likely devices.
2. **Send to ‹device›**: the second one.
3. **Choose device…**: below a separator, it opens a small borderless picker listing every paired device.

The two named devices are the paired ones, with connected devices first and then sorted by name. The Island
rewrites the entries under `HKCU\Software\Classes\*\shell\CONNECT` whenever that pair changes, so no admin rights
and no installer are needed.

- A named entry sends with no window, and the Island shows the progress. If the send fails, the picker opens with
  the reason.
- Explorer starts one process per selected file. The processes spool their paths, and the first one to take the lock
  sends the whole selection (or opens one picker).
- On Windows 11 these classic entries sit under "Show more options". Putting them in the compact menu needs a packaged
  app with an `IExplorerCommand` handler, which is later work.

## Latency budget for input (how it stays real-time)

- Pointer moves go on the UDP realtime path (`ADR-004`), **latest-wins**: the sender coalesces deltas into one
  accumulator per frame (an O(1) fold, not a queue), and each packet carries a sequence number. The receiver drops
  any packet older than the last one it applied, so a late packet never moves the cursor backwards.
- Clicks, key down/up and scroll steps are **ordered and reliable** on the control stream. An up event is never lost:
  a lost key-up is a stuck key.
- Mirrored frames use a single-slot "latest frame" buffer on both ends: decode always takes the newest frame, never a
  backlog (`screen-mirror.md` "Frame dropping").
- Budget: touch-to-pixel on the PC ≤ NFR-1 (25 ms one-way) on the realtime path; measured and recorded like Phase 0.

## Testing

- Screenshot tests of the dock, the sidebar and Files at 360 dp, 800 dp and 1280 dp, in dark and light themes.
- The Transfer Island on the phone: enter, progress, success and failure states; reduced motion swaps the springs for
  the reduced-motion tween.
- Controls: no two input modes are live at once (unit test on the session state machine); switching modes releases
  every held key.

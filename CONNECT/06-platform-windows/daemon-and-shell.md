# Windows Daemon and Shell Integration

**Phase:** 1
**Lives in:** `daemon/`, `platform-windows/`

---

## Packaging

| Item | Choice | Why |
|---|---|---|
| Runtime | Bundled JRE via `jpackage`/`jlink` | The user must never install Java |
| Installer | MSI from `jpackage`, or WiX for more control | |
| Install location | `%LOCALAPPDATA%\CONNECT` | **Per-user, no admin rights needed** for the base install |
| Config | `%USERPROFILE%\.connect\` | Matches the Unix path shape; easy to document and to git |
| Service | A per-user background process started at logon, **not** a Windows Service | |

> **Why a logon-started process rather than a Windows Service.** A Service runs as SYSTEM in session 0, which cannot see the user's desktop, cannot inject input, cannot read the clipboard, and cannot show UI. Everything this product does needs the interactive session. A Service would be architecturally wrong and would also require admin to install.

Autostart: a registry `Run` entry or a Task Scheduler logon task. Prefer Task Scheduler — it survives more cleanly and can be configured to restart on failure.

---

## JVM flags

```
-XX:+UseZGC                          # sub-millisecond pauses; see ADR-003
-XX:+ZGenerational
-Xmx512m                             # NFR-9 budget is 150 MB; the cap is a guard
-XX:MaxDirectMemorySize=128m         # NIO buffers for transport
-Djava.net.preferIPv4Stack=false     # IPv6 link-local is useful on LANs
```

ZGC is not an optimisation to add later. Configure it in the first commit, because switching collectors late changes your entire latency profile and invalidates earlier measurements.

---

## Input injection

`SendInput` via JNA. No native compilation needed for this part.

```kotlin
object WinInput {
    fun moveAbsolute(x: Int, y: Int) {
        // SendInput absolute coords are 0..65535 across the virtual desktop,
        // NOT pixels. Converting wrong is the classic bug here.
        val vx = (x * 65535.0 / virtualDesktopWidth).toInt()
        val vy = (y * 65535.0 / virtualDesktopHeight).toInt()
        sendInput(MOUSEEVENTF_MOVE or MOUSEEVENTF_ABSOLUTE or MOUSEEVENTF_VIRTUALDESK, vx, vy)
    }
}
```

Three gotchas worth knowing before you hit them:

1. Absolute coordinates are normalized to 0–65535 over the **virtual desktop** (all monitors), not pixels, and not per-monitor.
2. `SendInput` is blocked against elevated windows unless the sender is also elevated. CONNECT runs unelevated by design, so controlling an admin app will silently do nothing. Document it; do not solve it by requiring admin.
3. ⚠️ **UIPI (User Interface Privilege Isolation)** means synthetic input is also blocked at the secure desktop (UAC prompt, Ctrl+Alt+Del, lock screen). Expected and unfixable from user mode.

### Capture (for edge crossing)

Low-level hooks `WH_MOUSE_LL` and `WH_KEYBOARD_LL` to observe and swallow events while the cursor is remote.

⚠️ **The hook callback is on a strict timer.** Windows silently unhooks a callback that takes too long, and your input sharing stops with no error. Do the minimum: copy the event into a pre-allocated ring buffer, return. Target p99 under 100 µs, measured.

For deltas prefer **Raw Input** (`WM_INPUT`): unaccelerated, higher resolution, not affected by the pointer speed slider — which matters because the target device applies its own acceleration.

---

## Shell integration — "Send to → device"

A context-menu handler so right-clicking any file offers CONNECT's devices.

| Windows version | Mechanism |
|---|---|
| Windows 10 and the legacy menu | Classic shell extension, registry-registered COM `IContextMenu` |
| Windows 11 modern menu | Requires a **packaged (MSIX) sparse package** with an `IExplorerCommand` implementation |

⚠️ Windows 11's new context menu does not show classic shell extensions without the "Show more options" submenu. Supporting the top-level menu means shipping a sparse MSIX package alongside the MSI. 🔬 Decide in Phase 1 whether that complexity is worth it; the fallback — appearing under "Show more options" — is acceptable and free.

**Simplest acceptable v1:** a `Send To` shortcut in `%APPDATA%\Microsoft\Windows\SendTo` that invokes the CLI with the selected paths. Zero COM, zero registration, works on both Windows versions, and appears in a menu users already know. Start here; upgrade later if it chafes.

### Receiving side
- "Open containing folder" → `explorer /select,"<path>"`
- Register for `ACTION_SEND`-equivalent drops onto the Island window via OLE drag-and-drop.

---

## Clipboard

`AddClipboardFormatListener` on a hidden message-only window → `WM_CLIPBOARDUPDATE`. Event-driven, no polling.

⚠️ `OpenClipboard` fails if another process holds it — which happens constantly, briefly. **Retry 5 times with 10 ms backoff** before giving up. Code that calls `OpenClipboard` once and gives up will appear to randomly miss copies.

Format priority: `CF_UNICODETEXT` → `CF_HDROP` (file list) → `CF_DIB` (image). Honour `ExcludeClipboardContentFromMonitorProcessing` and `CanIncludeInClipboardHistory` (see `04-features/clipboard.md`).

---

## Power and network events

| Event | Response |
|---|---|
| `WM_POWERBROADCAST` / resume from sleep | Re-sync clocks, re-discover, reconnect |
| Network change (`NotifyAddrChange`) | Re-announce mDNS, attempt QUIC connection migration |
| Session lock / unlock | Pause mirroring; optionally pause input sharing |
| Shutdown | Flush manifests, close sessions cleanly so peers see a clean disconnect rather than a timeout |

The clean-shutdown case matters more than it sounds: a peer that sees a graceful close can show "Laptop went to sleep" instead of waiting 30 seconds and then showing "connection lost".

---

## Firewall

The installer must add a Windows Firewall rule for the QUIC UDP port, for **private networks only**.

```
netsh advfirewall firewall add rule name="CONNECT" dir=in action=allow ^
      protocol=UDP localport=47600 profile=private
```

- Private profile only. Never add a public-profile rule — that is the café-Wi-Fi case.
- This step needs admin; it is the **only** part of installation that does. Make it a clearly explained optional step with a "do this later" path, rather than demanding elevation for the whole installer.

---

## File paths and long names

- Windows `MAX_PATH` is 260 characters unless long paths are enabled. Use the `\\?\` prefix for file operations on received files to avoid failing on a deep destination folder with a long filename.
- Reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`–`COM9`, `LPT1`–`LPT9`) and illegal characters are handled by the sanitizer in `04-features/file-transfer.md`.
- Pre-allocate large files with `SetFileValidData` where the process has the privilege, otherwise create a sparse file. Pre-allocation avoids fragmentation on a 10 GB transfer.

---

## Testing

| Test | Type | Pass condition |
|---|---|---|
| Install without admin | manual | Base install completes; only the firewall step prompts |
| Autostart at logon | manual | Daemon running after reboot and login |
| `SendInput` absolute coords, multi-monitor | manual | Cursor lands correctly on every monitor, including negative coordinates |
| Hook callback duration | perf | p99 < 100 µs |
| Elevated-window injection | manual | Documented as failing; no crash, clear log |
| Clipboard contention | integration | Retry succeeds while another app holds the clipboard |
| Send To integration | manual | Appears and works |
| Sleep / resume | integration | Reconnects within 3 s of resume |
| Network change | integration | Session survives via migration, or reconnects within 3 s |
| Long path (>260 chars) | integration | File written successfully |
| Clean shutdown | integration | Peer shows a graceful disconnect, not a timeout |
| ZGC pause times | perf | Max pause during a 10-minute session reported; expect sub-millisecond |

---

## Agent instructions

**Task:** implement the Windows daemon packaging, `SendInput` injection via JNA, low-level hooks, clipboard listener, power/network event handling and the `Send To` integration.

**Acceptance criteria:**
- [ ] All twelve tests pass.
- [ ] Base installation requires no administrator rights; the firewall rule is a separate, explained, skippable step.
- [ ] ZGC is configured from the first commit and max pause times are reported.
- [ ] Hook callback p99 measured and under 100 µs.
- [ ] Multi-monitor absolute positioning verified on a setup including a monitor at negative coordinates.
- [ ] Clipboard `OpenClipboard` retry implemented and verified under contention.
- [ ] Clean shutdown produces a graceful close that the peer distinguishes from a timeout.
- [ ] Start with the `SendTo` shortcut approach; only build a COM shell extension if explicitly instructed.

**Do not:**
- Install as a Windows Service.
- Require admin for the main install.
- Add a public-profile firewall rule.
- Do real work in a hook callback.
- Assume pixel coordinates in `SendInput`.
- Call `OpenClipboard` once and give up.

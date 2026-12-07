# Capability Model

This is FR-2 — the "admin can select who can see and who can access" requirement, turned into a real data model.

---

## Why not just toggles

The obvious design is a settings screen with checkboxes per device. It fails for four reasons:

1. **No expiry.** A friend's phone granted file access keeps it forever.
2. **No distinction between "always" and "ask each time".** Mirroring your screen and receiving a file are not the same risk.
3. **Nothing to audit.** A boolean tells you the state now, not that the tablet read your clipboard 40 times last Tuesday.
4. **No enforcement point.** Checkboxes get checked in the UI; the actual enforcement ends up scattered across plugins, and one plugin forgets.

A capability grant is a **record**, checked at **one** place, with an **expiry** and a **mode**.

---

## The capability catalogue

Capabilities are named `<domain>.<verb>`. Every message's `cap` field must be one of these.

| Capability | Grants | Default mode | Risk |
|---|---|---|---|
| `session.pair` | Establish trust at all | — (implicit on pairing) | — |
| `file.recv` | Send files **to** this device | persistent | low |
| `file.send` | Accept files **from** this device | ask-first-then-persistent | low |
| `clip.read` | Read this device's clipboard | persistent | **medium** — clipboards contain passwords |
| `clip.write` | Set this device's clipboard | persistent | low |
| `clip.history` | Read this device's clipboard history | per-session | **high** |
| `input.inject` | Drive this device's cursor/keyboard | persistent | **high** |
| `input.capture` | Take input **from** this device's peripherals | persistent | medium |
| `screen.view` | Mirror this device's screen | **per-session** | **high** |
| `notif.read` | Mirror this device's notifications | persistent | **high** |
| `notif.act` | Trigger notification actions (reply, dismiss) | persistent | medium |
| `media.read` | See what's playing | persistent | low |
| `media.control` | Play/pause/skip | persistent | low |
| `call.read` | See incoming calls | persistent | medium |
| `call.act` | Answer/reject | persistent | medium |
| `camera.use` | Use this device's camera | **per-session** | **high** |
| `mic.use` | Use this device's microphone | **per-session** | **high** |
| `sensor.read` | GPS / IMU / magnetometer | per-session | **high** — location |
| `midi.use` | Attached MIDI device | persistent | low |
| `serial.use` | Attached serial device | **per-session** | medium |
| `fleet.read` | Battery/storage/thermal state | persistent | low |
| `admin.grant` | Issue and revoke grants | admin node only | critical |

> **Reading the directions carefully.** Capabilities are expressed from the perspective of the device they are granted *over*. `file.recv` granted to the laptop over the tablet means "the laptop may send files to the tablet." Getting this backwards is the single most common bug in permission systems. Write the direction into every variable name: `grantsOverThisDevice` vs `grantsThisDeviceHolds`.

---

## The grant record

```kotlin
@Serializable
data class Grant(
    val id: String,              // ULID
    val subject: NodeId,         // who may act
    val object_: NodeId,         // on which device
    val cap: String,             // "clip.read"
    val mode: GrantMode,         // PERSISTENT | PER_SESSION | ASK_ONCE
    val issuedAt: Long,
    val expiresAt: Long?,        // null = no expiry
    val issuedBy: NodeId,        // must hold admin.grant
    val signature: ByteArray     // Ed25519 over the canonical encoding
)

enum class GrantMode {
    PERSISTENT,   // applies silently every time
    PER_SESSION,  // prompts once per connection session, then silent
    ASK_ONCE      // prompts on every single use
}
```

### Why signed

The grant is signed by the admin node's key. The object device verifies the signature before honouring it. This means:
- A grant cannot be forged by a compromised peer.
- Grants can be synced through any path, including a relay, without trusting the path.
- Revocation by key rotation works: rotate the admin key and every old grant fails verification at once. That is how `panic` is implemented.

> **Junior note on canonical encoding:** signing a data structure means signing *specific bytes*. If two implementations serialize the same struct differently (field order, integer encoding), signatures won't verify. Define one canonical byte layout — concatenate the fields in a fixed order with length prefixes — and sign that, never the CBOR output. CBOR is for transport; the canonical form is for signing.

---

## The single enforcement point

```kotlin
// In PluginHost. The ONLY place a capability is checked.
suspend fun dispatch(peer: NodeId, env: Envelope) {
    // 1. Does the declared cap match the registered cap for this type?
    val expected = typeToCapTable[env.type]
        ?: return dropUnknownType(env)
    if (env.cap != expected) return rejectAndAudit(env, Reason.CAP_MISMATCH)

    // 2. Is it granted?
    val decision = grants.check(subject = peer, object_ = selfId, cap = env.cap)
    when (decision) {
        is Allow     -> { }
        is NeedPrompt-> if (!promptUser(peer, env.cap)) return rejectAndAudit(env, Reason.DENIED)
        is Deny      -> return rejectAndAudit(env, Reason.NO_GRANT)
    }

    // 3. Audit, then dispatch.
    audit.record(peer, env.type, env.cap, decision)
    plugins[pluginOf(env.type)]?.handle(peer, env)
}
```

**Rules:**
- No plugin calls `grants.check()` itself. If a plugin needs a different granularity, the capability catalogue is wrong, not the plugin.
- Outbound messages are checked too: a node must not send what it has not been granted. Checking only inbound means a buggy peer can be made to do things by a malicious sender.
- Every check is audited, including allows. An audit log that only records denials tells you nothing about what actually happened.

---

## Guest access (FR-2.4)

A guest grant is simply a grant with:
- `expiresAt = now + ttl`
- usually `cap = file.send` only
- `mode = ASK_ONCE`

A background job sweeps expired grants every 60 s and emits `cap.revoked` events so UIs update. Expiry is also re-checked at the moment of use — never rely on the sweep alone, because a sleeping device's sweep didn't run.

---

## Panic revoke (FR-2.5)

One action on the admin node:
1. Generate a new admin keypair.
2. Delete all grants.
3. Mark all peers as "re-pair required".
4. Close all sessions.
5. Write an audit entry.

Everything is now denied, because grants signed with the old key no longer verify and there are no new ones. Recovery is re-pairing each device in person. That is the correct cost for a panic button.

---

## Admin node

One node holds `admin.grant`. In practice the Windows laptop.

- Set during initial setup; the first node is admin by default.
- Transferring admin requires both devices present and confirming (same flow as pairing).
- If the admin device is lost, the fleet is read-only for grant changes. Recovery is a documented factory-reset-and-repair procedure. ⚠️ There is deliberately no backdoor. Write this limitation into the setup screen.

---

## The UI this implies

Not a list of checkboxes — a **matrix**:

```
                 │ Pixel 6a │ Redmi Pad │ Narzo │
─────────────────┼──────────┼───────────┼───────┤
 file.recv       │    ●     │     ●     │   ●   │   ● persistent
 clip.read       │    ●     │     ○     │   ·   │   ◐ per-session
 input.inject    │    ●     │     ◐     │   ·   │   ○ ask each time
 screen.view     │    ◐     │     ◐     │   ·   │   · denied
 camera.use      │    ◐     │     ·     │   ·   │
 sensor.read     │    ◐     │     ·     │   ·   │
```

Tapping a cell cycles its mode. Long-press sets an expiry. The whole model is visible in one screen, which is the point — a permission system nobody can see the shape of is a permission system nobody configures correctly.

---

## Audit log

```kotlin
data class AuditEntry(
    val ts: Long,
    val peer: NodeId,
    val type: String,
    val cap: String,
    val decision: String,     // ALLOW | PROMPT_ALLOW | PROMPT_DENY | NO_GRANT | CAP_MISMATCH
    val detail: String?       // e.g. filename, no payload contents ever
)
```

- Append-only, SQLite, capped at a configurable row count (default 100 000) with oldest-first eviction.
- **Never log payload contents.** Logging a clipboard value into an audit log defeats the purpose of controlling clipboard access.
- High-frequency realtime messages are **aggregated**, not logged individually: one entry per (peer, cap) per minute with a count. Otherwise cursor movement generates 60 000 audit rows a minute and the log is useless and slow.

---

## Agent instructions

**Task:** implement `core/session/caps` — `Grant`, `GrantMode`, canonical encoding, Ed25519 sign/verify, the SQLite grant store, `GrantChecker.check()`, the expiry sweeper, and the audit log with realtime aggregation.

**Acceptance criteria:**
- [ ] The capability catalogue above exists as a single Kotlin enum or sealed set; `typeToCapTable` is derived from plugin registration, and a type with no entry is rejected.
- [ ] A grant signed by key A fails verification after the admin key rotates to B.
- [ ] Canonical encoding is stable: encoding the same `Grant` twice produces identical bytes, and a round-trip through CBOR and back still verifies.
- [ ] `check()` returns `Deny` for an expired grant even if the sweeper has not run.
- [ ] Direction test: a grant of `file.recv` from laptop→tablet does **not** permit tablet→laptop. Write this test first; it catches the inversion bug.
- [ ] Outbound messages are checked, proven by a test where a node attempts to send a message for a cap it does not hold and the send is rejected locally.
- [ ] Audit aggregation: 10 000 `input.move` dispatches in one minute produce ≤ 2 audit rows.
- [ ] Panic revoke: after invoking it, every previously-working capability check returns `Deny`.

**Do not:**
- Let any plugin perform its own capability check.
- Store grants in TOML — they are signed records, not user-editable config.
- Log payload contents in the audit log.
- Add a "developer mode" or "trust all" flag. There is no bypass.

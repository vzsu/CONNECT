# Discovery Ladder

FR-1.1. How two nodes find each other, and what happens when the easy path fails.

---

## The ladder

Tried in order. Each rung is slower, more awkward, or more limited than the one above.

| # | Method | Works when | Latency to discover | Notes |
|---|---|---|---|---|
| 1 | **mDNS / DNS-SD** | Normal LAN, both on same subnet, AP isolation off | < 2 s | The default and the 95% case |
| 2 | **Cached direct connect** | Peer's last known IP still valid | < 500 ms | Tried in parallel with 1, not after |
| 3 | **Wi-Fi Direct / Wi-Fi Aware** | No AP, or AP isolation on, Android↔Android or Android↔PC with support | 3–10 s | ⚠️ OEM support for Wi-Fi Aware is inconsistent |
| 4 | **BLE discovery + Wi-Fi Direct data** | Both radios available | 5–15 s | How Quick Share works. BLE finds, Wi-Fi carries. |
| 5 | **USB** | Cable attached | < 1 s | Most reliable path that exists; also the highest bandwidth |
| 6 | **Manual IP entry** | Anything routable | — | Always available escape hatch. Never remove it. |
| 7 | 🔭 **Relay via owner's VPS** | Internet on both ends | 1–3 s | v2. Design below so v1 doesn't preclude it. |

**Rungs 1 and 2 run concurrently on every startup.** Do not serialise them — the cached IP usually works and gives a sub-second reconnect, while mDNS confirms or corrects it.

---

## Rung 1 — mDNS in detail

**Service type:** `_connect-node._udp.local`

**TXT record:**
```
v=1                       protocol version
id=<nodeid-short>         public-key fingerprint, first 16 chars
n=<display name>          URL-encoded
p=windows|android         platform
port=<quic udp port>
f=<feature bitmap hex>    coarse plugin availability, for UI before connecting
```

**Rules:**
- Announce on every interface, re-announce on network change.
- TTL 120 s, re-announce at 1/2 TTL.
- **Android: hold a `MulticastLock`** while discovery is active. Without it, multicast reception stops when the screen turns off and your devices silently become invisible to each other. This is a classic multi-day debugging session; avoid it by writing the lock on day one.
- Never put anything secret in the TXT record. It is broadcast in cleartext to the whole LAN. The node ID fingerprint is public by design; a display name is the user's choice.

**Implementation:** Android has `NsdManager` built in. JVM side use `jmdns` or similar. Both behind the `Discovery` interface in `core`.

---

## The AP-isolation detector

Many routers — especially guest networks, hotel Wi-Fi, and some ISP-supplied boxes with "AP isolation" or "client isolation" on — forward traffic to the internet but block device-to-device traffic. Symptom: mDNS resolves (because multicast from the AP works) but the direct connection times out. Users read this as "your app is broken".

**Detect and explain it:**

```kotlin
suspend fun diagnoseLink(peer: ResolvedPeer): LinkDiagnosis = when {
    !peer.resolvedByMdns              -> NotFound
    ping(peer.ip).isFailure           -> ApIsolationLikely
    quicHandshake(peer).isFailure     -> FirewallOrPortBlocked
    else                              -> Ok
}
```

When `ApIsolationLikely`, the UI must say something actionable:

> "Found Redmi Pad on this network, but your router is blocking devices from talking to each other (AP isolation). Turn off 'AP isolation' or 'client isolation' in your router settings, or connect both devices to a hotspot."

> **Why this matters more than it looks:** an unexplained failure makes the user blame your software and stop using it. A diagnosed failure with a named cause makes them fix their router. The diagnostic costs an afternoon and saves the product.

---

## Rungs 3 and 4 — no router

⚠️ **Wi-Fi Aware (NAN)** exists from Android 8 but OEM support is genuinely inconsistent; check `PackageManager.FEATURE_WIFI_AWARE` at runtime and never assume it. **Wi-Fi Direct** (`WifiP2pManager`) is more widely available but has a clumsier UX (group owner negotiation, system dialogs).

Strategy:
1. Probe for Wi-Fi Aware. If present on both, use it — it is peer-to-peer without the group-owner ceremony.
2. Otherwise Wi-Fi Direct, with the PC as group owner where possible.
3. Otherwise BLE for discovery and a Wi-Fi Direct group for data.

All three are 🔭 **Phase 4+**. v1 ships rungs 1, 2, 5 and 6, which cover the owner's actual home network. Build the `Discovery` interface so these slot in without touching anything above the transport.

---

## Rung 5 — USB

Underrated. For Android:
- USB tethering gives a normal IP link; everything above works unchanged.
- Or ADB port forwarding (`adb reverse`) when Shizuku's ADB path is already set up.

USB is the **highest-bandwidth, lowest-latency, most reliable** path available and should be the recommended mode for large transfers and for lowest-latency mirroring. Detect cable attachment and offer to switch.

---

## Rung 7 — the relay, designed now, built later

🔭 v2, but the design is fixed now so v1 doesn't paint us into a corner.

- The relay is a **dumb packet forwarder** on the owner's own VPS. It never holds keys and never sees plaintext — the Noise session is end-to-end between nodes, and the relay only sees ciphertext and connection IDs.
- Opt-in **per capability**: a user might allow file transfer over relay but never clipboard or screen.
- Clearly indicated in the UI whenever any traffic is relayed. "LAN-only" is the premise; silently leaving the LAN would be a betrayal of it.
- NFR-10 (zero data leaves the LAN by default) stays true because relay is off by default.

**What v1 must do to keep this possible:** ensure the transport's peer address is an abstraction, not a hardcoded LAN IP, and that the Noise session setup never depends on being on the same subnet.

---

## Reconnection policy

| Situation | Behaviour |
|---|---|
| Session drops, network still up | Immediate retry, then exponential backoff 1 s → 2 s → 4 s → … capped at 30 s |
| Network interface changes | QUIC connection migration attempts to carry the existing session; if that fails, full reconnect |
| Peer not discoverable | Keep announcing, retry discovery every 30 s, do not spin |
| Both devices wake simultaneously | Randomised jitter of 0–500 ms on the first attempt to avoid a thundering herd |

**NFR-7 target: ≤3 s to reconnect once the network returns.** The cached-IP path (rung 2) is what makes this achievable — do not wait for mDNS.

---

## Wake-on-LAN

For a sleeping PC: store its MAC at pairing, and send a WoL magic packet when a transfer is queued to it. Queue the transfer in the local outbox meanwhile. The phone can wake the laptop to receive a file, which feels like magic and is about thirty lines of code.

---

## Agent instructions

**Task:** implement `core/discovery` (interfaces) plus `platform-android/discovery` (`NsdManager`, `MulticastLock`) and `platform-windows/discovery` (jmdns). Implement rungs 1, 2, 5 and 6 only. Implement `diagnoseLink`.

**Acceptance criteria:**
- [ ] Two daemons on one LAN discover each other in < 2 s from cold start.
- [ ] Reconnect after a 30 s network outage completes in ≤ 3 s. Measured, reported.
- [ ] **Screen-off test:** Android node remains discoverable and connected with the screen off for 30 minutes. This test fails without the `MulticastLock`; run it early.
- [ ] `diagnoseLink` correctly returns `ApIsolationLikely` on a network with client isolation enabled. If you cannot produce one, simulate by firewalling the peer and state that the real case is untested.
- [ ] Manual IP entry works and is reachable from both the UI and the CLI.
- [ ] USB tethering path verified with the Pixel 6a; report the latency and throughput difference versus Wi-Fi.
- [ ] The TXT record contains nothing secret — verified by capturing the mDNS announcement and reading it.
- [ ] Reconnect backoff includes jitter; verified by a test that starts 5 peers simultaneously and confirms attempts are spread.

**Do not:**
- Implement Wi-Fi Direct, Wi-Fi Aware or BLE in this task.
- Remove manual IP entry, however good automatic discovery becomes.
- Put the display name, IP, or anything else into the node ID — the ID is a key fingerprint and nothing else.

# Pairing and Cryptography

FR-1.2, FR-1.4, FR-2. How trust is established and what protects it.

> **Rule zero:** do not invent a handshake. Cryptographic protocol design is a research discipline and amateur protocols fail in ways that are invisible until someone competent looks. Use the Noise Protocol Framework, which is a kit of pre-analysed patterns, and use a pattern as published.

---

## Identity

Each node generates, on first run, an **X25519 static keypair** stored in the OS secure store (Android Keystore, Windows DPAPI/TPM).

```
NodeId = base32( BLAKE3( publicKey )[0..10] )    // 16 chars, e.g. "pixel-9b1cd4f2a0"
```

The node ID *is* the public key fingerprint. Consequences:
- A node cannot change its ID without changing its key, so impersonation requires the private key.
- The ID is safe to broadcast (it is in the mDNS TXT record).
- Key rotation means a new identity and re-pairing. That is correct and it is how panic-revoke works.

---

## Pairing handshake

✅ **DECIDED:** Noise `XX` pattern for pairing (neither side knows the other's key yet), Noise `IK` for subsequent reconnects (initiator already knows the responder's static key — one fewer round trip).

```
Pairing (XX):
  A → B   e
  A ← B   e, ee, s, es
  A → B   s, se
  [both now have the other's static public key and a session]
  Both derive and display a Short Authentication String.
  Both users confirm → keys written to secure store.

Reconnect (IK):
  A → B   e, es, s, ss
  A ← B   e, ee, se
  [1-RTT, both authenticated against stored static keys]
```

### The Short Authentication String (FR-1.2)

```kotlin
fun sas(handshakeHash: ByteArray): String {
    val h = BLAKE3.hash(handshakeHash + "connect-sas-v1".toByteArray())
    val n = (h[0].toUInt() shl 16 or h[1].toUInt() shl 8 or h[2].toUInt()) % 1_000_000u
    return n.toString().padStart(6, '0')
}
```

Both devices show the same six digits; the user confirms they match on both screens, then taps Pair on both.

> **Why this step cannot be skipped.** Without it, an attacker on the same network can sit between the two devices, complete a separate handshake with each, and relay everything while reading it — a machine-in-the-middle. The handshake hash differs for each leg, so the SAS differs, so the user sees two different numbers and stops. Six digits over an out-of-band channel (the user's eyes) is what makes the whole thing sound. QR code is an acceptable alternative and better UX where one device can scan the other.

⚠️ **Never auto-pair.** Never "trust all devices on this network". A network is not a trust boundary.

---

## Session encryption

Noise produces two symmetric keys (one per direction). These feed the QUIC connection's crypto.

**Two possible integrations, decide in Phase 0:**

| Approach | How | Trade-off |
|---|---|---|
| **A. QUIC's own TLS 1.3, with raw public keys** (RFC 7250) | Use QUIC/TLS natively; Noise only for the pairing ceremony and SAS, then pin the peer's key as a raw-public-key credential | Simpler, uses the library's well-tested path. ✅ Preferred. |
| B. Noise ciphertext inside QUIC | Double encryption | Wasteful, more code, more to get wrong |

Go with **A** unless the chosen QUIC library makes raw public keys impossible, in which case self-signed certificates with the key pinned to the node ID achieves the same thing.

---

## What is signed vs encrypted

| Item | Protection |
|---|---|
| All session traffic | Encrypted + authenticated by the QUIC/TLS session |
| Capability grants | **Additionally Ed25519-signed by the admin node** | 
| Audit entries | Not signed (local only, no threat model that needs it) |
| Config TOML | Not protected — it is user-editable by design and contains no secrets |

> **Why grants get their own signature on top of an already-encrypted channel.** Encryption protects the channel; the signature protects the *record*. A grant must remain verifiable after it has been stored, synced through a third node, or carried over a future relay. Channel security says "this arrived safely from someone I have a session with". The signature says "the admin authorised this, and here is proof that travels with it."

---

## Key storage

| Platform | Mechanism | Notes |
|---|---|---|
| Android | **Android Keystore**, hardware-backed where available, `setUserAuthenticationRequired(false)` | Hardware-backed means the private key cannot be extracted even from a rooted device |
| Windows | **DPAPI** scoped to the user, or TPM-backed CNG where available | |

⚠️ **Never** `SharedPreferences`, never a file in the app directory, never config TOML. A private key in a file is a private key in a backup, in a screenshot, in a git repo.

---

## Threat model — be explicit

**Defended against:**

| Threat | Defence |
|---|---|
| Passive eavesdropper on the LAN | Session encryption |
| Active MITM during pairing | SAS confirmation |
| Rogue device on the network attempting to pair | Explicit user approval required |
| Paired device exceeding its permissions | Capability model, checked both inbound and outbound |
| Forged capability grant | Ed25519 signature |
| Stolen device | Panic revoke rotates the admin key, invalidating every grant |

**Explicitly NOT defended against:**

| Threat | Why |
|---|---|
| Compromised OS on a node | If the OS is owned, nothing in userspace helps. Out of scope. |
| Physical access to an unlocked, paired device | It is a paired device. That is what pairing means. |
| Malicious Shizuku build | Shizuku runs as shell UID; a trojaned Shizuku owns everything. Install from the official source. |
| Traffic analysis on the LAN | An observer can see that two devices are exchanging data and roughly how much. Not worth padding against. |

Writing the second table is as important as the first. A threat model that only lists wins is marketing.

---

## Re-pairing and recovery

| Situation | Behaviour |
|---|---|
| Node reinstalled, new keypair | Shows as a new, unpaired device. Old entry marked "key changed — re-pair or remove". **Never silently accept a key change.** |
| Key change detected on a known node ID | Hard-fail the connection, alert loudly. This is the signature of an impersonation attempt. |
| Admin device lost | Fleet is read-only for grants. Documented factory-reset-and-repair recovery. No backdoor. |

---

## Agent instructions

**Task:** implement `core/session/crypto` — identity keypair generation and secure storage (via a `KeyStore` interface with Android and Windows implementations), Noise `XX` and `IK` handshakes, SAS derivation, node ID derivation, Ed25519 grant signing, and key-change detection.

Use an established Noise library (e.g. Noise-Java / `southernstorm` or an equivalent maintained JVM implementation). **Do not implement Noise by hand.**

**Acceptance criteria:**
- [ ] Two daemons complete an `XX` pairing and derive **identical** SAS strings.
- [ ] A simulated MITM — a relay node that completes separate handshakes with each side — produces **different** SAS values on each side. Write this test; it is the one that proves the ceremony works.
- [ ] Reconnect uses `IK` and completes in 1 RTT; measured and reported.
- [ ] Private keys are never written outside the OS secure store. Verified by a filesystem scan of the app data directory for key material after a full pairing + session.
- [ ] A node ID is deterministically derived from its public key; the same key always yields the same ID.
- [ ] Key-change detection: re-pairing a known node ID with a different static key is rejected with a distinct error, not silently accepted.
- [ ] Ed25519 grant signatures verify; a one-bit flip anywhere in the canonical encoding causes verification failure.
- [ ] Panic revoke invalidates all existing grants, proven by a test.

**Do not:**
- Implement any cryptographic primitive or handshake yourself.
- Add a "skip verification" or "trust this network" option.
- Store any key material in `SharedPreferences`, a plain file, or the TOML config.
- Auto-accept a changed key for a known node ID under any circumstance.

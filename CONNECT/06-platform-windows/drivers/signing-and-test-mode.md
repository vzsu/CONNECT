# Driver Signing and Test Mode — The Honest Version

Reference document. Read it before anyone proposes a kernel driver.

---

## Why this document exists

Developers discover driver signing at the end of the work, after the driver is written, when they try to load it and Windows refuses. By then the sunk cost makes the decision emotional. Read this first instead.

---

## The rule

**Windows 10/11 x64 will not load an unsigned kernel-mode driver.** Enforced by the kernel at load time. It is not a warning, a prompt, or a setting inside Windows — the driver simply does not load.

User-mode code is unaffected. SmartScreen may warn about an unsigned executable, but it runs.

---

## The two tracks

### Track A — Distributable (anyone can install it)

| Step | Detail |
|---|---|
| 1. Identity | An **EV (Extended Validation) code-signing certificate** from a CA. Requires verifiable organisational identity — company registration, verified address, phone verification. Not available to an individual in most CA programs. |
| 2. Hardware Dev account | Register at the Microsoft Hardware Developer portal, validated with the EV certificate |
| 3. Build | Build the driver package (`.sys` + `.inf` + `.cat`) with the WDK |
| 4. Submit | Upload for **attestation signing**. Microsoft signs it with a certificate Windows trusts. |
| 5. Ship | Distribute the Microsoft-signed package |

Cost: an EV certificate is a recurring annual expense, plus a verification process measured in days to weeks, plus a submission cycle **for every driver build**. That last point surprises people — you cannot iterate on a driver the way you iterate on application code.

⚠️ This is a business decision, not an engineering one. Do not start down this path without the owner deciding to.

### Track B — Personal / test-signed (your own machine)

```powershell
# Administrator.
bcdedit /set testsigning on
# Secure Boot must also be OFF, in UEFI firmware settings.
# Reboot.
```

Then self-sign:
```powershell
New-SelfSignedCertificate -Type CodeSigningCert -Subject "CN=CONNECT Dev" `
    -CertStoreLocation Cert:\CurrentUser\My
signtool sign /v /fd sha256 /s My /n "CONNECT Dev" /t http://timestamp.digicert.com driver.sys
```

**What you give up:**

| Cost | Detail |
|---|---|
| Desktop watermark | "Test Mode" permanently in the corner of every screen |
| Secure Boot off | The machine no longer verifies the boot chain. A real reduction in security, not a cosmetic one. |
| Anti-cheat software | Many competitive games refuse to run with test signing enabled or Secure Boot off |
| DRM | Some protected video playback (certain streaming apps at higher resolutions) stops working |
| BitLocker | Changing Secure Boot can trigger recovery-key prompts. **Have your recovery key before you touch this.** |
| Not shareable | You cannot ask anyone else to do this |

> **The BitLocker warning is the one that ruins someone's evening.** Disabling Secure Boot changes the platform measurement, and an encrypted drive will ask for the recovery key on next boot. Retrieve and store it first.

---

## What does NOT need any of this

Everything in CONNECT v1:

| Component | Why it is fine |
|---|---|
| `MFCreateVirtualCamera` | User-mode Media Foundation API |
| `SendInput` | User-mode Win32 |
| Low-level hooks | User-mode Win32 |
| DirectShow filter | User-mode COM |
| Shell extension | User-mode COM |
| ViGEmBus | Already signed by its publisher; you ship against it, you do not sign it |

The architecture in `00-driver-overview.md` was chosen specifically so that none of this applies to v1. That is not a coincidence — it is the main reason the second display and the system microphone are in `scope-in-out.md` rather than in Phase 5.

---

## If you do need kernel mode later

In this order:

1. **Re-check for a user-mode API.** Microsoft has been steadily adding them — `MFCreateVirtualCamera` is exactly such an addition, and it eliminated a whole driver from this project.
2. **Find an existing signed driver** that does the job and ship against it. ViGEmBus is the model.
3. **Recommend a third-party product** to the user rather than building one. For a second display, spacedesk already exists and is signed.
4. **Test-sign for personal use**, with every cost above understood and the BitLocker key in hand.
5. **Only then** consider Track A, as a deliberate business decision.

---

## Agent instructions

**Task:** none. Reference only.

**Binding rules:**
1. Never write a kernel-mode driver unless a task explicitly instructs it **and** states which signing track applies.
2. Never instruct a user to disable Secure Boot or enable test signing in documentation, a setup wizard, or an error message, without reproducing the full cost table above.
3. If a feature appears to need kernel mode, stop and report it with the four alternatives from the list above evaluated.
4. Never suggest any method of bypassing driver signature enforcement beyond the two legitimate tracks described here.

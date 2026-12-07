# Vendored: noise-kotlin 1.0.1

Source: `nl.sanderdijkhuis:noise-kotlin:1.0.1` (Maven Central, MIT, https://github.com/sander/noise-kotlin).

Why vendored rather than a Maven dependency: the published library only accepts a remote static key that is
already in `trustedStaticKeys`. Noise `XX` pairing (03-transport/pairing-crypto.md) learns the peer key *during*
the handshake, so the unmodified library cannot run `XX`. Two small changes, all marked `CONNECT PATCH (n/5)`:

1. an explicit `trustAnyStaticKey` flag (patches 1–3) — used only for `XX` pairing, where trust is then
   established out-of-band by the SAS;
2. `Transport.remoteStaticKey` (patches 4–5) — the authenticated peer key, which an `XX` responder otherwise
   loses because it only arrives in the final message.

No primitive, token processing or key schedule was changed.

Cryptographic primitives (X25519, ChaCha20-Poly1305, SHA-256) are supplied by BouncyCastle in
`core/.../session/crypto/BcNoiseCryptography.kt`. The XX and IK token sequences are taken verbatim from the
Noise specification rev 34 §7.5.

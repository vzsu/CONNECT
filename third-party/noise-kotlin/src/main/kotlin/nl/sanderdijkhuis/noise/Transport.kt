package nl.sanderdijkhuis.noise

import nl.sanderdijkhuis.noise.cryptography.Digest

/**
 * Initial transport message state.
 *
 * Be careful to increment [nonces][nl.sanderdijkhuis.noise.cryptography.Nonce] when sending new transport messages.
 */
data class Transport(
    val initiatorCipherState: Cipher,
    val responderCipherState: Cipher,
    val handshakeHash: Digest,
    // CONNECT PATCH (4/5): expose the authenticated remote static key; for an XX responder it only becomes known
    // in the final message, which otherwise transitions straight to Transport and drops it.
    val remoteStaticKey: nl.sanderdijkhuis.noise.cryptography.PublicKey? = null
) : MessageType

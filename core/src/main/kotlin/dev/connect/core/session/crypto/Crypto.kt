package dev.connect.core.session.crypto

import dev.connect.core.envelope.Base32
import dev.connect.core.envelope.NodeId
import nl.sanderdijkhuis.noise.Handshake
import nl.sanderdijkhuis.noise.cryptography.AssociatedData
import nl.sanderdijkhuis.noise.cryptography.CipherKey
import nl.sanderdijkhuis.noise.cryptography.Ciphertext
import nl.sanderdijkhuis.noise.cryptography.Cryptography
import nl.sanderdijkhuis.noise.cryptography.Digest
import nl.sanderdijkhuis.noise.cryptography.Nonce
import nl.sanderdijkhuis.noise.cryptography.Plaintext
import nl.sanderdijkhuis.noise.cryptography.PrivateKey
import nl.sanderdijkhuis.noise.cryptography.PublicKey
import nl.sanderdijkhuis.noise.cryptography.SharedSecret
import nl.sanderdijkhuis.noise.data.Data
import org.bouncycastle.crypto.digests.Blake3Digest
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.math.ec.rfc7748.X25519
import java.security.SecureRandom

/** Shared CSPRNG. */
val secureRandom = SecureRandom()

/**
 * Primitive provider for the vendored Noise implementation. Every primitive is BouncyCastle's —
 * nothing cryptographic is implemented here (pairing-crypto.md "Rule zero").
 */
object BcNoiseCryptography : Cryptography {
    override fun agree(privateKey: PrivateKey, publicKey: PublicKey): SharedSecret {
        val out = ByteArray(32)
        X25519.scalarMult(privateKey.value, 0, publicKey.data.value, 0, out, 0)
        return SharedSecret(Data(out))
    }

    override fun encrypt(key: CipherKey, nonce: Nonce, associatedData: AssociatedData, plaintext: Plaintext): Ciphertext =
        Ciphertext(Data(Aead.seal(key.data.value, noiseNonce(nonce), associatedData.data.value, plaintext.data.value)))

    override fun decrypt(key: CipherKey, nonce: Nonce, associatedData: AssociatedData, ciphertext: Ciphertext): Plaintext? =
        Aead.open(key.data.value, noiseNonce(nonce), associatedData.data.value, ciphertext.data.value)?.let { Plaintext(Data(it)) }

    override fun hash(data: Data): Digest = Digest(Data(Hashes.sha256(data.value)))

    /** Noise ChaChaPoly nonce: 32 bits of zeros followed by little-endian n. */
    private fun noiseNonce(n: Nonce): ByteArray = ByteArray(4) + n.bytes
}

object Aead {
    fun seal(key: ByteArray, nonce12: ByteArray, ad: ByteArray, plaintext: ByteArray): ByteArray {
        val c = ChaCha20Poly1305()
        c.init(true, AEADParameters(KeyParameter(key), 128, nonce12, ad))
        val out = ByteArray(c.getOutputSize(plaintext.size))
        val n = c.processBytes(plaintext, 0, plaintext.size, out, 0)
        c.doFinal(out, n)
        return out
    }

    fun open(key: ByteArray, nonce12: ByteArray, ad: ByteArray, ciphertext: ByteArray): ByteArray? = try {
        val c = ChaCha20Poly1305()
        c.init(false, AEADParameters(KeyParameter(key), 128, nonce12, ad))
        val out = ByteArray(c.getOutputSize(ciphertext.size))
        val n = c.processBytes(ciphertext, 0, ciphertext.size, out, 0)
        c.doFinal(out, n)
        out
    } catch (_: Exception) { null }
}

object Hashes {
    fun sha256(b: ByteArray): ByteArray = SHA256Digest().run { update(b, 0, b.size); ByteArray(32).also { doFinal(it, 0) } }

    fun blake3(b: ByteArray, outLen: Int = 32): ByteArray =
        Blake3Digest(outLen * 8).run { update(b, 0, b.size); ByteArray(outLen).also { doFinal(it, 0) } }

    fun hkdf(ikm: ByteArray, info: String, len: Int = 32, salt: ByteArray? = null): ByteArray {
        val g = HKDFBytesGenerator(SHA256Digest())
        g.init(HKDFParameters(ikm, salt, info.toByteArray()))
        return ByteArray(len).also { g.generateBytes(it, 0, len) }
    }
}

/** Streaming BLAKE3 for files (file-transfer.md). */
class Blake3Stream { private val d = Blake3Digest(256)
    fun update(b: ByteArray, off: Int = 0, len: Int = b.size) = d.update(b, off, len)
    fun digest(): ByteArray = ByteArray(32).also { d.doFinal(it, 0) }
}

/** X25519 static identity. NodeId = base32(BLAKE3(publicKey)[0..10]) — the ID *is* the key fingerprint. */
class Identity(val privateKey: ByteArray, val publicKey: ByteArray) {
    val nodeId: NodeId = nodeIdOf(publicKey)
    val keyPair: Pair<PublicKey, PrivateKey> get() = PublicKey(Data(publicKey)) to PrivateKey(privateKey)

    companion object {
        fun generate(): Identity {
            val priv = ByteArray(32).also { X25519.generatePrivateKey(secureRandom, it) }
            val pub = ByteArray(32).also { X25519.generatePublicKey(priv, 0, it, 0) }
            return Identity(priv, pub)
        }

        fun fromPrivate(priv: ByteArray): Identity =
            Identity(priv, ByteArray(32).also { X25519.generatePublicKey(priv, 0, it, 0) })

        fun nodeIdOf(publicKey: ByteArray): NodeId = Base32.encode(Hashes.blake3(publicKey).copyOfRange(0, 10))

        fun ephemeral(): Pair<PublicKey, PrivateKey> = generate().keyPair
    }
}

/** Ed25519 keys for signing capability grants (capability-model.md "Why signed"). */
class SigningKey(val privateKey: ByteArray) {
    val publicKey: ByteArray = Ed25519PrivateKeyParameters(privateKey, 0).generatePublicKey().encoded

    fun sign(msg: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, Ed25519PrivateKeyParameters(privateKey, 0)); update(msg, 0, msg.size); generateSignature()
    }

    companion object {
        fun generate() = SigningKey(ByteArray(32).also { secureRandom.nextBytes(it) })

        fun verify(publicKey: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = try {
            Ed25519Signer().run {
                init(false, Ed25519PublicKeyParameters(publicKey, 0)); update(msg, 0, msg.size); verifySignature(sig)
            }
        } catch (_: Exception) { false }
    }
}

/** Noise patterns, token sequences verbatim from the Noise spec rev 34 §7.5. ✅ DECIDED in pairing-crypto.md. */
object NoisePatterns {
    private val E = Handshake.Token.E; private val S = Handshake.Token.S
    private val EE = Handshake.Token.EE; private val ES = Handshake.Token.ES
    private val SE = Handshake.Token.SE; private val SS = Handshake.Token.SS

    /** Pairing — neither side knows the other's key. */
    val XX = Handshake.Pattern(
        "Noise_XX_25519_ChaChaPoly_SHA256", listOf(),
        listOf(listOf(E), listOf(E, EE, S, ES), listOf(S, SE)),
    )

    /** Reconnect — initiator already knows the responder's static key. 1-RTT. */
    val IK = Handshake.Pattern(
        "Noise_IK_25519_ChaChaPoly_SHA256", listOf(listOf(), listOf(S)),
        listOf(listOf(E, ES, S, SS), listOf(E, EE, SE)),
    )
}

/**
 * Short Authentication String (FR-1.2). Both screens show the same six digits; a machine-in-the-middle produces
 * two different handshake hashes and therefore two different numbers.
 */
fun sas(handshakeHash: ByteArray): String {
    val h = Hashes.blake3(handshakeHash + "connect-sas-v1".toByteArray())
    val n = (((h[0].toUInt() and 0xffu) shl 16) or ((h[1].toUInt() and 0xffu) shl 8) or (h[2].toUInt() and 0xffu)) % 1_000_000u
    return n.toString().padStart(6, '0')
}

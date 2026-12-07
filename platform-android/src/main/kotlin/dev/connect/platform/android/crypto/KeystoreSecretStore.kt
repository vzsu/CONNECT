package dev.connect.platform.android.crypto

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.connect.core.session.crypto.SecretStore
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The node's private keys at rest on Android: each secret is AES-256-GCM encrypted under a key that lives in the
 * Android Keystore (hardware-backed — TEE or StrongBox — where the device has it) and never leaves it. The
 * ciphertext sits in the app's private files dir. Same [SecretStore] contract as DPAPI on Windows.
 */
class KeystoreSecretStore(private val dir: File) : SecretStore {
    override val mechanism = "Android Keystore (AES-256-GCM wrapping key)"

    init { dir.mkdirs() }

    private fun key(): SecretKey = synchronized(LOCK) {
        val ks = KeyStore.getInstance(PROVIDER).apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build(),
            )
        }.generateKey()
    }

    private fun file(name: String) = File(dir, SecretNames.fileName(name))

    override fun get(name: String): ByteArray? {
        val f = file(name)
        if (!f.exists()) return null
        val blob = f.readBytes()
        require(blob.size > IV_LEN) { "secret $name is truncated" }
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, blob, 0, IV_LEN))
        c.updateAAD(name.toByteArray())
        return c.doFinal(blob, IV_LEN, blob.size - IV_LEN)
    }

    override fun put(name: String, value: ByteArray) {
        val c = Cipher.getInstance(TRANSFORM)
        c.init(Cipher.ENCRYPT_MODE, key()) // the Keystore picks the IV; we never choose one
        c.updateAAD(name.toByteArray())
        val blob = c.iv + c.doFinal(value)
        val tmp = File(dir, file(name).name + ".tmp")
        tmp.writeBytes(blob)
        if (!tmp.renameTo(file(name))) { file(name).delete(); check(tmp.renameTo(file(name))) { "could not store secret $name" } }
    }

    override fun delete(name: String) { file(name).delete() }

    private companion object {
        val LOCK = Any()
        const val PROVIDER = "AndroidKeyStore"
        const val ALIAS = "connect.secrets.v1"
        const val TRANSFORM = "AES/GCM/NoPadding"
        const val IV_LEN = 12
        const val TAG_BITS = 128
    }
}

/** Secret names become file names: safe characters pass, anything else is hex-escaped. JVM-testable. */
object SecretNames {
    fun fileName(name: String): String = buildString {
        name.forEach { ch -> if (ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.') append(ch) else append("%%%02x".format(ch.code)) }
        append(".sec")
    }.let { if (it.startsWith(".")) "_$it" else it }
}

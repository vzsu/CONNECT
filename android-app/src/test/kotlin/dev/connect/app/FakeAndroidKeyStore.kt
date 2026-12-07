package dev.connect.app

import android.security.keystore.KeyGenParameterSpec
import java.io.InputStream
import java.io.OutputStream
import java.security.Key
import java.security.KeyStore
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Robolectric has no AndroidKeyStore. This stand-in answers to the same provider name with an in-memory key map, so
 * KeystoreSecretStore runs unmodified; the GCM wrapping itself is done by the regular JCE, exactly as on a phone
 * whose Keystore hands back an opaque key. What it cannot show is the hardware backing — that needs a device.
 */
object FakeAndroidKeyStore {
    private val keys = ConcurrentHashMap<String, SecretKey>()

    fun install() {
        if (Security.getProvider(NAME) != null) return
        Security.addProvider(object : Provider(NAME, 1.0, "test stand-in for the Android Keystore") {
            init {
                putService(object : Service(this, "KeyStore", NAME, Spi::class.java.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = Spi()
                })
                putService(object : Service(this, "KeyGenerator", "AES", Gen::class.java.name, null, null) {
                    override fun newInstance(constructorParameter: Any?): Any = Gen()
                })
            }
        })
    }

    private class Gen : KeyGeneratorSpi() {
        private var alias: String? = null
        private var bits = 256
        override fun engineInit(random: SecureRandom?) = error("Keystore keys need a KeyGenParameterSpec")
        override fun engineInit(keysize: Int, random: SecureRandom?) = error("Keystore keys need a KeyGenParameterSpec")
        override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) {
            val spec = params as KeyGenParameterSpec
            alias = spec.keystoreAlias
            bits = spec.keySize.takeIf { it > 0 } ?: 256
        }
        override fun engineGenerateKey(): SecretKey =
            SecretKeySpec(ByteArray(bits / 8).also { SecureRandom().nextBytes(it) }, "AES").also { keys[alias!!] = it }
    }

    private class Spi : KeyStoreSpi() {
        override fun engineGetEntry(alias: String, protParam: KeyStore.ProtectionParameter?): KeyStore.Entry? =
            keys[alias]?.let { KeyStore.SecretKeyEntry(it) }
        override fun engineGetKey(alias: String, password: CharArray?): Key? = keys[alias]
        override fun engineGetCertificateChain(alias: String): Array<Certificate>? = null
        override fun engineGetCertificate(alias: String): Certificate? = null
        override fun engineGetCreationDate(alias: String): Date? = null
        override fun engineSetKeyEntry(alias: String, key: Key, password: CharArray?, chain: Array<out Certificate>?) { keys[alias] = key as SecretKey }
        override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<out Certificate>?) = error("unsupported")
        override fun engineSetCertificateEntry(alias: String, cert: Certificate) = error("unsupported")
        override fun engineDeleteEntry(alias: String) { keys.remove(alias) }
        override fun engineAliases(): Enumeration<String> = Collections.enumeration(keys.keys)
        override fun engineContainsAlias(alias: String) = keys.containsKey(alias)
        override fun engineSize() = keys.size
        override fun engineIsKeyEntry(alias: String) = keys.containsKey(alias)
        override fun engineIsCertificateEntry(alias: String) = false
        override fun engineGetCertificateAlias(cert: Certificate): String? = null
        override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
        override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
    }

    private const val NAME = "AndroidKeyStore"
}

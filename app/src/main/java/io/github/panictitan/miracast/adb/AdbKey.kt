package io.github.panictitan.miracast.adb

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.RequiresApi
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Key
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

interface AdbKeyStore {
    fun put(bytes: ByteArray)
    fun get(): ByteArray?
    fun putFallbackPlain(bytes: ByteArray) {}
    fun getFallbackPlain(): ByteArray? = null
}

class PreferenceAdbKeyStore(private val preferences: SharedPreferences) : AdbKeyStore {
    override fun put(bytes: ByteArray) {
        preferences.edit()
            .putString(KEY_WRAPPED, Base64.encodeToString(bytes, Base64.NO_WRAP))
            .apply()
    }

    override fun get(): ByteArray? {
        val raw = preferences.getString(KEY_WRAPPED, null) ?: return null
        return runCatching { Base64.decode(raw, Base64.NO_WRAP) }.getOrNull()
    }

    override fun putFallbackPlain(bytes: ByteArray) {
        preferences.edit()
            .putString(KEY_FALLBACK, Base64.encodeToString(bytes, Base64.NO_WRAP))
            .apply()
    }

    override fun getFallbackPlain(): ByteArray? {
        val raw = preferences.getString(KEY_FALLBACK, null) ?: return null
        return runCatching { Base64.decode(raw, Base64.NO_WRAP) }.getOrNull()
    }

    companion object {
        private const val KEY_WRAPPED = "adbkey_wrapped"
        private const val KEY_FALLBACK = "adbkey_pkcs8_fallback"
    }
}

/**
 * Persistent RSA-2048 identity for the embedded Shizuku-compatible ADB client & pairing engine.
 * Generates a self-signed X.509 v3 DER certificate natively without external BouncyCastle JARs,
 * and supports both TLSv1.3 (`API 29+`) and legacy `A_AUTH` SHA-1 RSA challenge signing (`API 23+`).
 */
class AdbKey(private val adbKeyStore: AdbKeyStore, name: String) {

    private val privateKey: RSAPrivateKey
    private val publicKey: RSAPublicKey
    private val certificate: X509Certificate

    val adbPublicKey: ByteArray by lazy { publicKey.adbEncoded(name) }

    init {
        privateKey = getOrCreatePrivateKey()
        val pubSpec = RSAPublicKeySpec(
            privateKey.modulus,
            publicExponentOrF4(privateKey)
        )
        publicKey = KeyFactory.getInstance("RSA").generatePublic(pubSpec) as RSAPublicKey
        certificate = buildSelfSignedX509Certificate(privateKey, publicKey)
    }

    private fun publicExponentOrF4(priv: RSAPrivateKey): BigInteger {
        val crt = priv as? java.security.interfaces.RSAPrivateCrtKey
        return crt?.publicExponent ?: RSAKeyGenParameterSpec.F4
    }

    private fun getOrCreateEncryptionKey(): Key? {
        return runCatching {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE)
            keyStore.load(null)
            keyStore.getKey(ENCRYPTION_KEY_ALIAS, null) ?: run {
                val spec = KeyGenParameterSpec.Builder(
                    ENCRYPTION_KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
                val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
                keyGen.init(spec)
                keyGen.generateKey()
            }
        }.getOrNull()
    }

    private fun encryptWithKeyStore(key: Key, plaintext: ByteArray, aad: ByteArray): ByteArray? {
        return runCatching {
            val ciphertext = ByteArray(IV_SIZE_IN_BYTES + plaintext.size + TAG_SIZE_IN_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(aad)
            cipher.doFinal(plaintext, 0, plaintext.size, ciphertext, IV_SIZE_IN_BYTES)
            System.arraycopy(cipher.iv, 0, ciphertext, 0, IV_SIZE_IN_BYTES)
            ciphertext
        }.getOrNull()
    }

    private fun decryptWithKeyStore(key: Key, ciphertext: ByteArray, aad: ByteArray): ByteArray? {
        if (ciphertext.size < IV_SIZE_IN_BYTES + TAG_SIZE_IN_BYTES) return null
        return runCatching {
            val params = GCMParameterSpec(8 * TAG_SIZE_IN_BYTES, ciphertext, 0, IV_SIZE_IN_BYTES)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, params)
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext, IV_SIZE_IN_BYTES, ciphertext.size - IV_SIZE_IN_BYTES)
        }.getOrNull()
    }

    private fun getOrCreatePrivateKey(): RSAPrivateKey {
        val aad = ByteArray(16).also { "adbkey".toByteArray(Charsets.US_ASCII).copyInto(it) }
        val encKey = getOrCreateEncryptionKey()

        if (encKey != null) {
            val wrapped = adbKeyStore.get()
            if (wrapped != null) {
                val plain = decryptWithKeyStore(encKey, wrapped, aad)
                if (plain != null) {
                    runCatching {
                        return KeyFactory.getInstance("RSA")
                            .generatePrivate(PKCS8EncodedKeySpec(plain)) as RSAPrivateKey
                    }
                }
            }
        }

        // Legacy vendor Keymaster fallback (only used if AndroidKeyStore failed)
        adbKeyStore.getFallbackPlain()?.let { plain ->
            runCatching {
                return KeyFactory.getInstance("RSA")
                    .generatePrivate(PKCS8EncodedKeySpec(plain)) as RSAPrivateKey
            }
        }

        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        val priv = gen.generateKeyPair().private as RSAPrivateKey

        val wrapped = if (encKey != null) encryptWithKeyStore(encKey, priv.encoded, aad) else null
        if (wrapped != null) {
            adbKeyStore.put(wrapped)
        } else {
            adbKeyStore.putFallbackPlain(priv.encoded)
        }
        return priv
    }

    /**
     * Signs a 20-byte ADB_AUTH_TOKEN challenge using raw RSA PKCS#1 v1.5 SHA-1 framing.
     */
    fun sign(data: ByteArray?): ByteArray {
        val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, privateKey)
        cipher.update(PKCS1_SHA1_PADDING)
        return cipher.doFinal(data)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun getTlsContext(): SSLContext {
        return TlsContextFactory.create(privateKey, certificate)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private object TlsContextFactory {
        fun create(privateKey: RSAPrivateKey, certificate: X509Certificate): SSLContext {
            val keyManager = object : X509ExtendedKeyManager() {
                private val alias = "adbkey"

                override fun chooseClientAlias(
                    keyTypes: Array<out String>?,
                    issuers: Array<out Principal>?,
                    socket: Socket?
                ): String? {
                    if (keyTypes == null) return null
                    for (t in keyTypes) {
                        if (t == "RSA") return alias
                    }
                    return null
                }

                override fun getCertificateChain(alias: String?): Array<X509Certificate>? {
                    return if (alias == this.alias) arrayOf(certificate) else null
                }

                override fun getPrivateKey(alias: String?): PrivateKey? {
                    return if (alias == this.alias) privateKey else null
                }

                override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
                override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
                override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
            }

            val trustManager = object : X509ExtendedTrustManager() {
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
                @SuppressLint("TrustAllX509TrustManager")
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }

            val ctx = SSLContext.getInstance("TLSv1.3")
            ctx.init(arrayOf(keyManager), arrayOf(trustManager), SecureRandom())
            return ctx
        }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ENCRYPTION_KEY_ALIAS = "_miracast_adbkey_aes_"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE_IN_BYTES = 12
        private const val TAG_SIZE_IN_BYTES = 16

        private const val ANDROID_PUBKEY_MODULUS_SIZE = 2048 / 8
        private const val ANDROID_PUBKEY_MODULUS_SIZE_WORDS = ANDROID_PUBKEY_MODULUS_SIZE / 4
        private const val RSA_PUBLIC_KEY_STRUCT_SIZE = 524

        // PKCS#1 v1.5 block header + ASN.1 DigestInfo prefix for 20-byte SHA-1 ADB auth token
        private val PKCS1_SHA1_PADDING = byteArrayOf(
            0x00, 0x01, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1,
            -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, -1, 0x00,
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02, 0x1a, 0x05, 0x00,
            0x04, 0x14
        )

        internal fun buildSelfSignedX509Der(privateKey: RSAPrivateKey, publicKey: RSAPublicKey): ByteArray {
            // sha256WithRSAEncryption: 1.2.840.113549.1.1.11 + NULL
            val sha256WithRsaAlgId = derTlv(
                0x30,
                byteArrayOf(
                    0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(),
                    0x0d, 0x01, 0x01, 0x0b, 0x05, 0x00
                )
            )
            // Name: CN=00
            val cnOid = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)
            val cnVal = derTlv(0x0C, "00".toByteArray(Charsets.UTF_8))
            val rdn = derTlv(0x31, derTlv(0x30, concat(cnOid, cnVal)))
            val name = derTlv(0x30, rdn)

            // Validity: 1970-01-01 to 2048-01-01 (UTCTime per RFC 5280)
            val validity = derTlv(
                0x30,
                concat(
                    derTlv(0x17, "700101000000Z".toByteArray(Charsets.US_ASCII)),
                    derTlv(0x17, "480101000000Z".toByteArray(Charsets.US_ASCII))
                )
            )
            val versionV3 = derTlv(0xA0, derInteger(BigInteger.valueOf(2)))
            val serialNumber = derInteger(BigInteger.ONE)
            val spki = publicKey.encoded

            val tbs = derTlv(
                0x30,
                concat(versionV3, serialNumber, sha256WithRsaAlgId, name, validity, name, spki)
            )

            val signer = Signature.getInstance("SHA256withRSA")
            signer.initSign(privateKey)
            signer.update(tbs)
            val signatureBytes = signer.sign()

            val bitString = derTlv(0x03, concat(byteArrayOf(0x00), signatureBytes))
            return derTlv(0x30, concat(tbs, sha256WithRsaAlgId, bitString))
        }

        private fun buildSelfSignedX509Certificate(
            privateKey: RSAPrivateKey,
            publicKey: RSAPublicKey
        ): X509Certificate {
            val der = buildSelfSignedX509Der(privateKey, publicKey)
            return CertificateFactory.getInstance("X.509")
                .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        }

        private fun derLength(len: Int): ByteArray {
            if (len < 0x80) return byteArrayOf(len.toByte())
            val stack = ByteArrayOutputStream()
            var v = len
            val tmp = ByteArray(4)
            var count = 0
            while (v > 0) {
                tmp[count++] = (v and 0xFF).toByte()
                v = v ushr 8
            }
            stack.write(0x80 or count)
            for (i in count - 1 downTo 0) {
                stack.write(tmp[i].toInt())
            }
            return stack.toByteArray()
        }

        private fun derTlv(tag: Int, content: ByteArray): ByteArray {
            val lenBytes = derLength(content.size)
            val out = ByteArray(1 + lenBytes.size + content.size)
            out[0] = tag.toByte()
            System.arraycopy(lenBytes, 0, out, 1, lenBytes.size)
            System.arraycopy(content, 0, out, 1 + lenBytes.size, content.size)
            return out
        }

        private fun derInteger(v: BigInteger): ByteArray = derTlv(0x02, v.toByteArray())

        private fun concat(vararg parts: ByteArray): ByteArray {
            var total = 0
            for (p in parts) total += p.size
            val out = ByteArray(total)
            var off = 0
            for (p in parts) {
                System.arraycopy(p, 0, out, off, p.size)
                off += p.size
            }
            return out
        }

        private fun BigInteger.toAdbEncoded(): IntArray {
            val encoded = IntArray(ANDROID_PUBKEY_MODULUS_SIZE_WORDS)
            val r32 = BigInteger.ZERO.setBit(32)
            var tmp = this
            for (i in 0 until ANDROID_PUBKEY_MODULUS_SIZE_WORDS) {
                val qr = tmp.divideAndRemainder(r32)
                tmp = qr[0]
                encoded[i] = qr[1].toInt()
            }
            return encoded
        }

        internal fun RSAPublicKey.adbEncoded(name: String): ByteArray {
            val r32 = BigInteger.ZERO.setBit(32)
            val n0inv = modulus.remainder(r32).modInverse(r32).negate()
            val r = BigInteger.ZERO.setBit(ANDROID_PUBKEY_MODULUS_SIZE * 8)
            val rr = r.modPow(BigInteger.valueOf(2), modulus)

            val buffer = ByteBuffer.allocate(RSA_PUBLIC_KEY_STRUCT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buffer.putInt(ANDROID_PUBKEY_MODULUS_SIZE_WORDS)
            buffer.putInt(n0inv.toInt())
            for (word in modulus.toAdbEncoded()) buffer.putInt(word)
            for (word in rr.toAdbEncoded()) buffer.putInt(word)
            buffer.putInt(publicExponent.toInt())

            val base64Bytes = Base64.encode(buffer.array(), Base64.NO_WRAP)
            val nameBytes = " $name\u0000".toByteArray(Charsets.UTF_8)
            val result = ByteArray(base64Bytes.size + nameBytes.size)
            System.arraycopy(base64Bytes, 0, result, 0, base64Bytes.size)
            System.arraycopy(nameBytes, 0, result, base64Bytes.size, nameBytes.size)
            return result
        }
    }
}

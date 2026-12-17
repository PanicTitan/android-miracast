package io.github.panictitan.miracast.adb

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import io.github.panictitan.miracast.shizuku.HiddenApiCompat
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

class AdbInvalidPairingCodeException : Exception("Invalid ADB wireless pairing code")

object AdbIdentityProvider {
    private const val PREF_NAME = "miracast_embedded_adb"
    private const val KEY_LABEL = "android-miracast"

    @Volatile
    private var cachedKey: AdbKey? = null

    fun getKey(context: Context): AdbKey {
        cachedKey?.let { return it }
        return synchronized(this) {
            cachedKey ?: AdbKey(
                PreferenceAdbKeyStore(
                    context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                ),
                KEY_LABEL
            ).also { cachedKey = it }
        }
    }
}

/**
 * Pure-Kotlin client for Android 11+ (`API 30+`) Wireless Debugging pairing (`_adb-tls-pairing._tcp`).
 * Replaces RikkaApps/Shizuku's native C++/BoringSSL `libadb.so` with `Spake2Ed25519` + reflected Conscrypt TLS EKM.
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbPairingClient(
    private val host: String,
    private val port: Int,
    private val pairCode: String,
    private val key: AdbKey
) : Closeable {

    private var socket: Socket? = null
    private var tlsSocket: SSLSocket? = null
    private var inputStream: DataInputStream? = null
    private var outputStream: DataOutputStream? = null
    private var pairingCipher: Spake2Ed25519? = null

    fun start(): Boolean {
        setupTlsConnection()
        if (!doExchangeMsgs()) return false
        return doExchangePeerInfo()
    }

    private fun setupTlsConnection() {
        val plain = Socket()
        plain.tcpNoDelay = true
        plain.soTimeout = 15000
        plain.connect(InetSocketAddress(host, port), 8000)
        socket = plain

        val ssl = key.getTlsContext().socketFactory
            .createSocket(plain, host, port, true) as SSLSocket
        ssl.soTimeout = 15000
        ssl.startHandshake()
        tlsSocket = ssl

        inputStream = DataInputStream(ssl.inputStream)
        outputStream = DataOutputStream(ssl.outputStream)

        val keyMaterial = exportKeyingMaterialCompat(ssl)
        val codeBytes = pairCode.trim().toByteArray(Charsets.UTF_8)
        val password = ByteArray(codeBytes.size + keyMaterial.size)
        System.arraycopy(codeBytes, 0, password, 0, codeBytes.size)
        System.arraycopy(keyMaterial, 0, password, codeBytes.size, keyMaterial.size)

        pairingCipher = Spake2Ed25519.createClient(password)
    }

    private fun doExchangeMsgs(): Boolean {
        val cipher = pairingCipher ?: return false
        val msg = cipher.myMsg

        writePacket(TYPE_SPAKE2_MSG, msg)

        val (type, payload) = readPacket() ?: return false
        if (type != TYPE_SPAKE2_MSG) return false

        return cipher.initCipher(payload)
    }

    private fun doExchangePeerInfo(): Boolean {
        val cipher = pairingCipher ?: return false
        val peerInfoBuf = ByteArray(MAX_PEER_INFO_SIZE)
        peerInfoBuf[0] = PEER_INFO_TYPE_RSA_PUB_KEY
        val pubKey = key.adbPublicKey
        System.arraycopy(pubKey, 0, peerInfoBuf, 1, minOf(pubKey.size, MAX_PEER_INFO_SIZE - 1))

        val encrypted = cipher.encrypt(peerInfoBuf) ?: return false
        writePacket(TYPE_PEER_INFO, encrypted)

        val (type, payload) = readPacket() ?: return false
        if (type != TYPE_PEER_INFO) return false

        val decrypted = cipher.decrypt(payload) ?: throw AdbInvalidPairingCodeException()
        if (decrypted.size != MAX_PEER_INFO_SIZE) {
            Log.e(TAG, "Unexpected PeerInfo decrypted length: ${decrypted.size}")
            return false
        }
        return true
    }

    private fun writePacket(type: Byte, payload: ByteArray) {
        val out = outputStream ?: error("Pairing stream not open")
        val hdr = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
            put(HEADER_VERSION)
            put(type)
            putInt(payload.size)
        }.array()
        out.write(hdr)
        out.write(payload)
        out.flush()
    }

    private fun readPacket(): Pair<Byte, ByteArray>? {
        val inp = inputStream ?: return null
        val hdr = ByteArray(HEADER_SIZE)
        inp.readFully(hdr)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.BIG_ENDIAN)
        val version = bb.get()
        val type = bb.get()
        val payloadSize = bb.int

        if (version != HEADER_VERSION) {
            Log.e(TAG, "Unsupported PairingPacketHeader version=$version")
            return null
        }
        if (type != TYPE_SPAKE2_MSG && type != TYPE_PEER_INFO) {
            Log.e(TAG, "Unknown PairingPacketHeader type=$type")
            return null
        }
        if (payloadSize !in 1..MAX_PAYLOAD_SIZE) {
            Log.e(TAG, "Unsafe PairingPacket payloadSize=$payloadSize")
            return null
        }
        val payload = ByteArray(payloadSize)
        inp.readFully(payload)
        return type to payload
    }

    override fun close() {
        runCatching { inputStream?.close() }
        runCatching { outputStream?.close() }
        runCatching { tlsSocket?.close() }
        runCatching { socket?.close() }
    }

    companion object {
        private const val TAG = "MiracastAdbPairClient"

        private const val HEADER_VERSION: Byte = 1
        private const val HEADER_SIZE = 6
        private const val TYPE_SPAKE2_MSG: Byte = 0
        private const val TYPE_PEER_INFO: Byte = 1

        private const val PEER_INFO_TYPE_RSA_PUB_KEY: Byte = 0
        private const val MAX_PEER_INFO_SIZE = 8192
        private const val MAX_PAYLOAD_SIZE = MAX_PEER_INFO_SIZE * 2

        private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
        private const val EXPORTED_KEY_SIZE = 64

        private fun exportKeyingMaterialCompat(sslSocket: SSLSocket): ByteArray {
            HiddenApiCompat.exemptAll()
            val candidateClasses = listOf(
                "com.android.org.conscrypt.Conscrypt",
                "org.conscrypt.Conscrypt"
            )
            var lastError: Throwable? = null
            for (clsName in candidateClasses) {
                try {
                    val cls = Class.forName(clsName)
                    val method = cls.getDeclaredMethod(
                        "exportKeyingMaterial",
                        SSLSocket::class.java,
                        String::class.java,
                        ByteArray::class.java,
                        Int::class.javaPrimitiveType
                    )
                    method.isAccessible = true
                    val out = method.invoke(
                        null,
                        sslSocket,
                        EXPORTED_KEY_LABEL,
                        null,
                        EXPORTED_KEY_SIZE
                    ) as? ByteArray
                    if (out != null && out.size == EXPORTED_KEY_SIZE) {
                        return out
                    }
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw IllegalStateException("Conscrypt.exportKeyingMaterial unavailable", lastError)
        }
    }
}

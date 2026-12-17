package io.github.panictitan.miracast.adb

import android.os.Build
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

class AdbTlsAuthRejectedException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * Pure-Kotlin ADB protocol client supporting:
 *   - TLSv1.3 (`A_STLS`) for Android 11+ Wireless Debugging (`_adb-tls-connect._tcp`)
 *   - Legacy RSA challenge/response (`A_AUTH`) for Android 6–10 (`adb tcpip 5555`)
 */
class AdbClient(
    private val host: String,
    private val port: Int,
    private val key: AdbKey
) : Closeable {

    private var socket: Socket? = null
    private var plainInput: DataInputStream? = null
    private var plainOutput: DataOutputStream? = null

    private var useTls = false
    private var tlsSocket: SSLSocket? = null
    private var tlsInput: DataInputStream? = null
    private var tlsOutput: DataOutputStream? = null

    private val inputStream: DataInputStream
        get() = if (useTls) tlsInput!! else plainInput!!
    private val outputStream: DataOutputStream
        get() = if (useTls) tlsOutput!! else plainOutput!!

    fun connect(connectTimeoutMs: Int = 8000, readTimeoutMs: Int = 30000) {
        val sock = Socket()
        sock.tcpNoDelay = true
        sock.soTimeout = readTimeoutMs
        sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
        socket = sock

        plainInput = DataInputStream(sock.getInputStream())
        plainOutput = DataOutputStream(sock.getOutputStream())

        write(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::")

        var msg = read()
        if (msg.command == AdbProtocol.A_STLS) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                error("ADB TLSv1.3 requires Android 10+ (API 29+)")
            }
            write(AdbProtocol.A_STLS, AdbProtocol.A_STLS_VERSION, 0)

            val sslSocket = key.getTlsContext().socketFactory
                .createSocket(sock, host, port, true) as SSLSocket
            sslSocket.soTimeout = readTimeoutMs
            try {
                sslSocket.startHandshake()

                tlsSocket = sslSocket
                tlsInput = DataInputStream(sslSocket.inputStream)
                tlsOutput = DataOutputStream(sslSocket.outputStream)
                useTls = true

                msg = read()
            } catch (t: Throwable) {
                if (t is SSLException || t is EOFException || t is SocketException) {
                    throw AdbTlsAuthRejectedException(
                        "ADB TLS authentication rejected (${t.javaClass.simpleName}: ${t.message})",
                        t
                    )
                }
                throw t
            }
        } else if (msg.command == AdbProtocol.A_AUTH) {
            if (msg.arg0 != AdbProtocol.ADB_AUTH_TOKEN) {
                error("Expected ADB_AUTH_TOKEN, got arg0=${msg.arg0}")
            }
            write(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_SIGNATURE, 0, key.sign(msg.data))
            msg = read()
            if (msg.command != AdbProtocol.A_CNXN) {
                write(AdbProtocol.A_AUTH, AdbProtocol.ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                msg = read()
            }
        }

        if (msg.command != AdbProtocol.A_CNXN) {
            error("ADB handshake failed: unexpected ${msg.toStringShort()}")
        }
    }

    fun shellCommand(command: String, onOutput: ((ByteArray) -> Unit)? = null) {
        val localId = 1
        write(AdbProtocol.A_OPEN, localId, 0, "shell:$command")

        val openReply = read()
        when (openReply.command) {
            AdbProtocol.A_OKAY -> {
                while (true) {
                    val msg = read()
                    val remoteId = msg.arg0
                    when (msg.command) {
                        AdbProtocol.A_WRTE -> {
                            if (msg.data != null && msg.dataLength > 0) {
                                onOutput?.invoke(msg.data)
                            }
                            write(AdbProtocol.A_OKAY, localId, remoteId)
                        }
                        AdbProtocol.A_CLSE -> {
                            write(AdbProtocol.A_CLSE, localId, remoteId)
                            break
                        }
                        else -> error("Unexpected ADB stream packet: ${msg.toStringShort()}")
                    }
                }
            }
            AdbProtocol.A_CLSE -> {
                write(AdbProtocol.A_CLSE, localId, openReply.arg0)
            }
            else -> error("Unexpected A_OPEN response: ${openReply.toStringShort()}")
        }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) {
        write(AdbMessage(command, arg0, arg1, data))
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) {
        write(AdbMessage(command, arg0, arg1, data))
    }

    private fun write(message: AdbMessage) {
        outputStream.write(message.toByteArray())
        outputStream.flush()
    }

    private fun read(): AdbMessage {
        val hdr = ByteArray(AdbMessage.HEADER_LENGTH)
        inputStream.readFully(hdr, 0, hdr.size)
        val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
        val command = bb.int
        val arg0 = bb.int
        val arg1 = bb.int
        val dataLength = bb.int
        val checksum = bb.int
        val magic = bb.int

        if (dataLength < 0 || dataLength > 16 * 1024 * 1024) {
            error("Invalid ADB payload size: $dataLength")
        }
        val data = if (dataLength > 0) {
            ByteArray(dataLength).also { inputStream.readFully(it, 0, dataLength) }
        } else {
            null
        }
        val msg = AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data)
        msg.validateOrThrow(allowZeroChecksum = useTls)
        return msg
    }

    override fun close() {
        runCatching { plainInput?.close() }
        runCatching { plainOutput?.close() }
        runCatching { socket?.close() }
        runCatching { tlsInput?.close() }
        runCatching { tlsOutput?.close() }
        runCatching { tlsSocket?.close() }
    }
}

package io.github.panictitan.miracast.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder

object AdbProtocol {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_AUTH = 0x48545541
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_STLS = 0x534c5453

    const val A_VERSION = 0x01000000
    const val A_MAXDATA = 4096
    const val A_STLS_VERSION = 0x01000000

    const val ADB_AUTH_TOKEN = 1
    const val ADB_AUTH_SIGNATURE = 2
    const val ADB_AUTH_RSAPUBLICKEY = 3
}

class AdbMessage(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val dataLength: Int,
    val dataCrc32: Int,
    val magic: Int,
    val data: ByteArray?
) {
    constructor(command: Int, arg0: Int, arg1: Int, data: String) : this(
        command,
        arg0,
        arg1,
        "$data\u0000".toByteArray(Charsets.UTF_8)
    )

    constructor(command: Int, arg0: Int, arg1: Int, data: ByteArray?) : this(
        command,
        arg0,
        arg1,
        data?.size ?: 0,
        checksum(data),
        (command.toLong() xor 0xFFFFFFFFL).toInt(),
        data
    )

    fun validate(allowZeroChecksum: Boolean = false): Boolean {
        if (command != (magic xor -1)) return false
        if (dataLength != 0) {
            if (allowZeroChecksum && dataCrc32 == 0) return true
            if (checksum(data) != dataCrc32) return false
        }
        return true
    }

    fun validateOrThrow(allowZeroChecksum: Boolean = false) {
        if (!validate(allowZeroChecksum)) {
            throw IllegalArgumentException("Invalid ADB message header: ${toStringShort()}")
        }
    }

    fun toByteArray(): ByteArray {
        val len = HEADER_LENGTH + (data?.size ?: 0)
        return ByteBuffer.allocate(len).apply {
            order(ByteOrder.LITTLE_ENDIAN)
            putInt(command)
            putInt(arg0)
            putInt(arg1)
            putInt(dataLength)
            putInt(dataCrc32)
            putInt(magic)
            if (data != null) put(data)
        }.array()
    }

    fun toStringShort(): String {
        val cmdName = when (command) {
            AdbProtocol.A_SYNC -> "A_SYNC"
            AdbProtocol.A_CNXN -> "A_CNXN"
            AdbProtocol.A_AUTH -> "A_AUTH"
            AdbProtocol.A_OPEN -> "A_OPEN"
            AdbProtocol.A_OKAY -> "A_OKAY"
            AdbProtocol.A_CLSE -> "A_CLSE"
            AdbProtocol.A_WRTE -> "A_WRTE"
            AdbProtocol.A_STLS -> "A_STLS"
            else -> "0x${command.toUInt().toString(16)}"
        }
        return "cmd=$cmdName arg0=$arg0 arg1=$arg1 len=$dataLength crc=$dataCrc32"
    }

    companion object {
        const val HEADER_LENGTH = 24

        internal fun checksum(data: ByteArray?): Int {
            if (data == null) return 0
            var sum = 0
            for (b in data) {
                sum += b.toInt() and 0xFF
            }
            return sum
        }
    }
}

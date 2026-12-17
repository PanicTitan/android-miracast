package io.github.panictitan.miracast.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin implementation of BoringSSL's SPAKE2-Ed25519 + HKDF-SHA256 + AES-128-GCM
 * pairing cipher (`adb_pairing.cpp` / `crypto/curve25519/spake25519.cc`).
 *
 * Compatible bit-for-bit with Android 11+ (`API 30+`) `adbd` Wireless Debugging pairing
 * without requiring NDK/C++ BoringSSL binaries.
 */
class Spake2Ed25519 private constructor(
    private val isClient: Boolean,
    private val myName: ByteArray,
    private val theirName: ByteArray
) {
    private data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger
    )

    private var state = State.INIT
    private lateinit var privateScalar: BigInteger
    private lateinit var passwordHash: ByteArray
    private lateinit var passwordScalar: BigInteger
    private lateinit var myMsgBytes: ByteArray

    private var aesKey: SecretKeySpec? = null
    private var encSequence: Long = 0L
    private var decSequence: Long = 0L

    private enum class State {
        INIT,
        MSG_GENERATED,
        KEY_GENERATED
    }

    val myMsg: ByteArray
        get() {
            check(state != State.INIT) { "Call generateMsg first" }
            return myMsgBytes.copyOf()
        }

    fun generateMsg(password: ByteArray): ByteArray {
        check(state == State.INIT) { "SPAKE2 message already generated" }

        val randomBytes = ByteArray(64)
        SecureRandom().nextBytes(randomBytes)
        // x25519_sc_reduce then multiply by cofactor 8 (left_shift_3)
        privateScalar = fromLittleEndian(randomBytes).mod(L).shiftLeft(3)

        val sha512 = MessageDigest.getInstance("SHA-512")
        passwordHash = sha512.digest(password)

        // Match BoringSSL spake25519.cc cofactor-clearing hack on password_scalar:
        // preserve value mod L while clearing low 3 bits so password_scalar % 8 == 0.
        var pw = fromLittleEndian(passwordHash).mod(L)
        if (pw.testBit(0)) pw = pw.add(L)
        if (pw.testBit(1)) pw = pw.add(L.shiftLeft(1))
        if (pw.testBit(2)) pw = pw.add(L.shiftLeft(2))
        passwordScalar = pw

        val basePart = scalarMult(POINT_B, privateScalar)
        val maskPoint = if (isClient) POINT_M else POINT_N
        val maskPart = scalarMult(maskPoint, passwordScalar)
        val pStar = add(basePart, maskPart)

        myMsgBytes = encodePoint(pStar)
        state = State.MSG_GENERATED
        return myMsgBytes.copyOf()
    }

    fun initCipher(theirMsg: ByteArray): Boolean {
        if (state != State.MSG_GENERATED || theirMsg.size != 32) return false
        val qStar = decodePoint(theirMsg) ?: return false

        val peersMaskPoint = if (isClient) POINT_N else POINT_M
        val peersMask = scalarMult(peersMaskPoint, passwordScalar)
        val q = add(qStar, negate(peersMask))
        val dhShared = encodePoint(scalarMult(q, privateScalar))

        val sha = MessageDigest.getInstance("SHA-512")
        if (isClient) {
            updateWithLengthPrefix(sha, myName)
            updateWithLengthPrefix(sha, theirName)
            updateWithLengthPrefix(sha, myMsgBytes)
            updateWithLengthPrefix(sha, theirMsg)
        } else {
            updateWithLengthPrefix(sha, theirName)
            updateWithLengthPrefix(sha, myName)
            updateWithLengthPrefix(sha, theirMsg)
            updateWithLengthPrefix(sha, myMsgBytes)
        }
        updateWithLengthPrefix(sha, dhShared)
        updateWithLengthPrefix(sha, passwordHash)

        val keyMaterial = sha.digest()
        val gcmKey = hkdfSha256(
            ikm = keyMaterial,
            salt = null,
            info = HKDF_INFO,
            outputLength = 16
        )
        aesKey = SecretKeySpec(gcmKey, "AES")
        state = State.KEY_GENERATED
        return true
    }

    fun encrypt(plaintext: ByteArray): ByteArray? {
        val key = aesKey ?: return null
        return try {
            val nonce = sequenceNonce(encSequence)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
            val out = cipher.doFinal(plaintext)
            encSequence++
            out
        } catch (_: Throwable) {
            null
        }
    }

    fun decrypt(ciphertext: ByteArray): ByteArray? {
        val key = aesKey ?: return null
        return try {
            val nonce = sequenceNonce(decSequence)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
            val out = cipher.doFinal(ciphertext)
            decSequence++
            out
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        // ADB includes trailing NUL byte (sizeof(kClientName) == 16, sizeof(kServerName) == 16)
        private val CLIENT_NAME = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
        private val SERVER_NAME = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)
        private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)

        private val P = BigInteger("7fffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffed", 16)
        private val P_MINUS_5_DIV_8 = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
        private val L = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))

        // Twisted Edwards parameter d = -121665 / 121666 mod p
        private val D = BigInteger.valueOf(-121665)
            .multiply(BigInteger.valueOf(121666).modInverse(P))
            .mod(P)
        private val TWO_D = D.shiftLeft(1).mod(P)
        private val SQRT_MINUS_ONE = BigInteger.valueOf(2)
            .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)

        private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

        // Curve25519 / Ed25519 standard basepoint B (y = 4/5 mod p, x positive/even LSB = 0)
        private val POINT_B = decodePoint(
            ByteArray(32).also { b ->
                b[0] = 0x58
                for (i in 1 until 32) b[i] = 0x66
            }
        )!!

        // BoringSSL spake25519.cc N and M constants
        private val POINT_N = affineToExt(
            x = BigInteger("49918732221787544735331783592030787422991506689877079631459872391322455579424"),
            y = BigInteger("54629554431565467720832445949441049581317094546788069926228343916274969994000")
        )
        private val POINT_M = affineToExt(
            x = BigInteger("31406539342727633121250288103050113562375374900226415211311216773867585644232"),
            y = BigInteger("21177308356423958466833845032658859666296341766942662650232962324899758529114")
        )

        fun createClient(password: ByteArray): Spake2Ed25519 {
            return Spake2Ed25519(
                isClient = true,
                myName = CLIENT_NAME,
                theirName = SERVER_NAME
            ).apply { generateMsg(password) }
        }

        internal fun createServerForTest(password: ByteArray): Spake2Ed25519 {
            return Spake2Ed25519(
                isClient = false,
                myName = SERVER_NAME,
                theirName = CLIENT_NAME
            ).apply { generateMsg(password) }
        }

        private fun affineToExt(x: BigInteger, y: BigInteger): ExtPoint {
            val mx = x.mod(P)
            val my = y.mod(P)
            return ExtPoint(mx, my, BigInteger.ONE, mx.multiply(my).mod(P))
        }

        private fun add(p1: ExtPoint, p2: ExtPoint): ExtPoint {
            val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
            val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
            val c = p1.t.multiply(TWO_D).mod(P).multiply(p2.t).mod(P)
            val d = p1.z.multiply(p2.z).shiftLeft(1).mod(P)
            val e = b.subtract(a).mod(P)
            val f = d.subtract(c).mod(P)
            val g = d.add(c).mod(P)
            val h = b.add(a).mod(P)
            return ExtPoint(
                x = e.multiply(f).mod(P),
                y = g.multiply(h).mod(P),
                z = f.multiply(g).mod(P),
                t = e.multiply(h).mod(P)
            )
        }

        private fun dbl(p1: ExtPoint): ExtPoint {
            val a = p1.x.multiply(p1.x).mod(P)
            val b = p1.y.multiply(p1.y).mod(P)
            val c = p1.z.multiply(p1.z).shiftLeft(1).mod(P)
            val d = P.subtract(a).mod(P)
            val sum = p1.x.add(p1.y).mod(P)
            val e = sum.multiply(sum).subtract(a).subtract(b).mod(P)
            val g = d.add(b).mod(P)
            val f = g.subtract(c).mod(P)
            val h = d.subtract(b).mod(P)
            return ExtPoint(
                x = e.multiply(f).mod(P),
                y = g.multiply(h).mod(P),
                z = f.multiply(g).mod(P),
                t = e.multiply(h).mod(P)
            )
        }

        private fun negate(p: ExtPoint): ExtPoint {
            return ExtPoint(
                x = if (p.x.signum() == 0) BigInteger.ZERO else P.subtract(p.x),
                y = p.y,
                z = p.z,
                t = if (p.t.signum() == 0) BigInteger.ZERO else P.subtract(p.t)
            )
        }

        private fun scalarMult(base: ExtPoint, scalar: BigInteger): ExtPoint {
            var r = IDENTITY
            var q = base
            val bits = scalar.bitLength()
            for (i in 0 until bits) {
                if (scalar.testBit(i)) {
                    r = add(r, q)
                }
                q = dbl(q)
            }
            return r
        }

        private fun encodePoint(pt: ExtPoint): ByteArray {
            val zInv = pt.z.modInverse(P)
            val x = pt.x.multiply(zInv).mod(P)
            val y = pt.y.multiply(zInv).mod(P)
            val out = toLittleEndian32(y)
            if (x.testBit(0)) {
                out[31] = (out[31].toInt() or 0x80).toByte()
            }
            return out
        }

        private fun decodePoint(data: ByteArray): ExtPoint? {
            if (data.size != 32) return null
            val sign = (data[31].toInt() ushr 7) and 1
            val yBytes = data.copyOf()
            yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
            val y = fromLittleEndian(yBytes)
            if (y >= P) return null

            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
            val v3 = v.pow(3).mod(P)
            val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
            val uv7 = u.multiply(v7).mod(P)
            var x = u.multiply(v3).mod(P).multiply(uv7.modPow(P_MINUS_5_DIV_8, P)).mod(P)

            if (v.multiply(x).mod(P).multiply(x).mod(P) != u) {
                x = x.multiply(SQRT_MINUS_ONE).mod(P)
                if (v.multiply(x).mod(P).multiply(x).mod(P) != u) {
                    return null
                }
            }
            if (x.signum() == 0 && sign == 1) return null
            if (x.testBit(0) != (sign == 1)) {
                x = P.subtract(x)
            }
            return affineToExt(x, y)
        }

        private fun fromLittleEndian(le: ByteArray): BigInteger {
            val be = ByteArray(le.size)
            for (i in le.indices) {
                be[le.size - 1 - i] = le[i]
            }
            return BigInteger(1, be)
        }

        private fun toLittleEndian32(v: BigInteger): ByteArray {
            val out = ByteArray(32)
            val be = v.toByteArray()
            var outIdx = 0
            for (i in be.lastIndex downTo 0) {
                if (outIdx >= 32) break
                out[outIdx++] = be[i]
            }
            return out
        }

        private fun updateWithLengthPrefix(sha: MessageDigest, data: ByteArray) {
            val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .putLong(data.size.toLong())
                .array()
            sha.update(lenBuf)
            sha.update(data)
        }

        private fun sequenceNonce(seq: Long): ByteArray {
            val nonce = ByteArray(12)
            ByteBuffer.wrap(nonce).order(ByteOrder.LITTLE_ENDIAN).putLong(seq)
            return nonce
        }

        internal fun hkdfSha256(
            ikm: ByteArray,
            salt: ByteArray?,
            info: ByteArray,
            outputLength: Int
        ): ByteArray {
            val actualSalt = if (salt == null || salt.isEmpty()) ByteArray(32) else salt
            val extractMac = Mac.getInstance("HmacSHA256")
            extractMac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
            val prk = extractMac.doFinal(ikm)

            val okm = ByteArray(outputLength)
            var t = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < outputLength) {
                val expandMac = Mac.getInstance("HmacSHA256")
                expandMac.init(SecretKeySpec(prk, "HmacSHA256"))
                expandMac.update(t)
                expandMac.update(info)
                expandMac.update(counter.toByte())
                t = expandMac.doFinal()
                val toCopy = minOf(t.size, outputLength - offset)
                System.arraycopy(t, 0, okm, offset, toCopy)
                offset += toCopy
                counter++
            }
            return okm
        }
    }
}

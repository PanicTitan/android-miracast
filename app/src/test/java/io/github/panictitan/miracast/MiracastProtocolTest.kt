package io.github.panictitan.miracast

import android.view.KeyEvent
import io.github.panictitan.miracast.adb.AdbKey
import io.github.panictitan.miracast.adb.AdbMessage
import io.github.panictitan.miracast.adb.AdbProtocol
import io.github.panictitan.miracast.adb.Spake2Ed25519
import io.github.panictitan.miracast.media.NativeSurfaceDecoder
import io.github.panictitan.miracast.miracast.EdidBuilder
import io.github.panictitan.miracast.miracast.MiceDnsCodec
import io.github.panictitan.miracast.miracast.RtpMpegTsDemuxer
import io.github.panictitan.miracast.miracast.RtspSessionEngine
import io.github.panictitan.miracast.miracast.UibcClient
import io.github.panictitan.miracast.prefs.SinkPreferences
import io.github.panictitan.miracast.ui.AccessDecision
import io.github.panictitan.miracast.ui.AppStrings
import io.github.panictitan.miracast.ui.ConnectionAccessStore
import io.github.panictitan.miracast.ui.CurvePoint
import io.github.panictitan.miracast.ui.CustomCommand
import io.github.panictitan.miracast.ui.CustomCommandStore
import io.github.panictitan.miracast.ui.DockPlacement
import io.github.panictitan.miracast.ui.DockVisualTone
import io.github.panictitan.miracast.ui.HidKeyMapper
import io.github.panictitan.miracast.ui.PeerTrustEntry
import io.github.panictitan.miracast.ui.PenPressureCurve
import io.github.panictitan.miracast.ui.ShortcutDockConfig
import io.github.panictitan.miracast.ui.UiTheme
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAKeyGenParameterSpec

class MiracastProtocolTest {

    @Test
    fun edidChecksumsAndPreferredTimingAreValid() {
        val block0 = EdidBuilder.buildBaseBlock(1920, 1200, 60, "TabS9")
        val block1 = EdidBuilder.buildCtaExtensionBlock()
        assertEquals(128, block0.size)
        assertEquals(128, block1.size)

        var sum0 = 0
        for (b in block0) sum0 += (b.toInt() and 0xFF)
        assertEquals(0, sum0 and 0xFF)

        var sum1 = 0
        for (b in block1) sum1 += (b.toInt() and 0xFF)
        assertEquals(0, sum1 and 0xFF)

        val wfdParam = EdidBuilder.buildWfdEdidParam(1920, 1200)
        assertTrue(wfdParam.startsWith("0002 "))
        assertEquals(5 + 512, wfdParam.length)
    }

    @Test
    fun uibcHidcFramingAndDescriptorsMatchSpec() {
        assertEquals(52, UibcClient.DESC_MOUSE_BOOT.size)
        assertEquals(57, UibcClient.DESC_MOUSE.size)
        assertEquals(63, UibcClient.DESC_KEYBOARD_BOOT.size)
        assertEquals(65, UibcClient.DESC_KEYBOARD.size)
        assertEquals(47, UibcClient.DESC_KEYBOARD_INPUT_ONLY.size)
        assertEquals(25, UibcClient.DESC_CONSUMER.size)
        assertEquals(93, UibcClient.DESC_GAMEPAD.size)
        assertEquals(149, UibcClient.DESC_MOUSE_GAMEPAD.size)
        assertEquals(197, UibcClient.DESC_MOUSE_COMPOSITE.size)
        assertEquals(215, UibcClient.DESC_MOUSE_WDA_COMPOSITE.size)
        assertEquals(221, UibcClient.DESC_CONSUMER_COMPOSITE.size)
        assertEquals(631, UibcClient.DESC_MULTITOUCH_5F.size)
        assertEquals(139, UibcClient.DESC_PEN_STYLUS.size)
        assertArrayEquals(byteArrayOf(0x12, 0x0A, 0x00), UibcClient.FEATURE_MT_MAX_CONTACTS_10)

        // Exact Microsoft WDA / lazycast m2 keyboard descriptor bytes (8103/9103) + T=1 framing (76B = 0x004C)
        val wdaKbdHex = "05010906a1018529050719e029e71500250175019508810295017508810395057501050819012905910295017503910395067508150025650507190029658100c0"
        assertEquals(wdaKbdHex, UibcClient.DESC_KEYBOARD.joinToString("") { "%02x".format(it) })
        val kbdTsPkt = UibcClient.buildHidcPacket(
            hidType = UibcClient.HID_TYPE_KEYBOARD,
            usage = UibcClient.HID_USAGE_DESCRIPTOR,
            payload = UibcClient.DESC_KEYBOARD,
            includeTimestamp = true,
            timestamp16 = 0x3CE2
        )
        assertEquals(76, kbdTsPkt.size)
        assertEquals(0x10, kbdTsPkt[0].toInt() and 0xFF)
        assertEquals(0x01, kbdTsPkt[1].toInt() and 0xFF)
        assertEquals(0x4C, ((kbdTsPkt[2].toInt() and 0xFF) shl 8) or (kbdTsPkt[3].toInt() and 0xFF))
        assertEquals(UibcClient.HID_USAGE_DESCRIPTOR, kbdTsPkt[8].toInt() and 0xFF)
        assertEquals(65, ((kbdTsPkt[9].toInt() and 0xFF) shl 8) or (kbdTsPkt[10].toInt() and 0xFF))

        val pkt = UibcClient.buildHidcPacket(
            hidType = UibcClient.HID_TYPE_GESTURE,
            usage = UibcClient.HID_USAGE_DESCRIPTOR,
            payload = UibcClient.DESC_PEN_STYLUS
        )
        assertEquals(9 + 139, pkt.size)
        assertEquals(0x01, pkt[1].toInt() and 0xFF) // HIDC category
        val totalLen = ((pkt[2].toInt() and 0xFF) shl 8) or (pkt[3].toInt() and 0xFF)
        assertEquals(pkt.size, totalLen)
        val descLen = ((pkt[7].toInt() and 0xFF) shl 8) or (pkt[8].toInt() and 0xFF)
        assertEquals(139, descLen)
    }

    @Test
    fun rtspMessageReaderParsesHeadersAndExactContentLength() {
        val raw = (
            "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                "CSeq: 2\r\n" +
                "Content-Type: text/parameters\r\n" +
                "Content-Length: 19\r\n\r\n" +
                "wfd_video_formats\r\n"
            ).toByteArray(Charsets.UTF_8)

        val msg = RtspSessionEngine.readRtspMessage(BufferedInputStream(ByteArrayInputStream(raw)))
        assertNotNull(msg)
        assertEquals("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", msg!!.startLine)
        assertEquals("2", msg.headers["cseq"])
        assertEquals("wfd_video_formats\r\n", msg.body)
    }

    @Test
    fun rtpMpegTsDemuxerExtractsAnnexBAccessUnits() {
        var receivedKey = false
        var receivedAuSize = 0
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
                receivedKey = isKeyframe
                receivedAuSize = annexBData.size
            }

            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit

            override fun onPacketLossDetected(lostDelta: Int) = Unit
            override fun onLog(level: String, message: String) = Unit
        })

        val pesPayload = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xE0.toByte(), 0x1F,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()
        )
        val ts1 = ByteArray(188).apply {
            this[0] = 0x47
            this[1] = 0x50
            this[2] = 0x11
            this[3] = 0x10
            System.arraycopy(pesPayload, 0, this, 4, pesPayload.size)
        }
        val ts2 = ByteArray(188).apply {
            this[0] = 0x47
            this[1] = 0x50
            this[2] = 0x11
            this[3] = 0x11
            this[4] = 0x00; this[5] = 0x00; this[6] = 0x01; this[7] = 0xE0.toByte()
        }
        demuxer.processUdpDatagram(ts1 + ts2, 376)

        assertTrue(receivedKey)
        assertTrue(receivedAuSize >= pesPayload.size - 9)
    }

    @Test
    fun spake2Ed25519HandshakesAndEncryptsPeerInfoSymmetrically() {
        val pw = ("123456".toByteArray(Charsets.UTF_8)) + ByteArray(64) { (it * 7 + 3).toByte() }
        val client = Spake2Ed25519.createClient(pw)
        val server = Spake2Ed25519.createServerForTest(pw)

        assertEquals(32, client.myMsg.size)
        assertEquals(32, server.myMsg.size)

        assertTrue(client.initCipher(server.myMsg))
        assertTrue(server.initCipher(client.myMsg))

        val plain = ByteArray(8192).also { "adb-pub-key-test".toByteArray().copyInto(it, 1) }
        val sealedFromClient = client.encrypt(plain)
        assertNotNull(sealedFromClient)
        val unsealedOnServer = server.decrypt(sealedFromClient!!)
        assertNotNull(unsealedOnServer)
        assertArrayEquals(plain, unsealedOnServer)

        // Wrong pairing code must fail GCM authentication
        val wrongServer = Spake2Ed25519.createServerForTest("654321".toByteArray(Charsets.UTF_8))
        val client2 = Spake2Ed25519.createClient("123456".toByteArray(Charsets.UTF_8))
        assertTrue(client2.initCipher(wrongServer.myMsg))
        assertTrue(wrongServer.initCipher(client2.myMsg))
        val badSealed = client2.encrypt(plain)!!
        assertNull(wrongServer.decrypt(badSealed))
    }

    @Test
    fun adbMessageChecksumsAndTlsZeroChecksumValidationWork() {
        val msg = AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::")
        assertTrue(msg.validate(allowZeroChecksum = false))

        val zeroCheckMsg = AdbMessage(
            AdbProtocol.A_WRTE,
            1,
            2,
            4,
            0,
            AdbProtocol.A_WRTE xor -1,
            "ping".toByteArray(Charsets.UTF_8)
        )
        assertFalse(zeroCheckMsg.validate(allowZeroChecksum = false))
        assertTrue(zeroCheckMsg.validate(allowZeroChecksum = true))
    }

    @Test
    fun selfSignedX509DerCertificateParsesAndVerifies() {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(RSAKeyGenParameterSpec(2048, RSAKeyGenParameterSpec.F4))
        val kp = gen.generateKeyPair()
        val der = AdbKey.buildSelfSignedX509Der(
            kp.private as RSAPrivateKey,
            kp.public as RSAPublicKey
        )
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        assertEquals(3, cert.version)
        assertTrue(cert.subjectX500Principal.name.contains("CN=00"))
        cert.verify(kp.public)
    }

    @Test
    fun miceDnsCodecAnswersWithQueriedRrTypeInAnswerSection() {
        val guid = "652BE2A0-E6B4-4FA5-9371-147F09B89855"
        val svc = "Miracast-Tablet"
        val ipv4 = byteArrayOf(192.toByte(), 168.toByte(), 0, 133.toByte())
        val hostFqdn = "${MiceDnsCodec.buildHostLabel(svc, guid)}.local"

        fun u16(buf: ByteArray, off: Int): Int =
            ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)

        fun buildQuery(txId: Int, vararg items: Triple<String, Int, Int>): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(txId ushr 8); out.write(txId and 0xFF)
            out.write(0); out.write(0)
            out.write(0); out.write(items.size)
            out.write(0); out.write(0); out.write(0); out.write(0); out.write(0); out.write(0)
            for ((name, qType, qClass) in items) {
                for (lbl in name.trimEnd('.').split('.')) {
                    val b = lbl.toByteArray(Charsets.UTF_8)
                    out.write(b.size)
                    out.write(b)
                }
                out.write(0)
                out.write(qType ushr 8); out.write(qType and 0xFF)
                out.write(qClass ushr 8); out.write(qClass and 0xFF)
            }
            return out.toByteArray()
        }

        fun extractAnswerTypes(pkt: ByteArray): List<Int> {
            val anCount = u16(pkt, 6)
            val arCount = u16(pkt, 10)
            var pos = 12
            val out = ArrayList<Int>(anCount + arCount)
            for (i in 0 until anCount) {
                val decoded = MiceDnsCodec.decodeDnsName(pkt, pkt.size, pos)!!
                val rrOff = decoded.second
                val rrType = u16(pkt, rrOff)
                val rdLen = u16(pkt, rrOff + 8)
                out.add(rrType)
                pos = rrOff + 10 + rdLen
            }
            return out
        }

        // 1. PTR query -> AN=[PTR], AR=3
        val ptrQ = buildQuery(0, Triple("_display._tcp.local", MiceDnsCodec.TYPE_PTR, 0x0001))
        val parsedPtr = MiceDnsCodec.parseQueryPacket(ptrQ, ptrQ.size)!!
        val matchedPtr = MiceDnsCodec.matchQuestions(parsedPtr.questions, svc, guid)
        val ptrResp = MiceDnsCodec.buildQueryResponse(matchedPtr, svc, ipv4, 7250, guid, 120, 0, true)!!
        assertEquals(1, u16(ptrResp, 6))
        assertEquals(3, u16(ptrResp, 10))
        assertEquals(listOf(MiceDnsCodec.TYPE_PTR), extractAnswerTypes(ptrResp))

        // 2. SRV query -> AN=[SRV], AR=2 (TXT + A)
        val srvQ = buildQuery(0, Triple("$svc._display._tcp.local", MiceDnsCodec.TYPE_SRV, 0x8001))
        val parsedSrv = MiceDnsCodec.parseQueryPacket(srvQ, srvQ.size)!!
        assertTrue(parsedSrv.anyUnicastRequested)
        val matchedSrv = MiceDnsCodec.matchQuestions(parsedSrv.questions, svc, guid)
        val srvResp = MiceDnsCodec.buildQueryResponse(matchedSrv, svc, ipv4, 7250, guid, 120, 0, true)!!
        assertEquals(1, u16(srvResp, 6))
        assertEquals(2, u16(srvResp, 10))
        assertEquals(listOf(MiceDnsCodec.TYPE_SRV), extractAnswerTypes(srvResp))

        // 3. TXT legacy unicast -> keeps transactionId and puts TXT in AN
        val txtQ = buildQuery(0x4242, Triple("$svc._display._tcp.local", MiceDnsCodec.TYPE_TXT, 0x0001))
        val parsedTxt = MiceDnsCodec.parseQueryPacket(txtQ, txtQ.size)!!
        val matchedTxt = MiceDnsCodec.matchQuestions(parsedTxt.questions, svc, guid)
        val txtResp = MiceDnsCodec.buildQueryResponse(matchedTxt, svc, ipv4, 7250, guid, 10, parsedTxt.transactionId, false)!!
        assertEquals(0x4242, u16(txtResp, 0))
        assertEquals(1, u16(txtResp, 6))
        assertEquals(2, u16(txtResp, 10))
        assertEquals(listOf(MiceDnsCodec.TYPE_TXT), extractAnswerTypes(txtResp))

        // 4. ANY on instance -> AN=[SRV, TXT], AR=1 (A)
        val anyQ = buildQuery(0, Triple("$svc._display._tcp.local", MiceDnsCodec.TYPE_ANY, 0x0001))
        val parsedAny = MiceDnsCodec.parseQueryPacket(anyQ, anyQ.size)!!
        val matchedAny = MiceDnsCodec.matchQuestions(parsedAny.questions, svc, guid)
        val anyResp = MiceDnsCodec.buildQueryResponse(matchedAny, svc, ipv4, 7250, guid, 120, 0, true)!!
        assertEquals(2, u16(anyResp, 6))
        assertEquals(1, u16(anyResp, 10))
        assertEquals(listOf(MiceDnsCodec.TYPE_SRV, MiceDnsCodec.TYPE_TXT), extractAnswerTypes(anyResp))

        // 5. A query on host -> AN=[A], AR=0
        val aQ = buildQuery(0, Triple(hostFqdn, MiceDnsCodec.TYPE_A, 0x0001))
        val parsedA = MiceDnsCodec.parseQueryPacket(aQ, aQ.size)!!
        val matchedA = MiceDnsCodec.matchQuestions(parsedA.questions, svc, guid)
        val aResp = MiceDnsCodec.buildQueryResponse(matchedA, svc, ipv4, 7250, guid, 120, 0, true)!!
        assertEquals(1, u16(aResp, 6))
        assertEquals(0, u16(aResp, 10))
        assertEquals(listOf(MiceDnsCodec.TYPE_A), extractAnswerTypes(aResp))

        // 6. AAAA-only query does not trigger false PTR answer
        val aaaaQ = buildQuery(0, Triple(hostFqdn, 28, 0x0001))
        val parsedAaaa = MiceDnsCodec.parseQueryPacket(aaaaQ, aaaaQ.size)!!
        assertTrue(MiceDnsCodec.matchQuestions(parsedAaaa.questions, svc, guid).isEmpty())

        // 7. Announcement & Goodbye counts
        val ann = MiceDnsCodec.buildAnnouncementPacket(svc, ipv4, 7250, guid, ttlSeconds = 120, includeDnsSdMeta = true)
        assertEquals(5, u16(ann, 6))
        assertEquals(0, u16(ann, 10))
        val bye = MiceDnsCodec.buildGoodbyePacket(svc, ipv4, 7250, guid)
        assertEquals(4, u16(bye, 6))
        assertEquals(0, u16(bye, 10))
    }

    @Test
    fun rtspM3CapabilitiesReflectProfileSelectionAndWfdFields() {
        val dummyCb = object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        }
        val engine = RtspSessionEngine(7236, 19000, dummyCb)
        val query = "wfd_video_formats\r\nwfd_client_rtp_ports\r\nwfd_uibc_capability\r\n"

        engine.config = RtspSessionEngine.VideoProfileConfig(
            deviceName = "TabS6",
            edidWidth = 1920,
            edidHeight = 1200,
            streamPreset = "game_mode",
            lowLatencyBaselineOnly = true,
            videoCodecProfile = "h264_cbp_fast"
        )
        val cbpResp = engine.buildM3CapabilitiesResponse(query, "192.168.49.1")
        val cbpLine = cbpResp.lines().first { it.startsWith("wfd_video_formats:") }
        val cbpTokens = cbpLine.substringAfter(':').trim().split(' ')
        assertEquals(13, cbpTokens.size)
        assertEquals("01", cbpTokens[2])

        engine.config = RtspSessionEngine.VideoProfileConfig(
            deviceName = "TabS6",
            edidWidth = 1920,
            edidHeight = 1200,
            lowLatencyBaselineOnly = false,
            videoCodecProfile = "auto_high"
        )
        val dualResp = engine.buildM3CapabilitiesResponse(query, "192.168.49.1")
        val dualLine = dualResp.lines().first { it.startsWith("wfd_video_formats:") }
        // Dual tuple advertises High Profile (02) first, followed by Constrained Baseline (01) fallback
        val tuples = dualLine.substringAfter(':').trim().split(',')
        assertEquals(2, tuples.size)
        val highTokens = tuples[0].trim().split(' ')
        val fallbackCbpTokens = tuples[1].trim().split(' ')
        assertEquals("02", highTokens[2])
        assertEquals("FF", highTokens[3]) // Level 5.2 (FF) for 2000x1200@60/90/120Hz VFR
        assertEquals("1F", highTokens[10]) // Quality Mode VFR without frame skipping
        assertEquals("01", fallbackCbpTokens[0])
        assertEquals("FF", fallbackCbpTokens[1])

        // Case-insensitive lookup preserves canonical parameter names
        val mixedCaseResp = engine.buildM3CapabilitiesResponse(
            "wfd_presentation_url\r\nWFD_CLIENT_RTP_PORTS\r\nINTEL_SINK_DEVICE_URL\r\n",
            "192.168.49.1"
        )
        assertTrue(mixedCaseResp.contains("wfd_presentation_URL: rtsp://192.168.49.1/wfd1.0/streamid=0 none\r\n"))
        assertTrue(mixedCaseResp.contains("wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 19001 mode=play\r\n"))
        assertTrue(mixedCaseResp.contains("intel_sink_device_URL: https://localhost/\r\n"))
    }

    @Test
    fun rtspDirectConnectParserValidatesHostPortAndRejectsSelfOrAdbPort() {
        val okDefault = RtspSessionEngine.parseDirectConnectTarget(
            rawInput = "192.168.0.50",
            defaultPort = 7236,
            localLanIp = "192.168.0.133",
            wirelessAdbPort = 40377
        )
        assertTrue(okDefault.isValid)
        assertEquals("192.168.0.50", okDefault.ip)
        assertEquals(7236, okDefault.port)

        val okExplicitPort = RtspSessionEngine.parseDirectConnectTarget(
            rawInput = "rtsp://192.168.0.55:7238/wfd1.0",
            defaultPort = 7236,
            localLanIp = "192.168.0.133",
            wirelessAdbPort = 40377
        )
        assertTrue(okExplicitPort.isValid)
        assertEquals("192.168.0.55", okExplicitPort.ip)
        assertEquals(7238, okExplicitPort.port)

        val selfIpRejected = RtspSessionEngine.parseDirectConnectTarget(
            rawInput = "192.168.0.133:40377",
            defaultPort = 7236,
            localLanIp = "192.168.0.133",
            wirelessAdbPort = 40377
        )
        assertFalse(selfIpRejected.isValid)
        assertTrue(selfIpRejected.error.contains("own Wi-Fi IP"))

        val adbPortRejected = RtspSessionEngine.parseDirectConnectTarget(
            rawInput = "192.168.0.50:40377",
            defaultPort = 7236,
            localLanIp = "192.168.0.133",
            wirelessAdbPort = 40377
        )
        assertFalse(adbPortRejected.isValid)
        assertTrue(adbPortRejected.error.contains("ADB port"))

        val badIpv4Rejected = RtspSessionEngine.parseDirectConnectTarget("192.168.0.999")
        assertFalse(badIpv4Rejected.isValid)
    }

    @Test
    fun miceFriendlyNameDecodesUtf16LeBeAndStripsBomAndNulls() {
        val plainLe = "Desktop-PC\u0000".toByteArray(Charsets.UTF_16LE)
        assertEquals("Desktop-PC", MiceDnsCodec.decodeFriendlyName(plainLe))

        val bomLe = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "My-PC\u0000".toByteArray(Charsets.UTF_16LE)
        assertEquals("My-PC", MiceDnsCodec.decodeFriendlyName(bomLe))

        val bomBe = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "Mac-Win".toByteArray(Charsets.UTF_16BE)
        assertEquals("Mac-Win", MiceDnsCodec.decodeFriendlyName(bomBe))

        val oddUtf8 = "PC1".toByteArray(Charsets.UTF_8)
        assertEquals("PC1", MiceDnsCodec.decodeFriendlyName(oddUtf8))
    }

    @Test
    fun edidCustomResolutionAndRefreshRatesHaveValidCtaDtdAndChecksums() {
        fun dtdWidth(b: ByteArray, off: Int): Int =
            (b[off + 2].toInt() and 0xFF) or (((b[off + 4].toInt() ushr 4) and 0x0F) shl 8)

        fun dtdHeight(b: ByteArray, off: Int): Int =
            (b[off + 5].toInt() and 0xFF) or (((b[off + 7].toInt() ushr 4) and 0x0F) shl 8)

        fun dtdPixelClock10kHz(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

        fun assertChecksumZero(block: ByteArray) {
            var sum = 0
            for (byteVal in block) sum += (byteVal.toInt() and 0xFF)
            assertEquals(0, sum and 0xFF)
        }

        val b0_60 = EdidBuilder.buildBaseBlock(2000, 1200, 60, "TabS6")
        val b1_60 = EdidBuilder.buildCtaExtensionBlock(2000, 1200, 60)
        assertChecksumZero(b0_60)
        assertChecksumZero(b1_60)
        val dtdStart = b1_60[2].toInt() and 0xFF
        assertEquals(37, dtdStart) // Audio(4B) + Video(9B) + Speaker(4B) + HDMI1.4 VSDB(8B) + HF-VSDB(8B)
        // Verify HDMI 1.4 VSDB (340 MHz) & HDMI Forum VSDB (600 MHz) OUIs and max clocks
        assertEquals(0x03, b1_60[22].toInt() and 0xFF)
        assertEquals(0x0C, b1_60[23].toInt() and 0xFF)
        assertEquals(0x00, b1_60[24].toInt() and 0xFF)
        assertEquals(0x44, b1_60[28].toInt() and 0xFF) // 340 MHz
        assertEquals(0xD8, b1_60[30].toInt() and 0xFF)
        assertEquals(0x5D, b1_60[31].toInt() and 0xFF)
        assertEquals(0xC4, b1_60[32].toInt() and 0xFF)
        assertEquals(0x78, b1_60[34].toInt() and 0xFF) // 600 MHz

        assertEquals(2000, dtdWidth(b0_60, 54))
        assertEquals(1200, dtdHeight(b0_60, 54))
        assertEquals(2000, dtdWidth(b1_60, dtdStart))
        assertEquals(1200, dtdHeight(b1_60, dtdStart))
        assertEquals(16, b1_60[9].toInt() and 0x7F) // VIC 16 (1080p60 native bit 0x80)
        assertEquals(63, b1_60[10].toInt() and 0xFF) // VIC 63 (1080p120)
        assertEquals(31, b1_60[11].toInt() and 0xFF) // VIC 31 (1080p50)
        assertEquals(34, b1_60[12].toInt() and 0xFF) // VIC 34 (1080p30)
        assertEquals(4, b1_60[13].toInt() and 0xFF) // VIC 4 (720p60)
        assertEquals(47, b1_60[14].toInt() and 0xFF) // VIC 47 (720p120)
        assertEquals(97, b1_60[15].toInt() and 0xFF) // VIC 97 (3840x2160p60)
        assertEquals(95, b1_60[16].toInt() and 0xFF) // VIC 95 (3840x2160p30)
        // Verify 90Hz (dtdStart), 50Hz (+18), and 30Hz (+36) DTD pixel clocks are ordered properly (60/120Hz are in Block 0)
        assertTrue(dtdPixelClock10kHz(b1_60, dtdStart) > dtdPixelClock10kHz(b1_60, dtdStart + 18))
        assertTrue(dtdPixelClock10kHz(b1_60, dtdStart + 18) > dtdPixelClock10kHz(b1_60, dtdStart + 36))
        assertEquals(2560, dtdWidth(b1_60, dtdStart + 54))
        assertEquals(1600, dtdHeight(b1_60, dtdStart + 54))
        assertEquals(2560, dtdWidth(b1_60, dtdStart + 72))
        assertEquals(1440, dtdHeight(b1_60, dtdStart + 72))

        val b0_120 = EdidBuilder.buildBaseBlock(2000, 1200, 120, "TabS6")
        val b1_120 = EdidBuilder.buildCtaExtensionBlock(2000, 1200, 120)
        assertChecksumZero(b0_120)
        assertChecksumZero(b1_120)
        assertTrue(dtdPixelClock10kHz(b0_120, 54) > dtdPixelClock10kHz(b0_60, 54))

        val b1_2560 = EdidBuilder.buildCtaExtensionBlock(2560, 1600, 60)
        assertChecksumZero(b1_2560)
        assertEquals(2560, dtdWidth(b1_2560, dtdStart))
        assertEquals(1600, dtdHeight(b1_2560, dtdStart))
        assertEquals(1920, dtdWidth(b1_2560, dtdStart + 54))
        assertEquals(1200, dtdHeight(b1_2560, dtdStart + 54))
    }

    @Test
    fun rtspM3CapabilitiesIncludeAudioPrefMsWfdpeAndMaxRes() {
        val dummyCb = object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        }
        val engine = RtspSessionEngine(7236, 19000, dummyCb)
        val query = (
            "wfd_video_formats\r\nwfd_audio_codecs\r\n" +
                "microsoft_latency_management_capability\r\n" +
                "microsoft_format_change_capability\r\n"
            )

        engine.config = RtspSessionEngine.VideoProfileConfig(
            deviceName = "TabS6",
            edidWidth = 2000,
            edidHeight = 1200,
            edidRefreshHz = 60,
            lowLatencyBaselineOnly = false,
            audioCodecPref = "aac",
            streamPreset = "max_quality"
        )
        val respAac = engine.buildM3CapabilitiesResponse(query, "192.168.49.1")
        val vTuples = respAac.lines().first { it.startsWith("wfd_video_formats:") }
            .substringAfter(':').trim().split(',')
        val vTokens = vTuples[0].trim().split(' ')
        assertEquals("e9", vTokens[0])
        assertEquals("01", vTokens[1])
        assertEquals("02", vTokens[2])
        assertEquals("FF", vTokens[3]) // 2000x1200@60/90/120 VFR uses Level 5.2 (FF)
        assertEquals("07d0", vTokens[11]) // 2000
        assertEquals("04b0", vTokens[12]) // 1200
        assertTrue(respAac.contains("wfd_audio_codecs: AAC 00000001 00, LPCM 00000002 00\r\n"))
        // [MS-WFDPE] Section 2.2.15: M3 capability token must be "supported" or "none"
        assertTrue(respAac.contains("microsoft_latency_management_capability: supported\r\n"))
        assertEquals("normal", RtspSessionEngine.resolveStreamParams(engine.config).msLatencyMode)
        assertTrue(respAac.contains("microsoft_format_change_capability: supported\r\n"))

        engine.config = engine.config.copy(edidRefreshHz = 30, audioCodecPref = "lpcm", streamPreset = "game_mode")
        val resp30 = engine.buildM3CapabilitiesResponse(query, "192.168.49.1")
        val vTokens30 = resp30.lines().first { it.startsWith("wfd_video_formats:") }
            .substringAfter(':').trim().split(',')[0].trim().split(' ')
        assertEquals("e1", vTokens30[0])
        assertTrue(resp30.contains("wfd_audio_codecs: LPCM 00000002 00\r\n"))
        assertTrue(resp30.contains("microsoft_latency_management_capability: supported\r\n"))
        assertEquals("low", RtspSessionEngine.resolveStreamParams(engine.config).msLatencyMode)
    }

    @Test
    fun rtpMpegTsDemuxerParsesWfdLpcmAndAdtsAudioHeaders() {
        assertEquals(48000 to 2, RtpMpegTsDemuxer.parseWfdLpcmHeader(byteArrayOf(0xA0.toByte(), 0x00, 0x00, 0x11)))
        assertEquals(44100 to 2, RtpMpegTsDemuxer.parseWfdLpcmHeader(byteArrayOf(0xA0.toByte(), 0x00, 0x00, 0x09)))
        assertEquals(48000 to 1, RtpMpegTsDemuxer.parseWfdLpcmHeader(byteArrayOf(0xA0.toByte(), 0x00, 0x00, 0x10)))

        // ADTS header: freqIdx=3 (48kHz), chCfg=2 (stereo)
        val adts48kStereo = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), ((1 shl 6) or (3 shl 2)).toByte(), (2 shl 6).toByte(), 0, 0, 0)
        assertEquals(48000 to 2, RtpMpegTsDemuxer.parseAdtsAudioConfig(adts48kStereo))

        // ADTS header: freqIdx=4 (44.1kHz), chCfg=1 (mono)
        val adts44kMono = byteArrayOf(0xFF.toByte(), 0xF1.toByte(), ((1 shl 6) or (4 shl 2)).toByte(), (1 shl 6).toByte(), 0, 0, 0)
        assertEquals(44100 to 1, RtpMpegTsDemuxer.parseAdtsAudioConfig(adts44kMono))
    }

    @Test
    fun uibcClientAutoReleasesPenInRangeBeforeTouchMouseAndConsumer() {
        val packets = ArrayList<ByteArray>()
        val client = UibcClient { _, _ -> }
        client.setKbdMouseMode("auto_boot_hidc")
        client.testPacketSink = { pkt -> packets.add(pkt) }

        // 1. Stylus InRange -> Touch must prepend Stylus flags=0 inRange=0 packet before MultiTouch
        client.sendStylusReport(flags = 0x11, x = 10000, y = 12000, pressure = 2048, tiltX = 0, tiltY = 0, scanTime100Us = 100)
        packets.clear()
        client.sendMultiTouchReport(
            listOf(UibcClient.TouchPoint(slotId = 0, tipDown = true, confidence = true, normX = 16000, normY = 18000)),
            scanTime100Us = 200
        )
        assertEquals(2, packets.size)
        assertEquals(UibcClient.HID_TYPE_GESTURE, packets[0][5].toInt() and 0xFF)
        assertEquals(0x14, packets[0][9].toInt() and 0xFF)
        assertEquals(0x00, packets[0][10].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_MULTITOUCH, packets[1][5].toInt() and 0xFF)
        assertEquals(0x13, packets[1][9].toInt() and 0xFF)

        // 2. Stylus InRange -> Mouse must prepend Stylus flags=0 packet before 6-byte Report ID 0x28 Mouse report (9 + 6 = 15 -> padded to 16 bytes)
        client.sendStylusReport(flags = 0x10, x = 5000, y = 6000, pressure = 0, tiltX = 0, tiltY = 0, scanTime100Us = 300)
        packets.clear()
        client.sendMouseReport(buttons = 1, dx = 12, dy = -4, vWheel = 0, hWheel = 0)
        assertEquals(2, packets.size)
        assertEquals(UibcClient.HID_TYPE_GESTURE, packets[0][5].toInt() and 0xFF)
        assertEquals(0x00, packets[0][10].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_MOUSE, packets[1][5].toInt() and 0xFF)
        assertEquals(16, packets[1].size)
        assertEquals(6, ((packets[1][7].toInt() and 0xFF) shl 8) or (packets[1][8].toInt() and 0xFF)) // HID payload length is 6
        assertEquals(0x28, packets[1][9].toInt() and 0xFF) // Report ID 0x28
        assertEquals(0x01, packets[1][10].toInt() and 0xFF) // buttons byte at index 10
        assertEquals(12, packets[1][11].toInt())           // dx at index 11

        // 3. Keyboard Right-Ctrl modifier bit (0xE4 -> 0x10) in 8-byte No-Report-ID Boot Keyboard report (9 + 8 = 17 -> padded to 18 bytes) and Consumer Control tap
        packets.clear()
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0xE4, pressed = true)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0xE4, pressed = false)
        assertEquals(2, packets.size)
        assertEquals(UibcClient.HID_TYPE_KEYBOARD, packets[0][5].toInt() and 0xFF)
        assertEquals(18, packets[0].size)
        assertEquals(8, ((packets[0][7].toInt() and 0xFF) shl 8) or (packets[0][8].toInt() and 0xFF)) // HID payload length remains 8
        assertEquals(0x10, packets[0][9].toInt() and 0xFF) // modifier byte at index 9 (no Report ID)
        assertEquals(0x00, packets[1][9].toInt() and 0xFF)

        packets.clear()
        client.sendConsumerReport(0x00CD)
        assertEquals(2, packets.size)
        assertEquals(UibcClient.HID_TYPE_CONSUMER, packets[0][5].toInt() and 0xFF)
        assertEquals(0x2A, packets[0][9].toInt() and 0xFF)
        assertEquals(0xCD, packets[0][10].toInt() and 0xFF)
        assertEquals(0x00, packets[1][10].toInt() and 0xFF)
    }

    @Test
    fun hidKeyMapperMapsModifiersKeysNumpadAndConsumerUsages() {
        val modMask = HidKeyMapper.modifierMaskFromMetaState(
            KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_ALT_RIGHT_ON or KeyEvent.META_META_LEFT_ON
        )
        assertEquals(0x01 or 0x40 or 0x08, modMask)

        assertEquals(0x04, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_A))
        assertEquals(0x1D, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_Z))
        assertEquals(0x1E, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_1))
        assertEquals(0x27, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_0))
        assertEquals(0x3A, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_F1))
        assertEquals(0x45, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_F12))
        assertEquals(0x52, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(0x5D, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_NUMPAD_5))
        assertEquals(0xE4, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_CTRL_RIGHT))

        assertEquals(0x00E9, HidKeyMapper.mapKeyCodeToConsumerUsage(KeyEvent.KEYCODE_VOLUME_UP))
        assertEquals(0x00CD, HidKeyMapper.mapKeyCodeToConsumerUsage(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE))
    }

    @Test
    fun nativeSurfaceDecoderClassifiesConfigOnlyVsInlineSpsPpsWithVclSlices() {
        // 1. Standalone SPS (7) + PPS (8) -> config only (BUFFER_FLAG_CODEC_CONFIG)
        val configOnlyAu = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xE0.toByte(), 0x1F,
            0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte()
        )
        val configRes = NativeSurfaceDecoder.inspectAnnexBNals(configOnlyAu)
        assertTrue(configRes.hasSps)
        assertTrue(configRes.hasPps)
        assertFalse(configRes.hasVcl)
        assertFalse(configRes.hasIdr)
        assertTrue(configRes.isConfigOnly)
        assertNotNull(configRes.spsAnnexB)
        assertNotNull(configRes.ppsAnnexB)

        // 2. Inline SPS + PPS + non-IDR P-slice (nal=1) -> must NOT set isConfigOnly
        val inlinePFrameAu = configOnlyAu + byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22, 0x11
        )
        val pRes = NativeSurfaceDecoder.inspectAnnexBNals(inlinePFrameAu)
        assertTrue(pRes.hasSps)
        assertTrue(pRes.hasPps)
        assertTrue(pRes.hasVcl)
        assertFalse(pRes.hasIdr)
        assertFalse(pRes.isConfigOnly)

        // 3. Inline SPS + PPS + IDR slice (nal=5) -> hasIdr & hasVcl, not config-only
        val idrAu = configOnlyAu + byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21
        )
        val idrRes = NativeSurfaceDecoder.inspectAnnexBNals(idrAu)
        assertTrue(idrRes.hasIdr)
        assertTrue(idrRes.hasVcl)
        assertFalse(idrRes.isConfigOnly)
    }

    @Test
    fun hidKeyMapperMapsAsciiImeCharactersIncludingShiftedSymbols() {
        assertEquals(0x00 to 0x04, HidKeyMapper.mapCharToHidKey('a'))
        assertEquals(0x02 to 0x04, HidKeyMapper.mapCharToHidKey('A'))
        assertEquals(0x02 to 0x1D, HidKeyMapper.mapCharToHidKey('Z'))
        assertEquals(0x00 to 0x1E, HidKeyMapper.mapCharToHidKey('1'))
        assertEquals(0x00 to 0x27, HidKeyMapper.mapCharToHidKey('0'))
        assertEquals(0x02 to 0x1E, HidKeyMapper.mapCharToHidKey('!'))
        assertEquals(0x02 to 0x1F, HidKeyMapper.mapCharToHidKey('@'))
        assertEquals(0x02 to 0x2D, HidKeyMapper.mapCharToHidKey('_'))
        assertEquals(0x02 to 0x38, HidKeyMapper.mapCharToHidKey('?'))
        assertEquals(0x00 to 0x28, HidKeyMapper.mapCharToHidKey('\n'))
        assertEquals(0x00 to 0x2A, HidKeyMapper.mapCharToHidKey('\b'))
        assertEquals(0x00 to 0x2C, HidKeyMapper.mapCharToHidKey(' '))
        assertNull(HidKeyMapper.mapCharToHidKey('\u00E9'))
    }

    @Test
    fun sinkPreferencesResolvesNativePresetsCustomSizesAndRefreshRates() {
        assertEquals(2000 to 1200, SinkPreferences.computeNativeRounded(2000, 1200))
        assertEquals(1920 to 1200, SinkPreferences.Snapshot().resolveTargetResolution(1200, 2000))
        assertEquals(2560 to 1440, SinkPreferences.Snapshot().resolveTargetResolution(1220, 2712))
        assertEquals(1920 to 1080, SinkPreferences.Snapshot(resPreset = "1920x1080").resolveTargetResolution(2000, 1200))
        assertEquals(
            1600 to 1000,
            SinkPreferences.Snapshot(resPreset = "custom", customWidth = 1601, customHeight = 1001)
                .resolveTargetResolution(2000, 1200)
        )
        assertEquals(120, SinkPreferences.Snapshot().resolveTargetRefreshHz())
        assertEquals(120, SinkPreferences.Snapshot(refreshHzPreset = "custom", customHz = 120).resolveTargetRefreshHz())
        assertEquals(144, SinkPreferences.Snapshot(refreshHzPreset = "custom", customHz = 999).resolveTargetRefreshHz())
        assertTrue(SinkPreferences.Snapshot().statsShowFps)
        assertFalse(SinkPreferences.Snapshot().statsShowCodec)
        assertTrue(SinkPreferences.Snapshot().statsShowBattery)
        assertTrue(SinkPreferences.Snapshot().oledBurnInGuard)
    }

    @Test
    fun rtspUibcCapabilitiesParserHandlesHybridHidcAndGenericLists() {
        val hybrid = RtspSessionEngine.parseUibcCapabilitiesLine(
            "wfd_uibc_capability: input_category_list=GENERIC, HIDC;generic_cap_list=Keyboard, Mouse;hidc_cap_list=MultiTouch/USB, Gesture/USB;port=50000"
        )!!
        assertEquals(50000, hybrid.port)
        assertTrue(hybrid.hasHidc)
        assertTrue(hybrid.hasGeneric)
        assertTrue(hybrid.genericKeyboard)
        assertTrue(hybrid.genericMouse)
        assertFalse(hybrid.hidcKeyboard)
        assertFalse(hybrid.hidcMouse)
        assertTrue(hybrid.hidcMultiTouch)
        assertTrue(hybrid.hidcGesture)

        val hidcOnly = RtspSessionEngine.parseUibcCapabilitiesLine(
            "input_category_list=GENERIC, HIDC;generic_cap_list=none;hidc_cap_list=Keyboard/USB, Mouse/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB;port=50001"
        )!!
        assertEquals(50001, hidcOnly.port)
        assertTrue(hidcOnly.hasHidc)
        assertFalse(hidcOnly.hasGeneric)
        assertTrue(hidcOnly.hidcKeyboard)
        assertTrue(hidcOnly.hidcMouse)
        assertTrue(hidcOnly.hidcMultiTouch)
        assertTrue(hidcOnly.hidcGesture)
        assertTrue(hidcOnly.hidcRemoteControl)

        assertNull(RtspSessionEngine.parseUibcCapabilitiesLine("none"))
    }

    @Test
    fun uibcClientSplits10FingerMultiTouchAndSupportsGenericFallback() {
        val packets = ArrayList<ByteArray>()
        val client = UibcClient { _, _ -> }
        client.testPacketSink = { pkt -> packets.add(pkt) }

        val tenFingers = (0 until 10).map { idx ->
            UibcClient.TouchPoint(
                slotId = idx,
                tipDown = true,
                confidence = true,
                normX = 1000 + idx * 1000,
                normY = 2000 + idx * 500
            )
        }
        client.sendMultiTouchReport(tenFingers, scanTime100Us = 4242)
        assertEquals(2, packets.size)
        // Batch 1: ContactCount=10 at report byte 1 (packet index 10)
        assertEquals(UibcClient.HID_TYPE_MULTITOUCH, packets[0][5].toInt() and 0xFF)
        assertEquals(0x13, packets[0][9].toInt() and 0xFF)
        assertEquals(10, packets[0][10].toInt() and 0xFF)
        // Batch 2: ContactCount=0 at report byte 1 for second 5-finger hybrid chunk
        assertEquals(UibcClient.HID_TYPE_MULTITOUCH, packets[1][5].toInt() and 0xFF)
        assertEquals(0x13, packets[1][9].toInt() and 0xFF)
        assertEquals(0, packets[1][10].toInt() and 0xFF)

        // Switch negotiated caps to GENERIC Keyboard + Mouse + MultiTouch
        packets.clear()
        client.setVideoDimensions(2000, 1200)
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = false,
                hasGeneric = true,
                genericTypes = setOf("keyboard", "mouse", "multitouch")
            )
        )

        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x04, pressed = true, genericKeyCode = 'a'.code)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x04, pressed = false, genericKeyCode = 'a'.code)
        assertEquals(2, packets.size)
        assertEquals(12, packets[0].size)
        assertEquals(0x00, packets[0][1].toInt() and 0xFF) // GENERIC category
        assertEquals(UibcClient.GENERIC_KEY_DOWN, packets[0][4].toInt() and 0xFF)
        assertEquals('a'.code, ((packets[0][8].toInt() and 0xFF) shl 8) or (packets[0][9].toInt() and 0xFF))
        assertEquals(UibcClient.GENERIC_KEY_UP, packets[1][4].toInt() and 0xFF)

        packets.clear()
        client.sendMouseReport(buttons = 1, dx = 10, dy = -5, vWheel = 1, hWheel = 0)
        assertEquals(2, packets.size)
        assertEquals(UibcClient.GENERIC_TOUCH_DOWN, packets[0][4].toInt() and 0xFF)
        assertEquals(970, ((packets[0][9].toInt() and 0xFF) shl 8) or (packets[0][10].toInt() and 0xFF))
        assertEquals(595, ((packets[0][11].toInt() and 0xFF) shl 8) or (packets[0][12].toInt() and 0xFF))
        assertEquals(UibcClient.GENERIC_SCROLL_VERTICAL, packets[1][4].toInt() and 0xFF)
        assertEquals(0x6001, ((packets[1][7].toInt() and 0xFF) shl 8) or (packets[1][8].toInt() and 0xFF))
    }

    @Test
    fun hidKeyMapperMapsAbnt2ScanCodesInternationalKeysAndGenericAscii() {
        assertEquals(0x87, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_RO))
        assertEquals(0x89, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_YEN))
        assertEquals(0x85, HidKeyMapper.mapKeyCodeToHidUsage(KeyEvent.KEYCODE_NUMPAD_COMMA))
        assertEquals(0x64, HidKeyMapper.scanCodeToHidUsage(86)) // ABNT2 Non-US \ |
        assertEquals(0x87, HidKeyMapper.scanCodeToHidUsage(89)) // ABNT2 / ?
        assertEquals(0x04, HidKeyMapper.scanCodeToHidUsage(30)) // A
        assertEquals(0xE3, HidKeyMapper.scanCodeToHidUsage(125)) // Left Meta/Win
        assertEquals(0x0221, HidKeyMapper.mapKeyCodeToConsumerUsage(KeyEvent.KEYCODE_SEARCH))
        assertEquals(0x0D, HidKeyMapper.genericAsciiFromKeyEvent(KeyEvent.KEYCODE_ENTER, 0))
        assertEquals('A'.code, HidKeyMapper.genericAsciiFromKeyEvent(KeyEvent.KEYCODE_A, 'A'.code))
    }

    @Test
    fun rtpMpegTsDemuxerFlushesSingleFrameImmediatelyOnRtpMarkerBit() {
        var flushedCount = 0
        var flushedKeyframe = false
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
                flushedCount++
                flushedKeyframe = isKeyframe
            }

            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit

            override fun onPacketLossDetected(lostDelta: Int) = Unit
            override fun onLog(level: String, message: String) = Unit
        })

        val pesPayload = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
            0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x33,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()
        )
        val ts1 = ByteArray(188).apply {
            this[0] = 0x47
            this[1] = 0x50
            this[2] = 0x11
            this[3] = 0x10
            System.arraycopy(pesPayload, 0, this, 4, pesPayload.size)
        }
        // Build RTP header (12 bytes) with V=2 (0x80) and M=1 (0x80 | 33 = 0xA1)
        val rtpHeader = byteArrayOf(
            0x80.toByte(), 0xA1.toByte(), 0x00, 0x01,
            0x00, 0x00, 0x03, 0xE8.toByte(),
            0x12, 0x34, 0x56, 0x78
        )
        demuxer.processUdpDatagram(rtpHeader + ts1, 12 + 188)

        // Frame must flush immediately on RTP M=1 without waiting for a second frame's PES header!
        assertEquals(1, flushedCount)
        assertTrue(flushedKeyframe)
    }

    @Test
    fun nativeSurfaceDecoderInspectsHevcAnnexBNalUnits() {
        // HEVC VPS (32 -> byte0 = 32<<1 = 0x40), SPS (33 -> 0x42), PPS (34 -> 0x44)
        val hevcConfigAu = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x40, 0x01, 0x0C, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x42, 0x01, 0x01, 0x01,
            0x00, 0x00, 0x00, 0x01, 0x44, 0x01, 0xC1.toByte(), 0x73
        )
        val cfgRes = NativeSurfaceDecoder.inspectAnnexBNals(hevcConfigAu, isHevc = true)
        assertTrue(cfgRes.hasSps)
        assertTrue(cfgRes.hasPps)
        assertFalse(cfgRes.hasVcl)
        assertTrue(cfgRes.isConfigOnly)

        // Add HEVC IDR_W_RADL (nalType=19 -> byte0 = 19<<1 = 0x26)
        val hevcIdrAu = hevcConfigAu + byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x26, 0x01, 0xAF.toByte(), 0x12
        )
        val idrRes = NativeSurfaceDecoder.inspectAnnexBNals(hevcIdrAu, isHevc = true)
        assertTrue(idrRes.hasIdr)
        assertTrue(idrRes.hasVcl)
        assertFalse(idrRes.isConfigOnly)
    }

    @Test
    fun uibcClientSupportsBootMouseStylusMouseHybridGamepadAndEmulatedWasdMouseMode() {
        val packets = ArrayList<ByteArray>()
        val client = UibcClient { _, _ -> }
        client.setKbdMouseMode("auto_boot_hidc")
        client.testPacketSink = { pkt -> packets.add(pkt) }

        // auto_boot_hidc sends 6-byte Report ID 0x28 Mouse report (9 header + 6 report = 15 -> padded to 16 bytes)
        client.sendMouseReport(buttons = 1, dx = 5, dy = -3, vWheel = 1, hWheel = 2)
        assertEquals(1, packets.size)
        assertEquals(16, packets[0].size)
        assertEquals(0x28, packets[0][9].toInt() and 0xFF)
        assertEquals(0x01, packets[0][10].toInt() and 0xFF) // buttons byte at index 10
        assertEquals(2, packets[0][14].toInt())

        // Stylus-Mouse Hybrid mode ("stylus_mouse_hidc") routes mouse movement & clicks over Stylus (0x14)
        packets.clear()
        client.setKbdMouseMode("stylus_mouse_hidc")
        client.updateGenericCursorPosition(12345, 23456)
        client.sendMouseReport(buttons = 1, dx = 5, dy = -3, vWheel = 0, hWheel = 0)
        assertTrue(packets.any { (it[5].toInt() and 0xFF) == UibcClient.HID_TYPE_GESTURE && (it[9].toInt() and 0xFF) == 0x14 && (it[10].toInt() and 0xFF) == 0x11 })

        // Extended mode ("hidc_extended") sends 6-byte Mouse report including 0x28 Report ID and horizontal wheel (9 + 6 = 15 -> padded to 16 bytes)
        packets.clear()
        client.setKbdMouseMode("hidc_extended")
        client.sendMouseReport(buttons = 1, dx = 5, dy = -3, vWheel = 1, hWheel = 2)
        val extPkt = packets.last()
        assertEquals(16, extPkt.size)
        assertEquals(0x28, extPkt[9].toInt() and 0xFF)
        assertEquals(2, extPkt[14].toInt())

        // Gamepad fallback when Joystick is not negotiated vs when negotiated
        packets.clear()
        client.setKbdMouseMode("auto_boot_hidc")
        client.setControllerMode("auto")
        val aMapping = HidKeyMapper.mapGamepadKeyCode(KeyEvent.KEYCODE_BUTTON_A)!!
        assertEquals(0, aMapping.first)
        assertEquals(0x2C, aMapping.second) // Space
        client.sendGamepadButton(aMapping.first, aMapping.second, pressed = true)
        assertFalse(packets.any { (it[5].toInt() and 0xFF) == UibcClient.HID_TYPE_JOYSTICK })
        assertTrue(packets.any { (it[5].toInt() and 0xFF) == UibcClient.HID_TYPE_MOUSE && (it[9].toInt() and 0xFF) == 0x2B })

        packets.clear()
        client.setControllerMode("emulate_kb_mouse")
        client.sendGamepadButton(aMapping.first, aMapping.second, pressed = true)
        assertTrue(packets.any { (it[5].toInt() and 0xFF) == UibcClient.HID_TYPE_KEYBOARD && it.size == 18 && (it[11].toInt() and 0xFF) == 0x2C })
        client.setControllerMode("auto")

        packets.clear()
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = false,
                hidcTypes = setOf("keyboard", "mouse", "multitouch", "gesture", "remotecontrol", "joystick")
            )
        )
        client.sendGamepadButton(aMapping.first, aMapping.second, pressed = true)
        assertTrue(packets.any { (it[5].toInt() and 0xFF) == UibcClient.HID_TYPE_JOYSTICK && (it[9].toInt() and 0xFF) == 0x2B })
    }

    @Test
    fun rtpMpegTsDemuxerCoalescesMultiPesSlicesWithSamePtsIntoSingleAccessUnit() {
        val flushedUnits = ArrayList<ByteArray>()
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
                flushedUnits.add(annexBData)
            }

            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit

            override fun onPacketLossDetected(lostDelta: Int) = Unit
            override fun onLog(level: String, message: String) = Unit
        })

        // PES 1: PTS=90000 (1s), SPS + Slice 0, RTP M=0
        val pes1 = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x80.toByte(), 0x05,
            0x21, 0x00, 0x05, 0xBF.toByte(), 0x21, // 90kHz PTS = 90000
            0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x33,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()
        )
        // PES 2: Same PTS=90000 (1s), Slice 1, RTP M=1
        val pes2 = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x80.toByte(), 0x05,
            0x21, 0x00, 0x05, 0xBF.toByte(), 0x21, // same 90kHz PTS = 90000
            0x00, 0x00, 0x00, 0x01, 0x65, 0x01, 0x99.toByte()
        )
        val ts1 = ByteArray(188).apply {
            this[0] = 0x47; this[1] = 0x50; this[2] = 0x11; this[3] = 0x10
            System.arraycopy(pes1, 0, this, 4, pes1.size)
        }
        val ts2 = ByteArray(188).apply {
            this[0] = 0x47; this[1] = 0x50; this[2] = 0x11; this[3] = 0x11
            System.arraycopy(pes2, 0, this, 4, pes2.size)
        }
        val rtp1 = byteArrayOf(0x80.toByte(), 0x21, 0x00, 0x01, 0x00, 0x01, 0x5F, 0x90.toByte(), 0x12, 0x34, 0x56, 0x78)
        val rtp2 = byteArrayOf(0x80.toByte(), 0xA1.toByte(), 0x00, 0x02, 0x00, 0x01, 0x5F, 0x90.toByte(), 0x12, 0x34, 0x56, 0x78)

        demuxer.processUdpDatagram(rtp1 + ts1, 12 + 188)
        assertEquals(0, flushedUnits.size) // Not flushed yet before M=1
        demuxer.processUdpDatagram(rtp2 + ts2, 12 + 188)
        assertEquals(1, flushedUnits.size) // Coalesced into a single complete frame!
    }

    @Test
    fun rtspM3StreamPresetsAndCustomTuningMatchMsWfdpeAndWfdSpecs() {
        val dummyCb = object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        }
        val engine = RtspSessionEngine(7236, 19000, dummyCb)
        val query = (
            "wfd_video_formats\r\nwfd2_video_formats\r\n" +
                "microsoft_latency_management_capability\r\n" +
                "microsoft_max_bitrate\r\nwfd_uibc_capability\r\n"
            )

        // 1. Quality Mode preset: MS-Latency=supported (live mode=normal), 200 Mbps, H.265 HEVC + H.264 CHP, WFD-Lat=0A, RTCP=supported default
        engine.config = RtspSessionEngine.VideoProfileConfig(
            deviceName = "TabS6",
            edidWidth = 2000,
            edidHeight = 1200,
            streamPreset = "max_quality",
            strictSingleOptionMode = true
        )
        val maxResp = engine.buildM3CapabilitiesResponse(
            query + "microsoft_format_change_capability\r\nmicrosoft_rtcp_capability\r\nwfd_audio_codecs\r\n",
            "192.168.49.1"
        )
        assertTrue(maxResp.contains("microsoft_latency_management_capability: supported\r\n"))
        assertEquals("normal", RtspSessionEngine.resolveStreamParams(engine.config).msLatencyMode)
        assertEquals("0A", RtspSessionEngine.resolveStreamParams(engine.config).wfdLatencyHex)
        assertTrue(maxResp.contains("microsoft_max_bitrate: 200000000\r\n"))
        assertTrue(maxResp.contains("microsoft_format_change_capability: none\r\n"))
        assertTrue(maxResp.contains("microsoft_rtcp_capability: supported\r\n"))
        assertTrue(maxResp.contains("wfd_audio_codecs: AAC 00000001 00\r\n"))
        assertTrue(maxResp.contains("input_category_list=HIDC;generic_cap_list=none;hidc_cap_list=Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB"))
        // Strict Single-Option mode keeps 1 WFD1 tuple (High Profile 02) & locks bitmasks, while WFD2 retains HEVC (02) + H.264 CHP (04)
        val maxVLine = maxResp.lines().first { it.startsWith("wfd_video_formats:") }.substringAfter(':').trim()
        assertFalse(maxVLine.contains(","))
        assertTrue(maxVLine.contains("02 FF 00010100 10020000 00000000"))
        val maxWfd2Line = maxResp.lines().first { it.startsWith("wfd2_video_formats:") }.substringAfter(':').trim()
        assertTrue(maxWfd2Line.contains(","))
        assertEquals("02", maxWfd2Line.split(',')[0].trim().split(' ')[1])

        // When strictSingleOptionMode = false (Send-All mode), advertises spec-legal WFD2 & full WFD1 bitmasks + format change support + max AAC audio
        engine.config = engine.config.copy(strictSingleOptionMode = false, streamPreset = "max_quality")
        val sendAllResp = engine.buildM3CapabilitiesResponse(
            query + "microsoft_format_change_capability\r\nwfd_audio_codecs\r\n",
            "192.168.49.1"
        )
        val sendAllVLine = sendAllResp.lines().first { it.startsWith("wfd_video_formats:") }.substringAfter(':').trim()
        assertTrue(sendAllVLine.contains(","))
        assertTrue(sendAllVLine.contains("0001FFFF 3FFFFFFF 00000FFF"))
        val sendAllWfd2Line = sendAllResp.lines().first { it.startsWith("wfd2_video_formats:") }.substringAfter(':').trim()
        val sendAllWfd2Tokens = sendAllWfd2Line.split(',')[0].trim().split(' ')
        assertEquals("0010", sendAllWfd2Tokens[3]) // Single-bit WFD2 HEVC Level 5.1 token
        assertEquals("000003FFFFFF", sendAllWfd2Tokens[4]) // Bits 0..25 only (no reserved bits)
        assertEquals("0003FFFFFFFF", sendAllWfd2Tokens[5]) // Bits 0..33 only (no reserved bit 34)
        assertTrue(sendAllResp.contains("microsoft_format_change_capability: supported\r\n"))
        assertTrue(sendAllResp.contains("wfd_audio_codecs: AAC 00000001 00, LPCM 00000002 00\r\n"))

        // 2. Fast Input Mode preset: MS-Latency=supported (live mode=low), full 200 Mbps ceiling, H.264 CBP (01), WFD-Lat=00, Slice=0000, VFR=00 when strictSingleOptionMode=true
        engine.config = RtspSessionEngine.VideoProfileConfig(
            deviceName = "TabS6",
            edidWidth = 2000,
            edidHeight = 1200,
            streamPreset = "game_mode",
            strictSingleOptionMode = true
        )
        val gameResp = engine.buildM3CapabilitiesResponse(query, "192.168.49.1")
        assertTrue(gameResp.contains("microsoft_latency_management_capability: supported\r\n"))
        assertEquals("low", RtspSessionEngine.resolveStreamParams(engine.config).msLatencyMode)
        assertTrue(gameResp.contains("microsoft_max_bitrate: 200000000\r\n"))
        val gameVLine = gameResp.lines().first { it.startsWith("wfd_video_formats:") }
        val gameTokens = gameVLine.substringAfter(':').trim().split(' ')
        assertEquals("01", gameTokens[2]) // Constrained Baseline Only (0 B-frames)
        assertEquals("00", gameTokens[7]) // 0 ms WFD decoder latency
        assertEquals("0000", gameTokens[9]) // Full-frame encoding (prevents bottom-screen slice tearing)
        assertEquals("00", gameTokens[10]) // Locked frame rate when strictSingleOptionMode=true

        // 3. Custom preset: respects user-selected custom parameters (including WFD2 HEVC 12-token spec per Miracast v2.3 Section 6.1.22)
        engine.config = RtspSessionEngine.VideoProfileConfig(
            deviceName = "TabS6",
            edidWidth = 3840,
            edidHeight = 2400,
            streamPreset = "custom",
            strictSingleOptionMode = false,
            customCodecMask = "hevc_chp_cbp",
            customLevelHex = "7F",
            customMsLatencyMode = "normal",
            customMaxBitrateMbps = 150,
            customWfdLatencyHex = "04",
            customSliceEncoding = "0001",
            customVfrFpsCtl = "01"
        )
        val customResp = engine.buildM3CapabilitiesResponse(query, "192.168.49.1")
        assertTrue(customResp.contains("microsoft_latency_management_capability: supported\r\n"))
        assertEquals("normal", RtspSessionEngine.resolveStreamParams(engine.config).msLatencyMode)
        assertTrue(customResp.contains("microsoft_max_bitrate: 150000000\r\n"))
        val wfd2Line = customResp.lines().first { it.startsWith("wfd2_video_formats:") }.substringAfter(':').trim()
        val wfd2Tuples = wfd2Line.split(',')
        assertEquals(2, wfd2Tuples.size) // Miracast v2.3 Section 6.1.22 requires mandatory H.264 (01) tuple alongside H.265 (02)
        val wfd2FirstTupleTokens = wfd2Tuples[0].trim().split(' ')
        assertEquals(12, wfd2FirstTupleTokens.size) // 12 tokens for first tuple (native + 11 codec tokens per Section 6.1.22)
        assertEquals("02", wfd2FirstTupleTokens[1]) // H.265 / HEVC codec token
        assertEquals("01", wfd2FirstTupleTokens[2]) // HEVC Main Profile token
        assertEquals("0010", wfd2FirstTupleTokens[3]) // WFD2 single-bit H.265 Level 5.1 token
        val wfd2SecondTupleTokens = wfd2Tuples[1].trim().split(' ')
        assertEquals("01", wfd2SecondTupleTokens[0]) // Mandatory H.264 fallback tuple in wfd2_video_formats
        assertEquals("0040", wfd2SecondTupleTokens[2]) // WFD2 single-bit H.264 Level 5.1 token
        val customVLine = customResp.lines().first { it.startsWith("wfd_video_formats:") }
        val customTokens = customVLine.substringAfter(':').trim().split(',')[0].trim().split(' ')
        assertEquals("02", customTokens[2])
        assertEquals("7F", customTokens[3])
        assertEquals("04", customTokens[7])
        assertEquals("0001", customTokens[9])
        assertEquals("01", customTokens[10])

        // 4. Default SinkPreferences.Snapshot() starts with Balanced Mode (mid_balanced) + HEVC + RTCP adaptive_rtcp + locked res/Hz + hidden Android mouse cursor
        val defaultSnap = SinkPreferences.Snapshot()
        assertEquals("mid_balanced", defaultSnap.streamPreset)
        assertEquals("turbo_game", defaultSnap.framePacingMode)
        assertEquals("aac", defaultSnap.audioCodecPref)
        assertEquals("ultra_low", defaultSnap.audioLatencyMode)
        assertFalse(defaultSnap.maxAudioQuality)
        assertEquals(2500, defaultSnap.idrKeepAliveMs)
        assertEquals("hevc_wfd2", defaultSnap.videoCodecProfile)
        assertEquals("adaptive_rtcp", defaultSnap.rtcpFeedbackMode)
        assertTrue(defaultSnap.strictSingleOptionMode)
        assertFalse(defaultSnap.vrrEnabled)
        assertFalse(defaultSnap.showAndroidMouseCursor)
        assertFalse(defaultSnap.overrideVolumeButtons)
        assertEquals("hold_until_idr", defaultSnap.packetLossRecoveryMode)
        assertEquals("auto", defaultSnap.preferredDecoder)
        assertTrue(defaultSnap.statsShowFps)
        assertTrue(defaultSnap.statsShowBattery)
        assertFalse(defaultSnap.statsShowProfile)
        assertFalse(defaultSnap.statsShowPreset)
        assertFalse(defaultSnap.statsShowCodec)
        assertEquals("composite_mouse_all_hid", defaultSnap.kbdMouseMode)
        assertEquals(
            UibcClient.DESC_MOUSE.size + 92,
            UibcClient.DESC_MOUSE_GAMEPAD.size
        )
        assertEquals(1, UibcClient.DESC_MOUSE_GAMEPAD.size % 2)
        assertEquals(
            UibcClient.DESC_MOUSE.size + UibcClient.DESC_KEYBOARD_INPUT_ONLY.size + UibcClient.DESC_GAMEPAD.size,
            UibcClient.DESC_MOUSE_COMPOSITE.size
        )
        assertEquals(1, UibcClient.DESC_MOUSE_COMPOSITE.size % 2)
        assertEquals(215, UibcClient.DESC_MOUSE_WDA_COMPOSITE.size)
        assertEquals(1, UibcClient.DESC_MOUSE_WDA_COMPOSITE.size % 2)
        assertEquals(221, UibcClient.DESC_CONSUMER_COMPOSITE.size)
        assertEquals(1, UibcClient.DESC_CONSUMER_COMPOSITE.size % 2)
    }

    @Test
    fun miracastV23ResolutionsVrrSingleCapabilityMasksAndPacketLossModesWork() {
        // 1. 4K & 16:10 resolution presets in SinkPreferences
        assertEquals(3840 to 2400, SinkPreferences.Snapshot(resPreset = "3840x2400").resolveTargetResolution(2000, 1200))
        assertEquals(3840 to 2160, SinkPreferences.Snapshot(resPreset = "3840x2160").resolveTargetResolution(2000, 1200))
        assertEquals(2560 to 1600, SinkPreferences.Snapshot(resPreset = "2560x1600").resolveTargetResolution(2000, 1200))
        assertEquals(1680 to 1050, SinkPreferences.Snapshot(resPreset = "1680x1050").resolveTargetResolution(2000, 1200))

        // 2. Single-capability masks for Non-Lowerable Stream Lock (WFD2 Tables 71 & 72 bit indices)
        val m1200p60 = RtspSessionEngine.resolveSingleCapabilityMasks(2000, 1200, 60)
        assertEquals("00010100", m1200p60.cea1)
        assertEquals("10020000", m1200p60.vesa1)
        assertEquals("000000000000", m1200p60.cea2) // Blocks WFD2 downgrade to 1080p60
        assertEquals("000020000000", m1200p60.vesa2) // WFD2 VESA bit 29 = 1920x1200p60

        val m4k60 = RtspSessionEngine.resolveSingleCapabilityMasks(3840, 2160, 60)
        assertEquals("00010100", m4k60.cea1)
        assertEquals("00000000", m4k60.vesa1)
        assertEquals("000000200000", m4k60.cea2) // WFD2 Table 71 bit 21 = 3840x2160p60

        val m1610_2560 = RtspSessionEngine.resolveSingleCapabilityMasks(2560, 1600, 60)
        assertEquals("10020000", m1610_2560.vesa1)
        assertEquals("000000000000", m1610_2560.cea2)
        assertEquals("000200000000", m1610_2560.vesa2) // WFD2 Table 72 bit 33 = 2560x1600p60

        // Nearest valid Miracast resolution & aspect matching across phone/tablet displays
        assertEquals(2560 to 1440, SinkPreferences.computeNearestMiracastResolution(2712, 1220))
        assertEquals(1920 to 1080, SinkPreferences.computeNearestMiracastResolution(2400, 1080))
        assertEquals(1920 to 1200, SinkPreferences.computeNearestMiracastResolution(2000, 1200))
        assertEquals(2560 to 1600, SinkPreferences.computeNearestMiracastResolution(2560, 1600))
        val mPhone2712 = RtspSessionEngine.resolveSingleCapabilityMasks(2712, 1220, 120)
        assertEquals("000080000000", mPhone2712.vesa2) // WFD2 Table 72 bit 31 = 2560x1440p60
        val mPhone2560 = RtspSessionEngine.resolveSingleCapabilityMasks(2560, 1152, 120)
        assertEquals("000000010100", mPhone2560.cea2) // 2560x1152 snaps to 1920x1080p60

        // 3. EDID VRR toggle (Continuous Frequency bit0 of byte 24)
        val b0VrrOn = EdidBuilder.buildBaseBlock(3840, 2400, 60, "TabS6", vrrEnabled = true)
        val b0VrrOff = EdidBuilder.buildBaseBlock(3840, 2400, 60, "TabS6", vrrEnabled = false)
        assertEquals(1, b0VrrOn[24].toInt() and 0x01)
        assertEquals(0, b0VrrOff[24].toInt() and 0x01)

        // 4. 60fps Packet-Loss Recovery Modes & MPEG-TS Continuity Counter discontinuity detection
        val deliveredFrames = ArrayList<Boolean>()
        var lossNotifications = 0
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
                deliveredFrames.add(isKeyframe)
            }
            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit
            override fun onPacketLossDetected(lostDelta: Int) {
                lossNotifications++
            }
            override fun onLog(level: String, message: String) = Unit
        })

        fun buildRtpTsFrame(seq: Int, cc: Int, isIdr: Boolean): ByteArray {
            val nalType = if (isIdr) 0x65.toByte() else 0x41.toByte()
            val pes = byteArrayOf(
                0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x00, 0x00,
                0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x33,
                0x00, 0x00, 0x00, 0x01, 0x68, 0xEB.toByte(), 0xEF.toByte(), 0x20,
                0x00, 0x00, 0x00, 0x01, nalType, 0x88.toByte(), 0x84.toByte()
            )
            val ts = ByteArray(188).apply {
                this[0] = 0x47
                this[1] = 0x50
                this[2] = 0x11
                this[3] = (0x10 or (cc and 0x0F)).toByte()
                System.arraycopy(pes, 0, this, 4, pes.size)
            }
            val rtp = byteArrayOf(
                0x80.toByte(), 0xA1.toByte(),
                ((seq ushr 8) and 0xFF).toByte(), (seq and 0xFF).toByte(),
                0x00, 0x00, 0x03, 0xE8.toByte(),
                0x12, 0x34, 0x56, 0x78
            )
            return rtp + ts
        }

        // Default mode: "hold_until_idr" drops damaged frame AND subsequent P-frames until next IDR
        demuxer.packetLossRecoveryMode = "hold_until_idr"
        demuxer.processUdpDatagram(buildRtpTsFrame(seq = 1, cc = 1, isIdr = true), 200)
        assertEquals(1, deliveredFrames.size)
        // Simulate RTP seq gap (seq=1 -> seq=3) on a P-frame
        demuxer.processUdpDatagram(buildRtpTsFrame(seq = 3, cc = 3, isIdr = false), 200)
        assertEquals(1, deliveredFrames.size) // Corrupted P-frame dropped
        assertTrue(lossNotifications >= 1)
        // Next intact P-frame (seq=4, cc=4) is still held back while awaitingCleanIdr=true
        demuxer.processUdpDatagram(buildRtpTsFrame(seq = 4, cc = 4, isIdr = false), 200)
        assertEquals(1, deliveredFrames.size)
        // Clean IDR (seq=5, cc=5) resumes decoding immediately
        demuxer.processUdpDatagram(buildRtpTsFrame(seq = 5, cc = 5, isIdr = true), 200)
        assertEquals(2, deliveredFrames.size)

        // Mode 2: "drop_corrupted_frame" drops only the damaged frame and resumes on the next intact P-frame
        demuxer.packetLossRecoveryMode = "drop_corrupted_frame"
        // Simulate MPEG-TS Continuity Counter discontinuity (cc=5 -> cc=9) even when RTP seq is contiguous (seq=6)
        demuxer.processUdpDatagram(buildRtpTsFrame(seq = 6, cc = 9, isIdr = false), 200)
        assertEquals(2, deliveredFrames.size) // Corrupted frame dropped due to TS CC gap!
        // Next intact P-frame (seq=7, cc=10) is delivered immediately in drop_corrupted_frame mode
        demuxer.processUdpDatagram(buildRtpTsFrame(seq = 7, cc = 10, isIdr = false), 200)
        assertEquals(3, deliveredFrames.size)

        // 5. WFD R2 TCP Transport (RFC 4571 2-byte length framing + wfd2_transport_switch / wfd2_buffer_length)
        val rtpPkt = buildRtpTsFrame(seq = 8, cc = 11, isIdr = true)
        val rfc4571Stream = java.io.ByteArrayOutputStream().apply {
            write((rtpPkt.size ushr 8) and 0xFF)
            write(rtpPkt.size and 0xFF)
            write(rtpPkt)
        }.toByteArray()
        demuxer.processRfc4571Stream(java.io.ByteArrayInputStream(rfc4571Stream))
        assertEquals(4, deliveredFrames.size)

        val tcpEngine = RtspSessionEngine(7236, 19000, object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        })
        tcpEngine.config = tcpEngine.config.copy(customTransportMode = "tcp")
        val m3TcpResp = tcpEngine.buildM3CapabilitiesResponse(
            "wfd_client_rtp_ports\r\nwfd2_buffer_length\r\nwfd2_transport_switch\r\nwfd2_audio_playback_status\r\nwfd2_video_playback_status\r\n",
            "192.168.49.1"
        )
        // Per Miracast v2.3 Section 6.1.25 NOTE (Page 127), wfd_client_rtp_ports in M3 must always be RTP/AVP/UDP;unicast
        assertTrue(m3TcpResp.contains("wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 19001 mode=play\r\n"))
        assertTrue(m3TcpResp.contains("wfd2_buffer_length: 2000\r\n"))
        assertTrue(m3TcpResp.contains("wfd2_transport_switch: RTP/AVP/TCP;unicast mode=play\r\n"))
        assertTrue(m3TcpResp.contains("wfd2_audio_playback_status: none none\r\n"))
        assertTrue(m3TcpResp.contains("wfd2_video_playback_status: none none\r\n"))
    }

    @Test
    fun rtcpSrEchoAndReceiverReportPreserveLsrAndDlsr() {
        val sr = ByteArray(28).apply {
            this[0] = 0x80.toByte() // V=2, P=0, RC=0
            this[1] = 200.toByte()  // PT=200 (Sender Report)
            this[2] = 0x00; this[3] = 0x06
            // NTP MSW bytes 8..11 = 0x12 34 56 78, LSW bytes 12..15 = 0x9A BC DE F0
            // Middle 32 bits (bytes 10..13) = 0x56789ABC
            this[8] = 0x12; this[9] = 0x34; this[10] = 0x56; this[11] = 0x78
            this[12] = 0x9A.toByte(); this[13] = 0xBC.toByte(); this[14] = 0xDE.toByte(); this[15] = 0xF0.toByte()
        }
        val logs = ArrayList<String>()
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) = Unit
            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit
            override fun onPacketLossDetected(lostDelta: Int) = Unit
            override fun onLog(level: String, message: String) {
                logs.add(message)
            }
        })
        demuxer.handleIncomingRtcpPacket(sr, sr.size, "192.168.49.1", 19001)
        assertTrue(logs.any { it.contains("56789abc", ignoreCase = true) })

        val rr = RtpMpegTsDemuxer.buildRtcpReceiverReport(
            sourceSsrc = 0x11223344,
            extendedMax = 42,
            lastSrNtpMid32 = 0x56789ABC,
            dlsr16_16 = 0x00008000 // 0.5s in 1/65536s units
        )
        assertEquals(32, rr.size)
        assertEquals(201, rr[1].toInt() and 0xFF)
        assertEquals(0, rr[12].toInt() and 0xFF) // 0% fraction lost
        assertEquals(0, rr[20].toInt() or rr[21].toInt() or rr[22].toInt() or rr[23].toInt()) // 0 jitter
        assertEquals(0x56, rr[24].toInt() and 0xFF)
        assertEquals(0x78, rr[25].toInt() and 0xFF)
        assertEquals(0x9A, rr[26].toInt() and 0xFF)
        assertEquals(0xBC, rr[27].toInt() and 0xFF)
        assertEquals(0x80, rr[30].toInt() and 0xFF)
        assertEquals(0x00, rr[31].toInt() and 0xFF)
    }

    @Test
    fun formatDimensionParserAndGenericUibcAndRtcpModesWork() {
        // WFD1 & WFD2 format selector dimension decoding prevents false 303 See Other (552)
        assertEquals(
            1920 to 1200,
            RtspSessionEngine.parseSelectedFormatDimensions(
                "e9 01 02 FF 00000000 10000000 00000000 0A 0000 0000 01 07d0 04b0",
                isWfd2 = false
            )
        )
        assertEquals(
            3840 to 2160,
            RtspSessionEngine.parseSelectedFormatDimensions(
                "a8 02 01 0010 000000200000 000000000000 000000000000 0A 0000 0000 01 01",
                isWfd2 = true
            )
        )
        assertEquals(
            2560 to 1600,
            RtspSessionEngine.parseSelectedFormatDimensions(
                "e9 02 01 0010 000000000000 000200000000 000000000000 0A 0000 0000 01 01",
                isWfd2 = true
            )
        )
        assertEquals(
            1280 to 720,
            RtspSessionEngine.parseSelectedFormatDimensions(
                "30 01 01 10 00000020 00000000 00000000 00 0000 0000 00 0500 02d0",
                isWfd2 = false
            )
        )

        val engine = RtspSessionEngine(7236, 19000, object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        })
        engine.config = RtspSessionEngine.VideoProfileConfig(
            kbdMouseMode = "generic_uibc",
            rtcpFeedbackMode = "bypass_none"
        )
        val genResp = engine.buildM3CapabilitiesResponse(
            "wfd_uibc_capability\r\nmicrosoft_rtcp_capability\r\n",
            "192.168.49.1"
        )
        assertTrue(genResp.contains("wfd_uibc_capability: input_category_list=GENERIC;generic_cap_list=Keyboard, Mouse, SingleTouch, MultiTouch;hidc_cap_list=none;port=none\r\n"))
        assertTrue(genResp.contains("microsoft_rtcp_capability: none\r\n"))

        engine.config = engine.config.copy(rtcpFeedbackMode = "adaptive_rtcp")
        val rtcpOnResp = engine.buildM3CapabilitiesResponse("microsoft_rtcp_capability\r\n", "192.168.49.1")
        assertTrue(rtcpOnResp.contains("microsoft_rtcp_capability: supported\r\n"))
    }

    @Test
    fun hybridGenericHidcM3CapabilitiesAndRtcpPortGating() {
        val engine = RtspSessionEngine(7236, 19000, object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        })

        // Default composite_mouse_all_hid omits Keyboard/USB & Joystick/USB from M3 so Mouse+Keyboard+Gamepad all route via 0x01 Multi-TLC
        val compositeAllResp = engine.buildM3CapabilitiesResponse(
            "wfd_uibc_capability\r\n",
            "192.168.49.1"
        )
        assertTrue(
            compositeAllResp.contains(
                "wfd_uibc_capability: input_category_list=HIDC;generic_cap_list=none;" +
                    "hidc_cap_list=Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB;port=none\r\n"
            )
        )

        // composite_mouse_hid includes Keyboard/USB for WDA 0x29 on 0x00 and omits Joystick/USB so Mouse+Gamepad route via 0x01
        engine.config = engine.config.copy(kbdMouseMode = "composite_mouse_hid")
        val compositeHidResp = engine.buildM3CapabilitiesResponse(
            "wfd_uibc_capability\r\n",
            "192.168.49.1"
        )
        assertTrue(
            compositeHidResp.contains(
                "wfd_uibc_capability: input_category_list=HIDC;generic_cap_list=none;" +
                    "hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB;port=none\r\n"
            )
        )

        // hybrid_generic_hidc + adaptive_rtcp advertises both GENERIC Keyboard/Mouse + full USB HIDC and RTCP port 19001
        engine.config = engine.config.copy(kbdMouseMode = "hybrid_generic_hidc")
        val adaptiveDefaultResp = engine.buildM3CapabilitiesResponse(
            "wfd_uibc_capability\r\nwfd_client_rtp_ports\r\nmicrosoft_rtcp_capability\r\n",
            "192.168.49.1"
        )
        assertTrue(
            adaptiveDefaultResp.contains(
                "wfd_uibc_capability: input_category_list=GENERIC, HIDC;generic_cap_list=Keyboard, Mouse;" +
                    "hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB, Joystick/USB;port=none\r\n"
            )
        )
        assertTrue(adaptiveDefaultResp.contains("wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 19001 mode=play\r\n"))
        assertTrue(adaptiveDefaultResp.contains("microsoft_rtcp_capability: supported\r\n"))

        // Explicit bypass_none switches wfd_client_rtp_ports secondary port to 0
        engine.config = engine.config.copy(rtcpFeedbackMode = "bypass_none")
        val bypassResp = engine.buildM3CapabilitiesResponse(
            "wfd_client_rtp_ports\r\nmicrosoft_rtcp_capability\r\n",
            "192.168.49.1"
        )
        assertTrue(bypassResp.contains("wfd_client_rtp_ports: RTP/AVP/UDP;unicast 19000 0 mode=play\r\n"))
        assertTrue(bypassResp.contains("microsoft_rtcp_capability: none\r\n"))
    }

    @Test
    fun uibcHybridRoutingRoutesPrintableAndImeViaGenericAndHotkeysViaHidc() {
        val packets = ArrayList<ByteArray>()
        val client = UibcClient { _, _ -> }
        client.setKbdMouseMode("hybrid_generic_hidc")
        client.testPacketSink = { pkt -> packets.add(pkt) }
        client.setVideoDimensions(2000, 1200)
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = true,
                genericTypes = setOf("keyboard", "mouse"),
                hidcTypes = setOf("keyboard", "mouse", "multitouch", "gesture")
            )
        )

        // 1. Printable ASCII and Portuguese 'ç' (0x00E7) route cleanly over GENERIC (1 packet per edge, zero duplicate HIDC)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x04, pressed = true, genericKeyCode = 'a'.code)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0, pressed = true, genericKeyCode = '\u00E7'.code)
        assertEquals(2, packets.size)
        assertEquals(0x00, packets[0][1].toInt() and 0xFF) // GENERIC category
        assertEquals(UibcClient.GENERIC_KEY_DOWN, packets[0][4].toInt() and 0xFF)
        assertEquals('a'.code, ((packets[0][8].toInt() and 0xFF) shl 8) or (packets[0][9].toInt() and 0xFF))
        assertEquals(0x00, packets[1][1].toInt() and 0xFF)
        assertEquals('\u00E7'.code, ((packets[1][8].toInt() and 0xFF) shl 8) or (packets[1][9].toInt() and 0xFF))

        // 2. Shortcuts with Ctrl (Ctrl+Z), F1, and pure Win key route in hybrid_generic_hidc via 9-byte Report ID 0x29 Input-Only Keyboard
        packets.clear()
        client.sendKeyboardHidReport(modifiersMask = 0x01, hidUsageId = 0x1D, pressed = true, genericKeyCode = 'z'.code)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x1D, pressed = false, genericKeyCode = 'z'.code)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x3A, pressed = true, genericKeyCode = 0)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x3A, pressed = false, genericKeyCode = 0)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0xE3, pressed = true, genericKeyCode = 0)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0xE3, pressed = false, genericKeyCode = 0)
        assertEquals(6, packets.size)
        for (pkt in packets) {
            assertEquals(UibcClient.HID_TYPE_KEYBOARD, pkt[5].toInt() and 0xFF)
            assertEquals(18, pkt.size) // 4 UIBC + 5 HIDC + 9 report = 18
            assertEquals(9, ((pkt[7].toInt() and 0xFF) shl 8) or (pkt[8].toInt() and 0xFF))
            assertEquals(0x29, pkt[9].toInt() and 0xFF)
        }
        assertEquals(0x01, packets[0][10].toInt() and 0xFF) // Ctrl mod at byte 1
        assertEquals(0x00, packets[0][11].toInt() and 0xFF) // Reserved byte 2 = 0x00
        assertEquals(0x1D, packets[0][12].toInt() and 0xFF) // Z usage at key[0] (byte 3)
        assertEquals(0x3A, packets[2][12].toInt() and 0xFF) // F1 usage at key[0]
        assertEquals(0x08, packets[4][10].toInt() and 0xFF) // Left Win modifier bit at byte 1

        // ABNT2 Ctrl+'/' (0x87) routes via HIDC and normalizes to standard USB HID '/' (0x38) instead of clamping to Context Menu (0x65)
        packets.clear()
        client.sendKeyboardHidReport(modifiersMask = 0x01, hidUsageId = 0x87, pressed = true, genericKeyCode = 0)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x87, pressed = false, genericKeyCode = 0)
        assertEquals(2, packets.size)
        assertEquals(0x38, packets[0][12].toInt() and 0xFF)
        assertEquals(0x00, packets[1][12].toInt() and 0xFF)

        // Extended mode (hidc_extended) sends 9-byte Report ID 0x29 keyboard report
        packets.clear()
        client.setKbdMouseMode("hidc_extended")
        client.sendKeyboardHidReport(modifiersMask = 0x01, hidUsageId = 0x1D, pressed = true, genericKeyCode = 'z'.code)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x1D, pressed = false, genericKeyCode = 'z'.code)
        assertEquals(2, packets.size)
        assertEquals(9, ((packets[0][7].toInt() and 0xFF) shl 8) or (packets[0][8].toInt() and 0xFF))
        assertEquals(0x29, packets[0][9].toInt() and 0xFF)
        assertEquals(0x01, packets[0][10].toInt() and 0xFF)
        assertEquals(0x1D, packets[0][12].toInt() and 0xFF)

        // Legacy Boot mode (auto_boot_hidc) sends 8-byte USB Boot Keyboard report without Report ID
        packets.clear()
        client.setKbdMouseMode("auto_boot_hidc")
        client.sendKeyboardHidReport(modifiersMask = 0x01, hidUsageId = 0x1D, pressed = true, genericKeyCode = 'z'.code)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x1D, pressed = false, genericKeyCode = 'z'.code)
        assertEquals(2, packets.size)
        assertEquals(8, ((packets[0][7].toInt() and 0xFF) shl 8) or (packets[0][8].toInt() and 0xFF))
        assertEquals(0x01, packets[0][9].toInt() and 0xFF)
        assertEquals(0x1D, packets[0][11].toInt() and 0xFF)
        client.setKbdMouseMode("hybrid_generic_hidc")

        // 3. Mouse drag emits single-route event (no double firing)
        packets.clear()
        client.sendMouseReport(buttons = 1, dx = 10, dy = -4, vWheel = 0, hWheel = 0)
        assertEquals(1, packets.size)
        assertEquals(UibcClient.GENERIC_TOUCH_DOWN, packets[0][4].toInt() and 0xFF)

        // 4. Empty all-zero press guard in HIDC-only mode drops empty pressed=true usage=0 mods=0
        packets.clear()
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = false,
                hidcTypes = setOf("keyboard", "mouse")
            )
        )
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0, pressed = true, genericKeyCode = 0)
        assertEquals(0, packets.size)
    }

    @Test
    fun windows11HidcOnlyCapsSendNativeMouseAndBootKeyboardInHybridMode() {
        val packets = ArrayList<ByteArray>()
        val client = UibcClient { _, _ -> }
        client.testPacketSink = { pkt -> packets.add(pkt) }
        client.setVideoDimensions(2000, 1200)
        // Exact M4 capability Windows 11 negotiates: generic_cap_list=none, HIDC Keyboard/Mouse/Touch/Gesture/Remote/Joystick
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = false,
                hidcTypes = setOf("keyboard", "mouse", "singletouch", "multitouch", "gesture", "remotecontrol", "joystick")
            )
        )
        client.setKbdMouseMode("hybrid_generic_hidc")

        // Microsoft WDA format uses Report ID 0x28 (6B payload) for Mouse and Report ID 0x29 (9B payload) for Keyboard
        client.sendMouseReport(buttons = 1, dx = 7, dy = -3, vWheel = 0, hWheel = 0)
        assertEquals(1, packets.size)
        assertEquals(UibcClient.HID_TYPE_MOUSE, packets[0][5].toInt() and 0xFF)
        assertEquals(6, ((packets[0][7].toInt() and 0xFF) shl 8) or (packets[0][8].toInt() and 0xFF))
        assertEquals(0x28, packets[0][9].toInt() and 0xFF)
        assertEquals(0x01, packets[0][10].toInt() and 0xFF)
        assertEquals(7, packets[0][11].toInt())

        // Hybrid mode uses 9B Input-Only 0x29 Keyboard alongside 6B Report ID 0x28 Mouse
        packets.clear()
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x04, pressed = true, genericKeyCode = 'a'.code)
        assertEquals(1, packets.size)
        assertEquals(UibcClient.HID_TYPE_KEYBOARD, packets[0][5].toInt() and 0xFF)
        assertEquals(9, ((packets[0][7].toInt() and 0xFF) shl 8) or (packets[0][8].toInt() and 0xFF))
        assertEquals(0x29, packets[0][9].toInt() and 0xFF)
        assertEquals(0x04, packets[0][12].toInt() and 0xFF)

        // composite_mouse_hid with Keyboard/USB routes Mouse (0x28) + Gamepad (0x2B) via HID_TYPE_MOUSE (0x01) and WDA Keyboard (0x29) via HID_TYPE_KEYBOARD (0x00)
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = false,
                hidcTypes = setOf("keyboard", "mouse", "multitouch", "gesture", "remotecontrol")
            )
        )
        client.setKbdMouseMode("composite_mouse_hid")
        client.setControllerMode("hidc_gamepad")
        packets.clear()
        client.sendMouseReport(buttons = 1, dx = 4, dy = 2)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x05, pressed = true)
        client.sendGamepadButton(buttonBit = 0, emulatedHidUsage = 0, pressed = true)
        assertEquals(3, packets.size)
        assertEquals(UibcClient.HID_TYPE_MOUSE, packets[0][5].toInt() and 0xFF)
        assertEquals(0x28, packets[0][9].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_KEYBOARD, packets[1][5].toInt() and 0xFF)
        assertEquals(0x29, packets[1][9].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_MOUSE, packets[2][5].toInt() and 0xFF)
        assertEquals(0x2B, packets[2][9].toInt() and 0xFF)

        // composite_mouse_all_hid routes Mouse (0x28), Input-Only Keyboard (0x29), and W3C Gamepad (0x2B) all through HID_TYPE_MOUSE (0x01)
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = false,
                hidcTypes = setOf("mouse", "multitouch", "gesture", "remotecontrol")
            )
        )
        client.setKbdMouseMode("composite_mouse_all_hid")
        client.setControllerMode("hidc_gamepad")
        packets.clear()
        client.sendMouseReport(buttons = 1, dx = 4, dy = 2)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x05, pressed = true)
        client.sendGamepadButton(buttonBit = 0, emulatedHidUsage = 0, pressed = true)
        assertEquals(3, packets.size)
        assertEquals(UibcClient.HID_TYPE_MOUSE, packets[0][5].toInt() and 0xFF)
        assertEquals(0x28, packets[0][9].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_MOUSE, packets[1][5].toInt() and 0xFF)
        assertEquals(0x29, packets[1][9].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_MOUSE, packets[2][5].toInt() and 0xFF)
        assertEquals(0x2B, packets[2][9].toInt() and 0xFF)

        // Composite RemoteControl fallback routes Mouse (0x28), Keyboard (0x29), and Gamepad (0x2B) through HID_TYPE_CONSUMER (0x07)
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = false,
                hidcTypes = setOf("multitouch", "gesture", "remotecontrol")
            )
        )
        client.setKbdMouseMode("composite_remote_hid")
        client.setControllerMode("hidc_gamepad")
        packets.clear()
        client.sendMouseReport(buttons = 1, dx = 4, dy = 2)
        client.sendKeyboardHidReport(modifiersMask = 0, hidUsageId = 0x05, pressed = true)
        client.sendGamepadButton(buttonBit = 0, emulatedHidUsage = 0, pressed = true)
        assertEquals(3, packets.size)
        assertEquals(UibcClient.HID_TYPE_CONSUMER, packets[0][5].toInt() and 0xFF)
        assertEquals(0x28, packets[0][9].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_CONSUMER, packets[1][5].toInt() and 0xFF)
        assertEquals(0x29, packets[1][9].toInt() and 0xFF)
        assertEquals(UibcClient.HID_TYPE_CONSUMER, packets[2][5].toInt() and 0xFF)
        assertEquals(0x2B, packets[2][9].toInt() and 0xFF)
    }

    @Test
    fun rtcpReceiverReportTracksRealPacketLossAndJitter() {
        var lossCount = 0
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) = Unit
            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit
            override fun onPacketLossDetected(lostDelta: Int) {
                lossCount += lostDelta
            }
            override fun onLog(level: String, message: String) = Unit
        })
        // Adaptive RTCP feedback is enabled by default
        assertTrue(demuxer.rtcpFeedbackEnabled)

        // Real RFC 3550 RR packet populates non-zero fraction lost, cumulative lost, and interarrival jitter
        val rr = RtpMpegTsDemuxer.buildRtcpReceiverReport(
            sourceSsrc = 0x11223344,
            extendedMax = 1005,
            lastSrNtpMid32 = 0x12345678,
            dlsr16_16 = 0x00010000,
            fractionLost = 64,       // 25% packet loss (64/256)
            cumulativeLost = 12,     // 12 lost packets
            interarrivalJitter = 450 // 450 timestamp units
        )
        assertEquals(32, rr.size)
        assertEquals(64, rr[12].toInt() and 0xFF)
        val cum = ((rr[13].toInt() and 0xFF) shl 16) or ((rr[14].toInt() and 0xFF) shl 8) or (rr[15].toInt() and 0xFF)
        assertEquals(12, cum)
        val jit = ((rr[20].toInt() and 0xFF) shl 24) or ((rr[21].toInt() and 0xFF) shl 16) or
            ((rr[22].toInt() and 0xFF) shl 8) or (rr[23].toInt() and 0xFF)
        assertEquals(450, jit)

        // Compound RFC 3550 RR (PT=201, 32B) + SDES CNAME (PT=202, 16B) = 48B
        val compound = RtpMpegTsDemuxer.buildCompoundRtcpReceiverReport(
            sourceSsrc = 0x11223344,
            extendedMax = 1005,
            lastSrNtpMid32 = 0x12345678,
            dlsr16_16 = 0x00010000
        )
        assertEquals(48, compound.size)
        assertEquals(201, compound[1].toInt() and 0xFF)
        assertEquals(202, compound[33].toInt() and 0xFF)

        // Mid-stream format change sequence resync absorbs encoder restart jump without false loss alarm
        val rtp1 = byteArrayOf(0x80.toByte(), 0x21, 0x00, 0x0A, 0x00, 0x00, 0x03, 0xE8.toByte(), 0x11, 0x22, 0x33, 0x44) + ByteArray(188).apply { this[0] = 0x47 }
        val rtpJump = byteArrayOf(0x80.toByte(), 0x21, 0x00, 0x0C, 0x00, 0x00, 0x07, 0xD0.toByte(), 0x11, 0x22, 0x33, 0x44) + ByteArray(188).apply { this[0] = 0x47 }
        demuxer.processUdpDatagram(rtp1, rtp1.size)
        demuxer.onStreamFormatChanged()
        demuxer.processUdpDatagram(rtpJump, rtpJump.size)
        assertEquals(0, lossCount)
    }

    @Test
    fun demuxerSessionResetLargeJumpAbsorptionSrGuardAndPrefsMigrationWork() {
        var lossCount = 0
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) = Unit
            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit
            override fun onPacketLossDetected(lostDelta: Int) {
                lossCount += lostDelta
            }
            override fun onLog(level: String, message: String) = Unit
        })

        fun makeRtp(seq: Int, ssrc: Int = 0x11223344): ByteArray = byteArrayOf(
            0x80.toByte(), 0x21,
            ((seq ushr 8) and 0xFF).toByte(), (seq and 0xFF).toByte(),
            0x00, 0x00, 0x03, 0xE8.toByte(),
            ((ssrc ushr 24) and 0xFF).toByte(),
            ((ssrc ushr 16) and 0xFF).toByte(),
            ((ssrc ushr 8) and 0xFF).toByte(),
            (ssrc and 0xFF).toByte()
        ) + ByteArray(188).apply { this[0] = 0x47 }

        // 1. resetSessionState clears previous session's high seq number so new session seq=1 never fires false 24756 loss alarm
        val rtpOld = makeRtp(seq = 24757)
        demuxer.processUdpDatagram(rtpOld, rtpOld.size)
        demuxer.resetSessionState()
        val rtpNew = makeRtp(seq = 1)
        demuxer.processUdpDatagram(rtpNew, rtpNew.size)
        assertEquals(0, lossCount)

        // 2. Large sequence jump (>256) arriving on UDP ahead of TCP SET_PARAMETER absorbs cleanly without false loss
        val rtpFormatRestart = makeRtp(seq = 10000)
        demuxer.processUdpDatagram(rtpFormatRestart, rtpFormatRestart.size)
        assertEquals(0, lossCount)

        // 3. Never sends LSR=0 RR before first SR arrives; echoes exact LSR/DLSR with 0% loss once SR arrives
        val sentRtcp = ArrayList<Pair<ByteArray, Int>>()
        demuxer.testRtcpSink = { pkt, port -> sentRtcp.add(pkt to port) }
        demuxer.setSourceRtcpEndpoint("192.168.137.1", 61291, 61290)
        demuxer.sendRtcpReceiverReport()
        assertEquals(0, sentRtcp.size) // Guarded until first SR arrives

        val sr = ByteArray(28).apply {
            this[0] = 0x80.toByte()
            this[1] = 200.toByte()
            this[2] = 0x00; this[3] = 0x06
            this[4] = 0xAA.toByte(); this[5] = 0xC2.toByte(); this[6] = 0xDB.toByte(); this[7] = 0x59
            this[8] = 0x12; this[9] = 0x34; this[10] = 0x8E.toByte(); this[11] = 0x2A
            this[12] = 0x73; this[13] = 0x13; this[14] = 0x00; this[15] = 0x00
        }
        assertTrue(demuxer.handleIncomingRtcpPacket(sr, sr.size, "192.168.137.1", 7492))
        // Even in bypass_none mode, forceOnSr echoes to active ports (7492, 61291)
        demuxer.rtcpFeedbackEnabled = false
        demuxer.sendRtcpReceiverReport(forceOnSr = true)
        assertEquals(2, sentRtcp.size)
        val echoed = sentRtcp[0].first
        assertEquals(48, echoed.size)
        assertEquals(0, echoed[12].toInt() and 0xFF) // 0% loss
        assertEquals(0x8E, echoed[24].toInt() and 0xFF)
        assertEquals(0x2A, echoed[25].toInt() and 0xFF)
        assertEquals(0x73, echoed[26].toInt() and 0xFF)
        assertEquals(0x13, echoed[27].toInt() and 0xFF)

        // 4. SinkPreferences one-time migration upgrades legacy bypass_none -> adaptive_rtcp, then preserves explicit choice
        val store = HashMap<String, Any?>().apply {
            put("prefs_schema_version", 7)
            put("rtcp_feedback_mode", "bypass_none")
        }
        val fakePrefs = createInMemorySharedPrefs(store)
        val sinkPrefs = SinkPreferences(fakePrefs)
        val migrated = sinkPrefs.load()
        assertEquals("adaptive_rtcp", migrated.rtcpFeedbackMode)
        assertEquals(true, store["migrated_adaptive_rtcp_v3"])

        // Once migrated, user can explicitly save bypass_none and reload it without re-migrating
        sinkPrefs.save(migrated.copy(rtcpFeedbackMode = "bypass_none"))
        val reloaded = sinkPrefs.load()
        assertEquals("bypass_none", reloaded.rtcpFeedbackMode)

        // Schema v10 composite_mouse_hid & v11 generic_kbd_hidc / composite_mouse_nkro_hid upgrade to composite_mouse_all_hid on v12 migration,
        // while explicit v12 user choice persists cleanly
        val storeKbd = HashMap<String, Any?>().apply {
            put("prefs_schema_version", 10)
            put("kbd_mouse_mode", "composite_mouse_hid")
        }
        val sinkPrefsKbd = SinkPreferences(createInMemorySharedPrefs(storeKbd))
        val migratedKbd = sinkPrefsKbd.load()
        assertEquals("composite_mouse_all_hid", migratedKbd.kbdMouseMode)

        val storeV11Gen = HashMap<String, Any?>().apply {
            put("prefs_schema_version", 11)
            put("kbd_mouse_mode", "generic_kbd_hidc")
        }
        assertEquals("composite_mouse_all_hid", SinkPreferences(createInMemorySharedPrefs(storeV11Gen)).load().kbdMouseMode)

        val storeV11Nkro = HashMap<String, Any?>().apply {
            put("prefs_schema_version", 11)
            put("kbd_mouse_mode", "composite_mouse_nkro_hid")
        }
        assertEquals("composite_mouse_all_hid", SinkPreferences(createInMemorySharedPrefs(storeV11Nkro)).load().kbdMouseMode)

        sinkPrefsKbd.save(migratedKbd.copy(kbdMouseMode = "composite_mouse_wda_hid"))
        assertEquals("composite_mouse_wda_hid", sinkPrefsKbd.load().kbdMouseMode)
    }

    @Test
    fun startupInputGateMtSlotIsolationGamepadAndThreeModesWork() {
        // 1. UIBC client starts with input disabled by default until Windows sends wfd_uibc_setting: enable
        val client = UibcClient { _, _ -> }
        assertFalse(client.inputEnabledBySource)
        assertFalse(client.isLiveDispatchAllowed())
        client.onUibcSettingEnabled()
        assertTrue(client.inputEnabledBySource)
        client.onUibcSettingDisabled()
        assertFalse(client.inputEnabledBySource)

        // 2. Multi-Touch Report 0x13 assigns active point ContactID (1) and distinct inactive ContactIDs (91..94)
        val mtChunk = client.buildSingleMtChunk(
            contactCountField = 1,
            scanTime100Us = 1000,
            chunkPoints = listOf(UibcClient.TouchPoint(slotId = 1, tipDown = true, confidence = true, normX = 16000, normY = 12000))
        )
        assertEquals(64, mtChunk.size)
        assertEquals(0x13, mtChunk[0].toInt() and 0xFF)
        assertEquals(0x03, mtChunk[4].toInt() and 0xFF) // TipSwitch + Confidence for active finger
        assertEquals(1, mtChunk[5].toInt() and 0xFF)    // Active ContactID = 1
        assertEquals(0x00, mtChunk[16].toInt() and 0xFF)
        assertEquals(91, mtChunk[17].toInt() and 0xFF)  // Unused slot 1 uses distinct inactive ID 91

        // 3. Gamepad auto mode dispatches ONLY native HIDC Gamepad (0x2B) when hidcJoystick or composite Mouse+Gamepad is active,
        //    neutral W3C 17-button + 6x16-bit axes (X,Y,Z,Rx,Ry,Rz) encode 32768 (0x00, 0x80) at rest so triggers never pull Right Y to -1.0,
        //    and contiguous W3C bits B0..B16 match Xbox -> W3C order cleanly.
        val neutralPad = UibcClient.buildGamepadReportBytes(0, 0, 32768, 32768, 32768, 32768, 0, 0)
        assertEquals(17, neutralPad.size)
        assertEquals(0x2B, neutralPad[0].toInt() and 0xFF)
        for (axisOff in listOf(1, 3, 5, 7, 9, 11)) {
            assertEquals(0x00, neutralPad[axisOff].toInt() and 0xFF)
            assertEquals(0x80, neutralPad[axisOff + 1].toInt() and 0xFF)
        }
        assertEquals(0x00, neutralPad[13].toInt() and 0xFF)
        assertEquals(0x00, neutralPad[14].toInt() and 0xFF)
        assertEquals(0x00, neutralPad[15].toInt() and 0xFF)
        assertEquals(0x00, neutralPad[16].toInt() and 0xFF)

        val xBtn = HidKeyMapper.mapGamepadKeyCode(KeyEvent.KEYCODE_BUTTON_X)!!
        val lbBtn = HidKeyMapper.mapGamepadKeyCode(KeyEvent.KEYCODE_BUTTON_L1)!!
        val viewBtn = HidKeyMapper.mapGamepadKeyCode(KeyEvent.KEYCODE_BUTTON_SELECT)!!
        val r2 = HidKeyMapper.mapGamepadKeyCode(KeyEvent.KEYCODE_BUTTON_R2)!!
        val dpadUp = HidKeyMapper.mapGamepadKeyCode(KeyEvent.KEYCODE_DPAD_UP)!!
        val guideBtn = HidKeyMapper.mapGamepadKeyCode(KeyEvent.KEYCODE_BUTTON_MODE)!!
        assertEquals(2, xBtn.first)
        assertEquals(4, lbBtn.first)
        assertEquals(6, viewBtn.first)
        assertEquals(11, r2.first)
        assertEquals(12, dpadUp.first)
        assertEquals(16, guideBtn.first)

        fun readW3cButtonsMask(r: ByteArray): Int =
            (r[14].toInt() and 0xFF) or
                ((r[15].toInt() and 0xFF) shl 8) or
                ((r[16].toInt() and 0xFF) shl 16)

        assertEquals(1 shl 2, readW3cButtonsMask(UibcClient.buildGamepadReportBytes(1 shl xBtn.first, 0, 32768, 32768, 32768, 32768, 0, 0)))     // X -> B2
        assertEquals(1 shl 4, readW3cButtonsMask(UibcClient.buildGamepadReportBytes(1 shl lbBtn.first, 0, 32768, 32768, 32768, 32768, 0, 0)))    // LB -> B4
        assertEquals(1 shl 8, readW3cButtonsMask(UibcClient.buildGamepadReportBytes(1 shl viewBtn.first, 0, 32768, 32768, 32768, 32768, 0, 0)))  // View -> B8
        val rtHalfReport = UibcClient.buildGamepadReportBytes(0, 0, 32768, 32768, 32768, 32768, 0, 512)
        assertEquals(1 shl 7, readW3cButtonsMask(rtHalfReport)) // RT analog -> B7
        assertTrue((((rtHalfReport[11].toInt() and 0xFF) or ((rtHalfReport[12].toInt() and 0xFF) shl 8))) > 48000)
        val guideReport = UibcClient.buildGamepadReportBytes(1 shl guideBtn.first, 0, 32768, 32768, 32768, 32768, 0, 0)
        assertEquals(1 shl 16, readW3cButtonsMask(guideReport)) // Guide -> B16
        val dpadUpReport = UibcClient.buildGamepadReportBytes(1 shl dpadUp.first, 0, 32768, 32768, 32768, 32768, 0, 0)
        assertEquals(1, dpadUpReport[13].toInt() and 0x0F) // Hat Up = 1 in Logical 1..8
        assertEquals(1 shl 12, readW3cButtonsMask(dpadUpReport)) // D-Pad Up -> B12

        val padPackets = ArrayList<ByteArray>()
        client.testPacketSink = { pkt -> padPackets.add(pkt) }
        client.setControllerMode("auto")
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = true,
                hidcTypes = setOf("keyboard", "mouse", "multitouch", "gesture", "joystick"),
                genericTypes = setOf("keyboard", "mouse")
            )
        )
        client.sendGamepadButton(r2.first, r2.second, pressed = true)
        assertEquals(1, padPackets.size)
        assertEquals(UibcClient.HID_TYPE_JOYSTICK, padPackets[0][5].toInt() and 0xFF)

        padPackets.clear()
        client.setControllerMode("emulate_kb_mouse")
        client.sendGamepadButton(r2.first, r2.second, pressed = true)
        assertEquals(1, padPackets.size)
        assertEquals(0x01, padPackets[0][1].toInt() and 0xFF) // HIDC category
        assertEquals(UibcClient.HID_TYPE_MOUSE, padPackets[0][5].toInt() and 0xFF)
        assertEquals(0x29, padPackets[0][9].toInt() and 0xFF) // Emulated keyboard key on composite 0x01

        padPackets.clear()
        client.setControllerMode("auto")
        client.setKbdMouseMode("hidc_extended")
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = true,
                hidcTypes = setOf("keyboard", "mouse", "multitouch", "gesture"),
                genericTypes = setOf("keyboard", "mouse")
            )
        )
        client.sendGamepadButton(dpadUp.first, dpadUp.second, pressed = true)
        assertEquals(1, padPackets.size)
        assertEquals(0x01, padPackets[0][1].toInt() and 0xFF) // HIDC category
        assertEquals(UibcClient.HID_TYPE_KEYBOARD, padPackets[0][5].toInt() and 0xFF)
        assertEquals(0x29, padPackets[0][9].toInt() and 0xFF) // Emulated keyboard fallback when hidcJoystick=false

        padPackets.clear()
        client.setControllerMode("hidc_gamepad")
        client.setKbdMouseMode("composite_mouse_hid")
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = false,
                hidcTypes = setOf("mouse", "multitouch", "gesture", "remotecontrol")
            )
        )
        client.sendGamepadButton(dpadUp.first, dpadUp.second, pressed = true)
        assertEquals(1, padPackets.size)
        assertEquals(UibcClient.HID_TYPE_MOUSE, padPackets[0][5].toInt() and 0xFF)
        assertEquals(0x2B, padPackets[0][9].toInt() and 0xFF)

        padPackets.clear()
        client.setKbdMouseMode("auto_boot_hidc")
        client.setNegotiatedCapsForTest(
            RtspSessionEngine.UibcCapabilities(
                port = 50000,
                hasHidc = true,
                hasGeneric = true,
                hidcTypes = setOf("keyboard", "mouse", "multitouch", "gesture", "joystick"),
                genericTypes = setOf("keyboard", "mouse")
            )
        )
        client.sendGamepadButton(dpadUp.first, dpadUp.second, pressed = true)
        assertEquals(1, padPackets.size)
        assertEquals(UibcClient.HID_TYPE_JOYSTICK, padPackets[0][5].toInt() and 0xFF)

        // 4. Stream Modes ("max_quality", "mid_balanced", "game_mode") + Max Audio auto-sync + "Allow Windows to change resolution & refresh rate"
        val maxQualPref = SinkPreferences.Snapshot().withAppliedPreset("max_quality")
        assertFalse(maxQualPref.startWithInputEnabled)
        assertTrue(maxQualPref.strictSingleOptionMode)
        assertFalse(maxQualPref.vrrEnabled)
        assertEquals("adaptive_rtcp", maxQualPref.rtcpFeedbackMode)
        assertTrue(maxQualPref.maxAudioQuality)
        assertEquals("lpcm", maxQualPref.audioCodecPref)
        assertEquals("safe", maxQualPref.audioLatencyMode)
        assertEquals(200, maxQualPref.customMaxBitrateMbps)
        assertEquals("0A", maxQualPref.customWfdLatencyHex)

        val justSee = RtspSessionEngine.resolveStreamParams(maxQualPref.let {
            RtspSessionEngine.VideoProfileConfig(
                streamPreset = it.streamPreset,
                videoCodecProfile = it.videoCodecProfile,
                strictSingleOptionMode = it.strictSingleOptionMode,
                vrrEnabled = it.vrrEnabled,
                startWithInputEnabled = it.startWithInputEnabled
            )
        })
        assertEquals("normal", justSee.msLatencyMode)
        assertEquals(200_000_000, justSee.maxBitrateBps)
        assertEquals("0A", justSee.wfdLatencyHex)
        assertEquals("00", justSee.vfrFpsCtlHex)

        // Turning ON "Allow Windows to change resolution & refresh rate" in Quality Mode unlocks Send-All resolutions & Hz
        val flexQualPref = maxQualPref.withWindowsResHzSwitchable(true)
        assertEquals("max_quality", flexQualPref.streamPreset)
        assertFalse(flexQualPref.startWithInputEnabled)
        assertFalse(flexQualPref.strictSingleOptionMode)
        assertTrue(flexQualPref.vrrEnabled)
        assertEquals("adaptive_rtcp", flexQualPref.rtcpFeedbackMode)
        assertTrue(flexQualPref.customFormatChange)
        val flexParams = RtspSessionEngine.resolveStreamParams(flexQualPref.let {
            RtspSessionEngine.VideoProfileConfig(
                streamPreset = it.streamPreset,
                videoCodecProfile = it.videoCodecProfile,
                strictSingleOptionMode = it.strictSingleOptionMode,
                vrrEnabled = it.vrrEnabled,
                startWithInputEnabled = it.startWithInputEnabled
            )
        })
        assertTrue(flexParams.videoFormats.contains("0001FFFF 3FFFFFFF"))
        assertTrue(flexParams.wfd2VideoFormats.contains("000003FFFFFF 0003FFFFFFFF"))
        assertEquals("1F", flexParams.vfrFpsCtlHex)

        // Intermediate "mid_balanced" (Balanced Mode: 100 Mbps, Min Latency <50ms / 0ms, AAC, Input Off at Start);
        // Legacy "flexible_quality" still migrates cleanly to "max_quality"
        val balancedPref = SinkPreferences.Snapshot().withAppliedPreset("mid_balanced")
        assertEquals("mid_balanced", balancedPref.streamPreset)
        assertFalse(balancedPref.startWithInputEnabled)
        assertEquals("low", balancedPref.customMsLatencyMode)
        assertEquals(100, balancedPref.customMaxBitrateMbps)
        assertEquals("00", balancedPref.customWfdLatencyHex)
        assertEquals("turbo_game", balancedPref.framePacingMode)
        assertEquals("ultra_low", balancedPref.audioLatencyMode)
        assertEquals("aac", balancedPref.audioCodecPref)
        assertEquals("adaptive_rtcp", balancedPref.rtcpFeedbackMode)
        val balancedParams = RtspSessionEngine.resolveStreamParams(balancedPref.let {
            RtspSessionEngine.VideoProfileConfig(
                streamPreset = it.streamPreset,
                videoCodecProfile = it.videoCodecProfile,
                strictSingleOptionMode = it.strictSingleOptionMode,
                vrrEnabled = it.vrrEnabled,
                startWithInputEnabled = it.startWithInputEnabled
            )
        })
        assertEquals("low", balancedParams.msLatencyMode)
        assertEquals(100_000_000, balancedParams.maxBitrateBps)
        assertEquals("00", balancedParams.wfdLatencyHex)
        assertEquals("chp_cbp_hevc", balancedParams.codecMask)

        val migratedFlex = SinkPreferences.Snapshot().withAppliedPreset("flexible_quality")
        assertEquals("max_quality", migratedFlex.streamPreset)

        // Optional Sound persistence defaults OFF and round-trips cleanly when enabled
        val defaultSnap = SinkPreferences.Snapshot()
        assertFalse(defaultSnap.persistSoundEnabled)
        assertFalse(defaultSnap.savedAudioEnabled)
        val soundStore = HashMap<String, Any?>()
        val soundPrefs = SinkPreferences(createInMemorySharedPrefs(soundStore))
        soundPrefs.save(defaultSnap.copy(persistSoundEnabled = true, savedAudioEnabled = true))
        val loadedSound = soundPrefs.load()
        assertTrue(loadedSound.persistSoundEnabled)
        assertTrue(loadedSound.savedAudioEnabled)

        // Switching from flexQualPref -> game_mode preserves "Allow Windows to change res & Hz" while enabling Fast Mode
        val flexFastPref = flexQualPref.withAppliedPreset("game_mode")
        assertEquals("game_mode", flexFastPref.streamPreset)
        assertTrue(flexFastPref.startWithInputEnabled)
        assertFalse(flexFastPref.strictSingleOptionMode)
        assertTrue(flexFastPref.vrrEnabled)
        assertEquals("bypass_none", flexFastPref.rtcpFeedbackMode)
        assertEquals("turbo_game", flexFastPref.framePacingMode)
        assertEquals("lpcm", flexFastPref.audioCodecPref)
        assertEquals("ultra_low", flexFastPref.audioLatencyMode)
        assertEquals(200, flexFastPref.customMaxBitrateMbps)
        assertEquals("00", flexFastPref.customWfdLatencyHex)

        val lockedFastPref = flexFastPref.withWindowsResHzSwitchable(false)
        assertTrue(lockedFastPref.strictSingleOptionMode)
        assertTrue(lockedFastPref.vrrEnabled)
        assertFalse(lockedFastPref.customFormatChange)

        // M6 SETUP uses dual-port RTCP in adaptive_rtcp and single-port RTP in bypass_none (Fast Mode)
        val m6Engine = RtspSessionEngine(7236, 19000, object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        })
        m6Engine.config = RtspSessionEngine.VideoProfileConfig(rtcpFeedbackMode = "adaptive_rtcp")
        assertTrue(m6Engine.buildM6SetupRequest("rtsp://192.168.49.1/wfd1.0/streamid=0", 2).contains("client_port=19000-19001\r\n"))
        m6Engine.config = RtspSessionEngine.VideoProfileConfig(rtcpFeedbackMode = "bypass_none")
        val fastM6 = m6Engine.buildM6SetupRequest("rtsp://192.168.49.1/wfd1.0/streamid=0", 2)
        assertTrue(fastM6.contains("client_port=19000\r\n"))
        assertFalse(fastM6.contains("19000-19001"))

        val justInput = RtspSessionEngine.resolveStreamParams(lockedFastPref.let {
            RtspSessionEngine.VideoProfileConfig(
                streamPreset = it.streamPreset,
                videoCodecProfile = it.videoCodecProfile,
                lowLatencyBaselineOnly = it.lowLatencyBaseline,
                strictSingleOptionMode = it.strictSingleOptionMode,
                startWithInputEnabled = it.startWithInputEnabled
            )
        })
        assertEquals("low", justInput.msLatencyMode)
        assertEquals(200_000_000, justInput.maxBitrateBps)
        assertEquals("cbp_only", justInput.codecMask)
        assertEquals("00", justInput.wfdLatencyHex)
    }

    @Test
    fun m3UibcCapabilitiesMatchKbdMouseModes() {
        val engine = RtspSessionEngine(7236, 19000, object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = Unit
            override fun onSessionConnected(sourceIp: String) = Unit
            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
            override fun onSessionEnded(reason: String) = Unit
        })

        for (mode in listOf("composite_mouse_all_hid", "composite_mouse_wda_hid")) {
            engine.config = RtspSessionEngine.VideoProfileConfig(kbdMouseMode = mode)
            val resp = engine.buildM3CapabilitiesResponse("wfd_uibc_capability\r\n", "192.168.49.10")
            assertTrue(
                "Mode $mode missing expected Composite0x01 hidc_cap_list",
                resp.contains("hidc_cap_list=Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB")
            )
            assertFalse("Mode $mode must not advertise Keyboard/USB", resp.contains("Keyboard/USB"))
            assertFalse("Mode $mode must not advertise Joystick/USB", resp.contains("Joystick/USB"))
        }

        engine.config = RtspSessionEngine.VideoProfileConfig(kbdMouseMode = "composite_mouse_hid")
        val compMouseResp = engine.buildM3CapabilitiesResponse("wfd_uibc_capability\r\n", "192.168.49.10")
        assertTrue(compMouseResp.contains("Keyboard/USB"))
        assertTrue(compMouseResp.contains("Mouse/USB"))
        assertFalse(compMouseResp.contains("Joystick/USB"))

        engine.config = RtspSessionEngine.VideoProfileConfig(kbdMouseMode = "composite_remote_hid")
        val compRemoteResp = engine.buildM3CapabilitiesResponse("wfd_uibc_capability\r\n", "192.168.49.10")
        assertTrue(compRemoteResp.contains("RemoteControl/USB"))
        assertFalse(compRemoteResp.contains("Keyboard/USB"))
        assertFalse(compRemoteResp.contains("Mouse/USB"))
        assertFalse(compRemoteResp.contains("Joystick/USB"))

        engine.config = RtspSessionEngine.VideoProfileConfig(kbdMouseMode = "hidc_extended")
        val extResp = engine.buildM3CapabilitiesResponse("wfd_uibc_capability\r\n", "192.168.49.10")
        assertTrue(extResp.contains("Keyboard/USB"))
        assertTrue(extResp.contains("Mouse/USB"))
        assertTrue(extResp.contains("Joystick/USB"))
    }

    @Test
    fun rtpMpegTsDemuxerDoesNotChopHighBitrateFrameOnShortBurstGapAndSelfHealsOrphanedContinuation() {
        val flushedFrames = ArrayList<Pair<ByteArray, Boolean>>()
        var idrTriggers = 0
        val demuxer = RtpMpegTsDemuxer(19000, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
                flushedFrames.add(annexBData to isKeyframe)
            }

            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) = Unit

            override fun onPacketLossDetected(lostDelta: Int) {
                idrTriggers++
            }

            override fun onLog(level: String, message: String) = Unit
        }).apply {
            ultraLowLatencyFlush = true
        }

        fun wrapTs(pid: Int, pusi: Boolean, cc: Int, payload: ByteArray): ByteArray = ByteArray(188).apply {
            this[0] = 0x47
            this[1] = (((if (pusi) 0x40 else 0x00)) or ((pid ushr 8) and 0x1F)).toByte()
            this[2] = (pid and 0xFF).toByte()
            this[3] = (0x10 or (cc and 0x0F)).toByte()
            System.arraycopy(payload, 0, this, 4, minOf(payload.size, 184))
        }

        fun rtpHdr(seq: Int, pts90k: Long, marker: Boolean): ByteArray = byteArrayOf(
            0x80.toByte(),
            ((if (marker) 0x80 else 0x00) or 33).toByte(),
            ((seq ushr 8) and 0xFF).toByte(),
            (seq and 0xFF).toByte(),
            ((pts90k ushr 24) and 0xFF).toByte(),
            ((pts90k ushr 16) and 0xFF).toByte(),
            ((pts90k ushr 8) and 0xFF).toByte(),
            (pts90k and 0xFF).toByte(),
            0x12, 0x34, 0x56, 0x78
        )

        // 1. High-bitrate multi-packet P-frame with >2ms jitter gap before tail packet (M=0 -> M=1 on next frame's PUSI)
        val p1Payload = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x80.toByte(), 0x05,
            0x21, 0x00, 0x05, 0xBF.toByte(), 0x21, // PTS = 90000
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x11, 0x22
        )
        val p1Datagram = rtpHdr(1, 90000L, marker = false) + wrapTs(0x1011, pusi = true, cc = 0, payload = p1Payload)
        demuxer.processUdpDatagram(p1Datagram, p1Datagram.size)

        // 5 ms Wi-Fi burst gap must NOT chop frame 1 in half
        demuxer.flushPendingVideoOnBurstIdle(force = false, nowNano = System.nanoTime() + 5_000_000L)
        assertEquals(0, flushedFrames.size)

        // Tail slice packet (PUSI=0) arrives right after 5ms pause
        val tailTag = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
        val p2Datagram = rtpHdr(2, 90000L, marker = false) + wrapTs(0x1011, pusi = false, cc = 1, payload = tailTag)
        demuxer.processUdpDatagram(p2Datagram, p2Datagram.size)
        assertEquals(0, flushedFrames.size)

        // Frame 2 (new PTS, M=1) triggers clean boundary flush of Frame 1 + flushes Frame 2
        val f2Payload = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x80.toByte(), 0x05,
            0x21, 0x00, 0x05, 0xC6.toByte(), 0xC9.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x33, 0x44
        )
        val f2Datagram = rtpHdr(3, 91500L, marker = true) + wrapTs(0x1011, pusi = true, cc = 2, payload = f2Payload)
        demuxer.processUdpDatagram(f2Datagram, f2Datagram.size)
        assertEquals(2, flushedFrames.size)
        assertEquals(0, idrTriggers)
        val tailOffset = flushedFrames[0].first.size - 184
        assertTrue(flushedFrames[0].first.copyOfRange(tailOffset, tailOffset + tailTag.size).contentEquals(tailTag))

        // 2. Bounded PES (pesPacketLen = 300 > 184B received) must NOT be flushed even at 25 ms idle
        flushedFrames.clear()
        val boundedPayload = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x01, 0x2C, 0x80.toByte(), 0x80.toByte(), 0x05,
            0x21, 0x00, 0x05, 0xCD.toByte(), 0x71,
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x55, 0x66
        )
        val boundedDatagram = rtpHdr(4, 93000L, marker = false) + wrapTs(0x1011, pusi = true, cc = 3, payload = boundedPayload)
        demuxer.processUdpDatagram(boundedDatagram, boundedDatagram.size)
        demuxer.flushPendingVideoOnBurstIdle(force = false, nowNano = System.nanoTime() + 25_000_000L)
        assertEquals(0, flushedFrames.size)

        // Complete bounded PES cleanly with next frame PUSI
        demuxer.resetSessionState()
        flushedFrames.clear()
        idrTriggers = 0

        // 3. Static-screen unbounded PES flushes after >= 18 ms idle, and late orphaned tail triggers IDR & delivers next clean IDR immediately
        val staticPayload = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x80.toByte(), 0x05,
            0x21, 0x00, 0x05, 0xBF.toByte(), 0x21,
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x77, 0x88.toByte()
        )
        val staticDatagram = rtpHdr(10, 90000L, marker = false) + wrapTs(0x1011, pusi = true, cc = 0, payload = staticPayload)
        demuxer.processUdpDatagram(staticDatagram, staticDatagram.size)
        demuxer.flushPendingVideoOnBurstIdle(force = false, nowNano = System.nanoTime() + 25_000_000L)
        assertEquals(1, flushedFrames.size)

        val orphanDatagram = rtpHdr(11, 90000L, marker = false) + wrapTs(0x1011, pusi = false, cc = 1, payload = tailTag)
        demuxer.processUdpDatagram(orphanDatagram, orphanDatagram.size)
        assertEquals(1, idrTriggers)

        val cleanIdrPayload = byteArrayOf(
            0x00, 0x00, 0x01, 0xE0.toByte(), 0x00, 0x00, 0x80.toByte(), 0x80.toByte(), 0x05,
            0x21, 0x00, 0x05, 0xC6.toByte(), 0xC9.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x67, 0x64, 0x00, 0x33,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte()
        )
        val cleanIdrDatagram = rtpHdr(12, 91500L, marker = true) + wrapTs(0x1011, pusi = true, cc = 2, payload = cleanIdrPayload)
        demuxer.processUdpDatagram(cleanIdrDatagram, cleanIdrDatagram.size)
        assertEquals(2, flushedFrames.size)
        assertTrue(flushedFrames[1].second)
    }

    @Test
    fun balancedDefaultMaxAudioToggleDeviceNameAndCustomPresetParity() {
        // 1. Device name sanitization strips control chars, collapses whitespace, and enforces <= 32 UTF-8 bytes
        assertEquals("Galaxy Tab S6 Lite", SinkPreferences.sanitizeDeviceName("  Galaxy\t\nTab  S6 Lite "))
        val longName = "VeryLongDeviceNameExceeding32Utf8BytesLimit"
        assertTrue(SinkPreferences.sanitizeDeviceName(longName).toByteArray(Charsets.UTF_8).size <= 32)
        assertEquals("", SinkPreferences.sanitizeDeviceName("   \r\n  "))

        // 2. Snapshot defaults to Balanced Mode (mid_balanced) with Max Audio Quality OFF
        val def = SinkPreferences.Snapshot()
        assertEquals("mid_balanced", def.streamPreset)
        assertFalse(def.maxAudioQuality)
        assertEquals("aac", def.audioCodecPref)
        assertEquals("ultra_low", def.audioLatencyMode)
        assertEquals(2500, def.idrKeepAliveMs)

        // 3. Max Audio Quality toggle enables LPCM + safe (~120ms) buffer and cleanly restores each preset's audio on OFF
        val balMaxAudio = def.withMaxAudioQuality(true)
        assertTrue(balMaxAudio.maxAudioQuality)
        assertEquals("lpcm", balMaxAudio.audioCodecPref)
        assertEquals("safe", balMaxAudio.audioLatencyMode)

        val balRestored = balMaxAudio.withMaxAudioQuality(false)
        assertFalse(balRestored.maxAudioQuality)
        assertEquals("aac", balRestored.audioCodecPref)
        assertEquals("ultra_low", balRestored.audioLatencyMode)

        val qualPref = def.withAppliedPreset("max_quality")
        assertTrue(qualPref.maxAudioQuality)
        assertEquals("lpcm", qualPref.audioCodecPref)
        assertEquals("safe", qualPref.audioLatencyMode)

        val qualOff = qualPref.withMaxAudioQuality(false)
        assertFalse(qualOff.maxAudioQuality)
        assertEquals("aac", qualOff.audioCodecPref)
        assertEquals("ultra_low", qualOff.audioLatencyMode)

        // Switching away from Quality Mode to Balanced or Fast auto-disables Max Audio Quality;
        // switching to Custom preserves it.
        val balFromQual = qualPref.withAppliedPreset("mid_balanced")
        assertFalse(balFromQual.maxAudioQuality)
        assertEquals("aac", balFromQual.audioCodecPref)
        assertEquals("ultra_low", balFromQual.audioLatencyMode)

        val fastFromQual = qualPref.withAppliedPreset("game_mode")
        assertFalse(fastFromQual.maxAudioQuality)
        assertEquals("lpcm", fastFromQual.audioCodecPref)
        assertEquals("ultra_low", fastFromQual.audioLatencyMode)

        val customFromQual = qualPref.withAppliedPreset("custom")
        assertTrue(customFromQual.maxAudioQuality)
        assertEquals("lpcm", customFromQual.audioCodecPref)
        assertEquals("safe", customFromQual.audioLatencyMode)

        // Override volume buttons defaults false, persists, and v14 migration resets legacy all-5-true stats bar to FPS + Battery only
        assertFalse(def.overrideVolumeButtons)
        val v13Store = HashMap<String, Any?>(
            mapOf(
                "prefs_schema_version" to 13,
                "stats_show_fps" to true,
                "stats_show_profile" to true,
                "stats_show_preset" to true,
                "stats_show_codec" to true,
                "stats_show_battery" to true,
                "override_volume_buttons" to true
            )
        )
        val migratedSnap = SinkPreferences(createInMemorySharedPrefs(v13Store)).load()
        assertTrue(migratedSnap.statsShowFps)
        assertTrue(migratedSnap.statsShowBattery)
        assertFalse(migratedSnap.statsShowProfile)
        assertFalse(migratedSnap.statsShowPreset)
        assertFalse(migratedSnap.statsShowCodec)
        assertTrue(migratedSnap.overrideVolumeButtons)

        val fastRestored = def.withAppliedPreset("game_mode").withMaxAudioQuality(true).withMaxAudioQuality(false)
        assertEquals("lpcm", fastRestored.audioCodecPref)
        assertEquals("ultra_low", fastRestored.audioLatencyMode)

        // 4. Switching between presets overrides ALL global stream settings, while switching to Custom preserves 100% of them
        val fastSnap = def.withAppliedPreset("game_mode")
        assertTrue(fastSnap.startWithInputEnabled)
        assertEquals("cbp_only", fastSnap.customCodecMask)
        assertEquals("turbo_game", fastSnap.framePacingMode)
        assertEquals(0, fastSnap.idrKeepAliveMs)

        val backToBalanced = fastSnap.withAppliedPreset("mid_balanced")
        assertFalse(backToBalanced.startWithInputEnabled)
        assertEquals("hevc_chp_cbp", backToBalanced.customCodecMask)
        assertEquals(100, backToBalanced.customMaxBitrateMbps)
        assertEquals("adaptive_rtcp", backToBalanced.rtcpFeedbackMode)
        assertEquals("turbo_game", backToBalanced.framePacingMode)
        assertEquals(2500, backToBalanced.idrKeepAliveMs)

        val customFromFast = fastSnap.withAppliedPreset("custom")
        assertEquals("custom", customFromFast.streamPreset)
        assertEquals(fastSnap.startWithInputEnabled, customFromFast.startWithInputEnabled)
        assertEquals(fastSnap.framePacingMode, customFromFast.framePacingMode)
        assertEquals(fastSnap.idrKeepAliveMs, customFromFast.idrKeepAliveMs)
        assertEquals(fastSnap.audioCodecPref, customFromFast.audioCodecPref)
        assertEquals(fastSnap.audioLatencyMode, customFromFast.audioLatencyMode)
        assertEquals(fastSnap.rtcpFeedbackMode, customFromFast.rtcpFeedbackMode)
        assertEquals(fastSnap.customMsLatencyMode, customFromFast.customMsLatencyMode)
        assertEquals(fastSnap.customMaxBitrateMbps, customFromFast.customMaxBitrateMbps)
        assertEquals(fastSnap.customWfdLatencyHex, customFromFast.customWfdLatencyHex)

        val resolvedFast = RtspSessionEngine.resolveStreamParams(
            RtspSessionEngine.VideoProfileConfig(
                streamPreset = fastSnap.streamPreset,
                strictSingleOptionMode = fastSnap.strictSingleOptionMode,
                customCodecMask = fastSnap.customCodecMask,
                customLevelHex = fastSnap.customLevelHex,
                customMsLatencyMode = fastSnap.customMsLatencyMode,
                customMaxBitrateMbps = fastSnap.customMaxBitrateMbps,
                customWfdLatencyHex = fastSnap.customWfdLatencyHex,
                customSliceEncoding = fastSnap.customSliceEncoding,
                customVfrFpsCtl = fastSnap.customVfrFpsCtl,
                customFormatChange = fastSnap.customFormatChange,
                audioCodecPref = fastSnap.audioCodecPref
            )
        )
        val resolvedCustom = RtspSessionEngine.resolveStreamParams(
            RtspSessionEngine.VideoProfileConfig(
                streamPreset = customFromFast.streamPreset,
                strictSingleOptionMode = customFromFast.strictSingleOptionMode,
                customCodecMask = customFromFast.customCodecMask,
                customLevelHex = customFromFast.customLevelHex,
                customMsLatencyMode = customFromFast.customMsLatencyMode,
                customMaxBitrateMbps = customFromFast.customMaxBitrateMbps,
                customWfdLatencyHex = customFromFast.customWfdLatencyHex,
                customSliceEncoding = customFromFast.customSliceEncoding,
                customVfrFpsCtl = customFromFast.customVfrFpsCtl,
                customFormatChange = customFromFast.customFormatChange,
                audioCodecPref = customFromFast.audioCodecPref
            )
        )
        assertEquals(resolvedFast.codecMask, resolvedCustom.codecMask)
        assertEquals(resolvedFast.msLatencyMode, resolvedCustom.msLatencyMode)
        assertEquals(resolvedFast.maxBitrateBps, resolvedCustom.maxBitrateBps)
        assertEquals(resolvedFast.wfdLatencyHex, resolvedCustom.wfdLatencyHex)
        assertEquals(resolvedFast.audioCodecs, resolvedCustom.audioCodecs)
    }

    @Test
    fun qolPrefsDefaultsPortraitEdidAndResetToDefaultsWork() {
        val store = HashMap<String, Any?>()
        val sp = SinkPreferences(createInMemorySharedPrefs(store), defaultDeviceName = "Tab-S6-Lite")
        val def = sp.load()
        assertEquals("fit", def.screenFitMode)
        assertFalse(def.portraitEdidEnabled)
        assertEquals("right_click", def.spenButtonAction)
        assertEquals("normal", def.spenPressureCurve)
        assertFalse(def.enableMice)
        assertFalse(def.connectionAccessControlEnabled)
        assertEquals("", def.allowedPeersData)
        assertEquals("", def.deniedPeersData)
        assertTrue(def.showVolumeOsd)
        assertFalse(def.enableBrightnessTools)
        assertEquals(ShortcutDockConfig.DEFAULT_SERIALIZED, def.shortcutDockLayout)
        assertEquals(
            listOf("win", "ctrl_c", "ctrl_v", "enter", "prtsc", "esc", "keyboard"),
            ShortcutDockConfig.DEFAULT_MAIN_IDS
        )
        val moved = ShortcutDockConfig.parse(def.shortcutDockLayout)
            .moveTo("paste", DockPlacement.MAIN)
            .moveStep("paste", -1)
        assertEquals(DockPlacement.MAIN, moved.placementOf("paste"))
        assertEquals(6, moved.mainIds.indexOf("paste"))
        val roundTripped = ShortcutDockConfig.parse(moved.serialize())
        assertEquals(moved, roundTripped)
        assertFalse(def.statsShowBitrate)
        assertFalse(def.statsShowLoss)
        assertFalse(def.statsShowInput)
        assertEquals(AppStrings.LANG_SYSTEM, def.appLanguage)
        assertTrue(def.rememberLastPc)

        // Balanced & Quality keep startWithInputEnabled=false; Custom preserves user choice cleanly
        assertFalse(def.withAppliedPreset("mid_balanced").startWithInputEnabled)
        assertFalse(def.withAppliedPreset("max_quality").startWithInputEnabled)
        assertTrue(def.withAppliedPreset("game_mode").startWithInputEnabled)
        assertFalse(def.copy(startWithInputEnabled = false).withAppliedPreset("custom").startWithInputEnabled)
        assertTrue(def.copy(startWithInputEnabled = true).withAppliedPreset("custom").startWithInputEnabled)

        // Portrait EDID swaps landscape -> portrait ONLY when portraitEdidEnabled is true
        assertEquals(1920 to 1200, def.resolveTargetResolution(2000, 1200, isPortrait = true))
        val portraitPref = def.copy(
            portraitEdidEnabled = true,
            screenFitMode = "fill",
            spenButtonAction = "middle_click",
            spenPressureCurve = "soft",
            enableMice = true,
            connectionAccessControlEnabled = true,
            enableBrightnessTools = true,
            shortcutDockLayout = moved.serialize(),
            statsShowBitrate = true,
            statsShowLoss = true,
            statsShowInput = true,
            lastPcIp = "192.168.1.42",
            lastPcName = "WINDOWS-PC",
            lastPcPort = 7236
        )
        assertEquals(1200 to 1920, portraitPref.resolveTargetResolution(2000, 1200, isPortrait = true))
        val portraitEdid = EdidBuilder.buildBaseBlock(1200, 2000, 60)
        assertEquals(16, portraitEdid[21].toInt() and 0xFF)
        assertTrue((portraitEdid[22].toInt() and 0xFF) >= 24)

        sp.save(portraitPref)
        val reloaded = sp.load()
        assertEquals("fill", reloaded.screenFitMode)
        assertEquals("middle_click", reloaded.spenButtonAction)
        assertEquals("soft", reloaded.spenPressureCurve)
        assertTrue(reloaded.enableMice)
        assertTrue(reloaded.connectionAccessControlEnabled)
        assertTrue(reloaded.enableBrightnessTools)
        assertEquals(moved.serialize(), reloaded.shortcutDockLayout)
        assertTrue(reloaded.statsShowBitrate)
        assertTrue(reloaded.statsShowLoss)
        assertTrue(reloaded.statsShowInput)
        assertEquals("192.168.1.42", reloaded.lastPcIp)
        assertEquals("WINDOWS-PC", reloaded.lastPcName)

        val reset = sp.resetToDefaults()
        assertEquals("Tab-S6-Lite", reset.deviceName)
        assertEquals("fit", reset.screenFitMode)
        assertFalse(reset.portraitEdidEnabled)
        assertFalse(reset.enableMice)
        assertFalse(reset.connectionAccessControlEnabled)
        assertFalse(reset.statsShowInput)
        assertEquals(AppStrings.LANG_SYSTEM, reset.appLanguage)
        assertEquals("", reset.allowedPeersData)
        assertEquals("", reset.deniedPeersData)
        assertFalse(reset.enableBrightnessTools)
        assertEquals(ShortcutDockConfig.DEFAULT_SERIALIZED, reset.shortcutDockLayout)
        assertEquals("", reset.lastPcIp)
    }

    @Test
    fun penPressureCurveAndConnectionAccessControlWork() {
        val soft = PenPressureCurve.parse("soft")
        val normal = PenPressureCurve.parse("normal")
        val firm = PenPressureCurve.parse("firm")
        assertTrue(soft.evaluate(0.5f) > normal.evaluate(0.5f))
        assertTrue(firm.evaluate(0.5f) < normal.evaluate(0.5f))
        assertEquals(0f, normal.evaluate(0f), 0.001f)
        assertEquals(1f, normal.evaluate(1f), 0.001f)

        val custom = PenPressureCurve(
            presetId = "custom",
            points = listOf(
                CurvePoint(0f, 0.05f),
                CurvePoint(0.25f, 0.40f),
                CurvePoint(0.5f, 0.65f),
                CurvePoint(0.75f, 0.90f),
                CurvePoint(1f, 1f)
            )
        )
        val parsedCustom = PenPressureCurve.parse(custom.serialize())
        assertEquals("custom", parsedCustom.presetId)
        assertEquals(5, parsedCustom.points.size)
        assertEquals(custom.evaluate(0.35f), parsedCustom.evaluate(0.35f), 0.01f)
        val lut = parsedCustom.buildLut(256)
        assertEquals(256, lut.size)
        assertEquals(parsedCustom.evaluate(0.5f), PenPressureCurve.evaluateLut(lut, 0.5f), 0.02f)

        val allowed = ConnectionAccessStore.addOrUpdate(
            emptyList(),
            PeerTrustEntry(id = "aa:bb:cc:dd:ee:ff", name = "WINDOWS-PC", addedAtMs = 1000L)
        )
        val denied = ConnectionAccessStore.addOrUpdate(
            emptyList(),
            PeerTrustEntry(id = "ip:192.168.0.99", name = "STRANGER-PC", addedAtMs = 2000L)
        )
        assertEquals(
            AccessDecision.ALLOW,
            ConnectionAccessStore.evaluate(
                enabled = true,
                allowed = allowed,
                denied = denied,
                mac = "AA:BB:CC:DD:EE:FF",
                name = "",
                ip = "192.168.137.1"
            )
        )
        assertEquals(
            AccessDecision.DENY,
            ConnectionAccessStore.evaluate(
                enabled = true,
                allowed = allowed,
                denied = denied,
                mac = "",
                name = "STRANGER-PC",
                ip = "192.168.0.99"
            )
        )
        assertEquals(
            AccessDecision.ASK,
            ConnectionAccessStore.evaluate(
                enabled = true,
                allowed = allowed,
                denied = denied,
                mac = "11:22:33:44:55:66",
                name = "OTHER-PC",
                ip = "192.168.137.5"
            )
        )
        val allowedRoundTrip = ConnectionAccessStore.parse(ConnectionAccessStore.serialize(allowed))
        assertEquals(1, allowedRoundTrip.size)
        assertEquals("WINDOWS-PC", allowedRoundTrip[0].name)
        assertTrue(ConnectionAccessStore.removeById(allowedRoundTrip, "aa:bb:cc:dd:ee:ff").isEmpty())
    }

    @Test
    fun customCommandsShortcutDockLanguageAndSpenRoundTrip() {
        assertEquals(
            "Ctrl+Shift+S",
            CustomCommandStore.formatCombo(CustomCommandStore.MOD_CTRL or CustomCommandStore.MOD_SHIFT, 0x16)
        )
        assertEquals("F5", CustomCommandStore.formatCombo(0, 0x3E))
        assertEquals("Win", CustomCommandStore.formatCombo(CustomCommandStore.MOD_WIN, 0))
        assertTrue(CustomCommandStore.isCustomId("custom_1"))
        assertFalse(CustomCommandStore.isCustomId("right_click"))

        val initialCmds = listOf(
            CustomCommand(
                id = "custom_1",
                name = "Clip%50;Save\tFast\n",
                mods = CustomCommandStore.MOD_CTRL or CustomCommandStore.MOD_ALT,
                hidUsage = 0x16
            ),
            CustomCommand(
                id = "custom_3",
                name = "Refresh",
                mods = 0,
                hidUsage = 0x3E
            )
        )
        assertEquals("custom_2", CustomCommandStore.nextId(initialCmds))
        val encodedCmds = CustomCommandStore.serialize(initialCmds)
        val decodedCmds = CustomCommandStore.parse(encodedCmds)
        assertEquals(2, decodedCmds.size)
        assertEquals("Clip%50;Save\tFast", decodedCmds[0].name)
        assertEquals(initialCmds[0].mods, decodedCmds[0].mods)
        assertEquals(initialCmds[0].hidUsage, decodedCmds[0].hidUsage)
        assertEquals("custom_3", decodedCmds[1].id)

        val allWithCustom = ShortcutDockConfig.allItems(decodedCmds)
        val item1 = ShortcutDockConfig.findItem("custom_1", decodedCmds)
        assertNotNull(item1)
        assertEquals(DockVisualTone.CUSTOM, item1!!.tone)
        assertTrue(item1.isCustom)
        assertTrue(allWithCustom.any { it.id == "custom_3" })

        val layoutWithCustom = ShortcutDockConfig.parse(
            "${ShortcutDockConfig.DEFAULT_MAIN_IDS.joinToString(",")},custom_1|${ShortcutDockConfig.DEFAULT_MORE_IDS.joinToString(",")}|custom_3",
            decodedCmds
        )
        assertEquals(DockPlacement.MAIN, layoutWithCustom.placementOf("custom_1"))
        assertEquals(DockPlacement.HIDDEN, layoutWithCustom.placementOf("custom_3"))
        val prunedAfterDelete = ShortcutDockConfig.parse(layoutWithCustom.serialize(), listOf(decodedCmds[1]))
        assertFalse("custom_1" in prunedAfterDelete.mainIds)
        assertFalse("custom_1" in prunedAfterDelete.moreIds)
        assertFalse("custom_1" in prunedAfterDelete.hiddenIds)
        assertEquals(DockPlacement.HIDDEN, prunedAfterDelete.placementOf("custom_3"))

        try {
            assertEquals(AppStrings.LANG_PT_BR, AppStrings.normalizeLanguage("pt_br"))
            assertEquals(AppStrings.LANG_EN, AppStrings.normalizeLanguage("en-US"))
            assertEquals(AppStrings.LANG_SYSTEM, AppStrings.normalizeLanguage("fr"))

            AppStrings.applyLanguage(AppStrings.LANG_PT_BR)
            assertTrue(AppStrings.isPortuguese)
            assertEquals("Salvar", AppStrings.tr("Save", "Salvar"))

            AppStrings.applyLanguage(AppStrings.LANG_EN)
            assertFalse(AppStrings.isPortuguese)
            assertEquals("Save", AppStrings.tr("Save", "Salvar"))
        } finally {
            AppStrings.applyLanguage(AppStrings.LANG_SYSTEM)
        }

        try {
            assertEquals(UiTheme.THEME_SYSTEM, UiTheme.normalizeTheme(null))
            assertEquals(UiTheme.THEME_LIGHT, UiTheme.normalizeTheme("LIGHT"))
            assertEquals(UiTheme.THEME_DARK, UiTheme.normalizeTheme("dark"))
            UiTheme.applyTheme(UiTheme.THEME_LIGHT)
            assertTrue(UiTheme.isLight)
            UiTheme.applyTheme(UiTheme.THEME_DARK)
            assertFalse(UiTheme.isLight)
        } finally {
            UiTheme.applyTheme(UiTheme.THEME_DARK)
        }

        val backing = LinkedHashMap<String, Any?>()
        val sp = SinkPreferences(createInMemorySharedPrefs(backing), "Tab-S6-Lite")
        assertEquals(UiTheme.THEME_SYSTEM, sp.load().appTheme)
        val saved = sp.load().copy(
            appLanguage = AppStrings.LANG_PT_BR,
            appTheme = UiTheme.THEME_LIGHT,
            customCommandsData = encodedCmds,
            spenButtonAction = "custom_1",
            shortcutDockLayout = layoutWithCustom.serialize()
        )
        sp.save(saved)
        val reloaded = sp.load()
        assertEquals(AppStrings.LANG_PT_BR, reloaded.appLanguage)
        assertEquals(UiTheme.THEME_LIGHT, reloaded.appTheme)
        assertEquals(encodedCmds, reloaded.customCommandsData)
        assertEquals("custom_1", reloaded.spenButtonAction)
        assertTrue(reloaded.shortcutDockLayout.contains("custom_1"))

        val reset = sp.resetToDefaults()
        assertEquals(AppStrings.LANG_SYSTEM, reset.appLanguage)
        assertEquals(UiTheme.THEME_SYSTEM, reset.appTheme)
        assertEquals("", reset.customCommandsData)
        assertEquals("right_click", reset.spenButtonAction)
        assertEquals(ShortcutDockConfig.DEFAULT_SERIALIZED, reset.shortcutDockLayout)
    }

    private fun createInMemorySharedPrefs(store: MutableMap<String, Any?>): android.content.SharedPreferences {
        lateinit var sp: android.content.SharedPreferences
        val editorHandler = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "putString" -> { store[args[0] as String] = args[1]; null }
                "putInt" -> { store[args[0] as String] = args[1]; null }
                "putBoolean" -> { store[args[0] as String] = args[1]; null }
                "putFloat" -> { store[args[0] as String] = args[1]; null }
                "putLong" -> { store[args[0] as String] = args[1]; null }
                "remove" -> { store.remove(args[0] as String); null }
                "clear" -> { store.clear(); null }
                "commit" -> true
                "apply" -> Unit
                else -> null
            }
        }
        val editorIface = android.content.SharedPreferences.Editor::class.java
        val spHandler = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "getString" -> store[args[0] as String] as? String ?: args[1] as? String
                "getInt" -> (store[args[0] as String] as? Int) ?: args[1] as Int
                "getBoolean" -> (store[args[0] as String] as? Boolean) ?: args[1] as Boolean
                "getFloat" -> (store[args[0] as String] as? Float) ?: args[1] as Float
                "getLong" -> (store[args[0] as String] as? Long) ?: args[1] as Long
                "contains" -> store.containsKey(args[0] as String)
                "getAll" -> store
                "edit" -> java.lang.reflect.Proxy.newProxyInstance(editorIface.classLoader, arrayOf(editorIface)) { proxyObj, m, a ->
                    val res = editorHandler.invoke(proxyObj, m, a)
                    if (m.returnType == editorIface) proxyObj else res
                }
                else -> null
            }
        }
        sp = java.lang.reflect.Proxy.newProxyInstance(
            android.content.SharedPreferences::class.java.classLoader,
            arrayOf(android.content.SharedPreferences::class.java),
            spHandler
        ) as android.content.SharedPreferences
        return sp
    }
}

package io.github.panictitan.miracast.miracast

import android.os.Process
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Receives Miracast RTP/UDP (RFC 2250 MPEG2-TS) or raw MPEG2-TS-over-UDP on port 19000,
 * dynamically discovers Video (H.264) & Audio (LPCM / AAC) PIDs from PAT/PMT, extracts
 * Annex-B H.264 Access Units (with SPS/PPS caching & IDR injection) and audio PCM/AAC frames,
 * tracks RTP packet loss to trigger `wfd_idr_request`, and emits periodic RTCP Receiver Reports.
 */
class RtpMpegTsDemuxer(
    private val listenPort: Int = 19000,
    private val listener: StreamListener
) {
    interface StreamListener {
        fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean)
        fun onVideoCodecChanged(codec: VideoCodec) {}
        fun onAudioFrame(codec: AudioCodec, data: ByteArray, sampleRate: Int, channels: Int, ptsUs: Long)
        fun onPacketLossDetected(lostDelta: Int)
        fun onStreamBitrateMeasured(mbps: Double, elapsedSinceStartMs: Long) {}
        fun onLiveNetworkStats(mbps: Double, packetLossPercent: Double) {}
        fun onLog(level: String, message: String)
    }

    enum class VideoCodec {
        H264,
        HEVC
    }

    enum class AudioCodec {
        PCM_S16LE,
        AAC_ADTS
    }

    private val running = AtomicBoolean(false)
    private var rtpSocket: DatagramSocket? = null
    private var rtcpSocket: DatagramSocket? = null
    private var tcpServerSocket: java.net.ServerSocket? = null
    private var activeTcpClient: java.net.Socket? = null
    private var rtcpRxThread: Thread? = null
    private var rtcpScheduler: ScheduledExecutorService? = null

    @Volatile
    private var sourceAddr: InetAddress? = null

    @Volatile
    private var allowedSourceAddr: InetAddress? = null

    @Volatile
    var restrictToP2pWhenNoSource: Boolean = true

    @Volatile
    private var sourceRtcpPort: Int = 0

    @Volatile
    private var sourceRtpPort: Int = 0

    // Dynamic TS PIDs (initialized with standard WFD defaults in case we join mid-stream before PAT/PMT)
    private var pmtPid: Int = -1
    private var videoPid: Int = 0x1011
    private var videoStreamType: Int = STREAM_TYPE_H264
    private var audioPid: Int = 0x1100
    private var audioStreamType: Int = STREAM_TYPE_LPCM_WFD

    @Volatile
    var packetLossRecoveryMode: String = "hold_until_idr"

    @Volatile
    var rtcpFeedbackEnabled: Boolean = true

    @Volatile
    var ultraLowLatencyFlush: Boolean = false

    private var healthScheduler: ScheduledExecutorService? = null

    // Reassembly buffers
    private val videoPesBuffer = ByteArrayOutputStream(524288)
    private val audioPesBuffer = ByteArrayOutputStream(16384)
    private var currentVideoPtsUs: Long = -1L
    private var currentVideoRtpTs: Long = -1L
    private var currentAudioPtsUs: Long = 0L
    private var inVideoPes = false
    private var inAudioPes = false
    private var expectedVideoEsBytes = 0
    private var currentPesBytesWritten = 0
    private var sawVideoTsInDatagram = false
    private var currentVideoAuCorrupted = false
    private var waitingForCleanIdrAfterLoss = false
    private var waitingForIdrSinceMs = 0L
    private var lastVideoCc = -1
    private var lastVideoPacketNano: Long = 0L
    private var flushedByIdleTimeout: Boolean = false

    // Cached H.264 / HEVC parameter sets (Annex-B with 4-byte start code 00 00 00 01)
    private var cachedVps: ByteArray? = null
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null

    // RTP / RTCP stats
    private var baseSeq = -1
    private var maxSeq = 0
    private var seqCycles = 0
    private var sourceSsrc = 0
    private var startNano = 0L
    private var lastIdrTriggerMs = 0L
    private var discoveredPmtLogged = false
    private var bytesSinceHealth = 0L
    private var pktsSinceHealth = 0L
    private var lossesSinceHealth = 0L
    private var lastHealthLogMs = 0L
    private var liveBytesWindow = 0L
    private var livePktsReceivedWindow = 0L
    private var livePktsLostWindow = 0L
    private var liveWindowStartMs = 0L
    private var sessionTotalLostPackets = 0L
    @Volatile
    private var sessionFirstPacketMs = 0L
    @Volatile
    private var reported5sBitrate = false

    @Volatile
    private var lastSrNtpMid32: Long = 0L
    @Volatile
    private var lastSrNano: Long = 0L
    @Volatile
    private var srSenderSsrc: Int = 0
    @Volatile
    private var lastSrSourcePort: Int = 0
    @Volatile
    private var rtcpSrReceivedCount: Long = 0L
    @Volatile
    private var rtcpRrSentCount: Long = 0L
    @Volatile
    private var loggedFirstSr: Boolean = false
    @Volatile
    private var resyncSeqOnNextPacket: Boolean = false
    @Volatile
    internal var testRtcpSink: ((ByteArray, Int) -> Unit)? = null

    fun setAllowedSourceIp(ip: String) {
        val clean = ip.trim().substringBefore('%')
        allowedSourceAddr = if (clean.isNotEmpty()) {
            runCatching { InetAddress.getByName(clean) }.getOrNull()
        } else {
            null
        }
    }

    private fun isAllowedSender(addr: InetAddress?): Boolean {
        val pinned = allowedSourceAddr
        if (pinned != null) return addr == pinned
        if (!restrictToP2pWhenNoSource) return true
        val b = addr?.address ?: return false
        if (b.size != 4) return true
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        val b2 = b[2].toInt() and 0xFF
        return (b0 == 192 && b1 == 168 && (b2 == 137 || b2 == 49)) ||
            (b0 == 127 && b1 == 0 && b2 == 0 && (b[3].toInt() and 0xFF) == 1)
    }

    fun setSourceRtcpEndpoint(ip: String, rtcpPort: Int, rtpPort: Int = 0) {
        val prevIp = sourceAddr?.hostAddress.orEmpty()
        if (ip.isNotBlank()) {
            runCatching {
                sourceAddr = InetAddress.getByName(ip)
            }
        }
        sourceRtcpPort = if (rtcpPort > 0) rtcpPort else 0
        sourceRtpPort = if (rtpPort > 0) rtpPort else 0
        if (prevIp.isNotEmpty() && ip.isNotBlank() && prevIp != ip) {
            resetParserState()
        }
    }

    /**
     * Resets all per-session RTP/TS/RTCP parser state on connect, streaming start, or session end
     * so stale sequence numbers or SR timestamps from a previous session never trigger false loss alarms.
     */
    fun resetSessionState() {
        sourceRtcpPort = 0
        sourceRtpPort = 0
        resetParserState()
    }

    /**
     * Called when Windows sends a mid-stream `SET_PARAMETER` changing video resolution/format
     * so the encoder restart's 1-packet sequence jump is absorbed cleanly without false loss alarms.
     */
    fun onStreamFormatChanged() {
        resyncSeqOnNextPacket = true
        lastVideoCc = -1
        waitingForCleanIdrAfterLoss = false
        waitingForIdrSinceMs = 0L
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        resetParserState()

        val healthSched = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "StreamHealthLog").apply { isDaemon = true }
        }
        healthScheduler = healthSched
        healthSched.scheduleAtFixedRate(
            { runCatching { logStreamHealthIfDue() } },
            2_000L,
            2_000L,
            TimeUnit.MILLISECONDS
        )

        // Always bind UDP :(listenPort + 1) so incoming RTCP Sender Reports (PT=200) from Windows are captured
        // even if rtcpFeedbackEnabled is toggled live or enabled during M6 SETUP.
        runCatching {
            val rtcp = DatagramSocket(null).apply {
                reuseAddress = true
                soTimeout = 1000
                runCatching { trafficClass = 0xA0 }
                bind(InetSocketAddress(listenPort + 1))
            }
            rtcpSocket = rtcp
            // Listen for RTCP Sender Reports (PT=200) from Windows and echo immediately with real SR LSR/DLSR
            rtcpRxThread = thread(name = "RtcpRx", isDaemon = true) {
                val rtcpBuf = ByteArray(2048)
                val rtcpPkt = DatagramPacket(rtcpBuf, rtcpBuf.size)
                while (running.get() && !rtcp.isClosed) {
                    try {
                        rtcp.receive(rtcpPkt)
                        if (!isAllowedSender(rtcpPkt.address)) continue
                        if (rtcpPkt.address != null) {
                            sourceAddr = rtcpPkt.address
                        }
                        if (rtcpPkt.port > 0) {
                            lastSrSourcePort = rtcpPkt.port
                            if (sourceRtcpPort <= 0) {
                                sourceRtcpPort = rtcpPkt.port
                            }
                        }
                        if (handleIncomingRtcpPacket(rtcpBuf, rtcpPkt.length, rtcpPkt.address?.hostAddress.orEmpty(), rtcpPkt.port)) {
                            // Always echo a compound RR when Windows sends an RTCP SR on :19001, even if
                            // bypass_none was selected in M3, so Windows's 10s RTCP watchdog never clamps bitrate.
                            runCatching { sendRtcpReceiverReport(forceOnSr = true) }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                        // Poll loop timeout
                    } catch (_: Throwable) {
                        if (!running.get()) break
                    }
                }
            }
            val sched = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "RtcpReporter").apply { isDaemon = true }
            }
            rtcpScheduler = sched
            sched.scheduleAtFixedRate(
                {
                    if (rtcpFeedbackEnabled) {
                        runCatching { sendRtcpReceiverReport() }
                    }
                },
                500L,
                500L,
                TimeUnit.MILLISECONDS
            )
        }

        // Miracast v2.3 Section 4.10.6 (Page 60): WFD R2 TCP Transport (RTP/AVP/TCP;unicast)
        // Listens on TCP :listenPort for RFC 4571 2-byte length-framed RTP packets when negotiated via wfd2_transport_switch
        thread(name = "RtpTcp4571Demuxer", isDaemon = true) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            try {
                val srv = java.net.ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(listenPort))
                }
                tcpServerSocket = srv
                while (running.get()) {
                    val client = try {
                        srv.accept()
                    } catch (_: Throwable) {
                        if (!running.get()) break
                        continue
                    }
                    if (!isAllowedSender(client.inetAddress)) {
                        runCatching { client.close() }
                        continue
                    }
                    runCatching { activeTcpClient?.close() }
                    activeTcpClient = client
                    client.tcpNoDelay = true
                    client.receiveBufferSize = 4 * 1024 * 1024
                    if (sourceAddr == null) {
                        sourceAddr = client.inetAddress
                    }
                    listener.onLog("INFO", "WFD R2 TCP RTP (RFC 4571) stream connected from ${client.inetAddress?.hostAddress}:$listenPort")
                    runCatching {
                        processRfc4571Stream(client.getInputStream())
                    }
                }
            } catch (_: Throwable) {
                // Ignore if port busy or stopped
            }
        }

        thread(name = "RtpTsDemuxer", isDaemon = true) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
            try {
                var appliedLowLat = ultraLowLatencyFlush
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    receiveBufferSize = 16 * 1024 * 1024
                    soTimeout = if (appliedLowLat) 4 else 6 // Wake interval to check burst-idle threshold without chopping multi-packet frames
                    runCatching { trafficClass = 0xA0 } // CS5 / low-latency media
                    bind(InetSocketAddress(listenPort))
                    runCatching { trafficClass = 0xA0 }
                }
                rtpSocket = sock

                val rtcpLabel = if (rtcpFeedbackEnabled) "Adaptive RTCP :${listenPort + 1}" else "RTCP Bypass(none)"
                listener.onLog("INFO", "RTP/MPEG2-TS demuxer listening on UDP/TCP :$listenPort ($rtcpLabel)")
                val buf = ByteArray(65536)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get()) {
                    val wantLowLat = ultraLowLatencyFlush
                    if (wantLowLat != appliedLowLat) {
                        appliedLowLat = wantLowLat
                        runCatching { sock.soTimeout = if (wantLowLat) 4 else 6 }
                    }
                    try {
                        sock.receive(pkt)
                        if (!isAllowedSender(pkt.address)) continue
                        if (sourceAddr == null) {
                            sourceAddr = pkt.address
                        }
                        processUdpDatagram(buf, pkt.length)
                    } catch (_: java.net.SocketTimeoutException) {
                        flushPendingVideoOnBurstIdle()
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    listener.onLog("ERROR", "RTP receiver error: ${t.message}")
                }
            } finally {
                stopInternal()
            }
        }
    }

    /**
     * Reads RFC 4571 length-prefixed RTP packets (`[2-byte big-endian length][RTP packet]`)
     * over a WFD R2 `RTP/AVP/TCP;unicast` connection (Miracast Spec v2.3 Section 4.10.6, Page 60).
     */
    internal fun processRfc4571Stream(input: java.io.InputStream) {
        val hdr = ByteArray(2)
        val buf = ByteArray(65536)
        while (running.get() || input.available() > 0) {
            val h0 = input.read()
            if (h0 < 0) break
            val h1 = input.read()
            if (h1 < 0) break
            hdr[0] = h0.toByte()
            hdr[1] = h1.toByte()
            val pktLen = ((h0 and 0xFF) shl 8) or (h1 and 0xFF)
            if (pktLen <= 0) continue
            var readTotal = 0
            while (readTotal < pktLen) {
                val n = input.read(buf, readTotal, pktLen - readTotal)
                if (n <= 0) return
                readTotal += n
            }
            processUdpDatagram(buf, pktLen)
        }
        flushPendingVideoOnBurstIdle(force = true)
    }

    fun stop() {
        running.set(false)
        stopInternal()
    }

    private fun stopInternal() {
        runCatching { healthScheduler?.shutdownNow() }
        healthScheduler = null
        runCatching { rtcpScheduler?.shutdownNow() }
        rtcpScheduler = null
        runCatching { rtpSocket?.close() }
        rtpSocket = null
        runCatching { rtcpSocket?.close() }
        rtcpSocket = null
        runCatching { rtcpRxThread?.interrupt() }
        rtcpRxThread = null
        runCatching { activeTcpClient?.close() }
        activeTcpClient = null
        runCatching { tcpServerSocket?.close() }
        tcpServerSocket = null
    }

    private fun resetParserState() {
        pmtPid = -1
        videoPid = 0x1011
        videoStreamType = STREAM_TYPE_H264
        audioPid = 0x1100
        audioStreamType = STREAM_TYPE_LPCM_WFD
        videoPesBuffer.reset()
        audioPesBuffer.reset()
        currentVideoPtsUs = -1L
        currentVideoRtpTs = -1L
        inVideoPes = false
        inAudioPes = false
        expectedVideoEsBytes = 0
        currentPesBytesWritten = 0
        sawVideoTsInDatagram = false
        currentVideoAuCorrupted = false
        waitingForCleanIdrAfterLoss = false
        waitingForIdrSinceMs = 0L
        lastVideoCc = -1
        lastVideoPacketNano = 0L
        flushedByIdleTimeout = false
        cachedVps = null
        cachedSps = null
        cachedPps = null
        baseSeq = -1
        maxSeq = 0
        seqCycles = 0
        sourceSsrc = 0
        startNano = 0L
        discoveredPmtLogged = false
        bytesSinceHealth = 0L
        pktsSinceHealth = 0L
        lossesSinceHealth = 0L
        lastHealthLogMs = System.currentTimeMillis()
        liveBytesWindow = 0L
        livePktsReceivedWindow = 0L
        livePktsLostWindow = 0L
        liveWindowStartMs = lastHealthLogMs
        sessionTotalLostPackets = 0L
        sessionFirstPacketMs = 0L
        reported5sBitrate = false
        lastSrNtpMid32 = 0L
        lastSrNano = 0L
        srSenderSsrc = 0
        lastSrSourcePort = 0
        rtcpSrReceivedCount = 0L
        rtcpRrSentCount = 0L
        loggedFirstSr = false
        resyncSeqOnNextPacket = false
    }

    internal fun flushPendingVideoOnBurstIdle(
        force: Boolean = false,
        nowNano: Long = System.nanoTime()
    ) {
        if (!inVideoPes || videoPesBuffer.size() < 5) return
        if (!force) {
            val idleMs = if (lastVideoPacketNano > 0L) {
                ((nowNano - lastVideoPacketNano) / 1_000_000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val idleThresholdMs = if (ultraLowLatencyFlush) {
                BURST_IDLE_FLUSH_LOW_LATENCY_MS
            } else {
                BURST_IDLE_FLUSH_STANDARD_MS
            }
            if (idleMs < idleThresholdMs) return

            if (expectedVideoEsBytes > 0 && currentPesBytesWritten < expectedVideoEsBytes) {
                if (idleMs < INCOMPLETE_PES_ABORT_MS) return
                videoPesBuffer.reset()
                inVideoPes = false
                expectedVideoEsBytes = 0
                currentPesBytesWritten = 0
                triggerCleanIdrRecoveryWithoutTaintingNextAu(
                    "Incomplete bounded video PES timed out after ${idleMs}ms; gating until clean IDR"
                )
                return
            }
        }

        val rawCheck = videoPesBuffer.toByteArray()
        if (containsVclSlice(rawCheck, videoStreamType == STREAM_TYPE_HEVC)) {
            flushVideoAccessUnit(rawCheck)
            videoPesBuffer.reset()
            inVideoPes = false
            expectedVideoEsBytes = 0
            currentPesBytesWritten = 0
            flushedByIdleTimeout = !force
        }
    }

    private fun triggerCleanIdrRecoveryWithoutTaintingNextAu(logMessage: String) {
        listener.onLog("WARN", logMessage)
        flushedByIdleTimeout = false
        val mode = packetLossRecoveryMode
        if (mode != "drop_corrupted_frame" && mode != "slice_concealment") {
            waitingForCleanIdrAfterLoss = true
            if (waitingForIdrSinceMs == 0L) {
                waitingForIdrSinceMs = System.currentTimeMillis()
            }
        }
        val now = System.currentTimeMillis()
        if (now - lastIdrTriggerMs >= 400L) {
            lastIdrTriggerMs = now
            listener.onPacketLossDetected(1)
        }
    }

    internal fun processUdpDatagram(buf: ByteArray, len: Int) {
        if (len <= 0) return
        val nowMs = System.currentTimeMillis()
        if (sessionFirstPacketMs == 0L) {
            sessionFirstPacketMs = nowMs
            lastHealthLogMs = nowMs
            liveWindowStartMs = nowMs
        }
        bytesSinceHealth += len
        liveBytesWindow += len
        livePktsReceivedWindow++
        pktsSinceHealth++

        // Handle raw MPEG2-TS over UDP (starts directly with 0x47 sync bytes)
        var offset: Int
        var payloadLen: Int
        var rtpMarker = false
        var packetRtpTs = -1L
        if ((buf[0].toInt() and 0xFF) == 0x47 && len % 188 == 0) {
            offset = 0
            payloadLen = len
        } else if (len >= 12 && ((buf[0].toInt() and 0xC0) == 0x80)) {
            // Standard RTP v2 (RFC 3550) header parsing
            val cc = buf[0].toInt() and 0x0F
            val hasExt = (buf[0].toInt() and 0x10) != 0
            val hasPad = (buf[0].toInt() and 0x20) != 0
            rtpMarker = (buf[1].toInt() and 0x80) != 0

            val seq = ((buf[2].toInt() and 0xFF) shl 8) or (buf[3].toInt() and 0xFF)
            val ts = ((buf[4].toLong() and 0xFF) shl 24) or
                ((buf[5].toLong() and 0xFF) shl 16) or
                ((buf[6].toLong() and 0xFF) shl 8) or
                (buf[7].toLong() and 0xFF)
            packetRtpTs = ts
            val ssrc = ((buf[8].toInt() and 0xFF) shl 24) or
                ((buf[9].toInt() and 0xFF) shl 16) or
                ((buf[10].toInt() and 0xFF) shl 8) or
                (buf[11].toInt() and 0xFF)
            trackRtpStats(seq, ts, ssrc)

            offset = 12 + cc * 4
            if (hasExt && offset + 4 <= len) {
                val extWords = ((buf[offset + 2].toInt() and 0xFF) shl 8) or (buf[offset + 3].toInt() and 0xFF)
                offset += 4 + extWords * 4
            }
            var end = len
            if (hasPad && end > offset) {
                val padLen = buf[end - 1].toInt() and 0xFF
                if (padLen in 1..(end - offset)) {
                    end -= padLen
                }
            }
            payloadLen = end - offset
        } else {
            return
        }

        // Process 188-byte MPEG2-TS packets
        sawVideoTsInDatagram = false
        while (payloadLen >= 188) {
            if ((buf[offset].toInt() and 0xFF) != 0x47) {
                // Resynchronize within buffer if shifted
                offset++
                payloadLen--
                continue
            }
            parseTsPacket(buf, offset, packetRtpTs)
            offset += 188
            payloadLen -= 188
        }
        if ((rtpMarker || packetRtpTs < 0L) && sawVideoTsInDatagram && inVideoPes) {
            // Flush when RTP Marker=1 (RFC 2250 end-of-frame marker) or raw TS completes the PES payload,
            // provided at least one VCL slice is present and any explicit PES length has been satisfied.
            val pesLenSatisfied = if (rtpMarker) {
                expectedVideoEsBytes == 0 || currentPesBytesWritten >= expectedVideoEsBytes
            } else {
                expectedVideoEsBytes > 0 && currentPesBytesWritten >= expectedVideoEsBytes
            }
            if (pesLenSatisfied && videoPesBuffer.size() >= 5) {
                val rawCheck = videoPesBuffer.toByteArray()
                if (containsVclSlice(rawCheck, videoStreamType == STREAM_TYPE_HEVC)) {
                    flushVideoAccessUnit(rawCheck)
                    videoPesBuffer.reset()
                    inVideoPes = false
                    expectedVideoEsBytes = 0
                    currentPesBytesWritten = 0
                }
            }
        }
        if (!sawVideoTsInDatagram && inVideoPes) {
            flushPendingVideoOnBurstIdle(force = false)
        }
    }

    private fun parseTsPacket(buf: ByteArray, start: Int, packetRtpTs: Long = -1L) {
        val b1 = buf[start + 1].toInt() and 0xFF
        val b2 = buf[start + 2].toInt() and 0xFF
        val b3 = buf[start + 3].toInt() and 0xFF

        val tei = (b1 and 0x80) != 0
        if (tei) return
        val pusi = (b1 and 0x40) != 0
        val pid = ((b1 and 0x1F) shl 8) or b2
        val afc = (b3 ushr 4) and 0x03

        if (pid == 0x1FFF || afc == 0 || afc == 2) return // Null or adaptation-only

        val cc = b3 and 0x0F
        var discontinuityFlag = false
        var payloadOff = start + 4
        if (afc == 3) {
            val afLen = buf[payloadOff].toInt() and 0xFF
            if (afLen > 0 && payloadOff + 1 < start + 188) {
                discontinuityFlag = (buf[payloadOff + 1].toInt() and 0x80) != 0
            }
            payloadOff += 1 + afLen
        }
        val payloadEnd = start + 188
        if (payloadOff >= payloadEnd) return

        when (pid) {
            0x0000 -> parsePat(buf, payloadOff, payloadEnd, pusi)
            pmtPid -> parsePmt(buf, payloadOff, payloadEnd, pusi)
            videoPid -> {
                if (lastVideoCc != -1 && !discontinuityFlag) {
                    val expectedCc = (lastVideoCc + 1) and 0x0F
                    if (cc != expectedCc && cc != lastVideoCc) {
                        markVideoPacketLoss(1)
                    }
                }
                lastVideoCc = cc
                handleVideoTsPayload(buf, payloadOff, payloadEnd, pusi, packetRtpTs)
            }
            audioPid -> handleAudioTsPayload(buf, payloadOff, payloadEnd, pusi)
        }
    }

    private fun parsePat(buf: ByteArray, offInit: Int, end: Int, pusi: Boolean) {
        var off = offInit
        if (pusi) {
            val pointer = buf[off].toInt() and 0xFF
            off += 1 + pointer
        }
        if (off + 8 > end || (buf[off].toInt() and 0xFF) != 0x00) return
        val secLen = ((buf[off + 1].toInt() and 0x0F) shl 8) or (buf[off + 2].toInt() and 0xFF)
        val tableEnd = minOf(end, off + 3 + secLen - 4)
        var pos = off + 8
        while (pos + 4 <= tableEnd) {
            val progNum = ((buf[pos].toInt() and 0xFF) shl 8) or (buf[pos + 1].toInt() and 0xFF)
            val progPid = ((buf[pos + 2].toInt() and 0x1F) shl 8) or (buf[pos + 3].toInt() and 0xFF)
            if (progNum != 0) {
                pmtPid = progPid
                return
            }
            pos += 4
        }
    }

    private fun parsePmt(buf: ByteArray, offInit: Int, end: Int, pusi: Boolean) {
        var off = offInit
        if (pusi) {
            val pointer = buf[off].toInt() and 0xFF
            off += 1 + pointer
        }
        if (off + 12 > end || (buf[off].toInt() and 0xFF) != 0x02) return
        val secLen = ((buf[off + 1].toInt() and 0x0F) shl 8) or (buf[off + 2].toInt() and 0xFF)
        val tableEnd = minOf(end, off + 3 + secLen - 4)
        val progInfoLen = ((buf[off + 10].toInt() and 0x0F) shl 8) or (buf[off + 11].toInt() and 0xFF)
        var pos = off + 12 + progInfoLen
        var changed = false
        while (pos + 5 <= tableEnd) {
            val streamType = buf[pos].toInt() and 0xFF
            val esPid = ((buf[pos + 1].toInt() and 0x1F) shl 8) or (buf[pos + 2].toInt() and 0xFF)
            val esInfoLen = ((buf[pos + 3].toInt() and 0x0F) shl 8) or (buf[pos + 4].toInt() and 0xFF)
            when (streamType) {
                STREAM_TYPE_H264 -> {
                    if (videoPid != esPid || videoStreamType != STREAM_TYPE_H264) changed = true
                    videoPid = esPid
                    if (videoStreamType != STREAM_TYPE_H264) {
                        videoStreamType = STREAM_TYPE_H264
                        listener.onVideoCodecChanged(VideoCodec.H264)
                    }
                }
                STREAM_TYPE_HEVC -> {
                    if (videoPid != esPid || videoStreamType != STREAM_TYPE_HEVC) changed = true
                    videoPid = esPid
                    if (videoStreamType != STREAM_TYPE_HEVC) {
                        videoStreamType = STREAM_TYPE_HEVC
                        listener.onVideoCodecChanged(VideoCodec.HEVC)
                    }
                }
                STREAM_TYPE_AAC_ADTS, STREAM_TYPE_AAC_LATM -> {
                    if (audioPid != esPid || audioStreamType != STREAM_TYPE_AAC_ADTS) changed = true
                    audioPid = esPid
                    audioStreamType = STREAM_TYPE_AAC_ADTS
                }
                STREAM_TYPE_LPCM_WFD, 0x80, 0x06 -> {
                    if (audioPid != esPid || audioStreamType != STREAM_TYPE_LPCM_WFD) changed = true
                    audioPid = esPid
                    audioStreamType = STREAM_TYPE_LPCM_WFD
                }
            }
            pos += 5 + esInfoLen
        }
        if (changed || !discoveredPmtLogged) {
            discoveredPmtLogged = true
            val vName = if (videoStreamType == STREAM_TYPE_HEVC) "H.265/HEVC(0x24)" else "H.264/AVC(0x1B)"
            val aName = if (audioStreamType == STREAM_TYPE_AAC_ADTS) "AAC" else "LPCM"
            listener.onLog(
                "INFO",
                "MPEG-TS PMT discovered: Video=$vName pid=0x${videoPid.toString(16)}, Audio=$aName pid=0x${audioPid.toString(16)}"
            )
        }
    }

    private fun handleVideoTsPayload(buf: ByteArray, off: Int, end: Int, pusi: Boolean, packetRtpTs: Long) {
        sawVideoTsInDatagram = true
        lastVideoPacketNano = System.nanoTime()
        if (pusi) {
            val hasPesStartCode = off + 9 <= end &&
                buf[off] == 0x00.toByte() &&
                buf[off + 1] == 0x00.toByte() &&
                buf[off + 2] == 0x01.toByte()

            if (!hasPesStartCode) {
                if (inVideoPes && end > off) {
                    val chunkLen = end - off
                    videoPesBuffer.write(buf, off, chunkLen)
                    currentPesBytesWritten += chunkLen
                } else if (flushedByIdleTimeout && end > off) {
                    triggerCleanIdrRecoveryWithoutTaintingNextAu(
                        "Late video continuation packet after burst-idle flush; gating until clean IDR"
                    )
                }
                return
            }
            flushedByIdleTimeout = false

            val pesPacketLen = ((buf[off + 4].toInt() and 0xFF) shl 8) or (buf[off + 5].toInt() and 0xFF)
            val flags2 = buf[off + 7].toInt() and 0xFF
            val hdrDataLen = buf[off + 8].toInt() and 0xFF
            val esStart = off + 9 + hdrDataLen
            val newExpectedEs = if (pesPacketLen > 3 + hdrDataLen) pesPacketLen - 3 - hdrDataLen else 0
            val newPtsUs = if ((flags2 and 0x80) != 0 && off + 14 <= end) {
                parsePesPtsUs(buf, off + 9)
            } else {
                -1L
            }

            if (inVideoPes && videoPesBuffer.size() > 0) {
                val existingBytes = videoPesBuffer.toByteArray()
                val existingHasVcl = containsVclSlice(existingBytes, videoStreamType == STREAM_TYPE_HEVC)
                val samePts = newPtsUs >= 0L && currentVideoPtsUs >= 0L && newPtsUs == currentVideoPtsUs
                val sameRtpTs = newPtsUs < 0L && packetRtpTs >= 0L && currentVideoRtpTs >= 0L && packetRtpTs == currentVideoRtpTs
                if (!existingHasVcl || samePts || sameRtpTs) {
                    // Same Access Unit (e.g. SPS/PPS PES followed by slice PES, or multi-slice PES packets of same frame):
                    // Coalesce into videoPesBuffer so frame-level hardware decoders (OMX.qcom.video.decoder.avc) receive the full frame!
                    expectedVideoEsBytes = newExpectedEs
                    currentPesBytesWritten = 0
                    if (newPtsUs >= 0L) currentVideoPtsUs = newPtsUs
                    if (packetRtpTs >= 0L && currentVideoRtpTs < 0L) currentVideoRtpTs = packetRtpTs
                    if (esStart < end) {
                        val chunkLen = end - esStart
                        videoPesBuffer.write(buf, esStart, chunkLen)
                        currentPesBytesWritten += chunkLen
                    }
                    return
                } else {
                    flushVideoAccessUnit(existingBytes)
                }
            }

            videoPesBuffer.reset()
            inVideoPes = true
            expectedVideoEsBytes = newExpectedEs
            currentPesBytesWritten = 0
            if (newPtsUs >= 0L) {
                currentVideoPtsUs = newPtsUs
            } else if (currentVideoPtsUs < 0L) {
                currentVideoPtsUs = 0L
            }
            currentVideoRtpTs = packetRtpTs
            if (esStart < end) {
                val chunkLen = end - esStart
                videoPesBuffer.write(buf, esStart, chunkLen)
                currentPesBytesWritten += chunkLen
            }
        } else if (inVideoPes && end > off) {
            val chunkLen = end - off
            videoPesBuffer.write(buf, off, chunkLen)
            currentPesBytesWritten += chunkLen
        } else if (flushedByIdleTimeout && end > off) {
            triggerCleanIdrRecoveryWithoutTaintingNextAu(
                "Late video continuation packet after burst-idle flush; gating until clean IDR"
            )
        }
    }

    private fun containsVclSlice(raw: ByteArray, isHevc: Boolean): Boolean {
        var found = false
        forEachAnnexBNal(raw) { nalStart, nalLen ->
            if (nalLen <= 0 || found) return@forEachAnnexBNal
            if (isHevc) {
                val nalType = (raw[nalStart].toInt() ushr 1) and 0x3F
                if (nalType in 0..31) found = true
            } else {
                val nalType = raw[nalStart].toInt() and 0x1F
                if (nalType in 1..5) found = true
            }
        }
        return found
    }

    private fun flushVideoAccessUnit(preExtracted: ByteArray? = null) {
        val raw = preExtracted ?: videoPesBuffer.toByteArray()
        if (raw.size < 4) return

        val isHevc = (videoStreamType == STREAM_TYPE_HEVC)
        var hasVps = false
        var hasSps = false
        var hasPps = false
        var isIdr = false

        forEachAnnexBNal(raw) { nalStart, nalLen ->
            if (nalLen <= 0) return@forEachAnnexBNal
            if (isHevc) {
                val nalType = (raw[nalStart].toInt() ushr 1) and 0x3F
                when (nalType) {
                    in 16..21 -> isIdr = true
                    32 -> {
                        hasVps = true
                        cachedVps = ByteArray(4 + nalLen).apply {
                            this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                            System.arraycopy(raw, nalStart, this, 4, nalLen)
                        }
                    }
                    33 -> {
                        hasSps = true
                        cachedSps = ByteArray(4 + nalLen).apply {
                            this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                            System.arraycopy(raw, nalStart, this, 4, nalLen)
                        }
                    }
                    34 -> {
                        hasPps = true
                        cachedPps = ByteArray(4 + nalLen).apply {
                            this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                            System.arraycopy(raw, nalStart, this, 4, nalLen)
                        }
                    }
                }
            } else {
                when (raw[nalStart].toInt() and 0x1F) {
                    5 -> isIdr = true
                    7 -> {
                        hasSps = true
                        cachedSps = ByteArray(4 + nalLen).apply {
                            this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                            System.arraycopy(raw, nalStart, this, 4, nalLen)
                        }
                    }
                    8 -> {
                        hasPps = true
                        cachedPps = ByteArray(4 + nalLen).apply {
                            this[0] = 0; this[1] = 0; this[2] = 0; this[3] = 1
                            System.arraycopy(raw, nalStart, this, 4, nalLen)
                        }
                    }
                }
            }
        }

        // Ensure every IDR keyframe begins with inline (VPS+)SPS+PPS
        val outData = if (isIdr && (!hasSps || !hasPps || (isHevc && !hasVps))) {
            val vps = if (isHevc && !hasVps) cachedVps else null
            val sps = if (!hasSps) cachedSps else null
            val pps = if (!hasPps) cachedPps else null
            val extra = (vps?.size ?: 0) + (sps?.size ?: 0) + (pps?.size ?: 0)
            if (extra > 0) {
                ByteArray(extra + raw.size).also { out ->
                    var pos = 0
                    if (vps != null) {
                        System.arraycopy(vps, 0, out, pos, vps.size)
                        pos += vps.size
                    }
                    if (sps != null) {
                        System.arraycopy(sps, 0, out, pos, sps.size)
                        pos += sps.size
                    }
                    if (pps != null) {
                        System.arraycopy(pps, 0, out, pos, pps.size)
                        pos += pps.size
                    }
                    System.arraycopy(raw, 0, out, pos, raw.size)
                }
            } else {
                raw
            }
        } else {
            raw
        }

        val isCleanKeyframe = isIdr && !currentVideoAuCorrupted
        val mode = packetLossRecoveryMode

        if (currentVideoAuCorrupted) {
            currentVideoAuCorrupted = false
            when (mode) {
                "drop_corrupted_frame" -> {
                    // Drop the corrupted Access Unit so MediaCodec never decodes truncated macroblocks
                    return
                }
                "slice_concealment" -> {
                    // Forward to hardware decoder for error concealment while wfd_idr_request is in flight
                }
                else -> {
                    // Default "hold_until_idr": freeze last clean frame and gate P-frames until clean IDR arrives
                    waitingForCleanIdrAfterLoss = true
                    if (waitingForIdrSinceMs == 0L) {
                        waitingForIdrSinceMs = System.currentTimeMillis()
                    }
                    return
                }
            }
        }

        if (waitingForCleanIdrAfterLoss) {
            if (isCleanKeyframe) {
                waitingForCleanIdrAfterLoss = false
                waitingForIdrSinceMs = 0L
            } else {
                val now = System.currentTimeMillis()
                // Safety timeout: if Source takes >1500ms to send an IDR, allow resume while re-requesting IDR
                if (now - waitingForIdrSinceMs < 1500L) {
                    if (now - lastIdrTriggerMs >= 400L) {
                        lastIdrTriggerMs = now
                        listener.onPacketLossDetected(1)
                    }
                    return
                } else {
                    waitingForCleanIdrAfterLoss = false
                    waitingForIdrSinceMs = 0L
                }
            }
        }

        listener.onVideoAccessUnit(outData, currentVideoPtsUs, isIdr || hasSps)
    }

    private fun handleAudioTsPayload(buf: ByteArray, off: Int, end: Int, pusi: Boolean) {
        if (pusi) {
            if (inAudioPes && audioPesBuffer.size() > 0) {
                flushAudioPes()
            }
            audioPesBuffer.reset()
            inAudioPes = false

            if (off + 9 <= end &&
                buf[off] == 0x00.toByte() &&
                buf[off + 1] == 0x00.toByte() &&
                buf[off + 2] == 0x01.toByte()
            ) {
                val flags2 = buf[off + 7].toInt() and 0xFF
                val hdrDataLen = buf[off + 8].toInt() and 0xFF
                val esStart = off + 9 + hdrDataLen
                if ((flags2 and 0x80) != 0 && off + 14 <= end) {
                    currentAudioPtsUs = parsePesPtsUs(buf, off + 9)
                }
                inAudioPes = true
                if (esStart < end) {
                    audioPesBuffer.write(buf, esStart, end - esStart)
                }
            }
        } else if (inAudioPes) {
            audioPesBuffer.write(buf, off, end - off)
        }
    }

    private fun flushAudioPes() {
        val raw = audioPesBuffer.toByteArray()
        if (raw.isEmpty()) return

        if (audioStreamType == STREAM_TYPE_LPCM_WFD) {
            // WFD Spec Table 4-6: 4-byte private LPCM header before Big-Endian 16-bit PCM samples
            if (raw.size <= 4) return
            val hasWfdHeader = (raw[0].toInt() and 0xF0) == 0xA0
            val (sampleRate, channels) = parseWfdLpcmHeader(raw)
            val pcmOffset = if (hasWfdHeader) 4 else 0
            val pcmLen = (raw.size - pcmOffset) and 0xFFFFFFFE.toInt()
            if (pcmLen <= 0) return

            // Convert WFD Big-Endian signed 16-bit PCM -> Little-Endian PCM16 for Web Audio / AudioTrack
            val pcmLe = ByteArray(pcmLen)
            var i = 0
            while (i < pcmLen) {
                val hi = raw[pcmOffset + i]
                val lo = raw[pcmOffset + i + 1]
                pcmLe[i] = lo
                pcmLe[i + 1] = hi
                i += 2
            }
            listener.onAudioFrame(AudioCodec.PCM_S16LE, pcmLe, sampleRate, channels, currentAudioPtsUs)
        } else {
            val (sampleRate, channels) = parseAdtsAudioConfig(raw)
            listener.onAudioFrame(AudioCodec.AAC_ADTS, raw, sampleRate, channels, currentAudioPtsUs)
        }
    }

    private fun parsePesPtsUs(buf: ByteArray, off: Int): Long {
        val b0 = buf[off].toLong() and 0x0E
        val b1 = buf[off + 1].toLong() and 0xFF
        val b2 = buf[off + 2].toLong() and 0xFE
        val b3 = buf[off + 3].toLong() and 0xFF
        val b4 = buf[off + 4].toLong() and 0xFE
        val pts90k = (b0 shl 29) or (b1 shl 22) or (b2 shl 14) or (b3 shl 7) or (b4 ushr 1)
        return (pts90k * 100L) / 9L
    }

    private fun markVideoPacketLoss(lostPackets: Int) {
        currentVideoAuCorrupted = true
        val deltaLoss = lostPackets.coerceAtLeast(1)
        lossesSinceHealth += deltaLoss
        livePktsLostWindow += deltaLoss
        sessionTotalLostPackets += deltaLoss
        val now = System.currentTimeMillis()
        // Miracast Specification v2.3 Section 4.10.5 (Page 60):
        // Immediately request an IDR refresh with a fast 400ms cooldown when packet loss corrupts video
        if (now - lastIdrTriggerMs >= 400L) {
            lastIdrTriggerMs = now
            listener.onPacketLossDetected(lostPackets.coerceAtLeast(1))
        }
    }

    private fun trackRtpStats(seq: Int, ts: Long, ssrc: Int) {
        if (sourceSsrc != 0 && ssrc != sourceSsrc) {
            // New SSRC from a fresh session or encoder restart: absorb cleanly
            baseSeq = -1
            lastVideoCc = -1
            waitingForCleanIdrAfterLoss = false
            waitingForIdrSinceMs = 0L
            currentVideoAuCorrupted = false
        }
        sourceSsrc = ssrc

        if (baseSeq == -1 || resyncSeqOnNextPacket) {
            resyncSeqOnNextPacket = false
            baseSeq = seq
            maxSeq = seq
            seqCycles = 0
            if (startNano == 0L) startNano = System.nanoTime()
        } else {
            val delta = ((seq - (maxSeq and 0xFFFF)).toShort()).toInt()
            if (delta < -256 || delta > 256) {
                // Large sequence jump from encoder restart / format switch arriving ahead of RTSP SET_PARAMETER
                baseSeq = seq
                maxSeq = seq
                seqCycles = 0
                lastVideoCc = -1
                waitingForCleanIdrAfterLoss = false
                waitingForIdrSinceMs = 0L
                currentVideoAuCorrupted = false
            } else if (delta > 0) {
                if (delta > 1) {
                    markVideoPacketLoss(delta - 1)
                }
                if (seq < (maxSeq and 0xFFFF)) {
                    seqCycles += 0x10000
                }
                maxSeq = seq
            }
        }
    }

    internal fun handleIncomingRtcpPacket(buf: ByteArray, len: Int, srcIp: String, srcPort: Int): Boolean {
        if (len < 28) return false
        val version = (buf[0].toInt() ushr 6) and 0x03
        val pt = buf[1].toInt() and 0xFF
        if (version != 2 || pt != 200) return false // PT=200 (Sender Report)
        val ssrc = ((buf[4].toInt() and 0xFF) shl 24) or
            ((buf[5].toInt() and 0xFF) shl 16) or
            ((buf[6].toInt() and 0xFF) shl 8) or
            (buf[7].toInt() and 0xFF)
        if (ssrc != 0) {
            srSenderSsrc = ssrc
        }
        if (srcPort > 0) {
            lastSrSourcePort = srcPort
        }
        // RFC 3550 SR: NTP MSW at bytes 8..11, NTP LSW at bytes 12..15 -> LSR is middle 32 bits (bytes 10..13)
        val lsr = ((buf[10].toLong() and 0xFF) shl 24) or
            ((buf[11].toLong() and 0xFF) shl 16) or
            ((buf[12].toLong() and 0xFF) shl 8) or
            (buf[13].toLong() and 0xFF)
        lastSrNtpMid32 = lsr
        lastSrNano = System.nanoTime()
        rtcpSrReceivedCount++
        if (!loggedFirstSr) {
            loggedFirstSr = true
            listener.onLog(
                "DEBUG",
                "RTCP SR received from $srcIp:$srcPort (len=$len, SSRC=0x${ssrc.toUInt().toString(16)}, LSR=0x${lsr.toString(16).padStart(8, '0')})"
            )
        }
        return true
    }

    private fun logStreamHealthIfDue() {
        val nowMs = System.currentTimeMillis()
        if (baseSeq == -1 || lastHealthLogMs <= 0L) return

        val liveElapsed = nowMs - liveWindowStartMs
        if (liveWindowStartMs > 0L && liveElapsed >= 1_500L) {
            val liveMbps = (liveBytesWindow * 8.0) / (liveElapsed.coerceAtLeast(1L) * 1000.0)
            val expectedPkts = livePktsReceivedWindow + livePktsLostWindow
            val lossPct = if (expectedPkts > 0L) {
                ((livePktsLostWindow * 100.0) / expectedPkts).coerceIn(0.0, 100.0)
            } else {
                0.0
            }
            listener.onLiveNetworkStats(liveMbps, lossPct)
            liveBytesWindow = 0L
            livePktsReceivedWindow = 0L
            livePktsLostWindow = 0L
            liveWindowStartMs = nowMs
        }

        val sinceFirstMs = if (sessionFirstPacketMs > 0L) nowMs - sessionFirstPacketMs else 0L
        if (!reported5sBitrate && sessionFirstPacketMs > 0L && sinceFirstMs >= 5_000L) {
            reported5sBitrate = true
            val earlyElapsedMs = (nowMs - lastHealthLogMs).coerceAtLeast(1L)
            val earlyMbps = (bytesSinceHealth * 8.0) / (earlyElapsedMs * 1000.0)
            listener.onStreamBitrateMeasured(earlyMbps, sinceFirstMs)
        }

        if (nowMs - lastHealthLogMs >= 10_000L) {
            val elapsedMs = (nowMs - lastHealthLogMs).coerceAtLeast(1L)
            val mbps = (bytesSinceHealth * 8.0) / (elapsedMs * 1000.0)
            val vName = if (videoStreamType == STREAM_TYPE_HEVC) "HEVC" else "H.264"
            val aName = if (audioStreamType == STREAM_TYPE_AAC_ADTS) "AAC" else "LPCM"
            val rtcpStatus = if (rtcpFeedbackEnabled) {
                "RTCP SR=$rtcpSrReceivedCount/RR=$rtcpRrSentCount"
            } else {
                "RTCP=Bypass(SR=$rtcpSrReceivedCount/RR=$rtcpRrSentCount)"
            }
            listener.onLog(
                "INFO",
                String.format(
                    java.util.Locale.US,
                    "Stream health (10s): %.1f Mbps, %d pkts, loss=%d, codec=%s/%s, %s",
                    mbps,
                    pktsSinceHealth,
                    lossesSinceHealth,
                    vName,
                    aName,
                    rtcpStatus
                )
            )
            listener.onStreamBitrateMeasured(mbps, if (sinceFirstMs > 0L) sinceFirstMs else elapsedMs)
            bytesSinceHealth = 0L
            pktsSinceHealth = 0L
            lossesSinceHealth = 0L
            lastHealthLogMs = nowMs
        }
    }

    internal fun sendRtcpReceiverReport(forceOnSr: Boolean = false) {
        if (!rtcpFeedbackEnabled && !forceOnSr) return
        // Never emit an uninitialized LSR=0 / DLSR=0 RR before the Source's first RTCP SR arrives.
        if (lastSrNtpMid32 == 0L || lastSrNano <= 0L) return
        if (baseSeq == -1 && !forceOnSr) return

        val destPorts = LinkedHashSet<Int>(3)
        if (lastSrSourcePort > 0) destPorts.add(lastSrSourcePort)
        if (sourceRtcpPort > 0) destPorts.add(sourceRtcpPort)
        if (sourceRtpPort > 0) destPorts.add(sourceRtpPort + 1)
        if (destPorts.isEmpty()) return

        val extendedMax = if (baseSeq == -1) 0 else seqCycles + (maxSeq and 0xFFFF)
        val deltaNs = (System.nanoTime() - lastSrNano).coerceAtLeast(0L)
        val dlsr16_16 = ((deltaNs * 65536L) / 1_000_000_000L) and 0xFFFFFFFFL
        val effectiveSsrc = if (srSenderSsrc != 0) srSenderSsrc else sourceSsrc
        val compoundRr = buildCompoundRtcpReceiverReport(
            sourceSsrc = effectiveSsrc,
            extendedMax = extendedMax,
            lastSrNtpMid32 = lastSrNtpMid32,
            dlsr16_16 = dlsr16_16,
            fractionLost = 0,
            cumulativeLost = 0,
            interarrivalJitter = 0
        )

        val sink = testRtcpSink
        if (sink != null) {
            for (port in destPorts) {
                sink.invoke(compoundRr, port)
            }
            rtcpRrSentCount++
        }

        val addr = sourceAddr ?: return
        val sock = rtcpSocket ?: return
        runCatching {
            for (port in destPorts) {
                sock.send(DatagramPacket(compoundRr, compoundRr.size, addr, port))
            }
            if (sink == null) {
                rtcpRrSentCount++
            }
        }
    }

    companion object {
        const val STREAM_TYPE_H264 = 0x1B
        const val STREAM_TYPE_HEVC = 0x24
        const val STREAM_TYPE_AAC_ADTS = 0x0F
        const val STREAM_TYPE_AAC_LATM = 0x11
        const val STREAM_TYPE_LPCM_WFD = 0x83
        const val BURST_IDLE_FLUSH_LOW_LATENCY_MS = 18L
        const val BURST_IDLE_FLUSH_STANDARD_MS = 25L
        const val INCOMPLETE_PES_ABORT_MS = 80L

        /**
         * Builds a 32-byte RFC 3550 RTCP Receiver Report echoing the Source's SR middle-32 NTP timestamp (`LSR`)
         * and delay since last SR (`DLSR` in 1/65536s) along with real RFC 3550 loss & interarrival jitter.
         */
        fun buildRtcpReceiverReport(
            sourceSsrc: Int,
            extendedMax: Int,
            lastSrNtpMid32: Long = 0L,
            dlsr16_16: Long = 0L,
            fractionLost: Int = 0,
            cumulativeLost: Int = 0,
            interarrivalJitter: Int = 0
        ): ByteArray {
            val rr = ByteArray(32)
            rr[0] = 0x81.toByte() // V=2, P=0, RC=1
            rr[1] = 201.toByte()  // PT=RR
            rr[2] = 0x00; rr[3] = 0x07 // length in 32-bit words minus 1 = 7
            // Receiver SSRC ('MWS1')
            rr[4] = 0x4D; rr[5] = 0x57; rr[6] = 0x53; rr[7] = 0x01
            // Source SSRC
            rr[8] = ((sourceSsrc ushr 24) and 0xFF).toByte()
            rr[9] = ((sourceSsrc ushr 16) and 0xFF).toByte()
            rr[10] = ((sourceSsrc ushr 8) and 0xFF).toByte()
            rr[11] = (sourceSsrc and 0xFF).toByte()
            // Fraction lost (8b) + Cumulative lost (24b)
            val cum = cumulativeLost.coerceIn(0, 0x7FFFFF)
            rr[12] = (fractionLost and 0xFF).toByte()
            rr[13] = ((cum ushr 16) and 0xFF).toByte()
            rr[14] = ((cum ushr 8) and 0xFF).toByte()
            rr[15] = (cum and 0xFF).toByte()
            // Extended highest sequence number
            rr[16] = ((extendedMax ushr 24) and 0xFF).toByte()
            rr[17] = ((extendedMax ushr 16) and 0xFF).toByte()
            rr[18] = ((extendedMax ushr 8) and 0xFF).toByte()
            rr[19] = (extendedMax and 0xFF).toByte()
            // Interarrival jitter
            val j = interarrivalJitter.coerceAtLeast(0)
            rr[20] = ((j ushr 24) and 0xFF).toByte()
            rr[21] = ((j ushr 16) and 0xFF).toByte()
            rr[22] = ((j ushr 8) and 0xFF).toByte()
            rr[23] = (j and 0xFF).toByte()
            // LSR (middle 32 bits of last SR NTP timestamp)
            rr[24] = ((lastSrNtpMid32 ushr 24) and 0xFF).toByte()
            rr[25] = ((lastSrNtpMid32 ushr 16) and 0xFF).toByte()
            rr[26] = ((lastSrNtpMid32 ushr 8) and 0xFF).toByte()
            rr[27] = (lastSrNtpMid32 and 0xFF).toByte()
            // DLSR (delay since last SR in 1/65536 sec units)
            rr[28] = ((dlsr16_16 ushr 24) and 0xFF).toByte()
            rr[29] = ((dlsr16_16 ushr 16) and 0xFF).toByte()
            rr[30] = ((dlsr16_16 ushr 8) and 0xFF).toByte()
            rr[31] = (dlsr16_16 and 0xFF).toByte()
            return rr
        }

        /**
         * Builds an RFC 3550 Section 6.1 Compound RTCP packet (`RR PT=201` 32B + `SDES PT=202 CNAME` 16B = 48B)
         * required by Windows `MiracastSource` RTCP validation.
         */
        fun buildCompoundRtcpReceiverReport(
            sourceSsrc: Int,
            extendedMax: Int,
            lastSrNtpMid32: Long = 0L,
            dlsr16_16: Long = 0L,
            fractionLost: Int = 0,
            cumulativeLost: Int = 0,
            interarrivalJitter: Int = 0
        ): ByteArray {
            val rr = buildRtcpReceiverReport(
                sourceSsrc = sourceSsrc,
                extendedMax = extendedMax,
                lastSrNtpMid32 = lastSrNtpMid32,
                dlsr16_16 = dlsr16_16,
                fractionLost = fractionLost,
                cumulativeLost = cumulativeLost,
                interarrivalJitter = interarrivalJitter
            )
            val sdes = ByteArray(16)
            sdes[0] = 0x81.toByte() // V=2, P=0, SC=1
            sdes[1] = 202.toByte()  // PT=SDES (202)
            sdes[2] = 0x00; sdes[3] = 0x03 // length in 32-bit words minus 1 = 3 (16 bytes total)
            // Receiver SSRC ('MWS1')
            sdes[4] = 0x4D; sdes[5] = 0x57; sdes[6] = 0x53; sdes[7] = 0x01
            // SDES Item CNAME (1), length=4, "MWS1", END (0), padding (0)
            sdes[8] = 0x01; sdes[9] = 0x04
            sdes[10] = 0x4D; sdes[11] = 0x57; sdes[12] = 0x53; sdes[13] = 0x31
            sdes[14] = 0x00; sdes[15] = 0x00
            return rr + sdes
        }

        private val ADTS_SAMPLE_RATES = intArrayOf(
            96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
        )

        fun parseWfdLpcmHeader(raw: ByteArray): Pair<Int, Int> {
            if (raw.size >= 4 && (raw[0].toInt() and 0xF0) == 0xA0) {
                val flags = raw[3].toInt() and 0xFF
                val freqCode = (flags ushr 3) and 0x07
                val sampleRate = when (freqCode) {
                    1 -> 44100
                    2 -> 48000
                    else -> 48000
                }
                val channels = ((flags and 0x07) + 1).coerceIn(1, 2)
                return sampleRate to channels
            }
            return 48000 to 2
        }

        fun parseAdtsAudioConfig(raw: ByteArray): Pair<Int, Int> {
            if (raw.size >= 7 && (raw[0].toInt() and 0xFF) == 0xFF && (raw[1].toInt() and 0xF0) == 0xF0) {
                val freqIdx = (raw[2].toInt() ushr 2) and 0x0F
                val chCfg = ((raw[2].toInt() and 0x01) shl 2) or ((raw[3].toInt() ushr 6) and 0x03)
                val sampleRate = ADTS_SAMPLE_RATES.getOrElse(freqIdx) { 48000 }
                val channels = if (chCfg == 1) 1 else 2
                return sampleRate to channels
            }
            return 48000 to 2
        }

        inline fun forEachAnnexBNal(data: ByteArray, onNal: (start: Int, length: Int) -> Unit) {
            var i = 0
            var nalStart = -1
            val n = data.size
            while (i < n) {
                val scLen = when {
                    i + 3 < n && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                        data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte() -> 4
                    i + 2 < n && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                        data[i + 2] == 1.toByte() -> 3
                    else -> 0
                }
                if (scLen > 0) {
                    if (nalStart >= 0) {
                        onNal(nalStart, i - nalStart)
                    }
                    nalStart = i + scLen
                    i = nalStart
                } else {
                    i++
                }
            }
            if (nalStart in 0 until n) {
                onNal(nalStart, n - nalStart)
            }
        }
    }
}

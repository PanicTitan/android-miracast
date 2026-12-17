package io.github.panictitan.miracast.miracast

import io.github.panictitan.miracast.prefs.SinkPreferences
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Dual-mode Miracast RTSP (WFD 1.0) Session Engine:
 *  - Listens on TCP 7236 for Source-initiated Wi-Fi Direct sessions
 *  - Also supports proactive Source dial-out (MS-MICE / reverse-P2P Sources listening on 7236)
 * Implements M1–M7 negotiation, custom tablet EDID reporting, UIBC capability/port extraction,
 * keep-alive heartbeat 200 OK handling, and `wfd_idr_request` triggers.
 */
class RtspSessionEngine(
    private val rtspPort: Int = 7236,
    private val rtpPort: Int = 19000,
    private val callbacks: SessionCallbacks
) {
    data class UibcCapabilities(
        val port: Int,
        val hasHidc: Boolean,
        val hasGeneric: Boolean,
        val hidcTypes: Set<String> = emptySet(),
        val genericTypes: Set<String> = emptySet(),
        val rawLine: String = ""
    ) {
        val hidcKeyboard: Boolean get() = hasHidc && ("keyboard" in hidcTypes || (hidcTypes.isEmpty() && "keyboard" !in genericTypes))
        val hidcMouse: Boolean get() = hasHidc && ("mouse" in hidcTypes || (hidcTypes.isEmpty() && "mouse" !in genericTypes))
        val hidcMultiTouch: Boolean get() = hasHidc && ("multitouch" in hidcTypes || (hidcTypes.isEmpty() && "multitouch" !in genericTypes))
        val hidcGesture: Boolean get() = hasHidc && ("gesture" in hidcTypes || (hidcTypes.isEmpty() && "gesture" !in genericTypes))
        val hidcRemoteControl: Boolean get() = hasHidc && ("remotecontrol" in hidcTypes || (hidcTypes.isEmpty() && "remotecontrol" !in genericTypes))
        val hidcJoystick: Boolean get() = hasHidc && ("joystick" in hidcTypes)

        val genericKeyboard: Boolean get() = hasGeneric && (genericTypes.isEmpty() || "keyboard" in genericTypes)
        val genericMouse: Boolean get() = hasGeneric && (genericTypes.isEmpty() || "mouse" in genericTypes)
        val genericMultiTouch: Boolean get() = hasGeneric && (genericTypes.isEmpty() || "multitouch" in genericTypes)
        val genericSingleTouch: Boolean get() = hasGeneric && ("singletouch" in genericTypes)

        fun summaryLabel(): String {
            val parts = ArrayList<String>(4)
            if (hasHidc) {
                val list = if (hidcTypes.isEmpty()) "all" else hidcTypes.sorted().joinToString(",")
                parts.add("HIDC[$list]")
            }
            if (hasGeneric) {
                val list = if (genericTypes.isEmpty()) "all" else genericTypes.sorted().joinToString(",")
                parts.add("GENERIC[$list]")
            }
            return if (parts.isEmpty()) "none" else parts.joinToString(" + ")
        }
    }

    interface SessionCallbacks {
        fun onLog(level: String, message: String)
        fun onBeforeAcceptSession(sourceIp: String, direction: String): Boolean = true
        fun onSessionConnected(sourceIp: String)
        fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean)
        fun onUibcCapabilitiesReady(sourceIp: String, caps: UibcCapabilities) {
            onUibcReady(sourceIp, caps.port, caps.hasHidc, caps.hasGeneric)
        }
        fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String)
        fun onStreamingStartedWithRtcp(sourceIp: String, sourceRtpPort: Int, sourceRtcpPort: Int, sessionId: String) {
            onStreamingStarted(sourceIp, sourceRtpPort, sessionId)
        }
        fun onVideoCodecNegotiated(isHevc: Boolean, rawFormatLine: String) {}
        fun onStreamFormatUpdated() {}
        fun onUibcSettingChanged(enabled: Boolean) {}
        fun onSessionEnded(reason: String)
    }

    data class VideoProfileConfig(
        var deviceName: String = "Miracast-Tablet",
        var edidWidth: Int = 1920,
        var edidHeight: Int = 1200,
        var edidRefreshHz: Int = 60,
        var vrrEnabled: Boolean = true,
        var packetLossRecoveryMode: String = "hold_until_idr",
        var lowLatencyBaselineOnly: Boolean = false,
        var videoCodecProfile: String = "auto_high",
        var audioCodecPref: String = "auto",
        var kbdMouseMode: String = "composite_mouse_all_hid",
        var controllerMode: String = "auto",
        var streamPreset: String = "max_quality",
        var startWithInputEnabled: Boolean = false,
        var strictSingleOptionMode: Boolean = false,
        var customCodecMask: String = "chp_cbp",
        var customLevelHex: String = "FF",
        var customMsLatencyMode: String = "normal",
        var customMaxBitrateMbps: Int = 100,
        var customWfdLatencyHex: String = "02",
        var customSliceEncoding: String = "0000",
        var customVfrFpsCtl: String = "01",
        var customFormatChange: Boolean = true,
        var customTransportMode: String = "udp",
        var customIdrKeepAliveMs: Int = 2500,
        var rtcpFeedbackMode: String = "adaptive_rtcp",
        var renegotiateMode: String = "auto_pause_reconnect"
    )

    internal data class ResolvedStreamParams(
        val presetLabel: String,
        val strictSingleOptionMode: Boolean,
        val codecMask: String,
        val levelHex: String,
        val msLatencyMode: String,
        val maxBitrateBps: Int,
        val wfdLatencyHex: String,
        val minSliceHex: String,
        val sliceEncCtlHex: String,
        val vfrFpsCtlHex: String,
        val formatChangeSupported: Boolean,
        val videoFormats: String,
        val wfd2VideoFormats: String,
        val audioCodecs: String
    ) {
        val sliceEncodingHex: String get() = sliceEncCtlHex
    }

    @Volatile
    var config = VideoProfileConfig()

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val activeSocket = AtomicReference<Socket?>(null)
    private val activeOutput = AtomicReference<OutputStream?>(null)
    private val writeLock = Any()

    private val sinkCSeq = AtomicInteger(1)
    private val activeDialTargets = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    private val allowedDirectIps = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())
    @Volatile
    var allowLanInbound: Boolean = false
    private val pendingCseqLabels = ConcurrentHashMap<Int, String>()

    fun allowDirectIp(ip: String) {
        val clean = ip.trim().substringBefore('%')
        if (clean.isNotEmpty()) {
            allowedDirectIps.add(clean)
        }
    }

    private fun isAllowedInboundSocket(client: Socket): Boolean {
        if (allowLanInbound) return true
        val remoteIp = client.inetAddress?.hostAddress?.substringBefore('%').orEmpty()
        if (remoteIp == "127.0.0.1" || isLikelyP2pSubnet(remoteIp) || remoteIp in allowedDirectIps) {
            return true
        }
        val localAddr = client.localAddress
        if (localAddr != null) {
            val onP2pIface = runCatching {
                NetworkInterface.getByInetAddress(localAddr)?.name?.lowercase(Locale.US)?.startsWith("p2p") == true
            }.getOrDefault(false)
            if (onP2pIface) return true
        }
        return false
    }
    @Volatile
    private var currentSessionId = ""
    @Volatile
    private var currentSourceIp = ""
    @Volatile
    private var presentationUrl = ""
    @Volatile
    private var pendingSetupCseq = -1
    @Volatile
    private var m2Sent = false
    @Volatile
    private var playSent = false
    @Volatile
    private var playSentAtMs = 0L
    @Volatile
    private var sourceSentUibcEnable = false
    @Volatile
    private var pendingStartupUibcDisable = false
    @Volatile
    private var sourceNegotiatedMsLatency = ""
    @Volatile
    private var negotiatedUibcPort = -1
    @Volatile
    private var lastDowngradeIdrMs = 0L
    @Volatile
    private var lastQualityKeepAliveIdrMs = 0L
    @Volatile
    private var unlockPulseAttempted = false
    @Volatile
    private var pausePlayUnlockAttempted = false
    @Volatile
    private var qualityKeepAliveScheduler: ScheduledExecutorService? = null

    fun startServer() {
        if (!running.compareAndSet(false, true)) return
        thread(name = "RtspServerAccept", isDaemon = true) {
            try {
                val srv = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(rtspPort), 16)
                }
                serverSocket = srv
                callbacks.onLog("INFO", "RTSP engine listening on TCP :$rtspPort")
                while (running.get()) {
                    val client = srv.accept()
                    if (!isAllowedInboundSocket(client)) {
                        val remoteIp = client.inetAddress?.hostAddress?.substringBefore('%').orEmpty()
                        callbacks.onLog(
                            "WARN",
                            "Blocked inbound RTSP from LAN IP $remoteIp (Wi-Fi LAN discovery is OFF)"
                        )
                        runCatching { client.close() }
                        continue
                    }
                    handleAcceptedOrConnectedSocket(client, "inbound")
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    callbacks.onLog("ERROR", "RTSP server error: ${t.message}")
                }
            }
        }
    }

    private fun isLikelyP2pSubnet(ip: String): Boolean =
        ip.startsWith("192.168.137.") || ip.startsWith("192.168.49.")

    private fun findP2pLocalBindAddress(targetIp: String): Inet4Address? {
        val parts = targetIp.split('.')
        val targetPrefix = if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}." else ""
        var anyP2pIpv4: Inet4Address? = null
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val ifaceName = iface.name.orEmpty().lowercase(Locale.US)
                if (!ifaceName.startsWith("p2p")) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isMulticastAddress && !addr.isAnyLocalAddress) {
                        val host = addr.hostAddress.orEmpty()
                        if (targetPrefix.isNotEmpty() && host.startsWith(targetPrefix)) {
                            return addr
                        }
                        if (anyP2pIpv4 == null) {
                            anyP2pIpv4 = addr
                        }
                    }
                }
            }
        }
        return if (isLikelyP2pSubnet(targetIp)) anyP2pIpv4 else null
    }

    fun connectToSource(ip: String, port: Int = rtspPort, delayMs: Long = 0L) {
        if (!running.get() || ip.isBlank() || activeSocket.get() != null) return
        val targetKey = "$ip:$port"
        if (!activeDialTargets.add(targetKey)) return
        thread(name = "RtspDialOut-$ip", isDaemon = true) {
            try {
                if (delayMs > 0L) Thread.sleep(delayMs)
                val maxAttempts = 8
                val p2pTarget = isLikelyP2pSubnet(ip)
                var loggedWaitingForP2pIp = false
                var loggedInitialDial = false
                var lastErr: Throwable? = null
                for (attempt in 1..maxAttempts) {
                    if (!running.get() || activeSocket.get() != null) return@thread
                    val p2pBindAddr = findP2pLocalBindAddress(ip)
                    if (p2pBindAddr == null && p2pTarget && attempt <= 4) {
                        if (!loggedWaitingForP2pIp) {
                            loggedWaitingForP2pIp = true
                            callbacks.onLog(
                                "INFO",
                                "Waiting for P2P DHCP IP before dialing RTSP source $ip:$port..."
                            )
                        }
                        Thread.sleep(450L)
                        continue
                    }

                    // Bind outbound P2P sockets to the p2p interface IP so Android doesn't route out wlan0;
                    // only fall back to unbound on the final attempt if previous errors weren't ECONNREFUSED.
                    val bindAddr = if (
                        attempt == maxAttempts &&
                        p2pBindAddr != null &&
                        lastErr != null &&
                        lastErr !is java.net.ConnectException
                    ) {
                        null
                    } else {
                        p2pBindAddr
                    }

                    var connectedSock: Socket? = null
                    val readySock = try {
                        if (!loggedInitialDial) {
                            loggedInitialDial = true
                            val viaSuffix = bindAddr?.hostAddress?.let { " via $it" }.orEmpty()
                            callbacks.onLog("INFO", "Dialing RTSP source $ip:$port$viaSuffix...")
                        } else if (attempt == 2 || attempt == 5 || attempt == maxAttempts) {
                            val viaSuffix = bindAddr?.hostAddress?.let { " via $it" } ?: " (unbound)"
                            callbacks.onLog(
                                "DEBUG",
                                "Retrying RTSP source $ip:$port$viaSuffix (attempt $attempt/$maxAttempts, lastErr=${lastErr?.message ?: "-"})..."
                            )
                        }
                        Socket().apply {
                            connectedSock = this
                            tcpNoDelay = true
                            keepAlive = true
                            bindAddr?.let { bind(InetSocketAddress(it, 0)) }
                            connect(InetSocketAddress(ip, port), 1500)
                        }
                    } catch (t: Throwable) {
                        lastErr = t
                        runCatching { connectedSock?.close() }
                        null
                    }
                    if (readySock != null) {
                        handleAcceptedOrConnectedSocket(readySock, "outbound")
                        return@thread
                    }
                    if (attempt < maxAttempts && running.get() && activeSocket.get() == null) {
                        Thread.sleep(450L)
                    }
                }
                if (activeSocket.get() == null && lastErr != null && running.get()) {
                    callbacks.onLog(
                        "WARN",
                        "RTSP outbound connect to $ip:$port failed (${lastErr.message}); still listening on :$rtspPort (if Windows stalls at Connecting, allow Wireless Display / TCP $rtspPort in Windows Firewall)"
                    )
                }
            } catch (t: Throwable) {
                if (activeSocket.get() == null && running.get()) {
                    callbacks.onLog("WARN", "RTSP outbound connect to $ip:$port failed (${t.message}); still listening on :$rtspPort")
                }
            } finally {
                activeDialTargets.remove(targetKey)
            }
        }
    }

    fun sendIdrRequest(quiet: Boolean = false) {
        val out = activeOutput.get() ?: return
        val ip = currentSourceIp.ifBlank { "localhost" }
        val body = "wfd_idr_request\r\n"
        val cseqNum = sinkCSeq.getAndIncrement()
        pendingCseqLabels[cseqNum] = if (quiet) "IDR_KEEPALIVE" else "IDR_REQUEST"
        val req = buildString {
            append("SET_PARAMETER rtsp://").append(ip).append("/wfd1.0 RTSP/1.0\r\n")
            append("CSeq: ").append(cseqNum).append("\r\n")
            if (currentSessionId.isNotEmpty()) {
                append("Session: ").append(currentSessionId).append("\r\n")
            }
            append("Content-Type: text/parameters\r\n")
            append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n\r\n")
            append(body)
        }
        val ok = runCatching { sendRaw(out, req) }.isSuccess
        if (ok) {
            lastQualityKeepAliveIdrMs = System.currentTimeMillis()
            if (!quiet) {
                callbacks.onLog("DEBUG", "Sent wfd_idr_request (CSeq=$cseqNum) to $ip")
            }
        }
    }

    /**
     * Tells the Miracast Source to enable or disable UIBC input (`SET_PARAMETER wfd_uibc_setting`).
     * Used at startup and teardown so Windows never caches an active UIBC state across sessions.
     */
    fun sendUibcSetting(enabled: Boolean, quiet: Boolean = false) {
        val out = activeOutput.get() ?: return
        val ip = currentSourceIp.ifBlank { "localhost" }
        val stateWord = if (enabled) "enable" else "disable"
        val body = "wfd_uibc_setting: $stateWord\r\n"
        val cseqNum = sinkCSeq.getAndIncrement()
        pendingCseqLabels[cseqNum] = if (enabled) "UIBC_ENABLE" else "UIBC_DISABLE"
        val req = buildString {
            append("SET_PARAMETER rtsp://").append(ip).append("/wfd1.0 RTSP/1.0\r\n")
            append("CSeq: ").append(cseqNum).append("\r\n")
            if (currentSessionId.isNotEmpty()) {
                append("Session: ").append(currentSessionId).append("\r\n")
            }
            append("Content-Type: text/parameters\r\n")
            append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n\r\n")
            append(body)
        }
        val ok = runCatching { sendRaw(out, req) }.isSuccess
        if (ok && !quiet) {
            callbacks.onLog("INFO", "Sent wfd_uibc_setting: $stateWord (CSeq=$cseqNum) to $ip")
        }
    }

    /**
     * Proactively sustains encoder quality once the initial 3s BWE ramp-up completes.
     * Fires silently every 1200ms in Max Quality (2500ms in Mid Balanced), resetting whenever
     * another IDR request is already sent so keyframe bursts never trigger during startup.
     */
    private fun startQualityKeepAliveLoop() {
        stopQualityKeepAliveLoop()
        lastQualityKeepAliveIdrMs = System.currentTimeMillis()
        val sched = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "RtspQualityKeepAlive").apply { isDaemon = true }
        }
        qualityKeepAliveScheduler = sched
        sched.scheduleAtFixedRate(
            {
                runCatching {
                    if (!running.get() || !playSent || activeOutput.get() == null) return@runCatching
                    val cfg = config
                    val preset = cfg.streamPreset.lowercase(Locale.US)
                    val intervalMs = when (preset) {
                        "max_quality" -> 1_200L
                        "mid_balanced" -> 2_500L
                        "custom" -> cfg.customIdrKeepAliveMs.toLong().coerceAtLeast(0L)
                        else -> 0L
                    }
                    if (intervalMs <= 0L) return@runCatching
                    val now = System.currentTimeMillis()
                    if (now - lastQualityKeepAliveIdrMs >= intervalMs) {
                        lastQualityKeepAliveIdrMs = now
                        sendIdrRequest(quiet = true)
                    }
                }
            },
            3_000L,
            300L,
            TimeUnit.MILLISECONDS
        )
    }

    /**
     * Called with measured RTP/TS stream bitrate from [RtpMpegTsDemuxer].
     * If Windows starts a `max_quality` / `mid_balanced` session stuck in the ~4.8 Mbps fallback
     * tier, issues a clean `[MS-WFDPE]` unlock pulse (and a fast PAUSE/PLAY refresh if needed).
     */
    fun onMeasuredBitrate(mbps: Double, elapsedSinceStartMs: Long) {
        if (!running.get() || !playSent || activeOutput.get() == null) return
        val resolved = resolveStreamParams(config)
        val allowBoost = resolved.presetLabel == "max_quality" ||
            resolved.presetLabel == "mid_balanced" ||
            (resolved.presetLabel == "custom" && config.customMaxBitrateMbps >= 50)
        if (!allowBoost) return

        if (!unlockPulseAttempted && elapsedSinceStartMs in 4_000L..12_000L && mbps < 10.0) {
            unlockPulseAttempted = true
            callbacks.onLog(
                "INFO",
                String.format(
                    Locale.US,
                    "Early stream bitrate %.1f Mbps (<10 Mbps at %.1fs); sending high-bitrate unlock pulse",
                    mbps,
                    elapsedSinceStartMs / 1000.0
                )
            )
            sendHighBitrateUnlockPulse(usePausePlay = false)
        } else if (unlockPulseAttempted && !pausePlayUnlockAttempted && elapsedSinceStartMs >= 13_000L && mbps < 8.0) {
            pausePlayUnlockAttempted = true
            callbacks.onLog(
                "INFO",
                String.format(
                    Locale.US,
                    "Stream bitrate still %.1f Mbps (<8 Mbps at %.1fs); performing fast PAUSE/PLAY encoder refresh",
                    mbps,
                    elapsedSinceStartMs / 1000.0
                )
            )
            sendHighBitrateUnlockPulse(usePausePlay = true)
        }
    }

    fun sendHighBitrateUnlockPulse(usePausePlay: Boolean = false) {
        val out = activeOutput.get() ?: return
        val ip = currentSourceIp.ifBlank { "localhost" }
        val resolved = resolveStreamParams(config)
        val targetUrl = presentationUrl.ifBlank { "rtsp://$ip/wfd1.0/streamid=0" }
        val shouldPausePlay = usePausePlay && playSent && currentSessionId.isNotEmpty()

        thread(name = "RtspBitrateUnlock", isDaemon = true) {
            runCatching {
                if (shouldPausePlay) {
                    val pauseCseq = sinkCSeq.getAndIncrement()
                    pendingCseqLabels[pauseCseq] = "LIVE_UNLOCK_PAUSE"
                    val pauseReq = buildString {
                        append("PAUSE ").append(targetUrl).append(" RTSP/1.0\r\n")
                        append("CSeq: ").append(pauseCseq).append("\r\n")
                        append("Session: ").append(currentSessionId).append("\r\n\r\n")
                    }
                    sendRaw(out, pauseReq)
                    Thread.sleep(35L)
                }

                val setParamCseq = sinkCSeq.getAndIncrement()
                pendingCseqLabels[setParamCseq] = "LIVE_UNLOCK_PULSE"
                val body = buildString {
                    if (resolved.msLatencyMode != "off") {
                        append("microsoft_latency_management_capability: ").append(resolved.msLatencyMode).append("\r\n")
                    }
                    append("microsoft_max_bitrate: ").append(resolved.maxBitrateBps).append("\r\n")
                    if (shouldPausePlay) {
                        append("wfd_video_formats: ").append(resolved.videoFormats).append("\r\n")
                        append("wfd2_video_formats: ").append(resolved.wfd2VideoFormats).append("\r\n")
                    }
                    append("wfd_idr_request\r\n")
                }
                val setParamReq = buildString {
                    append("SET_PARAMETER rtsp://").append(ip).append("/wfd1.0 RTSP/1.0\r\n")
                    append("CSeq: ").append(setParamCseq).append("\r\n")
                    if (currentSessionId.isNotEmpty()) {
                        append("Session: ").append(currentSessionId).append("\r\n")
                    }
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n\r\n")
                    append(body)
                }
                sendRaw(out, setParamReq)
                lastQualityKeepAliveIdrMs = System.currentTimeMillis()

                if (shouldPausePlay) {
                    Thread.sleep(35L)
                    val playCseq = sinkCSeq.getAndIncrement()
                    pendingCseqLabels[playCseq] = "LIVE_UNLOCK_PLAY"
                    val playReq = buildString {
                        append("PLAY ").append(targetUrl).append(" RTSP/1.0\r\n")
                        append("CSeq: ").append(playCseq).append("\r\n")
                        append("Session: ").append(currentSessionId).append("\r\n\r\n")
                    }
                    sendRaw(out, playReq)
                }
            }.onFailure { err ->
                callbacks.onLog("WARN", "High-bitrate unlock pulse failed: ${err.message}")
            }
        }
    }

    private fun stopQualityKeepAliveLoop() {
        runCatching { qualityKeepAliveScheduler?.shutdownNow() }
        qualityKeepAliveScheduler = null
    }

    /**
     * Sends a live mid-stream parameter update (`SET_PARAMETER`) and optional `PAUSE` -> `PLAY` cycle
     * to renegotiate `[MS-WFDPE]` encoder latency (`low` <50ms, `normal` <100ms, `high` <500ms),
     * `microsoft_max_bitrate`, `wfd_video_formats`, and request an immediate IDR keyframe.
     */
    fun sendLiveCodecRenegotiation(forcePausePlay: Boolean = false) {
        val out = activeOutput.get() ?: return
        val ip = currentSourceIp.ifBlank { "localhost" }
        val resolved = resolveStreamParams(config)
        val targetUrl = presentationUrl.ifBlank { "rtsp://$ip/wfd1.0/streamid=0" }
        val shouldPausePlay = forcePausePlay || (
            config.renegotiateMode != "live_set_param_only" &&
                playSent &&
                currentSessionId.isNotEmpty()
            )

        thread(name = "RtspLiveRenegotiate", isDaemon = true) {
            runCatching {
                if (shouldPausePlay && currentSessionId.isNotEmpty()) {
                    val pauseCseq = sinkCSeq.getAndIncrement()
                    pendingCseqLabels[pauseCseq] = "LIVE_PAUSE"
                    val pauseReq = buildString {
                        append("PAUSE ").append(targetUrl).append(" RTSP/1.0\r\n")
                        append("CSeq: ").append(pauseCseq).append("\r\n")
                        append("Session: ").append(currentSessionId).append("\r\n\r\n")
                    }
                    sendRaw(out, pauseReq)
                    Thread.sleep(35L)
                }

                val setParamCseq = sinkCSeq.getAndIncrement()
                pendingCseqLabels[setParamCseq] = "LIVE_SET_PARAMETER"
                val body = buildString {
                    if (resolved.msLatencyMode != "off") {
                        append("microsoft_latency_management_capability: ").append(resolved.msLatencyMode).append("\r\n")
                    }
                    append("microsoft_max_bitrate: ").append(resolved.maxBitrateBps).append("\r\n")
                    append("wfd_video_formats: ").append(resolved.videoFormats).append("\r\n")
                    append("wfd2_video_formats: ").append(resolved.wfd2VideoFormats).append("\r\n")
                    append("wfd_idr_request\r\n")
                }
                val setParamReq = buildString {
                    append("SET_PARAMETER rtsp://").append(ip).append("/wfd1.0 RTSP/1.0\r\n")
                    append("CSeq: ").append(setParamCseq).append("\r\n")
                    if (currentSessionId.isNotEmpty()) {
                        append("Session: ").append(currentSessionId).append("\r\n")
                    }
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n\r\n")
                    append(body)
                }
                sendRaw(out, setParamReq)

                if (shouldPausePlay && currentSessionId.isNotEmpty()) {
                    Thread.sleep(35L)
                    val playCseq = sinkCSeq.getAndIncrement()
                    pendingCseqLabels[playCseq] = "LIVE_PLAY"
                    val playReq = buildString {
                        append("PLAY ").append(targetUrl).append(" RTSP/1.0\r\n")
                        append("CSeq: ").append(playCseq).append("\r\n")
                        append("Session: ").append(currentSessionId).append("\r\n\r\n")
                    }
                    sendRaw(out, playReq)
                }

                callbacks.onLog(
                    "INFO",
                    "Sent live RTSP renegotiation (CSeq=$setParamCseq, ${resolved.presetLabel}: msLatency=${resolved.msLatencyMode}, maxBitrate=${resolved.maxBitrateBps / 1_000_000}Mbps, codec=${resolved.codecMask}, pausePlay=$shouldPausePlay) to $ip"
                )
            }.onFailure { err ->
                callbacks.onLog("WARN", "Live RTSP renegotiation failed: ${err.message}")
            }
        }
    }

    /**
     * Performs an explicit manual in-session RTSP M2 OPTIONS + PAUSE -> SET_PARAMETER (with updated EDID,
     * WFD1 & WFD2 formats) -> PLAY + IDR re-handshake over the existing TCP socket.
     * Note: Windows only reads resolution, Hz, VRR, HEVC, and EDID at initial M3/M4 connect; this is kept
     * strictly for explicit user-triggered renegotiation and never auto-invoked on UI edits.
     */
    fun renegotiateRtspSession(): Boolean {
        val out = activeOutput.get()
        val ip = currentSourceIp.trim()
        if (out == null || ip.isEmpty()) {
            callbacks.onLog("INFO", "Preset saved for next M3 negotiation (no active RTSP source connected)")
            return false
        }
        val cfg = config
        val resolved = resolveStreamParams(cfg)
        val targetUrl = presentationUrl.ifBlank { "rtsp://$ip/wfd1.0/streamid=0" }
        thread(name = "RtspInSessionRehandshake", isDaemon = true) {
            runCatching {
                val m2Cseq = sinkCSeq.getAndIncrement()
                pendingCseqLabels[m2Cseq] = "RENEG_OPTIONS"
                val m2 = buildString {
                    append("OPTIONS * RTSP/1.0\r\n")
                    append("CSeq: ").append(m2Cseq).append("\r\n")
                    append("Require: org.wfa.wfd1.0\r\n\r\n")
                }
                sendRaw(out, m2)
                Thread.sleep(30L)

                if (currentSessionId.isNotEmpty()) {
                    val pauseCseq = sinkCSeq.getAndIncrement()
                    pendingCseqLabels[pauseCseq] = "RENEG_PAUSE"
                    val pauseReq = buildString {
                        append("PAUSE ").append(targetUrl).append(" RTSP/1.0\r\n")
                        append("CSeq: ").append(pauseCseq).append("\r\n")
                        append("Session: ").append(currentSessionId).append("\r\n\r\n")
                    }
                    sendRaw(out, pauseReq)
                    Thread.sleep(35L)
                }

                val edidParam = EdidBuilder.buildWfdEdidParam(
                    cfg.edidWidth,
                    cfg.edidHeight,
                    cfg.edidRefreshHz,
                    cfg.deviceName,
                    cfg.vrrEnabled
                )
                val setParamCseq = sinkCSeq.getAndIncrement()
                pendingCseqLabels[setParamCseq] = "RENEG_SET_PARAMETER"
                val body = buildString {
                    if (resolved.msLatencyMode != "off") {
                        append("microsoft_latency_management_capability: ").append(resolved.msLatencyMode).append("\r\n")
                    }
                    append("microsoft_max_bitrate: ").append(resolved.maxBitrateBps).append("\r\n")
                    append("wfd_display_edid: ").append(edidParam).append("\r\n")
                    append("wfd_video_formats: ").append(resolved.videoFormats).append("\r\n")
                    append("wfd2_video_formats: ").append(resolved.wfd2VideoFormats).append("\r\n")
                    append("wfd_audio_codecs: ").append(resolved.audioCodecs).append("\r\n")
                    append("wfd_idr_request\r\n")
                }
                val setParamReq = buildString {
                    append("SET_PARAMETER rtsp://").append(ip).append("/wfd1.0 RTSP/1.0\r\n")
                    append("CSeq: ").append(setParamCseq).append("\r\n")
                    if (currentSessionId.isNotEmpty()) {
                        append("Session: ").append(currentSessionId).append("\r\n")
                    }
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n\r\n")
                    append(body)
                }
                sendRaw(out, setParamReq)

                if (currentSessionId.isNotEmpty()) {
                    Thread.sleep(35L)
                    val playCseq = sinkCSeq.getAndIncrement()
                    pendingCseqLabels[playCseq] = "RENEG_PLAY"
                    val playReq = buildString {
                        append("PLAY ").append(targetUrl).append(" RTSP/1.0\r\n")
                        append("CSeq: ").append(playCseq).append("\r\n")
                        append("Session: ").append(currentSessionId).append("\r\n\r\n")
                    }
                    sendRaw(out, playReq)
                }
                callbacks.onLog(
                    "INFO",
                    "Completed manual RTSP re-handshake (CSeq=$setParamCseq, ${resolved.presetLabel}, res=${cfg.edidWidth}x${cfg.edidHeight}@${cfg.edidRefreshHz}Hz, vrr=${cfg.vrrEnabled}, strict=${resolved.strictSingleOptionMode}, bitrate=${resolved.maxBitrateBps / 1_000_000}Mbps)"
                )
            }.onFailure { err ->
                callbacks.onLog("WARN", "In-session RTSP re-handshake error: ${err.message}")
            }
        }
        return true
    }

    fun closeActiveSession(reason: String = "Stopped by user") {
        stopQualityKeepAliveLoop()
        val out = activeOutput.getAndSet(null)
        val sock = activeSocket.getAndSet(null)
        val ip = currentSourceIp
        val sid = currentSessionId
        currentSessionId = ""
        currentSourceIp = ""
        presentationUrl = ""
        pendingSetupCseq = -1
        pendingCseqLabels.clear()
        m2Sent = false
        playSent = false
        playSentAtMs = 0L
        val hadSourceUibcEnable = sourceSentUibcEnable
        sourceSentUibcEnable = false
        pendingStartupUibcDisable = false
        sourceNegotiatedMsLatency = ""
        negotiatedUibcPort = -1
        unlockPulseAttempted = false
        pausePlayUnlockAttempted = false

        if (sock != null) {
            val isSourceInitiatedTeardown = reason.contains("TEARDOWN", ignoreCase = true) ||
                reason.contains("Source disconnected", ignoreCase = true)
            val shouldSendTeardown = out != null && sid.isNotEmpty() && !isSourceInitiatedTeardown
            val shouldClearUibcOnExit = !config.startWithInputEnabled && hadSourceUibcEnable
            thread(name = "RtspSessionClose", isDaemon = true) {
                try {
                    if (shouldSendTeardown) {
                        if (shouldClearUibcOnExit) {
                            val uibcBody = "wfd_uibc_setting: disable\r\n"
                            val uibcReq = buildString {
                                append("SET_PARAMETER rtsp://").append(ip.ifBlank { "localhost" }).append("/wfd1.0 RTSP/1.0\r\n")
                                append("CSeq: ").append(sinkCSeq.getAndIncrement()).append("\r\n")
                                append("Session: ").append(sid).append("\r\n")
                                append("Content-Type: text/parameters\r\n")
                                append("Content-Length: ").append(uibcBody.length).append("\r\n\r\n")
                                append(uibcBody)
                            }
                            runCatching { sendRaw(out!!, uibcReq) }
                        }

                        val body = "wfd_trigger_method: TEARDOWN\r\n"
                        val req = buildString {
                            append("SET_PARAMETER rtsp://").append(ip.ifBlank { "localhost" }).append("/wfd1.0 RTSP/1.0\r\n")
                            append("CSeq: ").append(sinkCSeq.getAndIncrement()).append("\r\n")
                            append("Session: ").append(sid).append("\r\n")
                            append("Content-Type: text/parameters\r\n")
                            append("Content-Length: ").append(body.length).append("\r\n\r\n")
                            append(body)
                        }
                        runCatching { sendRaw(out!!, req) }
                    }
                } finally {
                    runCatching { sock.close() }
                }
            }
        }
        callbacks.onSessionEnded(reason)
    }

    fun stopServer() {
        running.set(false)
        closeActiveSession("Engine stopped")
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private fun handleAcceptedOrConnectedSocket(sock: Socket, direction: String) {
        val sourceIp = sock.inetAddress.hostAddress?.substringBefore('%') ?: ""
        if (!callbacks.onBeforeAcceptSession(sourceIp, direction)) {
            callbacks.onLog("WARN", "Rejected $direction RTSP session from $sourceIp by Connection Access Control")
            runCatching { sock.close() }
            return
        }
        if (!activeSocket.compareAndSet(null, sock)) {
            callbacks.onLog("DEBUG", "Closing duplicate $direction RTSP socket ($sourceIp); session already active")
            runCatching { sock.close() }
            return
        }

        sock.tcpNoDelay = true
        sock.keepAlive = true
        sock.soTimeout = 0

        val localIp = sock.localAddress?.hostAddress
            ?.substringBefore('%')
            ?.takeIf { it.isNotBlank() && it != "0.0.0.0" }
            ?: "192.168.49.1"
        currentSourceIp = sourceIp
        currentSessionId = ""
        presentationUrl = "rtsp://$sourceIp/wfd1.0/streamid=0"
        sinkCSeq.set(1)
        pendingSetupCseq = -1
        m2Sent = false
        playSent = false
        playSentAtMs = 0L
        sourceSentUibcEnable = false
        pendingStartupUibcDisable = false
        sourceNegotiatedMsLatency = ""
        negotiatedUibcPort = -1
        unlockPulseAttempted = false
        pausePlayUnlockAttempted = false

        val out = sock.getOutputStream()
        activeOutput.set(out)
        callbacks.onLog("INFO", "RTSP session established ($direction) with $sourceIp")
        callbacks.onSessionConnected(sourceIp)

        try {
            val input = BufferedInputStream(sock.getInputStream())
            while (running.get()) {
                val msg = readRtspMessage(input) ?: break
                handleIncomingMessage(msg, sourceIp, localIp, out)
            }
        } catch (t: Throwable) {
            if (running.get()) {
                callbacks.onLog("WARN", "RTSP socket ended: ${t.message}")
            }
        } finally {
            stopQualityKeepAliveLoop()
            if (activeSocket.compareAndSet(sock, null)) {
                activeOutput.set(null)
                runCatching { sock.close() }
                callbacks.onSessionEnded("RTSP connection closed")
            }
        }
    }

    private fun handleIncomingMessage(msg: RtspMessage, sourceIp: String, localIp: String, out: OutputStream) {
        val firstLine = msg.startLine
        val cseq = msg.headers["cseq"] ?: "1"

        // Is this a Response (e.g., 200 OK to our M2 / M6 SETUP / M7 PLAY)?
        if (firstLine.startsWith("RTSP/1.", ignoreCase = true)) {
            handleResponse(msg, sourceIp, out)
            return
        }

        val method = firstLine.substringBefore(' ').uppercase(Locale.US)
        when (method) {
            // M1: Source OPTIONS -> 200 OK + immediately send M2 OPTIONS *
            "OPTIONS" -> {
                val resp = buildString {
                    append("RTSP/1.0 200 OK\r\n")
                    append("CSeq: ").append(cseq).append("\r\n")
                    append("Public: org.wfa.wfd1.0, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER\r\n\r\n")
                }
                sendRaw(out, resp)
                if (!m2Sent) {
                    m2Sent = true
                    val m2 = buildString {
                        append("OPTIONS * RTSP/1.0\r\n")
                        append("CSeq: ").append(sinkCSeq.getAndIncrement()).append("\r\n")
                        append("Require: org.wfa.wfd1.0\r\n\r\n")
                    }
                    sendRaw(out, m2)
                    callbacks.onLog("DEBUG", "Sent M1 200 OK + M2 OPTIONS *")
                }
            }

            // M3 capability query OR periodic empty keep-alive GET_PARAMETER
            "GET_PARAMETER" -> {
                val body = msg.body.trim()
                if (body.isEmpty()) {
                    sendSimple200(out, cseq)
                    return
                }
                val requestedKeys = body.split('\n', '\r')
                    .map { it.trim().substringBefore(':').trim() }
                    .filter { it.isNotEmpty() }
                callbacks.onLog("DEBUG", "M3 GET_PARAMETER keys: ${requestedKeys.joinToString(", ")}")
                val respBody = buildM3CapabilitiesResponse(body, localIp)
                val respBytes = respBody.toByteArray(Charsets.UTF_8)
                val resp = buildString {
                    append("RTSP/1.0 200 OK\r\n")
                    append("CSeq: ").append(cseq).append("\r\n")
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ").append(respBytes.size).append("\r\n\r\n")
                    append(respBody)
                }
                sendRaw(out, resp)
                val resolved = resolveStreamParams(config)
                val maxMbps = resolved.maxBitrateBps / 1_000_000
                callbacks.onLog(
                    "INFO",
                    "M3 GET_PARAMETER sent (${resolved.presetLabel}, EDID=${config.edidWidth}x${config.edidHeight}@${config.edidRefreshHz}Hz vrr=${config.vrrEnabled}, strict=${resolved.strictSingleOptionMode}, codec=${resolved.codecMask}, msLatCap=${if (resolved.msLatencyMode == "off") "none" else "supported"}, msRtcp=${if (config.rtcpFeedbackMode == "adaptive_rtcp") "supported" else "none"}, maxBitrate=${maxMbps}Mbps, wfdLat=${resolved.wfdLatencyHex}, vfr=${resolved.vfrFpsCtlHex})"
                )
            }

            // M4 session params / UIBC port, M5 trigger SETUP, IDR, TEARDOWN, format switch, WFD R2 transport switch
            "SET_PARAMETER" -> {
                val body = msg.body
                val vfmt = if (body.contains("wfd_video_formats:", ignoreCase = true)) {
                    extractParamValue(body, "wfd_video_formats")
                } else {
                    ""
                }
                val vfmt2 = if (body.contains("wfd2_video_formats:", ignoreCase = true)) {
                    extractParamValue(body, "wfd2_video_formats")
                } else {
                    ""
                }
                val transportSwitch = if (body.contains("wfd2_transport_switch:", ignoreCase = true)) {
                    extractParamValue(body, "wfd2_transport_switch")
                } else {
                    ""
                }
                val bufferLenReq = body.lines().any {
                    val trimmed = it.trim()
                    trimmed.equals("wfd2_buffer_length", ignoreCase = true) ||
                        trimmed.startsWith("wfd2_buffer_length:", ignoreCase = true)
                }

                // Determine whether a mid-stream format switch is ACTUALLY lowering resolution below target.
                // Do NOT trigger on `wfd_av_format_change_timing` alone, and accurately decode WFD1/WFD2 bitmasks
                // so 1920x1200/4K updates are never falsely rejected with 303 See Other (552).
                val parsedWfd2Dims = if (vfmt2.isNotEmpty() && !vfmt2.equals("none", ignoreCase = true)) {
                    parseSelectedFormatDimensions(vfmt2, isWfd2 = true)
                } else null
                val parsedWfd1Dims = if (vfmt.isNotEmpty() && !vfmt.equals("none", ignoreCase = true)) {
                    parseSelectedFormatDimensions(vfmt, isWfd2 = false)
                } else null
                val chosenDims = parsedWfd2Dims ?: parsedWfd1Dims
                val (snapW, snapH) = SinkPreferences.computeNearestMiracastResolution(config.edidWidth, config.edidHeight)
                val snapArea = snapW.toLong() * snapH.toLong()
                val isWidescreen = snapW * 100 >= snapH * 169
                // WFD1 CEA/VESA tops out at 1080p (16:9) or 1920x1200 (16:10) when Windows falls back from WFD2.
                val minExpectedArea = if (parsedWfd2Dims != null) {
                    snapArea
                } else {
                    minOf(snapArea, if (isWidescreen) 1920L * 1080L else 1920L * 1200L)
                }
                val isLowResDowngrade = playSent && config.strictSingleOptionMode && chosenDims != null &&
                    (chosenDims.first.toLong() * chosenDims.second.toLong()) < minExpectedArea

                if (isLowResDowngrade) {
                    // Miracast Specification v2.3 Section 6.2.3 (Page 133) & Table 96 (Page 134):
                    // Reject downgraded mid-stream video format change with RTSP/1.0 303 See Other + 552
                    val errBody = buildString {
                        if (vfmt2.isNotEmpty() && !vfmt2.equals("none", ignoreCase = true)) {
                            append("wfd2_video_formats: 552\r\n")
                        }
                        if (vfmt.isNotEmpty() || isEmpty()) {
                            append("wfd_video_formats: 552\r\n")
                        }
                    }
                    val errBytes = errBody.toByteArray(Charsets.UTF_8)
                    val rejectResp = buildString {
                        append("RTSP/1.0 303 See Other\r\n")
                        append("CSeq: ").append(cseq).append("\r\n")
                        append("Content-Type: text/parameters\r\n")
                        append("Content-Length: ").append(errBytes.size).append("\r\n\r\n")
                        append(errBody)
                    }
                    sendRaw(out, rejectResp)
                    val rejectedDesc = vfmt2.ifEmpty { vfmt }
                    callbacks.onLog(
                        "WARN",
                        "Rejected mid-stream format downgrade (${chosenDims?.first}x${chosenDims?.second} < min for ${config.edidWidth}x${config.edidHeight}; $rejectedDesc) with RTSP 303 See Other (552)"
                    )
                    val now = System.currentTimeMillis()
                    if (now - lastDowngradeIdrMs >= 1500L) {
                        lastDowngradeIdrMs = now
                        sendIdrRequest()
                    }
                } else if (transportSwitch.isNotEmpty() && bufferLenReq) {
                    // Miracast v2.3 Appendix E.3 (Page 188): M4 response to wfd2_transport_switch + wfd2_buffer_length
                    val bufMs = if (config.customTransportMode == "tcp") "2000" else "1000"
                    val respBody = "wfd2_buffer_length: $bufMs\r\n"
                    val respBytes = respBody.toByteArray(Charsets.UTF_8)
                    val okResp = buildString {
                        append("RTSP/1.0 200 OK\r\n")
                        append("CSeq: ").append(cseq).append("\r\n")
                        append("Content-Type: text/parameters\r\n")
                        append("Content-Length: ").append(respBytes.size).append("\r\n\r\n")
                        append(respBody)
                    }
                    sendRaw(out, okResp)
                } else {
                    sendSimple200(out, cseq)
                }

                val summaryLines = body.lines().map { it.trim() }.filter { it.isNotEmpty() }
                if (summaryLines.isNotEmpty()) {
                    callbacks.onLog("DEBUG", "RTSP SET_PARAMETER (${summaryLines.size} lines): ${summaryLines.joinToString(" | ")}")
                }

                if ((vfmt2.isNotEmpty() || vfmt.isNotEmpty()) && playSent && !isLowResDowngrade) {
                    callbacks.onStreamFormatUpdated()
                }
                if (vfmt2.isNotEmpty() && !isLowResDowngrade) {
                    val tokens = vfmt2.trim().split(Regex("\\s+"))
                    val isHevc = !vfmt2.equals("none", ignoreCase = true) && tokens.getOrNull(1) == "02"
                    val dimsLabel = parsedWfd2Dims?.let { "${it.first}x${it.second}" } ?: "ms-ext"
                    callbacks.onLog("INFO", "Source selected wfd2_video_formats ($dimsLabel, HEVC=$isHevc): $vfmt2")
                    if (!vfmt2.equals("none", ignoreCase = true) && vfmt2.isNotBlank()) {
                        callbacks.onVideoCodecNegotiated(isHevc, vfmt2)
                    }
                }
                if (vfmt.isNotEmpty() && !isLowResDowngrade) {
                    val dimsLabel = parsedWfd1Dims?.let { "${it.first}x${it.second}" } ?: "?"
                    callbacks.onLog("INFO", "Source selected wfd_video_formats ($dimsLabel): $vfmt")
                    if (vfmt2.isEmpty() || vfmt2.equals("none", ignoreCase = true)) {
                        callbacks.onVideoCodecNegotiated(false, vfmt)
                    }
                }
                if (body.contains("wfd_audio_codecs:", ignoreCase = true)) {
                    val acodec = extractParamValue(body, "wfd_audio_codecs")
                    callbacks.onLog("INFO", "Source selected wfd_audio_codecs: $acodec")
                }
                if (body.contains("microsoft_latency", ignoreCase = true)) {
                    val latLine = body.lines().firstOrNull {
                        it.trim().startsWith("microsoft_latency", ignoreCase = true)
                    }?.trim().orEmpty()
                    if (latLine.isNotEmpty()) {
                        val latVal = latLine.substringAfter(':', "").trim().lowercase(Locale.US)
                        if (latVal.isNotEmpty()) {
                            sourceNegotiatedMsLatency = latVal
                        }
                        callbacks.onLog("INFO", "Source latency extension: $latLine")
                    }
                }
                if (body.contains("microsoft_max_bitrate", ignoreCase = true)) {
                    val brLine = extractParamValue(body, "microsoft_max_bitrate")
                    if (brLine.isNotEmpty()) {
                        callbacks.onLog("INFO", "Source microsoft_max_bitrate: $brLine")
                    }
                }
                if (body.contains("microsoft_rtcp_capability", ignoreCase = true)) {
                    val rtcpLine = extractParamValue(body, "microsoft_rtcp_capability")
                    if (rtcpLine.isNotEmpty()) {
                        callbacks.onLog("INFO", "Source microsoft_rtcp_capability: $rtcpLine")
                    }
                }
                if (body.contains("microsoft_video_formats", ignoreCase = true)) {
                    val msFmtLine = extractParamValue(body, "microsoft_video_formats")
                    if (msFmtLine.isNotEmpty()) {
                        callbacks.onLog("INFO", "Source microsoft_video_formats: $msFmtLine")
                    }
                }
                if (body.contains("wfd_presentation_URL:", ignoreCase = true)) {
                    val rawUrl = extractParamValue(body, "wfd_presentation_URL")
                    val firstToken = rawUrl.split(Regex("\\s+")).firstOrNull {
                        it.isNotBlank() && !it.equals("none", ignoreCase = true)
                    }
                    if (!firstToken.isNullOrBlank()) {
                        presentationUrl = firstToken
                        callbacks.onLog("DEBUG", "Parsed wfd_presentation_URL=$presentationUrl")
                    }
                }
                if (body.contains("wfd_uibc_capability:", ignoreCase = true)) {
                    parseAndNotifyUibc(body, sourceIp)
                    if (config.startWithInputEnabled && negotiatedUibcPort > 0 &&
                        !body.contains("wfd_uibc_setting:", ignoreCase = true)
                    ) {
                        sendUibcSetting(enabled = true, quiet = true)
                    }
                }
                if (body.contains("wfd_uibc_setting:", ignoreCase = true)) {
                    val setting = extractParamValue(body, "wfd_uibc_setting")
                    val isEnabled = setting.equals("enable", ignoreCase = true) || setting == "1"
                    val isStartupPhase = !playSent || (System.currentTimeMillis() - playSentAtMs) < 4_000L
                    if (isEnabled && !config.startWithInputEnabled && !playSent) {
                        sourceSentUibcEnable = false
                        pendingStartupUibcDisable = true
                        callbacks.onLog(
                            "INFO",
                            "Source sent cached wfd_uibc_setting: $setting in M4 while startWithInput=false; sending immediate UIBC disable before SETUP/PLAY"
                        )
                        callbacks.onUibcSettingChanged(false)
                        sendUibcSetting(enabled = false, quiet = false)
                    } else if (isEnabled) {
                        pendingStartupUibcDisable = false
                        sourceSentUibcEnable = true
                        callbacks.onLog("INFO", "Source set wfd_uibc_setting: $setting (enabled=true)")
                        callbacks.onUibcSettingChanged(true)
                    } else if (config.startWithInputEnabled && isStartupPhase) {
                        pendingStartupUibcDisable = false
                        callbacks.onLog(
                            "INFO",
                            "Source sent wfd_uibc_setting: disable at startup (Check 'Allow input' once in Windows Win+K so Windows remembers it); sending UIBC enable request"
                        )
                        sendUibcSetting(enabled = true, quiet = false)
                    } else {
                        pendingStartupUibcDisable = false
                        sourceSentUibcEnable = false
                        callbacks.onLog("INFO", "Source set wfd_uibc_setting: $setting (enabled=false)")
                        callbacks.onUibcSettingChanged(false)
                    }
                }
                if (transportSwitch.isNotEmpty()) {
                    val useTcp = transportSwitch.contains("RTP/AVP/TCP", ignoreCase = true)
                    callbacks.onLog("INFO", "WFD R2 wfd2_transport_switch requested: $transportSwitch (useTcp=$useTcp)")
                    if (!body.contains("wfd_trigger_method:", ignoreCase = true)) {
                        sendM6Setup(out, sourceIp, useTcp = useTcp)
                    }
                }
                if (body.contains("wfd_trigger_method:", ignoreCase = true)) {
                    val trigger = extractParamValue(body, "wfd_trigger_method").uppercase(Locale.US)
                    when {
                        trigger.contains("SETUP") -> {
                            val useTcp = transportSwitch.contains("RTP/AVP/TCP", ignoreCase = true)
                            sendM6Setup(out, sourceIp, useTcp = useTcp)
                        }
                        trigger.contains("PLAY") -> {
                            callbacks.onLog("INFO", "Source sent PLAY trigger")
                            if (!playSent && currentSessionId.isNotEmpty()) {
                                sendM7Play(out, sourceIp, currentSessionId)
                            }
                        }
                        trigger.contains("TEARDOWN") -> {
                            callbacks.onLog("INFO", "Source requested TEARDOWN")
                            closeActiveSession("Source disconnected")
                        }
                    }
                }
            }

            "TEARDOWN" -> {
                sendSimple200(out, cseq)
                closeActiveSession("RTSP TEARDOWN")
            }

            else -> {
                sendSimple200(out, cseq)
            }
        }
    }

    private fun handleResponse(msg: RtspMessage, sourceIp: String, out: OutputStream) {
        val statusCode = msg.startLine.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        val respCseq = msg.headers["cseq"]?.toIntOrNull() ?: -1
        val cmdLabel = pendingCseqLabels.remove(respCseq) ?: "REQ"
        if (statusCode != 200) {
            val bodyPreview = msg.body.trim().replace("\r\n", " | ")
            val suffix = if (bodyPreview.isNotEmpty()) " [$bodyPreview]" else ""
            callbacks.onLog("WARN", "RTSP non-200 for $cmdLabel (CSeq=$respCseq): ${msg.startLine}$suffix")
            return
        }
        if (cmdLabel.startsWith("LIVE_") || cmdLabel.startsWith("RENEG_") || cmdLabel.startsWith("UIBC_")) {
            callbacks.onLog("INFO", "RTSP 200 OK for $cmdLabel (CSeq=$respCseq)")
            if (cmdLabel == "UIBC_ENABLE") {
                pendingStartupUibcDisable = false
                sourceSentUibcEnable = true
                callbacks.onUibcSettingChanged(true)
            } else if (cmdLabel == "UIBC_DISABLE") {
                pendingStartupUibcDisable = false
                sourceSentUibcEnable = false
                callbacks.onUibcSettingChanged(false)
            }
        }

        // M6 SETUP response contains Transport: ... server_port=... and Session: ...
        val transport = msg.headers["transport"]
        val sessionHdr = msg.headers["session"]
        val isSetupResponse = (pendingSetupCseq > 0 && respCseq == pendingSetupCseq) ||
            (sessionHdr != null && transport != null)

        if (isSetupResponse) {
            pendingSetupCseq = -1
            if (sessionHdr != null) {
                currentSessionId = sessionHdr.substringBefore(';').trim()
            } else if (currentSessionId.isBlank()) {
                currentSessionId = "00000001"
            }
            val (serverRtpPort, serverRtcpPort) = transport?.let { parseServerPorts(it) } ?: (0 to 0)
            val isTcpTransport = transport?.contains("RTP/AVP/TCP", ignoreCase = true) == true
            callbacks.onLog("INFO", "M6 SETUP OK: Session=$currentSessionId transport=${if (isTcpTransport) "TCP(RFC4571)" else "UDP"} server_port=$serverRtpPort-$serverRtcpPort")
            if (!playSent) {
                sendM7Play(out, sourceIp, currentSessionId)
                callbacks.onStreamingStartedWithRtcp(sourceIp, serverRtpPort, serverRtcpPort, currentSessionId)
            }
        }
    }

    internal fun buildM6SetupRequest(
        targetUrl: String,
        cseqNum: Int,
        useTcp: Boolean = false,
        sessionId: String = ""
    ): String {
        val proto = if (useTcp) "RTP/AVP/TCP" else "RTP/AVP/UDP"
        val portSpec = if (config.rtcpFeedbackMode == "adaptive_rtcp") {
            "$rtpPort-${rtpPort + 1}"
        } else {
            "$rtpPort"
        }
        return buildString {
            append("SETUP ").append(targetUrl).append(" RTSP/1.0\r\n")
            append("CSeq: ").append(cseqNum).append("\r\n")
            if (sessionId.isNotEmpty() && useTcp) {
                append("Session: ").append(sessionId).append("\r\n")
            }
            append("Transport: ").append(proto).append(";unicast;client_port=").append(portSpec).append("\r\n\r\n")
        }
    }

    private fun sendM6Setup(out: OutputStream, sourceIp: String, useTcp: Boolean = false) {
        val cseqNum = sinkCSeq.getAndIncrement()
        pendingSetupCseq = cseqNum
        val targetUrl = presentationUrl.ifBlank { "rtsp://$sourceIp/wfd1.0/streamid=0" }
        val proto = if (useTcp) "RTP/AVP/TCP" else "RTP/AVP/UDP"
        val portSpec = if (config.rtcpFeedbackMode == "adaptive_rtcp") "$rtpPort-${rtpPort + 1}" else "$rtpPort"
        val m6 = buildM6SetupRequest(targetUrl, cseqNum, useTcp = useTcp, sessionId = currentSessionId)
        sendRaw(out, m6)
        callbacks.onLog("INFO", "Sent M6 SETUP $targetUrl ($proto ports $portSpec)")
    }

    private fun sendM7Play(out: OutputStream, sourceIp: String, sessionId: String) {
        playSent = true
        playSentAtMs = System.currentTimeMillis()
        val targetUrl = presentationUrl.ifBlank { "rtsp://$sourceIp/wfd1.0/streamid=0" }
        val m7 = buildString {
            append("PLAY ").append(targetUrl).append(" RTSP/1.0\r\n")
            append("CSeq: ").append(sinkCSeq.getAndIncrement()).append("\r\n")
            append("Session: ").append(sessionId).append("\r\n\r\n")
        }
        sendRaw(out, m7)
        startQualityKeepAliveLoop()
        callbacks.onLog("INFO", "Sent M7 PLAY -> awaiting live video stream!")
        if (config.startWithInputEnabled && negotiatedUibcPort > 0 && !sourceSentUibcEnable) {
            thread(name = "RtspStartupUibcEnable", isDaemon = true) {
                runCatching {
                    Thread.sleep(180L)
                    if (running.get() && playSent && activeOutput.get() != null && !sourceSentUibcEnable) {
                        sendUibcSetting(enabled = true, quiet = true)
                    }
                }
            }
        } else if (!config.startWithInputEnabled && pendingStartupUibcDisable) {
            thread(name = "RtspStartupUibcDisable", isDaemon = true) {
                runCatching {
                    Thread.sleep(180L)
                    if (running.get() && playSent && activeOutput.get() != null && pendingStartupUibcDisable && !sourceSentUibcEnable) {
                        pendingStartupUibcDisable = false
                        sendUibcSetting(enabled = false, quiet = false)
                    }
                }
            }
        }
        schedulePostPlayLatencyOverride(sourceIp)
    }

    private fun schedulePostPlayLatencyOverride(sourceIp: String) {
        thread(name = "RtspPostPlayLatency", isDaemon = true) {
            runCatching {
                Thread.sleep(350L)
                if (!running.get() || !playSent) return@runCatching
                val activeOut = activeOutput.get() ?: return@runCatching
                val resolved = resolveStreamParams(config)
                if (resolved.msLatencyMode != "low") return@runCatching
                val negotiated = sourceNegotiatedMsLatency
                if (negotiated.equals("low", ignoreCase = true)) return@runCatching
                val ip = currentSourceIp.ifBlank { sourceIp }
                val body = buildString {
                    append("microsoft_latency_management_capability: low\r\n")
                    append("microsoft_max_bitrate: ").append(resolved.maxBitrateBps).append("\r\n")
                    append("wfd_idr_request\r\n")
                }
                val cseqNum = sinkCSeq.getAndIncrement()
                pendingCseqLabels[cseqNum] = "LIVE_POSTPLAY_LATENCY_LOW"
                val req = buildString {
                    append("SET_PARAMETER rtsp://").append(ip).append("/wfd1.0 RTSP/1.0\r\n")
                    append("CSeq: ").append(cseqNum).append("\r\n")
                    if (currentSessionId.isNotEmpty()) {
                        append("Session: ").append(currentSessionId).append("\r\n")
                    }
                    append("Content-Type: text/parameters\r\n")
                    append("Content-Length: ").append(body.toByteArray(Charsets.UTF_8).size).append("\r\n\r\n")
                    append(body)
                }
                sendRaw(activeOut, req)
                callbacks.onLog(
                    "INFO",
                    "Post-PLAY low-latency override: Source selected '${negotiated.ifBlank { "default" }}' -> sending microsoft_latency_management_capability: low + max_bitrate=${resolved.maxBitrateBps}"
                )
            }
        }
    }

    private fun sendSimple200(out: OutputStream, cseq: String) {
        sendRaw(out, "RTSP/1.0 200 OK\r\nCSeq: $cseq\r\n\r\n")
    }

    private fun sendRaw(out: OutputStream, data: String) {
        synchronized(writeLock) {
            out.write(data.toByteArray(Charsets.UTF_8))
            out.flush()
        }
    }

    internal fun resolveStreamParams(cfg: VideoProfileConfig): ResolvedStreamParams {
        val nativeHex = resolveWfdNativeHex(cfg.edidWidth, cfg.edidHeight, cfg.edidRefreshHz)
        val wfd2NativeHex = resolveWfd2NativeHex(cfg.edidWidth, cfg.edidHeight, cfg.edidRefreshHz)
        val maxHresHex = String.format(Locale.US, "%04x", maxOf(cfg.edidWidth, 1920).coerceIn(640, 4096))
        val maxVresHex = String.format(Locale.US, "%04x", maxOf(cfg.edidHeight, 1200).coerceIn(480, 2400))

        // Support legacy callers/unit tests that set lowLatencyBaselineOnly or videoCodecProfile directly
        val preset = when {
            cfg.streamPreset.equals("max_quality", ignoreCase = true) -> "max_quality"
            cfg.streamPreset.equals("mid_balanced", ignoreCase = true) -> "mid_balanced"
            cfg.streamPreset.equals("game_mode", ignoreCase = true) -> "game_mode"
            cfg.streamPreset.equals("custom", ignoreCase = true) -> "custom"
            cfg.lowLatencyBaselineOnly || cfg.videoCodecProfile.equals("h264_cbp_fast", ignoreCase = true) -> "game_mode"
            else -> "max_quality"
        }

        val codecMask: String
        val levelHex: String
        val msLatencyMode: String
        val maxBitrateBps: Int
        val wfdLatencyHex: String
        val minSliceHex: String
        val sliceEncCtlHex: String
        val baseVfrFpsCtlHex: String
        val formatChangeSupported: Boolean
        val defaultAudioPref: String

        val strict = cfg.strictSingleOptionMode
        when (preset) {
            "game_mode" -> {
                codecMask = "cbp_only" // Constrained Baseline (01) -> zero B-frame delay
                levelHex = "FF"
                msLatencyMode = "low" // < 50 ms Windows low-latency gaming encoder pipeline
                maxBitrateBps = 200_000_000 // Full 200 Mbps ceiling so Windows never throttles Fast Mode
                wfdLatencyHex = "00" // 0 ms decoder latency token
                minSliceHex = "0000"
                sliceEncCtlHex = "0000" // Full-frame Access Units so hardware decoder never drops lower slices
                baseVfrFpsCtlHex = if (!strict) "1F" else "00"
                formatChangeSupported = !strict
                defaultAudioPref = "lpcm"
            }
            "mid_balanced" -> {
                codecMask = when {
                    cfg.videoCodecProfile.equals("h264_high_50m", ignoreCase = true) -> if (strict) "chp_only" else "chp_cbp"
                    else -> "chp_cbp_hevc"
                }
                levelHex = "FF"
                msLatencyMode = "low"          // Minimum <50 ms Windows low-latency encoder pipeline
                maxBitrateBps = 100_000_000    // Middle 100 Mbps bitrate ceiling
                wfdLatencyHex = "00"           // Minimum 0 ms sink decoder latency budget
                minSliceHex = "0000"
                sliceEncCtlHex = "0000"
                baseVfrFpsCtlHex = if (!strict) "1F" else "00"
                formatChangeSupported = !strict
                defaultAudioPref = "aac"
            }
            "custom" -> {
                val rawMask = cfg.customCodecMask.trim().lowercase(Locale.US).ifBlank { "chp_cbp" }
                codecMask = if (strict && rawMask == "chp_cbp") "chp_only" else rawMask
                levelHex = cfg.customLevelHex.trim().uppercase(Locale.US).ifBlank { "FF" }
                msLatencyMode = cfg.customMsLatencyMode.trim().lowercase(Locale.US).ifBlank { "normal" }
                maxBitrateBps = cfg.customMaxBitrateMbps.coerceIn(15, 200) * 1_000_000
                wfdLatencyHex = cfg.customWfdLatencyHex.trim().uppercase(Locale.US).ifBlank { "02" }
                sliceEncCtlHex = cfg.customSliceEncoding.trim().uppercase(Locale.US).ifBlank { "0000" }
                minSliceHex = if (sliceEncCtlHex == "0000") "0000" else "0001"
                baseVfrFpsCtlHex = cfg.customVfrFpsCtl.trim().uppercase(Locale.US).ifBlank { "01" }
                formatChangeSupported = if (strict) false else cfg.customFormatChange
                defaultAudioPref = "auto"
            }
            else -> {
                // "max_quality": Quality Mode ("Just to See": Full 200 Mbps Quality, Highest Smoothing Cushion, Best AAC Sound)
                // Keep HEVC (WFD2 02) enabled even in strictSingleOptionMode; H.264 CHP is kept as mandatory WFD2 fallback.
                codecMask = when {
                    cfg.videoCodecProfile.equals("h264_high_50m", ignoreCase = true) -> if (strict) "chp_only" else "chp_cbp"
                    else -> "chp_cbp_hevc"
                }
                levelHex = "FF"
                msLatencyMode = "normal" // < 100 ms pipeline unlocks 20–28+ Mbps VBR in Windows 11
                maxBitrateBps = 200_000_000
                wfdLatencyHex = "0A" // 50 ms highest decoder smoothing cushion
                minSliceHex = "0000"
                sliceEncCtlHex = "0000"
                baseVfrFpsCtlHex = if (!strict) "1F" else "00"
                formatChangeSupported = !strict
                defaultAudioPref = "aac"
            }
        }

        // Miracast Specification v2.3 Section 4.10.3.2 (Page 59):
        // When Non-Lowerable Stream Lock (strictSingleOptionMode) is ON or VRR is disabled,
        // set frame-rate-control-support = "00" (Frame Rate Change Support bit b0 = 0) so the Source
        // is forbidden from dynamically lowering frame rate mid-session.
        val vfrFpsCtlHex = if (strict || (!cfg.vrrEnabled && preset != "custom")) {
            "00"
        } else {
            baseVfrFpsCtlHex
        }

        // Resolution Bitmasks (Miracast Specification v2.3 Section 6.1.22, Tables 71-88):
        // - When strictSingleOptionMode == true: advertise ONLY the exact single capability bit for
        //   the target resolution & refresh rate so Windows never downgrades mid-stream.
        // - When strictSingleOptionMode == false: advertise all CEA/VESA/HH + WFD2 4K/16:10 bits.
        val singleMasks = resolveSingleCapabilityMasks(cfg.edidWidth, cfg.edidHeight, cfg.edidRefreshHz)
        val ceaMask = if (strict) singleMasks.cea1 else "0001FFFF"
        val vesaMask = if (strict) singleMasks.vesa1 else "3FFFFFFF"
        val hhMask = if (strict) singleMasks.hh1 else "00000FFF"

        // WFD 1.0 Table 5-11: Each 11-token H.264 codec entry has a single profile bit set (02=CHP or 01=CBP)
        val chpEntry = "$nativeHex 01 02 $levelHex $ceaMask $vesaMask $hhMask $wfdLatencyHex $minSliceHex $sliceEncCtlHex $vfrFpsCtlHex $maxHresHex $maxVresHex"
        val cbpStandalone = "$nativeHex 01 01 $levelHex $ceaMask $vesaMask $hhMask $wfdLatencyHex $minSliceHex $sliceEncCtlHex $vfrFpsCtlHex $maxHresHex $maxVresHex"
        val cbpSecondTuple = "01 $levelHex $ceaMask $vesaMask $hhMask $wfdLatencyHex $minSliceHex $sliceEncCtlHex $vfrFpsCtlHex $maxHresHex $maxVresHex"

        val videoFormats = when {
            codecMask == "cbp_only" -> cbpStandalone
            codecMask == "chp_only" || strict -> chpEntry
            else -> "$chpEntry, $cbpSecondTuple"
        }

        // Miracast v2.3 Section 6.1.22 Tables 71, 72 & 78:
        // - Full WFD2 CEA mask bits 0..25 = "000003FFFFFF" (no reserved bits 26+)
        // - Full WFD2 VESA mask bits 0..33 = "0003FFFFFFFF" (bit 34 is reserved; setting it causes Source rejection!)
        // - Level field in WFD2 allows ONLY ONE bit set per codec tuple:
        //     H.265 Table 78: b0=3.1("0001"), b1=4.0("0002"), b2=4.1("0004"), b3=5.0("0008"), b4=5.1("0010"), b5..15 reserved!
        //     H.264 Table 78: b4=4.2("0010"), b5=5.0("0020"), b6=5.1("0040"), b7=5.2("0080"), b8..15 reserved!
        val wfd2Cea = if (strict) singleMasks.cea2 else "000003FFFFFF"
        val wfd2Vesa = if (strict) singleMasks.vesa2 else "0003FFFFFFFF"
        val wfd2Hh = if (strict) singleMasks.hh2 else "000000000FFF"
        val wfd2HevcLevel = when (levelHex) {
            "04", "08", "10" -> "0008" // H.265 Level 5.0
            else -> "0010"             // H.265 Level 5.1
        }
        val wfd2H264Level = when (levelHex) {
            "FF" -> "0080" // H.264 Level 5.2
            "7F" -> "0040" // H.264 Level 5.1
            "3F" -> "0020" // H.264 Level 5.0
            "1F", "10" -> "0010" // H.264 Level 4.2
            "08" -> "0008" // H.264 Level 4.1
            else -> "0004" // H.264 Level 4.0
        }

        // Per Section 6.1.22, a WFD2 Sink MUST always include the mandatory H.264 (01) entry alongside H.265 (02)
        // so Sources whose hardware encoder only supports H.264 never abort the RTSP session after M3.
        val wfd2HevcFirstTuple = "$wfd2NativeHex 02 01 $wfd2HevcLevel $wfd2Cea $wfd2Vesa $wfd2Hh $wfdLatencyHex $minSliceHex $sliceEncCtlHex $vfrFpsCtlHex 01"
        val wfd2ChpSecondTuple = "01 04 $wfd2H264Level $wfd2Cea $wfd2Vesa $wfd2Hh $wfdLatencyHex $minSliceHex $sliceEncCtlHex $vfrFpsCtlHex 01"
        val wfd2VideoFormats = when (codecMask) {
            "chp_cbp_hevc", "hevc_chp_cbp", "hevc_only" ->
                "$wfd2HevcFirstTuple, $wfd2ChpSecondTuple"
            "cbp_only" ->
                "$wfd2NativeHex 01 01 $wfd2H264Level $wfd2Cea $wfd2Vesa $wfd2Hh $wfdLatencyHex $minSliceHex $sliceEncCtlHex $vfrFpsCtlHex 01"
            else ->
                "$wfd2NativeHex 01 04 $wfd2H264Level $wfd2Cea $wfd2Vesa $wfd2Hh $wfdLatencyHex $minSliceHex $sliceEncCtlHex $vfrFpsCtlHex 01"
        }

        val effectiveAudioPref = cfg.audioCodecPref.lowercase(Locale.US).let {
            if (it == "auto") defaultAudioPref else it
        }
        val audioCodecs = when {
            effectiveAudioPref == "aac" && strict -> "AAC 00000001 00"
            effectiveAudioPref == "aac" -> "AAC 00000001 00, LPCM 00000002 00"
            effectiveAudioPref == "lpcm" -> "LPCM 00000002 00"
            strict -> "AAC 00000001 00"
            else -> "LPCM 00000002 00, AAC 00000001 00"
        }

        return ResolvedStreamParams(
            presetLabel = preset,
            strictSingleOptionMode = strict,
            codecMask = codecMask,
            levelHex = levelHex,
            msLatencyMode = msLatencyMode,
            maxBitrateBps = maxBitrateBps,
            wfdLatencyHex = wfdLatencyHex,
            minSliceHex = minSliceHex,
            sliceEncCtlHex = sliceEncCtlHex,
            vfrFpsCtlHex = vfrFpsCtlHex,
            formatChangeSupported = formatChangeSupported,
            videoFormats = videoFormats,
            wfd2VideoFormats = wfd2VideoFormats,
            audioCodecs = audioCodecs
        )
    }

    internal fun buildM3CapabilitiesResponse(requestedKeysBody: String, localIp: String): String {
        val cfg = config
        val resolved = resolveStreamParams(cfg)

        val uibcCapability = when (cfg.kbdMouseMode.lowercase(Locale.US)) {
            "composite_mouse_hid" ->
                "input_category_list=HIDC;generic_cap_list=none;hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB;port=none"
            "composite_mouse_all_hid", "composite_mouse_wda_hid" ->
                "input_category_list=HIDC;generic_cap_list=none;hidc_cap_list=Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB;port=none"
            "hidc_extended" ->
                "input_category_list=HIDC;generic_cap_list=none;hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB, Joystick/USB;port=none"
            "composite_remote_hid" ->
                "input_category_list=HIDC;generic_cap_list=none;hidc_cap_list=SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB;port=none"
            "hybrid_generic_hidc" ->
                // Recommended Windows 11 Hybrid: GENERIC Keyboard/Mouse + HIDC Standard E.6 Boot Keyboard / 0x28 Mouse / Touch / Stylus / Consumer / Gamepad
                "input_category_list=GENERIC, HIDC;generic_cap_list=Keyboard, Mouse;hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB, Joystick/USB;port=none"
            "generic_uibc" ->
                // Pure GENERIC mode: omit HIDC so Windows negotiates clean GENERIC Keyboard/Mouse/Touch instead of falling back to generic_cap_list=none
                "input_category_list=GENERIC;generic_cap_list=Keyboard, Mouse, SingleTouch, MultiTouch;hidc_cap_list=none;port=none"
            else ->
                // Legacy ("auto_boot_hidc" / "stylus_mouse_hidc"): USB Boot HIDC + Stylus/Touch/Consumer/Gamepad
                "input_category_list=GENERIC, HIDC;generic_cap_list=none;hidc_cap_list=Keyboard/USB, Mouse/USB, SingleTouch/USB, MultiTouch/USB, Gesture/USB, RemoteControl/USB, Joystick/USB;port=none"
        }
        val maxBitrateStr = resolved.maxBitrateBps.toString()
        // [MS-WFDPE] Section 2.2.15: M3 Sink GET_PARAMETER capability value MUST be "supported" or "none".
        val msLatencyCap = if (resolved.msLatencyMode == "off") "none" else "supported"
        val msFormatChangeCap = if (resolved.formatChangeSupported) "supported" else "none"
        // [MS-WFDPE] Section 2.2.19: Sink M3 value must be "none" or "supported" ("enable" is invalid).
        // Default "bypass_none" emits "none" so Windows does not collapse bitrate via RTCP congestion feedback after ~10s.
        val msRtcpCap = if (cfg.rtcpFeedbackMode == "adaptive_rtcp") "supported" else "none"
        val advertisedRtcpPort = if (cfg.rtcpFeedbackMode == "adaptive_rtcp") rtpPort + 1 else 0
        // When Non-Lowerable Stream Lock is ON, do not let microsoft_video_formats advertise 3:2 2256x1504.
        val msVideoFormats = if (resolved.strictSingleOptionMode) "none" else "0000003fffff"

        val knownParams = mapOf(
            "wfd_video_formats" to resolved.videoFormats,
            "wfd2_video_formats" to resolved.wfd2VideoFormats,
            "wfd2_audio_codecs" to "none",
            "wfd2_video_stream_control" to "none",
            "wfd2_rotation_capability" to "none",
            "wfd2_buffer_length" to if (cfg.customTransportMode == "tcp") "2000" else "1000",
            "wfd2_audio_playback_status" to "none none",
            "wfd2_video_playback_status" to "none none",
            "wfd2_transport_switch" to if (cfg.customTransportMode == "tcp") {
                "RTP/AVP/TCP;unicast mode=play"
            } else {
                "RTP/AVP/UDP;unicast mode=play"
            },
            "wfd_audio_codecs" to resolved.audioCodecs,
            "wfd_3d_video_formats" to "none",
            "wfd_content_protection" to "none",
            "wfd_coupled_sink" to "none",
            "wfd_presentation_URL" to "rtsp://$localIp/wfd1.0/streamid=0 none",
            "wfd_client_rtp_ports" to "RTP/AVP/UDP;unicast $rtpPort $advertisedRtcpPort mode=play",
            "wfd_connector_type" to "05",
            "wfd_standby_resume_capability" to "none",
            "wfd_idr_request_capability" to "1",
            "wfd_uibc_capability" to uibcCapability,
            "wfd_display_edid" to EdidBuilder.buildWfdEdidParam(
                cfg.edidWidth,
                cfg.edidHeight,
                cfg.edidRefreshHz,
                cfg.deviceName,
                cfg.vrrEnabled || !resolved.strictSingleOptionMode
            ),
            "intel_friendly_name" to cfg.deviceName,
            "intel_sink_manufacturer_name" to "AndroidMiracast",
            "intel_sink_model_name" to cfg.deviceName,
            "intel_sink_version" to "2.0.0",
            "intel_sink_device_URL" to "https://localhost/",
            "intel_sink_device-url" to "https://localhost/",
            "microsoft_latency_management_capability" to msLatencyCap,
            "microsoft_format_change_capability" to msFormatChangeCap,
            "microsoft_rtcp_capability" to msRtcpCap,
            "microsoft_max_bitrate" to maxBitrateStr,
            "microsoft_video_formats" to msVideoFormats,
            "microsoft_multiscreen_projection" to "none",
            "microsoft_audio_mute" to "supported",
            "microsoft_color_space_conversion" to "none",
            "microsoft_diagnostics_capability" to "none",
            "microsoft_cursor" to "none"
        )

        val knownByLower = knownParams.entries.associate { (k, v) ->
            k.lowercase(Locale.US) to (k to v)
        }

        val sb = StringBuilder()
        val unhandledKeys = ArrayList<String>()
        val lines = requestedKeysBody.split('\n', '\r')
        for (rawLine in lines) {
            val key = rawLine.trim().substringBefore(':').trim()
            if (key.isEmpty()) continue
            val match = knownByLower[key.lowercase(Locale.US)]
            if (match != null) {
                val outKey = if (key.equals("intel_sink_device-url", ignoreCase = true)) key else match.first
                sb.append(outKey).append(": ").append(match.second).append("\r\n")
            } else {
                unhandledKeys.add(key)
            }
        }
        if (unhandledKeys.isNotEmpty()) {
            callbacks.onLog("DEBUG", "M3 unhandled keys ignored: ${unhandledKeys.joinToString(", ")}")
        }
        // Guarantee essential WFD parameters if Source queried them implicitly or cleanly
        if (sb.isEmpty()) {
            sb.append("wfd_client_rtp_ports: ").append(knownParams["wfd_client_rtp_ports"]).append("\r\n")
            sb.append("wfd_video_formats: ").append(resolved.videoFormats).append("\r\n")
            sb.append("wfd_audio_codecs: ").append(knownParams["wfd_audio_codecs"]).append("\r\n")
            sb.append("wfd_uibc_capability: ").append(knownParams["wfd_uibc_capability"]).append("\r\n")
        }
        return sb.toString()
    }

    private fun parseAndNotifyUibc(body: String, sourceIp: String) {
        val line = body.lines().firstOrNull { it.trim().startsWith("wfd_uibc_capability:", ignoreCase = true) }
            ?: return
        val content = line.substringAfter(':', "").trim()
        callbacks.onLog("INFO", "Source wfd_uibc_capability: $content")
        val caps = parseUibcCapabilitiesLine(content) ?: return
        if (caps.port in 1..65535) {
            negotiatedUibcPort = caps.port
            callbacks.onLog("INFO", "Parsed UIBC caps: port=${caps.port} (${caps.summaryLabel()})")
            callbacks.onUibcCapabilitiesReady(sourceIp, caps)
        }
    }

    private fun extractParamValue(body: String, paramName: String): String {
        val line = body.lines().firstOrNull {
            it.trim().startsWith("$paramName:", ignoreCase = true)
        } ?: return ""
        return line.substringAfter(':').trim()
    }

    internal fun parseServerPorts(transportHdr: String): Pair<Int, Int> {
        for (token in transportHdr.split(';')) {
            val t = token.trim()
            if (t.startsWith("server_port=", ignoreCase = true)) {
                val range = t.substringAfter('=').trim()
                val first = range.substringBefore('-').trim().toIntOrNull() ?: 0
                val second = if (range.contains('-')) {
                    range.substringAfter('-').trim().toIntOrNull() ?: (if (first > 0) first + 1 else 0)
                } else {
                    if (first > 0) first + 1 else 0
                }
                return first to second
            }
        }
        return 0 to 0
    }

    internal data class RtspMessage(
        val startLine: String,
        val headers: Map<String, String>,
        val body: String
    )

    companion object {
        internal fun resolveStreamParams(cfg: VideoProfileConfig): ResolvedStreamParams {
            val dummy = RtspSessionEngine(7236, 19000, object : SessionCallbacks {
                override fun onLog(level: String, message: String) = Unit
                override fun onSessionConnected(sourceIp: String) = Unit
                override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) = Unit
                override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) = Unit
                override fun onSessionEnded(reason: String) = Unit
            })
            return dummy.resolveStreamParams(cfg)
        }

        internal data class SingleCapabilityMasks(
            val cea1: String,
            val vesa1: String,
            val hh1: String,
            val cea2: String,
            val vesa2: String,
            val hh2: String
        )

        /**
         * Parses the single resolution selected by the Source in `wfd_video_formats` or `wfd2_video_formats`
         * so mid-stream downgrade enforcement inspects actual pixel dimensions rather than fixed substrings.
         */
        internal fun parseSelectedFormatDimensions(rawFormat: String, isWfd2: Boolean): Pair<Int, Int>? {
            val tokens = rawFormat.trim().split(Regex("\\s+"))
            if (tokens.size < 7) return null
            val cea = runCatching { java.lang.Long.parseUnsignedLong(tokens[4], 16) }.getOrDefault(0L)
            val vesa = runCatching { java.lang.Long.parseUnsignedLong(tokens[5], 16) }.getOrDefault(0L)
            val hh = runCatching { java.lang.Long.parseUnsignedLong(tokens[6], 16) }.getOrDefault(0L)

            if (cea != 0L) {
                val bit = java.lang.Long.numberOfTrailingZeros(cea)
                return when {
                    isWfd2 && bit in 22..25 -> 4096 to 2160
                    isWfd2 && bit in 19..21 -> 3840 to 2160
                    bit in 17..18 -> 1920 to 1080
                    bit == 16 || bit in 13..15 || bit in 7..8 -> 1920 to 1080
                    bit in 11..12 || bit in 5..6 -> 1280 to 720
                    bit in 1..4 || bit in 9..10 -> 720 to 480
                    else -> 640 to 480
                }
            }
            if (vesa != 0L) {
                val bit = java.lang.Long.numberOfTrailingZeros(vesa)
                return if (isWfd2) {
                    when (bit) {
                        32, 33 -> 2560 to 1600
                        30, 31 -> 2560 to 1440
                        28, 29 -> 1920 to 1200
                        26, 27 -> 1680 to 1050
                        24, 25 -> 1600 to 1200
                        22, 23 -> 1600 to 900
                        18, 19 -> 1440 to 900
                        16, 17 -> 1400 to 1050
                        8, 9 -> 1280 to 800
                        else -> 1280 to 768
                    }
                } else {
                    when (bit) {
                        28, 17 -> 1920 to 1200
                        27, 16 -> 1680 to 1050
                        25, 9 -> 1440 to 900
                        10, 11 -> 1600 to 900
                        7, 8, 23, 24 -> 1280 to 800
                        else -> 1280 to 768
                    }
                }
            }
            if (hh != 0L) {
                val bit = java.lang.Long.numberOfTrailingZeros(hh)
                return when {
                    bit >= 8 -> 960 to 540
                    else -> 800 to 480
                }
            }
            return null
        }

        /**
         * Miracast Specification v2.3 Section 6.1.22 (Tables 71, 72 & 85):
         * Resolves exact single-capability bitmasks when Non-Lowerable Stream Lock (`strictSingleOptionMode`)
         * is enabled:
         * - WFD2 CEA Table 71: b19=3840x2160p30 (`000000080000`), b21=3840x2160p60 (`000000200000`), b25=4096x2160p60
         * - WFD2 VESA Table 72: b28/b29=1920x1200p30/p60, b30/b31=2560x1440p30/p60, b32/b33=2560x1600p30/p60 (b34 is reserved!)
         */
        internal fun resolveSingleCapabilityMasks(width: Int, height: Int, refreshHz: Int): SingleCapabilityMasks {
            val use30 = refreshHz in 24..45
            if (width >= 3840 && height >= 2400) {
                val vesa2Bit = if (use30) "000100000000" else "000200000000" // Bit 32 (2560x1600p30) or Bit 33 (2560x1600p60)
                return SingleCapabilityMasks(
                    cea1 = "00010100",
                    vesa1 = "10020000",
                    hh1 = "00000000",
                    cea2 = "000000000000",
                    vesa2 = vesa2Bit,
                    hh2 = "000000000000"
                )
            }
            if (width >= 3840 && height >= 2160) {
                val cea1Bit = if (use30) "00000080" else "00010100"
                val cea2Bit = if (use30) "000000080000" else "000000200000" // Bit 19 (3840x2160p30) or Bit 21 (3840x2160p60)
                return SingleCapabilityMasks(
                    cea1 = cea1Bit,
                    vesa1 = "00000000",
                    hh1 = "00000000",
                    cea2 = cea2Bit,
                    vesa2 = "000000000000",
                    hh2 = "000000000000"
                )
            }
            val (mw, mh) = SinkPreferences.computeNearestMiracastResolution(width, height)
            return when {
                mw == 3840 && mh == 2160 -> {
                    val cea1Bit = if (use30) "00000080" else "00010100"
                    val cea2Bit = if (use30) "000000080000" else "000000200000"
                    SingleCapabilityMasks(cea1Bit, "00000000", "00000000", cea2Bit, "000000000000", "000000000000")
                }
                mw == 2560 && mh == 1600 -> SingleCapabilityMasks(
                    cea1 = "00010100",
                    vesa1 = "10020000",
                    hh1 = "00000000",
                    cea2 = "000000000000",
                    vesa2 = if (use30) "000100000000" else "000200000000", // Bit 32 (2560x1600p30) or Bit 33 (2560x1600p60)
                    hh2 = "000000000000"
                )
                mw == 2560 && mh == 1440 -> SingleCapabilityMasks(
                    cea1 = if (use30) "00000080" else "00010100",
                    vesa1 = "00000000",
                    hh1 = "00000000",
                    cea2 = "000000000000",
                    vesa2 = if (use30) "000040000000" else "000080000000", // Bit 30 (2560x1440p30) or Bit 31 (2560x1440p60)
                    hh2 = "000000000000"
                )
                mw == 1920 && mh == 1080 -> {
                    val ceaBit = if (use30) "00000080" else "00010100"
                    val cea2Bit = if (use30) "000000000080" else "000000010100"
                    SingleCapabilityMasks(ceaBit, "00000000", "00000000", cea2Bit, "000000000000", "000000000000")
                }
                mw == 1680 && mh == 1050 -> {
                    val vesaBit = if (use30) "00008000" else "08010000"
                    val vesa2Bit = if (use30) "000004000000" else "000008000000" // Bit 26 / 27
                    SingleCapabilityMasks("00000000", vesaBit, "00000000", "000000000000", vesa2Bit, "000000000000")
                }
                mw == 1600 && mh == 900 -> {
                    val vesaBit = if (use30) "00000400" else "00000800"
                    val vesa2Bit = if (use30) "000000400000" else "000000800000" // Bit 22 / 23
                    SingleCapabilityMasks("00000000", vesaBit, "00000000", "000000000000", vesa2Bit, "000000000000")
                }
                mw == 1440 && mh == 900 -> {
                    val vesaBit = if (use30) "00000100" else "02000200"
                    val vesa2Bit = if (use30) "000000040000" else "000000080000" // Bit 18 / 19
                    SingleCapabilityMasks("00000000", vesaBit, "00000000", "000000000000", vesa2Bit, "000000000000")
                }
                mw == 1280 && mh == 800 -> {
                    val vesaBit = if (use30) "00000080" else "00800100"
                    val vesa2Bit = if (use30) "000000000100" else "000000000200" // Bit 8 / 9
                    SingleCapabilityMasks("00000000", vesaBit, "00000000", "000000000000", vesa2Bit, "000000000000")
                }
                mw == 1280 && mh == 720 -> {
                    val ceaBit = if (use30) "00000010" else "00000020" // Bit 4 (720p30) or Bit 5 (720p60)
                    SingleCapabilityMasks(ceaBit, "00000000", "00000000", "0000$ceaBit", "000000000000", "000000000000")
                }
                else -> {
                    // Default 1920x1200 native 16:10 lock:
                    // WFD1 Table 72: 1920x1200p60 is bit 28 (10000000) + bit 17 (00020000)
                    // WFD2 Table 85: 1920x1200p60 is bit 29 (000020000000), p30 is bit 28 (000010000000)
                    SingleCapabilityMasks(
                        cea1 = "00010100",
                        vesa1 = "10020000",
                        hh1 = "00000000",
                        cea2 = "000000000000",
                        vesa2 = if (use30) "000010000000" else "000020000000",
                        hh2 = "000000000000"
                    )
                }
            }
        }

        private fun resolveWfdNativeHex(width: Int, height: Int, refreshHz: Int): String {
            val use30 = refreshHz in 24..45
            val (mw, mh) = SinkPreferences.computeNearestMiracastResolution(width, height)
            return when {
                mw == 1280 && mh == 720 -> if (use30) "28" else "30"
                mw == 1920 && mh == 1080 -> if (use30) "38" else "40"
                mw == 1280 && mh == 800 -> if (use30) "41" else "49"
                mw == 1440 && mh == 900 -> if (use30) "91" else "99"
                mw == 1600 && mh == 900 -> if (use30) "a1" else "a9"
                mw == 1680 && mh == 1050 -> if (use30) "d1" else "d9"
                mw == 1920 && mh == 1200 -> if (use30) "e1" else "e9"
                mw * 100 >= mh * 169 -> if (use30) "38" else "40"
                else -> if (use30) "e1" else "e9"
            }
        }

        private fun resolveWfd2NativeHex(width: Int, height: Int, refreshHz: Int): String {
            val use30 = refreshHz in 24..45
            if (width >= 3840 && height >= 2400) {
                return if (use30) "e1" else "e9" // 16:10 5-bit max index 29 (avoids >31 wrap to 00)
            }
            if (width >= 3840 && height >= 2160) {
                return if (use30) "98" else "a8" // CEA idx 19 (4K30) or idx 21 (4K60)
            }
            val (mw, mh) = SinkPreferences.computeNearestMiracastResolution(width, height)
            return when {
                mw >= 3840 && mh == 2160 -> if (use30) "98" else "a8" // CEA idx 19 (4K30) or idx 21 (4K60)
                mw == 2560 && mh == 1600 -> if (use30) "e1" else "e9" // 16:10 5-bit max index 29 (EDID + vesa2 bit 32/33 advertise 2560x1600)
                mw == 2560 && mh == 1440 -> if (use30) "f1" else "f9" // VESA idx 30 (1440p30) or idx 31 (1440p60)
                else -> resolveWfdNativeHex(mw, mh, refreshHz)
            }
        }

        internal fun parseUibcCapabilitiesLine(rawLine: String): UibcCapabilities? {
            val content = rawLine.trim().let {
                if (it.startsWith("wfd_uibc_capability:", ignoreCase = true)) {
                    it.substringAfter(':').trim()
                } else {
                    it
                }
            }
            if (content.isEmpty() || content.equals("none", ignoreCase = true)) return null

            var port = -1
            var hasHidcCat = false
            var hasGenericCat = false
            var hidcNone = false
            var genericNone = false
            val hidcTypes = LinkedHashSet<String>()
            val genericTypes = LinkedHashSet<String>()

            for (rawPart in content.split(';')) {
                val kv = rawPart.trim()
                if (kv.isEmpty()) continue
                val eq = kv.indexOf('=')
                if (eq <= 0) continue
                val k = kv.substring(0, eq).trim().lowercase(Locale.US)
                val v = kv.substring(eq + 1).trim()
                when (k) {
                    "port" -> {
                        port = v.toIntOrNull() ?: -1
                    }
                    "input_category_list" -> {
                        for (tok in v.split(',')) {
                            when (tok.trim().uppercase(Locale.US)) {
                                "HIDC" -> hasHidcCat = true
                                "GENERIC" -> hasGenericCat = true
                            }
                        }
                    }
                    "hidc_cap_list" -> {
                        if (v.equals("none", ignoreCase = true)) {
                            hidcNone = true
                        } else {
                            for (tok in v.split(',')) {
                                val normalized = tok.trim()
                                    .substringBefore('/')
                                    .trim()
                                    .lowercase(Locale.US)
                                if (normalized.isNotEmpty() && normalized != "none") {
                                    hidcTypes.add(normalized)
                                }
                            }
                        }
                    }
                    "generic_cap_list" -> {
                        if (v.equals("none", ignoreCase = true)) {
                            genericNone = true
                        } else {
                            for (tok in v.split(',')) {
                                val normalized = tok.trim().lowercase(Locale.US)
                                if (normalized.isNotEmpty() && normalized != "none") {
                                    genericTypes.add(normalized)
                                }
                            }
                        }
                    }
                }
            }

            val hasHidc = (hasHidcCat && !hidcNone) || hidcTypes.isNotEmpty()
            val hasGeneric = (hasGenericCat && !genericNone) || genericTypes.isNotEmpty()
            return UibcCapabilities(
                port = port,
                hasHidc = hasHidc,
                hasGeneric = hasGeneric,
                hidcTypes = hidcTypes,
                genericTypes = genericTypes,
                rawLine = content
            )
        }

        data class DirectConnectTarget(
            val ip: String = "",
            val port: Int = 0,
            val error: String = ""
        ) {
            val isValid: Boolean get() = error.isEmpty() && ip.isNotEmpty() && port in 1..65535
        }

        internal fun parseDirectConnectTarget(
            rawInput: String,
            defaultPort: Int = 7236,
            localLanIp: String = "",
            wirelessAdbPort: Int = -1,
            adbTcpPort: Int = -1
        ): DirectConnectTarget {
            var cleaned = rawInput.trim()
            if (cleaned.startsWith("rtsp://", ignoreCase = true)) {
                cleaned = cleaned.substring(7)
            }
            val slashIdx = cleaned.indexOf('/')
            if (slashIdx >= 0) {
                cleaned = cleaned.substring(0, slashIdx)
            }
            cleaned = cleaned.trim()
            if (cleaned.isEmpty()) {
                return DirectConnectTarget(error = "Enter a source PC IPv4 address (e.g. 192.168.0.50)")
            }

            val colonCount = cleaned.count { it == ':' }
            val host: String
            val port: Int
            when (colonCount) {
                0 -> {
                    host = cleaned
                    port = defaultPort.coerceIn(1, 65535)
                }
                1 -> {
                    val idx = cleaned.indexOf(':')
                    host = cleaned.substring(0, idx).trim()
                    val portStr = cleaned.substring(idx + 1).trim()
                    val parsedPort = portStr.toIntOrNull()
                    if (parsedPort == null || parsedPort !in 1..65535) {
                        return DirectConnectTarget(error = "Invalid RTSP port '$portStr' (expected 1..65535)")
                    }
                    port = parsedPort
                }
                else -> {
                    return DirectConnectTarget(
                        error = "Invalid target '$cleaned'. Use IPv4 or IPv4:port (e.g. 192.168.0.50)"
                    )
                }
            }

            val octets = host.split('.')
            val parsedOctets = octets.map { seg ->
                if (seg.isEmpty() || seg.length > 3 || !seg.all { it.isDigit() }) -1 else seg.toIntOrNull() ?: -1
            }
            if (octets.size != 4 || parsedOctets.any { it !in 0..255 }) {
                return DirectConnectTarget(error = "Invalid IPv4 address '$host' (expected e.g. 192.168.0.50)")
            }

            if (parsedOctets[0] == 127 || host == "0.0.0.0" || parsedOctets[0] in 224..239) {
                return DirectConnectTarget(
                    error = "Cannot direct-connect to loopback/non-unicast IP ($host). Enter the source PC's LAN IP."
                )
            }
            val selfIp = localLanIp.trim()
            if (selfIp.isNotEmpty() && host == selfIp) {
                return DirectConnectTarget(
                    error = "$host is this tablet's own Wi-Fi IP (not the source PC). Windows Win+K connects automatically via WFD or MS-MICE."
                )
            }
            if ((wirelessAdbPort in 1..65535 && port == wirelessAdbPort) ||
                (adbTcpPort in 1..65535 && port == adbTcpPort)
            ) {
                return DirectConnectTarget(
                    error = "Port $port is the tablet's ADB port, not a Miracast RTSP source port (7236)."
                )
            }

            return DirectConnectTarget(ip = host, port = port)
        }

        internal fun readRtspMessage(input: BufferedInputStream): RtspMessage? {
            val headerBytes = ByteArrayOutputStream(512)
            var matched = 0
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (headerBytes.size() == 0) null else null
                }
                headerBytes.write(b)
                matched = when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> 4
                    b == '\r'.code -> 1
                    else -> 0
                }
                if (matched == 4) break
            }

            val hdrStr = headerBytes.toString(Charsets.UTF_8.name())
            val lines = hdrStr.split("\r\n").filter { it.isNotEmpty() }
            if (lines.isEmpty()) return null

            val startLine = lines[0].trim()
            val headers = HashMap<String, String>()
            var contentLength = 0
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) {
                    val k = lines[i].substring(0, idx).trim().lowercase(Locale.US)
                    val v = lines[i].substring(idx + 1).trim()
                    headers[k] = v
                    if (k == "content-length") {
                        contentLength = v.toIntOrNull() ?: 0
                    }
                }
            }

            val body = if (contentLength > 0) {
                val buf = ByteArray(contentLength)
                var readTotal = 0
                while (readTotal < contentLength) {
                    val n = input.read(buf, readTotal, contentLength - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
                String(buf, 0, readTotal, Charsets.UTF_8)
            } else {
                ""
            }
            return RtspMessage(startLine, headers, body)
        }
    }
}


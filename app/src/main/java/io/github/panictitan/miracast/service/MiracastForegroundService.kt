package io.github.panictitan.miracast.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.NetworkInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcelable
import android.os.PowerManager
import android.util.Log
import android.view.Surface
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.panictitan.miracast.BuildConfig
import io.github.panictitan.miracast.MainActivity
import io.github.panictitan.miracast.R
import io.github.panictitan.miracast.media.NativeSurfaceDecoder
import io.github.panictitan.miracast.miracast.MiceServer
import io.github.panictitan.miracast.miracast.RtpMpegTsDemuxer
import io.github.panictitan.miracast.miracast.RtspSessionEngine
import io.github.panictitan.miracast.miracast.UibcClient
import io.github.panictitan.miracast.prefs.SinkPreferences
import io.github.panictitan.miracast.shizuku.ShizukuBridgeManager
import io.github.panictitan.miracast.shizuku.StandaloneShellEntry
import io.github.panictitan.miracast.ui.AccessDecision
import io.github.panictitan.miracast.ui.ConnectionAccessStore
import io.github.panictitan.miracast.ui.PeerTrustEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Orchestrates the entire pure-native Miracast Sink pipeline inside a foreground service:
 *   - Shizuku / Standalone ADB / Direct WFD privilege bridge (Wi-Fi Direct beacons + `ip neigh`)
 *   - `[MS-MICE]` mDNS + TCP 7250 responder (infrastructure Wi-Fi Miracast for older Android devices)
 *   - RTSP WFD 1.0 M1-M7 engine (dual-mode accept & dial-out on TCP 7236)
 *   - RTP/MPEG2-TS demuxer -> Zero-copy hardware MediaCodec SurfaceView + AudioTrack
 *   - UIBC HIDC / Generic back-channel (Touch, Pen/Stylus with pressure/tilt/eraser, Mouse, Keyboard)
 */
class MiracastForegroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): MiracastForegroundService = this@MiracastForegroundService
    }

    data class LogEntry(
        val seq: Long,
        val ts: String,
        val level: String,
        val message: String
    )

    data class UiStateSnapshot(
        val sinkActive: Boolean,
        val sessionState: String,
        val activeSourceIp: String,
        val uibcConnected: Boolean,
        val uibcHidc: Boolean,
        val uibcInputAllowed: Boolean = false,
        val uibcSummary: String = "",
        val audioEnabled: Boolean,
        val nativeFps: Int,
        val activeDecoderCodec: String,
        val negotiatedStreamProfile: String = "H.264 High",
        val videoWidth: Int,
        val videoHeight: Int,
        val rtspPort: Int,
        val rtpPort: Int,
        val micePort: Int,
        val localLanIp: String,
        val edidWidth: Int,
        val edidHeight: Int,
        val edidRefreshHz: Int,
        val audioCodecPref: String,
        val streamPreset: String = "mid_balanced",
        val startWithInputEnabled: Boolean = false,
        val videoCodecProfile: String = "hevc_wfd2",
        val rtcpFeedbackMode: String = "adaptive_rtcp",
        val pendingM3Restart: Boolean = false,
        val pendingM3ChangesSummary: String = "",
        val framePacingMode: String = "turbo_game",
        val audioLatencyMode: String = "ultra_low",
        val liveBitrateMbps: Double = 0.0,
        val livePacketLossPercent: Double = 0.0,
        val activePeerName: String = "",
        val activePeerMac: String = "",
        val vrrEnabled: Boolean = true,
        val kbdMouseMode: String = "composite_mouse_all_hid",
        val controllerMode: String = "auto",
        val p2pBand: String,
        val enableMice: Boolean,
        val preferBuiltInMdns: Boolean,
        val configuredDeviceName: String,
        val reportedDeviceName: String,
        val backendMode: String,
        val strategy: String,
        val error: String,
        val shellDaemonConnected: Boolean,
        val shellUid: Int,
        val daemonVersion: Int,
        val expectedDaemonVersion: Int,
        val daemonOutdated: Boolean,
        val staleApkOnDisk: Boolean,
        val wirelessAdbPort: Int,
        val pairingAdbPort: Int,
        val wirelessPairingRequired: Boolean,
        val adbWifiEnabled: Boolean = false,
        val wirelessAdbReachable: Boolean = false,
        val sleepRecoveryWarning: String = "",
        val adbTcpPort: Int,
        val isRooted: Boolean,
        val supportsWirelessDebugging: Boolean,
        val lowLatencyBoostActive: Boolean,
        val adbCommand: String,
        val appSdk: Int,
        val deviceModel: String
    )

    interface UiHostCallbacks {
        fun onStateSnapshot(snapshot: UiStateSnapshot) {}
        fun onLogEntry(entry: LogEntry) {}
        fun onNativeVideoSizeChanged(width: Int, height: Int) {}
        fun onNativeStatsChanged(fps: Int, codecName: String, sessionState: String) {}
        fun onLiveNetworkStats(bitrateMbps: Double, packetLossPercent: Double) {}
        fun onConnectionApprovalRequested(requestId: Int, deviceName: String, mac: String, ip: String) {}
        fun onAccessControlListsUpdated(allowedData: String, deniedData: String) {}
        fun onAudioStateChanged(enabled: Boolean) {}
        fun onRequestAndroidPermissions()
        fun onToast(message: String)
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    var uiHostCallbacks: UiHostCallbacks? = null

    @Volatile
    private var audioEnabled: Boolean = false

    @Volatile
    private var nativeSurface: Surface? = null

    @Volatile
    private var nativeFps: Int = 0

    @Volatile
    private var activeDecoderCodec: String = ""

    @Volatile
    private var negotiatedStreamProfile: String = "H.264 High"

    @Volatile
    private var liveBitrateMbps: Double = 0.0

    @Volatile
    private var livePacketLossPercent: Double = 0.0

    @Volatile
    private var currentVideoWidth: Int = 0

    @Volatile
    private var currentVideoHeight: Int = 0

    @Volatile
    private var lastWfdStatusJson: String = "{}"

    @Volatile
    private var sessionState: String = "IDLE" // IDLE | ADVERTISING | CONNECTING | STREAMING

    @Volatile
    private var activeSourceIp: String = ""

    @Volatile
    private var activePeerName: String = ""

    @Volatile
    private var activePeerMac: String = ""

    private data class PendingApproval(
        val trustId: String,
        val mac: String,
        val name: String,
        val ip: String,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var allowed: Boolean = false
    )

    private val approvalReqSeq = AtomicInteger(1)
    private val pendingApprovalsById = ConcurrentHashMap<Int, PendingApproval>()
    private val pendingApprovalsByKey = ConcurrentHashMap<String, PendingApproval>()

    private val sinkActive = AtomicBoolean(false)
    private val userStoppedSink = AtomicBoolean(false)
    private val isServiceDestroying = AtomicBoolean(false)
    private val loggedWaitForPerm = AtomicBoolean(false)
    private val logHistoryLock = Any()
    private val logSeq = AtomicLong(0L)
    private val recentLogs = ArrayDeque<LogEntry>(512)
    private val wfdOpMutex = Mutex()

    @Volatile
    private var pendingM3Restart: Boolean = false

    @Volatile
    private var pendingM3ChangesSummary: String = ""

    private data class SinkConfig(
        val deviceName: String = SinkPreferences.DEFAULT_DEVICE_NAME,
        val width: Int = 1920,
        val height: Int = 1200,
        val refreshHz: Int = 60,
        val streamPreset: String = "mid_balanced",
        val startWithInputEnabled: Boolean = false,
        val lowLatencyBaseline: Boolean = false,
        val videoCodecProfile: String = "hevc_wfd2",
        val rtcpFeedbackMode: String = "adaptive_rtcp",
        val framePacingMode: String = "turbo_game",
        val audioLatencyMode: String = "ultra_low",
        val preferredDecoder: String = "auto",
        val kbdMouseMode: String = "composite_mouse_all_hid",
        val controllerMode: String = "auto",
        val audioCodecPref: String = "aac",
        val p2pBand: String = "auto_5ghz",
        val createGroup: Boolean = false,
        val enableMice: Boolean = false,
        val preferBuiltInMdns: Boolean = false,
        val connectionAccessControlEnabled: Boolean = false,
        val allowedPeersData: String = "",
        val deniedPeersData: String = ""
    )

    @Volatile
    private var lastSinkConfig = SinkConfig()

    @Volatile
    private var lastWfdEnableMs: Long = 0L

    @Volatile
    private var lastEnabledUid: Int = -1

    @Volatile
    private var lastEnabledDaemonTag: String = ""

    @Volatile
    private var appP2pReceiverRegistered: Boolean = false

    @Volatile
    private var lastAppPeersKey: String = ""

    @Volatile
    private var lastAppGroupFormed: Boolean? = null

    @Volatile
    private var sawConnectingInApp: Boolean = false

    @Volatile
    private var lastAppDiscoveryState: Int = -1

    private val p2pGroupEpoch = AtomicLong(0L)
    @Volatile
    private var p2pWatchdogJob: Job? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private lateinit var shizukuBridge: ShizukuBridgeManager
    private lateinit var uibcClient: UibcClient
    private lateinit var demuxer: RtpMpegTsDemuxer
    private lateinit var rtspEngine: RtspSessionEngine
    private lateinit var miceServer: MiceServer
    private lateinit var nativeDecoder: NativeSurfaceDecoder

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        val initPrefs = SinkPreferences(this).load()
        io.github.panictitan.miracast.ui.AppStrings.applyLanguage(initPrefs.appLanguage, this)
        createNotificationChannel()
        startForegroundCompat()
        pushLog(
            "INFO",
            "Native Miracast Sink service ready (v${BuildConfig.VERSION_NAME}, daemonTarget=v${StandaloneShellEntry.DAEMON_CODE_VERSION})"
        )

        audioEnabled = if (initPrefs.persistSoundEnabled) initPrefs.savedAudioEnabled else false
        uibcClient = UibcClient { level, msg -> pushLog(level, msg) }.apply {
            setKbdMouseMode(initPrefs.kbdMouseMode)
            setControllerMode(initPrefs.controllerMode)
            setStartWithInputEnabled(initPrefs.startWithInputEnabled)
        }
        nativeDecoder = NativeSurfaceDecoder(
            onLog = { level, msg -> pushLog(level, msg) },
            onVideoSizeChanged = { w, h ->
                currentVideoWidth = w
                currentVideoHeight = h
                uibcClient.setVideoDimensions(w, h)
                uiHostCallbacks?.onNativeVideoSizeChanged(w, h)
                pushStateSnapshot()
            },
            onFpsUpdated = { fps ->
                nativeFps = fps
                uiHostCallbacks?.onNativeStatsChanged(fps, activeDecoderCodec, sessionState)
            },
            onCodecSelected = { name ->
                activeDecoderCodec = name
                uiHostCallbacks?.onNativeStatsChanged(nativeFps, name, sessionState)
                pushStateSnapshot()
            },
            onNeedIdr = {
                rtspEngine.sendIdrRequest()
            }
        )
        nativeDecoder.setPreferredDecoder(initPrefs.preferredDecoder)
        nativeDecoder.setFramePacingMode(initPrefs.framePacingMode)
        nativeDecoder.setAudioLatencyMode(initPrefs.audioLatencyMode)
        nativeDecoder.setAudioEnabled(audioEnabled)

        demuxer = RtpMpegTsDemuxer(RTP_PORT, object : RtpMpegTsDemuxer.StreamListener {
            override fun onVideoAccessUnit(annexBData: ByteArray, ptsUs: Long, isKeyframe: Boolean) {
                nativeDecoder.submitVideo(annexBData, ptsUs, isKeyframe)
            }

            override fun onAudioFrame(
                codec: RtpMpegTsDemuxer.AudioCodec,
                data: ByteArray,
                sampleRate: Int,
                channels: Int,
                ptsUs: Long
            ) {
                if (!audioEnabled) return
                if (codec == RtpMpegTsDemuxer.AudioCodec.PCM_S16LE) {
                    nativeDecoder.submitPcmAudio(data, sampleRate, channels)
                } else {
                    nativeDecoder.submitAacAudio(data, sampleRate, channels, ptsUs)
                }
            }

            override fun onPacketLossDetected(lostDelta: Int) {
                pushLog("WARN", "RTP gap detected ($lostDelta pkts lost) -> sending wfd_idr_request")
                rtspEngine.sendIdrRequest()
            }

            override fun onStreamBitrateMeasured(mbps: Double, elapsedSinceStartMs: Long) {
                rtspEngine.onMeasuredBitrate(mbps, elapsedSinceStartMs)
            }

            override fun onLiveNetworkStats(mbps: Double, packetLossPercent: Double) {
                liveBitrateMbps = mbps
                livePacketLossPercent = packetLossPercent
                uiHostCallbacks?.onLiveNetworkStats(mbps, packetLossPercent)
            }

            override fun onLog(level: String, message: String) {
                pushLog(level, message)
            }
        }).apply {
            packetLossRecoveryMode = initPrefs.packetLossRecoveryMode
            rtcpFeedbackEnabled = (initPrefs.rtcpFeedbackMode == "adaptive_rtcp")
            ultraLowLatencyFlush = (initPrefs.framePacingMode == "turbo_game")
            restrictToP2pWhenNoSource = !initPrefs.enableMice
        }

        rtspEngine = RtspSessionEngine(RTSP_PORT, RTP_PORT, object : RtspSessionEngine.SessionCallbacks {
            override fun onLog(level: String, message: String) = pushLog(level, message)

            override fun onBeforeAcceptSession(sourceIp: String, direction: String): Boolean {
                val (mac, name) = resolvePeerMetaForAccess(sourceIp)
                val allowed = evaluateOrPromptPeerAccess(mac, name, sourceIp)
                if (!allowed) {
                    serviceScope.launch {
                        if (sessionState == "CONNECTING" && activeSourceIp.isBlank()) {
                            sessionState = if (sinkActive.get()) "ADVERTISING" else "IDLE"
                            pushStateSnapshot()
                        }
                    }
                }
                return allowed
            }

            override fun onSessionConnected(sourceIp: String) {
                demuxer.resetSessionState()
                demuxer.setAllowedSourceIp(sourceIp)
                activeSourceIp = sourceIp
                sessionState = "CONNECTING"
                pendingM3Restart = false
                pendingM3ChangesSummary = ""
                nativeFps = 0
                liveBitrateMbps = 0.0
                livePacketLossPercent = 0.0
                rememberConnectedPc(sourceIp, RTSP_PORT, "")
                currentVideoWidth = 0
                currentVideoHeight = 0
                negotiatedStreamProfile = "H.264 High"
                nativeDecoder.setVideoMimeType(android.media.MediaFormat.MIMETYPE_VIDEO_AVC)
                nativeDecoder.resetSession()
                uiHostCallbacks?.onNativeStatsChanged(0, activeDecoderCodec, sessionState)
                pushStateSnapshot()
            }

            override fun onVideoCodecNegotiated(isHevc: Boolean, rawFormatLine: String) {
                val mime = if (isHevc) {
                    android.media.MediaFormat.MIMETYPE_VIDEO_HEVC
                } else {
                    android.media.MediaFormat.MIMETYPE_VIDEO_AVC
                }
                val tokens = rawFormatLine.trim().split(Regex("\\s+"))
                negotiatedStreamProfile = when {
                    isHevc -> "HEVC"
                    tokens.getOrNull(2) == "01" -> "H.264 CBP"
                    else -> "H.264 High"
                }
                nativeDecoder.setVideoMimeType(mime)
                pushStateSnapshot()
            }

            override fun onStreamFormatUpdated() {
                demuxer.onStreamFormatChanged()
            }

            override fun onUibcCapabilitiesReady(sourceIp: String, caps: RtspSessionEngine.UibcCapabilities) {
                uibcClient.setStartWithInputEnabled(rtspEngine.config.startWithInputEnabled)
                uibcClient.setVideoDimensions(currentVideoWidth(), currentVideoHeight())
                uibcClient.connect(sourceIp, caps)
                pushStateSnapshot()
            }

            override fun onUibcReady(sourceIp: String, uibcPort: Int, hasHidc: Boolean, hasGeneric: Boolean) {
                uibcClient.setStartWithInputEnabled(rtspEngine.config.startWithInputEnabled)
                uibcClient.setVideoDimensions(currentVideoWidth(), currentVideoHeight())
                uibcClient.connect(sourceIp, uibcPort, preferHidc = hasHidc || !hasGeneric)
                pushStateSnapshot()
            }

            override fun onUibcSettingChanged(enabled: Boolean) {
                if (enabled) {
                    uibcClient.onUibcSettingEnabled()
                } else {
                    uibcClient.onUibcSettingDisabled()
                }
                pushStateSnapshot()
            }

            override fun onStreamingStarted(sourceIp: String, sourceRtpPort: Int, sessionId: String) {
                onStreamingStartedWithRtcp(
                    sourceIp = sourceIp,
                    sourceRtpPort = sourceRtpPort,
                    sourceRtcpPort = if (sourceRtpPort > 0) sourceRtpPort + 1 else 0,
                    sessionId = sessionId
                )
            }

            override fun onStreamingStartedWithRtcp(
                sourceIp: String,
                sourceRtpPort: Int,
                sourceRtcpPort: Int,
                sessionId: String
            ) {
                sessionState = "STREAMING"
                uibcClient.setVideoDimensions(currentVideoWidth(), currentVideoHeight())
                demuxer.resetSessionState()
                demuxer.setAllowedSourceIp(sourceIp)
                val rtcpEnabled = (rtspEngine.config.rtcpFeedbackMode == "adaptive_rtcp")
                demuxer.rtcpFeedbackEnabled = rtcpEnabled
                val rtcpTarget = if (sourceRtcpPort > 0) {
                    sourceRtcpPort
                } else if (sourceRtpPort > 0) {
                    sourceRtpPort + 1
                } else {
                    0
                }
                demuxer.setSourceRtcpEndpoint(sourceIp, rtcpTarget, sourceRtpPort)
                uiHostCallbacks?.onNativeStatsChanged(nativeFps, activeDecoderCodec, sessionState)
                pushStateSnapshot()
                serviceScope.launch {
                    val updated = shizukuBridge.setLowLatencyBoost(true)
                    if (updated.isNotBlank() && updated != "{}") {
                        lastWfdStatusJson = updated
                        pushStateSnapshot()
                    }
                }
            }

            override fun onSessionEnded(reason: String) {
                pushLog("INFO", "Miracast session ended: $reason")
                demuxer.setAllowedSourceIp("")
                demuxer.resetSessionState()
                uibcClient.disconnect()
                activeSourceIp = ""
                activePeerName = ""
                activePeerMac = ""
                nativeFps = 0
                liveBitrateMbps = 0.0
                livePacketLossPercent = 0.0
                currentVideoWidth = 0
                currentVideoHeight = 0
                nativeDecoder.resetSession()
                sessionState = if (sinkActive.get()) "ADVERTISING" else "IDLE"
                uiHostCallbacks?.onNativeStatsChanged(0, activeDecoderCodec, sessionState)
                pushStateSnapshot()
                serviceScope.launch {
                    val updated = shizukuBridge.setLowLatencyBoost(false)
                    if (updated.isNotBlank() && updated != "{}") {
                        lastWfdStatusJson = updated
                        pushStateSnapshot()
                    }
                    if (sinkActive.get() && !userStoppedSink.get() && !isServiceDestroying.get() &&
                        !reason.equals("Engine stopped", ignoreCase = true)
                    ) {
                        delay(450L)
                        if (!sinkActive.get() || userStoppedSink.get() || isServiceDestroying.get() ||
                            sessionState != "ADVERTISING" || activeSourceIp.isNotBlank()
                        ) {
                            return@launch
                        }
                        val cfg = lastSinkConfig
                        pushLog("INFO", "Auto-restarting receiver after disconnect; ready for Windows Win + K")
                        demuxer.start()
                        rtspEngine.startServer()
                        if (cfg.enableMice) {
                            miceServer.start(cfg.deviceName, preferBuiltInMdns = cfg.preferBuiltInMdns)
                        } else {
                            miceServer.stop()
                        }
                        wfdOpMutex.withLock {
                            if (!sinkActive.get() || userStoppedSink.get() || isServiceDestroying.get() ||
                                sessionState != "ADVERTISING" || activeSourceIp.isNotBlank()
                            ) {
                                return@withLock
                            }
                            lastWfdEnableMs = android.os.SystemClock.elapsedRealtime()
                            val status = shizukuBridge.probeAndEnableWfd(
                                deviceName = cfg.deviceName,
                                ctrlPort = RTSP_PORT,
                                maxThroughputMbps = 300,
                                createGroup = cfg.createGroup,
                                p2pBand = cfg.p2pBand,
                                preservePersistentGroups = cfg.startWithInputEnabled
                            )
                            val statusObj = runCatching { JSONObject(status) }.getOrNull()
                            lastEnabledUid = statusObj?.optInt("uid", -1) ?: -1
                            lastEnabledDaemonTag = statusObj?.optString("daemonBuildTag", "").orEmpty()
                            lastWfdStatusJson = status
                            pushStateSnapshot()
                        }
                    }
                }
            }
        })

        shizukuBridge = ShizukuBridgeManager(this, object : ShizukuBridgeManager.BridgeCallbacks {
            override fun onLog(level: String, message: String) = pushLog(level, message)

            override fun onBridgeStatusChanged(statusJson: String) {
                lastWfdStatusJson = statusJson
                val obj = runCatching { JSONObject(statusJson) }.getOrNull()
                val daemonConnected = obj?.optBoolean("shellDaemonConnected", false) == true
                val daemonOutdated = obj?.optBoolean("daemonOutdated", false) == true
                val staleApkOnDisk = obj?.optBoolean("staleApkOnDisk", false) == true
                if ((!daemonConnected || (daemonOutdated && !staleApkOnDisk)) && (lastEnabledUid == 0 || lastEnabledUid == 2000)) {
                    lastEnabledUid = -1
                    lastEnabledDaemonTag = ""
                }
                pushStateSnapshot()
            }

            override fun onPrivilegedShellReady(
                uid: Int,
                mode: ShizukuBridgeManager.BackendMode,
                daemonBuildTag: String
            ) {
                val tagChanged = daemonBuildTag.isNotEmpty() && lastEnabledDaemonTag != daemonBuildTag
                if (sinkActive.get() && (uid == 0 || uid == 2000) && (lastEnabledUid != uid || tagChanged)) {
                    val cfg = lastSinkConfig
                    pushLog("INFO", "Privileged shell ready (uid=$uid, $mode); re-applying WFD Sink beacon for '${cfg.deviceName}'")
                    serviceScope.launch {
                        wfdOpMutex.withLock {
                            if (!sinkActive.get() || (lastEnabledUid == uid && !tagChanged)) return@withLock
                            val status = shizukuBridge.probeAndEnableWfd(
                                deviceName = cfg.deviceName,
                                ctrlPort = RTSP_PORT,
                                maxThroughputMbps = 300,
                                createGroup = cfg.createGroup,
                                p2pBand = cfg.p2pBand,
                                preservePersistentGroups = cfg.startWithInputEnabled
                            )
                            val statusObj = runCatching { JSONObject(status) }.getOrNull()
                            lastEnabledUid = statusObj?.optInt("uid", uid) ?: uid
                            lastEnabledDaemonTag = statusObj?.optString("daemonBuildTag", daemonBuildTag).orEmpty().ifEmpty { daemonBuildTag }
                            lastWfdStatusJson = status
                            pushStateSnapshot()
                        }
                        if (sinkActive.get() && cfg.enableMice) {
                            miceServer.refreshAnnouncement(cfg.deviceName)
                        }
                    }
                }
            }

            override fun onPeerConnected(
                peerIp: String,
                peerMac: String,
                deviceName: String,
                controlPort: Int,
                isGroupOwner: Boolean
            ) {
                if (deviceName.isNotBlank()) activePeerName = deviceName
                if (peerMac.isNotBlank()) activePeerMac = peerMac
                if (sinkActive.get() && sessionState == "ADVERTISING") {
                    sessionState = "CONNECTING"
                }
                if (peerIp.isNotBlank() && sinkActive.get() && activeSourceIp.isBlank()) {
                    serviceScope.launch {
                        if (!evaluateOrPromptPeerAccess(peerMac, deviceName, peerIp)) {
                            if (sessionState == "CONNECTING" && activeSourceIp.isBlank()) {
                                sessionState = if (sinkActive.get()) "ADVERTISING" else "IDLE"
                                pushStateSnapshot()
                            }
                            return@launch
                        }
                        if (sinkActive.get() && activeSourceIp.isBlank()) {
                            rtspEngine.connectToSource(peerIp, controlPort, delayMs = 500L)
                        }
                    }
                }
                pushStateSnapshot()
            }
        })
        rtspEngine.allowLanInbound = initPrefs.enableMice
        shizukuBridge.init()

        miceServer = MiceServer(this, MICE_PORT, object : MiceServer.MiceCallbacks {
            override fun onLog(level: String, message: String) = pushLog(level, message)

            override fun onSourceReady(sourceIp: String, rtspPort: Int, friendlyName: String) {
                pushLog("INFO", "MS-MICE source '$friendlyName' ($sourceIp) ready on RTSP :$rtspPort")
                if (friendlyName.isNotBlank()) activePeerName = friendlyName
                serviceScope.launch {
                    if (!evaluateOrPromptPeerAccess("", friendlyName, sourceIp)) {
                        return@launch
                    }
                    rememberConnectedPc(sourceIp, rtspPort, friendlyName)
                    if (!sinkActive.get()) {
                        demuxer.start()
                        rtspEngine.startServer()
                    }
                    rtspEngine.allowDirectIp(sourceIp)
                    demuxer.setAllowedSourceIp(sourceIp)
                    rtspEngine.connectToSource(sourceIp, rtspPort, delayMs = 0L)
                }
            }

            override fun onStopProjection(sourceIp: String) {
                rtspEngine.closeActiveSession("Stopped via MS-MICE")
            }
        })

        registerAppP2pMonitor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        stopServerIfIdle("App task removed while not connected")
    }

    override fun onDestroy() {
        isServiceDestroying.set(true)
        if (activeInstance === this) activeInstance = null
        val wasActive = sinkActive.get() || activeSourceIp.isNotBlank() || sessionState == "STREAMING"
        unregisterAppP2pMonitor()
        stopMiracastSink(asyncDisableWfd = false, byUser = false)
        shizukuBridge.shutdown(disableWfdFirst = wasActive)
        nativeDecoder.stop()
        serviceScope.cancel()
        releaseLocks()
        super.onDestroy()
    }

    fun isSinkActive(): Boolean = sinkActive.get()

    fun isSessionConnectedOrStreaming(): Boolean =
        sessionState == "STREAMING" || sessionState == "CONNECTING" || activeSourceIp.isNotBlank()

    fun stopServerIfIdle(reason: String = "App closed or backgrounded while not connected"): Boolean {
        if (isSessionConnectedOrStreaming()) return false
        pushLog("INFO", "$reason; stopping Miracast server")
        stopMiracastSink(asyncDisableWfd = true, byUser = false)
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        stopSelf()
        return true
    }

    fun getCurrentSessionState(): String = sessionState

    fun autoStartIfPermitted(hasWifiPerm: Boolean, width: Int = 1920, height: Int = 1200) {
        if (sinkActive.get() || userStoppedSink.get()) return
        if (!hasWifiPerm) {
            if (loggedWaitForPerm.compareAndSet(false, true)) {
                pushLog("WARN", "Grant Nearby Wi-Fi / Location permission so Windows (Win+K) can discover this tablet")
            }
            return
        }
        val saved = SinkPreferences(this).load()
        val (targetW, targetH) = saved.resolveTargetResolution(width, height)
        val targetHz = saved.resolveTargetRefreshHz()
        startMiracastSink(
            deviceName = saved.deviceName,
            width = targetW,
            height = targetH,
            refreshHz = targetHz,
            streamPreset = saved.streamPreset,
            lowLatencyBaseline = saved.lowLatencyBaseline,
            videoCodecProfile = saved.videoCodecProfile,
            framePacingMode = saved.framePacingMode,
            audioLatencyMode = saved.audioLatencyMode,
            kbdMouseMode = saved.kbdMouseMode,
            controllerMode = saved.controllerMode,
            audioCodecPref = saved.audioCodecPref,
            p2pBand = saved.p2pBand,
            createGroup = saved.createGroup,
            enableMice = saved.enableMice,
            preferBuiltInMdns = saved.preferBuiltInMdns,
            customPrefs = saved
        )
    }

    fun currentEdidWidth(): Int = rtspEngine.config.edidWidth

    fun currentEdidHeight(): Int = rtspEngine.config.edidHeight

    fun currentVideoWidth(): Int = if (currentVideoWidth > 16) currentVideoWidth else currentEdidWidth()

    fun currentVideoHeight(): Int = if (currentVideoHeight > 16) currentVideoHeight else currentEdidHeight()

    fun isAudioEnabled(): Boolean = audioEnabled

    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        nativeDecoder.setAudioEnabled(enabled)
        val prefsStore = SinkPreferences(this)
        val cur = prefsStore.load()
        if (cur.persistSoundEnabled && cur.savedAudioEnabled != enabled) {
            prefsStore.save(cur.copy(savedAudioEnabled = enabled))
        }
        uiHostCallbacks?.onAudioStateChanged(enabled)
        pushStateSnapshot()
    }

    fun setAudioLatencyModeLive(mode: String) {
        val norm = if (mode.equals("safe", ignoreCase = true)) "safe" else "ultra_low"
        nativeDecoder.setAudioLatencyMode(norm)
        lastSinkConfig = lastSinkConfig.copy(audioLatencyMode = norm)
        pushLog("INFO", "Audio buffer mode switched live: $norm")
        pushStateSnapshot()
    }

    fun requestIdr() {
        rtspEngine.sendIdrRequest()
    }

    fun enableUibcInputIfPaused(triggerReason: String): Boolean {
        if (!uibcClient.isConnected || uibcClient.inputEnabledBySource) return false
        pushLog("INFO", "Enabling UIBC input ($triggerReason) because startup paused input")
        uibcClient.onUibcSettingEnabled()
        serviceScope.launch(Dispatchers.IO) {
            rtspEngine.sendUibcSetting(enabled = true, quiet = false)
        }
        pushStateSnapshot()
        return true
    }

    fun resendUibcHidDescriptors(reason: String = "Manual UI trigger") {
        if (sessionState == "STREAMING" || sessionState == "CONNECTING") {
            serviceScope.launch(Dispatchers.IO) {
                rtspEngine.sendUibcSetting(enabled = true, quiet = false)
            }
        }
        uibcClient.resendHidDescriptors(reason)
        pushStateSnapshot()
    }

    fun releaseMouseHoverBridge() {
        uibcClient.releaseStylusMouseHover()
    }

    /**
     * Triggers an immediate stream renegotiation on the active RTSP session (`SET_PARAMETER` + `PAUSE`/`PLAY`,
     * and if `forceFullReconnect == true` or `renegotiateMode == "auto_pause_reconnect"`, a fast RTSP TCP
     * re-handshake over the existing Wi-Fi Direct / MICE connection).
     */
    fun renegotiateActiveStream(forceFullReconnect: Boolean = false) {
        if (sessionState == "STREAMING" || sessionState == "CONNECTING") {
            if (forceFullReconnect) {
                val reconnected = rtspEngine.renegotiateRtspSession()
                if (reconnected) {
                    uiHostCallbacks?.onToast("Renegotiating RTSP session with new stream preset...")
                }
            } else {
                rtspEngine.sendLiveCodecRenegotiation(forcePausePlay = true)
                uiHostCallbacks?.onToast("Sent live RTSP parameter renegotiation + keyframe request")
            }
        } else {
            pushLog("INFO", "Stream preset '${rtspEngine.config.streamPreset}' ready for next connection")
            uiHostCallbacks?.onToast("Preset saved; applies on next connection")
        }
        pushStateSnapshot()
    }

    fun applyLiveStreamTuning(
        prefs: SinkPreferences.Snapshot,
        physWidth: Int = 0,
        physHeight: Int = 0,
        isPortrait: Boolean = false
    ) {
        val prevRtspCfg = rtspEngine.config
        val prevCfg = lastSinkConfig
        nativeDecoder.setPreferredDecoder(prefs.preferredDecoder)
        nativeDecoder.setFramePacingMode(prefs.framePacingMode)
        nativeDecoder.setAudioLatencyMode(prefs.audioLatencyMode)
        uibcClient.setKbdMouseMode(prefs.kbdMouseMode)
        uibcClient.setControllerMode(prefs.controllerMode)
        uibcClient.setStartWithInputEnabled(prefs.startWithInputEnabled)

        val cleanName = prefs.deviceName.ifBlank { SinkPreferences.resolveDefaultDeviceName(this) }
        val baseW = if (physWidth > 0) physWidth else rtspEngine.config.edidWidth
        val baseH = if (physHeight > 0) physHeight else rtspEngine.config.edidHeight
        val (targetW, targetH) = prefs.resolveTargetResolution(baseW, baseH, isPortrait = isPortrait)
        val targetHz = prefs.resolveTargetRefreshHz()
        val cleanAudio = prefs.audioCodecPref.lowercase(Locale.US).let {
            if (it == "lpcm" || it == "aac") it else "auto"
        }
        val cleanBand = prefs.p2pBand.trim().lowercase(Locale.US).let {
            if (it == "5ghz_ch36" || it == "24ghz_ch6") it else "auto_5ghz"
        }

        demuxer.packetLossRecoveryMode = prefs.packetLossRecoveryMode
        demuxer.rtcpFeedbackEnabled = (prefs.rtcpFeedbackMode == "adaptive_rtcp")
        demuxer.ultraLowLatencyFlush = (prefs.framePacingMode == "turbo_game")
        demuxer.restrictToP2pWhenNoSource = !prefs.enableMice
        rtspEngine.allowLanInbound = prefs.enableMice

        val newRtspCfg = rtspEngine.config.copy(
            deviceName = cleanName,
            edidWidth = targetW,
            edidHeight = targetH,
            edidRefreshHz = targetHz,
            vrrEnabled = prefs.vrrEnabled,
            packetLossRecoveryMode = prefs.packetLossRecoveryMode,
            lowLatencyBaselineOnly = prefs.lowLatencyBaseline || prefs.videoCodecProfile == "h264_cbp_fast",
            videoCodecProfile = prefs.videoCodecProfile,
            audioCodecPref = cleanAudio,
            kbdMouseMode = prefs.kbdMouseMode,
            controllerMode = prefs.controllerMode,
            streamPreset = prefs.streamPreset,
            startWithInputEnabled = prefs.startWithInputEnabled,
            strictSingleOptionMode = prefs.strictSingleOptionMode,
            rtcpFeedbackMode = prefs.rtcpFeedbackMode,
            customCodecMask = prefs.customCodecMask,
            customLevelHex = prefs.customLevelHex,
            customMsLatencyMode = prefs.customMsLatencyMode,
            customMaxBitrateMbps = prefs.customMaxBitrateMbps,
            customWfdLatencyHex = prefs.customWfdLatencyHex,
            customSliceEncoding = prefs.customSliceEncoding,
            customVfrFpsCtl = prefs.customVfrFpsCtl,
            customFormatChange = prefs.customFormatChange,
            customTransportMode = prefs.customTransportMode,
            customIdrKeepAliveMs = prefs.idrKeepAliveMs,
            renegotiateMode = prefs.renegotiateMode
        )
        rtspEngine.config = newRtspCfg
        lastSinkConfig = lastSinkConfig.copy(
            deviceName = cleanName,
            width = targetW,
            height = targetH,
            refreshHz = targetHz,
            streamPreset = prefs.streamPreset,
            startWithInputEnabled = prefs.startWithInputEnabled,
            lowLatencyBaseline = prefs.lowLatencyBaseline,
            videoCodecProfile = prefs.videoCodecProfile,
            rtcpFeedbackMode = prefs.rtcpFeedbackMode,
            framePacingMode = prefs.framePacingMode,
            audioLatencyMode = prefs.audioLatencyMode,
            preferredDecoder = prefs.preferredDecoder,
            kbdMouseMode = prefs.kbdMouseMode,
            controllerMode = prefs.controllerMode,
            audioCodecPref = cleanAudio,
            p2pBand = cleanBand,
            createGroup = prefs.createGroup,
            enableMice = prefs.enableMice,
            preferBuiltInMdns = prefs.preferBuiltInMdns,
            connectionAccessControlEnabled = prefs.connectionAccessControlEnabled,
            allowedPeersData = prefs.allowedPeersData,
            deniedPeersData = prefs.deniedPeersData
        )

        // Parameters that Windows only negotiates during RTSP M3/M4 / initial connect
        val changedM3Labels = ArrayList<String>(8)
        if (prevRtspCfg.streamPreset != newRtspCfg.streamPreset) {
            changedM3Labels.add("Preset=${newRtspCfg.streamPreset}")
        }
        if (prevRtspCfg.edidWidth != newRtspCfg.edidWidth || prevRtspCfg.edidHeight != newRtspCfg.edidHeight) {
            changedM3Labels.add("Res=${targetW}x${targetH}")
        }
        if (prevRtspCfg.edidRefreshHz != newRtspCfg.edidRefreshHz) changedM3Labels.add("Hz=$targetHz")
        if (prevRtspCfg.vrrEnabled != newRtspCfg.vrrEnabled) changedM3Labels.add("VRR=${newRtspCfg.vrrEnabled}")
        if (prevRtspCfg.strictSingleOptionMode != newRtspCfg.strictSingleOptionMode) {
            changedM3Labels.add("Lock=${newRtspCfg.strictSingleOptionMode}")
        }
        if (prevRtspCfg.videoCodecProfile != newRtspCfg.videoCodecProfile ||
            prevRtspCfg.customCodecMask != newRtspCfg.customCodecMask ||
            prevRtspCfg.customLevelHex != newRtspCfg.customLevelHex
        ) {
            changedM3Labels.add("Codec=${newRtspCfg.customCodecMask}")
        }
        if (prevRtspCfg.customMsLatencyMode != newRtspCfg.customMsLatencyMode ||
            prevRtspCfg.customWfdLatencyHex != newRtspCfg.customWfdLatencyHex
        ) {
            changedM3Labels.add("Latency=${newRtspCfg.customMsLatencyMode}/0x${newRtspCfg.customWfdLatencyHex}")
        }
        if (prevRtspCfg.customMaxBitrateMbps != newRtspCfg.customMaxBitrateMbps) {
            changedM3Labels.add("Bitrate=${newRtspCfg.customMaxBitrateMbps}M")
        }
        if (prevRtspCfg.customSliceEncoding != newRtspCfg.customSliceEncoding ||
            prevRtspCfg.customVfrFpsCtl != newRtspCfg.customVfrFpsCtl ||
            prevRtspCfg.customFormatChange != newRtspCfg.customFormatChange
        ) {
            changedM3Labels.add("Slice/VFR")
        }
        if (prevRtspCfg.rtcpFeedbackMode != newRtspCfg.rtcpFeedbackMode) changedM3Labels.add("RTCP=${newRtspCfg.rtcpFeedbackMode}")
        if (prevRtspCfg.audioCodecPref != newRtspCfg.audioCodecPref) changedM3Labels.add("Audio=${newRtspCfg.audioCodecPref}")
        if (prevRtspCfg.customTransportMode != newRtspCfg.customTransportMode) changedM3Labels.add("Transport=${newRtspCfg.customTransportMode}")
        fun uibcM3CapabilityGroup(mode: String): String = when (mode.lowercase(Locale.US)) {
            "composite_mouse_all_hid", "composite_mouse_wda_hid" -> "composite_mouse_01"
            else -> mode.lowercase(Locale.US)
        }
        if (uibcM3CapabilityGroup(prevRtspCfg.kbdMouseMode) != uibcM3CapabilityGroup(newRtspCfg.kbdMouseMode)) {
            changedM3Labels.add("UIBC=${newRtspCfg.kbdMouseMode}")
        }

        val startWithInputChanged = (prevRtspCfg.startWithInputEnabled != newRtspCfg.startWithInputEnabled)
        val fullRehandshakeNeeded = changedM3Labels.isNotEmpty()

        if (fullRehandshakeNeeded ||
            startWithInputChanged ||
            prevRtspCfg.packetLossRecoveryMode != newRtspCfg.packetLossRecoveryMode ||
            prevRtspCfg.customIdrKeepAliveMs != newRtspCfg.customIdrKeepAliveMs ||
            prevCfg.preferredDecoder != prefs.preferredDecoder ||
            prevCfg.framePacingMode != prefs.framePacingMode ||
            prevCfg.audioLatencyMode != prefs.audioLatencyMode
        ) {
            pushLog(
                "INFO",
                "Stream tuning updated: preset=${prefs.streamPreset}, startInput=${prefs.startWithInputEnabled}, lock=${prefs.strictSingleOptionMode}, rtcp=${prefs.rtcpFeedbackMode}, res=${targetW}x${targetH}@${targetHz}Hz(vrr=${prefs.vrrEnabled}), decoder=${prefs.preferredDecoder}, pacing=${prefs.framePacingMode}, idrMs=${prefs.idrKeepAliveMs}, lossRecovery=${prefs.packetLossRecoveryMode}, codec=${prefs.customCodecMask}, msLatency=${prefs.customMsLatencyMode}, maxBitrate=${prefs.customMaxBitrateMbps}Mbps, audio=${prefs.audioCodecPref}/${prefs.audioLatencyMode}(maxAudio=${prefs.maxAudioQuality})"
            )
        }
        if (sinkActive.get() && startWithInputChanged) {
            serviceScope.launch {
                shizukuBridge.setPreservePersistentP2pGroup(prefs.startWithInputEnabled)
            }
        }
        if (sinkActive.get() && (prevCfg.enableMice != prefs.enableMice || prevCfg.preferBuiltInMdns != prefs.preferBuiltInMdns)) {
            if (prefs.enableMice) {
                miceServer.start(cleanName, preferBuiltInMdns = prefs.preferBuiltInMdns)
            } else {
                miceServer.stop()
            }
        }
        if (sinkActive.get() && sessionState == "ADVERTISING") {
            val beaconChanged = prevCfg.deviceName != cleanName ||
                prevCfg.p2pBand != cleanBand ||
                prevCfg.createGroup != prefs.createGroup ||
                prevRtspCfg.streamPreset != newRtspCfg.streamPreset ||
                startWithInputChanged ||
                prevRtspCfg.strictSingleOptionMode != newRtspCfg.strictSingleOptionMode ||
                prevRtspCfg.vrrEnabled != newRtspCfg.vrrEnabled ||
                prevRtspCfg.edidWidth != newRtspCfg.edidWidth ||
                prevRtspCfg.edidHeight != newRtspCfg.edidHeight ||
                prevRtspCfg.edidRefreshHz != newRtspCfg.edidRefreshHz
            if (prevCfg.deviceName != cleanName && prefs.enableMice) {
                miceServer.start(cleanName, preferBuiltInMdns = prefs.preferBuiltInMdns)
            }
            if (beaconChanged) {
                serviceScope.launch {
                    wfdOpMutex.withLock {
                        if (!sinkActive.get() || sessionState != "ADVERTISING") return@withLock
                        lastWfdEnableMs = android.os.SystemClock.elapsedRealtime()
                        val status = shizukuBridge.probeAndEnableWfd(
                            deviceName = cleanName,
                            ctrlPort = RTSP_PORT,
                            maxThroughputMbps = 300,
                            createGroup = prefs.createGroup,
                            p2pBand = cleanBand,
                            preservePersistentGroups = prefs.startWithInputEnabled
                        )
                        lastWfdStatusJson = status
                        pushStateSnapshot()
                    }
                }
            }
        } else if (sessionState == "STREAMING" || sessionState == "CONNECTING") {
            if (startWithInputChanged) {
                serviceScope.launch(Dispatchers.IO) {
                    rtspEngine.sendUibcSetting(enabled = newRtspCfg.startWithInputEnabled, quiet = false)
                }
                if (newRtspCfg.startWithInputEnabled) {
                    uibcClient.onUibcSettingEnabled()
                } else {
                    uibcClient.onUibcSettingDisabled()
                }
            }
            // Never auto-drop or restart active RTSP / P2P sockets when M3/EDID capabilities change mid-stream:
            // save config in memory & preferences, flag pendingM3Restart, and let the user disconnect in Windows first.
            if (fullRehandshakeNeeded) {
                pendingM3Restart = true
                val combined = (pendingM3ChangesSummary.split(", ").filter { it.isNotBlank() } + changedM3Labels)
                    .distinct()
                    .joinToString(", ")
                pendingM3ChangesSummary = combined
                pushLog(
                    "INFO",
                    "Saved M3/EDID changes ($combined) in memory & preferences. Disconnect from Windows (Win + K -> Disconnect) and reconnect to apply."
                )
            }
        }
        pushStateSnapshot()
    }

    fun dispatchStylusInput(flags: Int, x: Int, y: Int, pressure: Int, tiltX: Int, tiltY: Int, scanTime100Us: Int) {
        uibcClient.sendStylusReport(flags, x, y, pressure, tiltX, tiltY, scanTime100Us)
    }

    fun dispatchMultiTouchInput(points: List<UibcClient.TouchPoint>, scanTime100Us: Int) {
        uibcClient.sendMultiTouchReport(points, scanTime100Us)
    }

    fun dispatchMouseInput(buttons: Int, dx: Int, dy: Int, vWheel: Int, hWheel: Int) {
        uibcClient.sendMouseReport(buttons, dx, dy, vWheel, hWheel)
    }

    fun dispatchMouseCursorNorm(normX: Int, normY: Int) {
        uibcClient.updateGenericCursorPosition(normX, normY)
    }

    fun dispatchKeyboardInput(
        modifiersMask: Int,
        hidUsageId: Int,
        pressed: Boolean,
        genericKeyCode: Int = 0
    ) {
        uibcClient.sendKeyboardHidReport(modifiersMask, hidUsageId, pressed, genericKeyCode)
    }

    fun dispatchGamepadButton(buttonBit: Int, emulatedHidUsage: Int, pressed: Boolean): Boolean {
        return uibcClient.sendGamepadButton(buttonBit, emulatedHidUsage, pressed)
    }

    fun dispatchGamepadAxes(
        lx: Float,
        ly: Float,
        rx: Float,
        ry: Float,
        lt: Float,
        rt: Float,
        hatX: Float,
        hatY: Float
    ): Boolean {
        return uibcClient.sendGamepadAxes(lx, ly, rx, ry, lt, rt, hatX, hatY)
    }

    fun isUibcHidcRemoteControl(): Boolean = uibcClient.negotiatedCaps.hidcRemoteControl

    fun dispatchConsumerKeyInput(usage16: Int) {
        uibcClient.sendConsumerReport(usage16)
    }

    fun releaseAllRemoteInputs() {
        uibcClient.releaseAllInputs()
    }

    fun attachNativeSurface(surface: Surface?, width: Int, height: Int) {
        val sameValid = surface != null && nativeSurface === surface && surface.isValid && nativeDecoder.isRunning()
        nativeSurface = surface
        if (surface != null) {
            if (!sameValid) {
                nativeDecoder.start(surface, width, height)
                if (sessionState == "CONNECTING" || sessionState == "STREAMING") {
                    rtspEngine.sendIdrRequest()
                }
            }
        } else {
            nativeDecoder.stop()
        }
    }

    fun startMiracastSink(
        deviceName: String = SinkPreferences.DEFAULT_DEVICE_NAME,
        width: Int = 1920,
        height: Int = 1200,
        refreshHz: Int = 60,
        streamPreset: String = "mid_balanced",
        lowLatencyBaseline: Boolean = false,
        videoCodecProfile: String = "hevc_wfd2",
        framePacingMode: String = "turbo_game",
        audioLatencyMode: String = "ultra_low",
        kbdMouseMode: String = "composite_mouse_all_hid",
        controllerMode: String = "auto",
        audioCodecPref: String = "aac",
        p2pBand: String = "auto_5ghz",
        createGroup: Boolean = false,
        enableMice: Boolean = false,
        preferBuiltInMdns: Boolean = false,
        customPrefs: SinkPreferences.Snapshot? = null
    ) {
        val cleanName = deviceName.ifBlank { SinkPreferences.resolveDefaultDeviceName(this) }
        val cleanW = width.coerceIn(640, 4096)
        val cleanH = height.coerceIn(480, 2400)
        val cleanHz = refreshHz.coerceIn(24, 144)
        val cleanAudio = audioCodecPref.lowercase(Locale.US).let {
            if (it == "lpcm" || it == "aac") it else "auto"
        }
        val cleanBand = p2pBand.trim().lowercase(Locale.US).let {
            if (it == "5ghz_ch36" || it == "24ghz_ch6") it else "auto_5ghz"
        }
        val effectivePrefs = customPrefs ?: SinkPreferences(this).load()
        nativeDecoder.setPreferredDecoder(effectivePrefs.preferredDecoder)
        nativeDecoder.setFramePacingMode(framePacingMode)
        nativeDecoder.setAudioLatencyMode(audioLatencyMode)
        demuxer.packetLossRecoveryMode = effectivePrefs.packetLossRecoveryMode
        demuxer.rtcpFeedbackEnabled = (effectivePrefs.rtcpFeedbackMode == "adaptive_rtcp")
        demuxer.ultraLowLatencyFlush = (framePacingMode == "turbo_game")
        demuxer.restrictToP2pWhenNoSource = !enableMice
        demuxer.setAllowedSourceIp("")
        rtspEngine.allowLanInbound = enableMice
        uibcClient.setKbdMouseMode(kbdMouseMode)
        uibcClient.setControllerMode(controllerMode)
        uibcClient.setStartWithInputEnabled(effectivePrefs.startWithInputEnabled)

        val nowMs = android.os.SystemClock.elapsedRealtime()
        val prevCfg = lastSinkConfig
        val alreadyAdvertisingSameBeacon = sinkActive.get() &&
            sessionState == "ADVERTISING" &&
            prevCfg.deviceName == cleanName &&
            prevCfg.p2pBand == cleanBand &&
            prevCfg.createGroup == createGroup &&
            prevCfg.startWithInputEnabled == effectivePrefs.startWithInputEnabled &&
            (nowMs - lastWfdEnableMs) in 0L..2000L

        lastSinkConfig = SinkConfig(
            deviceName = cleanName,
            width = cleanW,
            height = cleanH,
            refreshHz = cleanHz,
            streamPreset = streamPreset,
            startWithInputEnabled = effectivePrefs.startWithInputEnabled,
            lowLatencyBaseline = lowLatencyBaseline,
            videoCodecProfile = videoCodecProfile,
            rtcpFeedbackMode = effectivePrefs.rtcpFeedbackMode,
            framePacingMode = framePacingMode,
            audioLatencyMode = audioLatencyMode,
            preferredDecoder = effectivePrefs.preferredDecoder,
            kbdMouseMode = kbdMouseMode,
            controllerMode = controllerMode,
            audioCodecPref = cleanAudio,
            p2pBand = cleanBand,
            createGroup = createGroup,
            enableMice = enableMice,
            preferBuiltInMdns = preferBuiltInMdns,
            connectionAccessControlEnabled = effectivePrefs.connectionAccessControlEnabled,
            allowedPeersData = effectivePrefs.allowedPeersData,
            deniedPeersData = effectivePrefs.deniedPeersData
        )
        userStoppedSink.set(false)
        pendingM3Restart = false
        pendingM3ChangesSummary = ""
        acquireLocks()
        sinkActive.set(true)

        rtspEngine.config = RtspSessionEngine.VideoProfileConfig(
            deviceName = cleanName,
            edidWidth = cleanW,
            edidHeight = cleanH,
            edidRefreshHz = cleanHz,
            vrrEnabled = effectivePrefs.vrrEnabled,
            packetLossRecoveryMode = effectivePrefs.packetLossRecoveryMode,
            lowLatencyBaselineOnly = lowLatencyBaseline || videoCodecProfile == "h264_cbp_fast",
            videoCodecProfile = videoCodecProfile,
            audioCodecPref = cleanAudio,
            kbdMouseMode = kbdMouseMode,
            controllerMode = controllerMode,
            streamPreset = streamPreset,
            startWithInputEnabled = effectivePrefs.startWithInputEnabled,
            strictSingleOptionMode = effectivePrefs.strictSingleOptionMode,
            rtcpFeedbackMode = effectivePrefs.rtcpFeedbackMode,
            customCodecMask = effectivePrefs.customCodecMask,
            customLevelHex = effectivePrefs.customLevelHex,
            customMsLatencyMode = effectivePrefs.customMsLatencyMode,
            customMaxBitrateMbps = effectivePrefs.customMaxBitrateMbps,
            customWfdLatencyHex = effectivePrefs.customWfdLatencyHex,
            customSliceEncoding = effectivePrefs.customSliceEncoding,
            customVfrFpsCtl = effectivePrefs.customVfrFpsCtl,
            customFormatChange = effectivePrefs.customFormatChange,
            customTransportMode = effectivePrefs.customTransportMode,
            customIdrKeepAliveMs = effectivePrefs.idrKeepAliveMs,
            renegotiateMode = effectivePrefs.renegotiateMode
        )

        if (alreadyAdvertisingSameBeacon) {
            pushLog("INFO", "Updated Miracast Sink RTSP config in-place (preserving active WFD P2P beacon for '$cleanName')")
            pushStateSnapshot()
            return
        }

        p2pGroupEpoch.incrementAndGet()
        p2pWatchdogJob?.cancel()
        p2pWatchdogJob = null
        lastAppPeersKey = ""
        lastAppGroupFormed = null
        sawConnectingInApp = false
        lastAppDiscoveryState = -1
        sessionState = "ADVERTISING"
        pushLog("INFO", "Starting Miracast Sink '$cleanName' (preset=$streamPreset, lock=${effectivePrefs.strictSingleOptionMode}, rtcp=${effectivePrefs.rtcpFeedbackMode}, ${cleanW}x${cleanH}@${cleanHz}Hz, vrr=${effectivePrefs.vrrEnabled}, decoder=${effectivePrefs.preferredDecoder}, lossRecovery=${effectivePrefs.packetLossRecoveryMode}, codec=$videoCodecProfile, audio=$cleanAudio/$audioLatencyMode, kbdMouse=$kbdMouseMode, controller=$controllerMode, band=$cleanBand)")

        demuxer.start()
        rtspEngine.startServer()
        if (enableMice) {
            miceServer.start(cleanName, preferBuiltInMdns = preferBuiltInMdns)
        } else {
            miceServer.stop()
        }
        pushStateSnapshot()

        serviceScope.launch {
            wfdOpMutex.withLock {
                lastWfdEnableMs = android.os.SystemClock.elapsedRealtime()
                val status = shizukuBridge.probeAndEnableWfd(
                    deviceName = cleanName,
                    ctrlPort = RTSP_PORT,
                    maxThroughputMbps = 300,
                    createGroup = createGroup,
                    p2pBand = cleanBand,
                    preservePersistentGroups = effectivePrefs.startWithInputEnabled
                )
                val statusObj = runCatching { JSONObject(status) }.getOrNull()
                lastEnabledUid = statusObj?.optInt("uid", -1) ?: -1
                lastEnabledDaemonTag = statusObj?.optString("daemonBuildTag", "").orEmpty()
                lastWfdStatusJson = status
                pushStateSnapshot()
            }
        }
    }

    fun stopMiracastSink(asyncDisableWfd: Boolean = true, byUser: Boolean = true) {
        if (byUser) userStoppedSink.set(true)
        if (sessionState == "STREAMING" || sessionState == "CONNECTING") {
            rtspEngine.closeActiveSession("Stopped by user")
        }
        sinkActive.set(false)
        p2pGroupEpoch.incrementAndGet()
        p2pWatchdogJob?.cancel()
        p2pWatchdogJob = null
        lastEnabledUid = -1
        sessionState = "IDLE"
        activeSourceIp = ""
        activePeerName = ""
        activePeerMac = ""
        livePacketLossPercent = 0.0
        for (p in pendingApprovalsById.values) p.latch.countDown()
        pendingApprovalsById.clear()
        pendingApprovalsByKey.clear()
        uibcClient.disconnect()
        rtspEngine.stopServer()
        demuxer.setAllowedSourceIp("")
        demuxer.stop()
        miceServer.stop()
        if (asyncDisableWfd) {
            serviceScope.launch {
                wfdOpMutex.withLock {
                    shizukuBridge.setLowLatencyBoost(false)
                    lastWfdStatusJson = shizukuBridge.disableWfd()
                    pushStateSnapshot()
                }
            }
        }
        releaseLocks()
        pushStateSnapshot()
    }

    fun restartMiracastSink(
        deviceName: String = SinkPreferences.DEFAULT_DEVICE_NAME,
        width: Int = 1920,
        height: Int = 1200,
        refreshHz: Int = 60,
        streamPreset: String = "mid_balanced",
        lowLatencyBaseline: Boolean = false,
        videoCodecProfile: String = "hevc_wfd2",
        framePacingMode: String = "turbo_game",
        audioLatencyMode: String = "ultra_low",
        kbdMouseMode: String = "composite_mouse_all_hid",
        controllerMode: String = "auto",
        audioCodecPref: String = "aac",
        p2pBand: String = "auto_5ghz",
        createGroup: Boolean = false,
        enableMice: Boolean = false,
        preferBuiltInMdns: Boolean = false,
        customPrefs: SinkPreferences.Snapshot? = null
    ) {
        val wasConnected = sessionState == "STREAMING" || sessionState == "CONNECTING"
        val wasActive = sinkActive.get() || sessionState != "IDLE"
        if (wasConnected) {
            rtspEngine.closeActiveSession("Restarting receiver")
        }
        if (wasActive) {
            stopMiracastSink(asyncDisableWfd = false, byUser = false)
        }
        userStoppedSink.set(false)
        serviceScope.launch {
            if (wasActive) {
                wfdOpMutex.withLock {
                    shizukuBridge.setLowLatencyBoost(false)
                    lastWfdStatusJson = shizukuBridge.disableWfd()
                }
                delay(if (wasConnected) 220L else 100L)
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                startMiracastSink(
                    deviceName = deviceName,
                    width = width,
                    height = height,
                    refreshHz = refreshHz,
                    streamPreset = streamPreset,
                    lowLatencyBaseline = lowLatencyBaseline,
                    videoCodecProfile = videoCodecProfile,
                    framePacingMode = framePacingMode,
                    audioLatencyMode = audioLatencyMode,
                    kbdMouseMode = kbdMouseMode,
                    controllerMode = controllerMode,
                    audioCodecPref = audioCodecPref,
                    p2pBand = p2pBand,
                    createGroup = createGroup,
                    enableMice = enableMice,
                    preferBuiltInMdns = preferBuiltInMdns,
                    customPrefs = customPrefs
                )
            }
        }
    }

    fun getCurrentUiState(refreshBridge: Boolean = false): UiStateSnapshot {
        if (refreshBridge) {
            lastWfdStatusJson = shizukuBridge.getSummaryJson()
        }
        return buildUiStateSnapshot()
    }

    fun refreshStateAsync(verifyHealth: Boolean = false) {
        serviceScope.launch {
            val summary = if (verifyHealth) {
                shizukuBridge.verifyHealthAfterResume(sinkActive.get())
            } else {
                shizukuBridge.getSummaryJson()
            }
            lastWfdStatusJson = summary
            if (verifyHealth && sinkActive.get() && sessionState == "ADVERTISING" && activeSourceIp.isBlank()) {
                val obj = runCatching { JSONObject(summary) }.getOrNull()
                val daemonAlive = obj?.optBoolean("shellDaemonConnected", false) == true
                val strat = obj?.optString("strategy", "NONE").orEmpty()
                val wfdOk = strat == "SHELL_SET_WFD_INFO" ||
                    strat == "ROOT_SET_WFD_INFO" ||
                    strat == "DIRECT_SET_WFD_INFO" ||
                    strat == "SHELL_VENDOR_ELEMENTS_WFD_IE" ||
                    strat == "UNSUPPORTED_STOCK_WFD_BEACON"
                val warn = obj?.optString("sleepRecoveryWarning", "").orEmpty()
                val recentlyEnabled = (android.os.SystemClock.elapsedRealtime() - lastWfdEnableMs) in 0L..4500L
                if (daemonAlive && !wfdOk && !recentlyEnabled && !wfdOpMutex.isLocked) {
                    val cfg = lastSinkConfig
                    wfdOpMutex.withLock {
                        val stillRecent = (android.os.SystemClock.elapsedRealtime() - lastWfdEnableMs) in 0L..4500L
                        if (!stillRecent && sinkActive.get() && sessionState == "ADVERTISING" && activeSourceIp.isBlank()) {
                            pushLog("WARN", "WFD Sink beacon dropped after sleep (strategy=$strat); re-applying for '${cfg.deviceName}'")
                            lastWfdEnableMs = android.os.SystemClock.elapsedRealtime()
                            val updated = shizukuBridge.probeAndEnableWfd(
                                deviceName = cfg.deviceName,
                                ctrlPort = RTSP_PORT,
                                maxThroughputMbps = 300,
                                createGroup = cfg.createGroup,
                                p2pBand = cfg.p2pBand,
                                preservePersistentGroups = cfg.startWithInputEnabled
                            )
                            val updatedObj = runCatching { JSONObject(updated) }.getOrNull()
                            lastEnabledUid = updatedObj?.optInt("uid", lastEnabledUid) ?: lastEnabledUid
                            lastEnabledDaemonTag = updatedObj?.optString("daemonBuildTag", lastEnabledDaemonTag).orEmpty()
                            lastWfdStatusJson = updated
                        }
                    }
                } else if (daemonAlive && !recentlyEnabled) {
                    shizukuBridge.pokeP2p(discoveryStopped = true)
                } else if (warn.isNotBlank()) {
                    pushLog("WARN", warn)
                }
            }
            pushStateSnapshot()
        }
    }

    fun getRecentLogsSnapshot(): List<LogEntry> = synchronized(logHistoryLock) {
        recentLogs.toList()
    }

    fun clearLogs() {
        synchronized(logHistoryLock) {
            recentLogs.clear()
        }
    }

    fun appendUiLog(level: String, message: String) {
        pushLog(level, message)
    }

    fun setMiceMdnsMode(preferBuiltInMdns: Boolean) {
        val cfg = lastSinkConfig.copy(preferBuiltInMdns = preferBuiltInMdns)
        lastSinkConfig = cfg
        if (sinkActive.get() && cfg.enableMice) {
            miceServer.start(cfg.deviceName, preferBuiltInMdns = preferBuiltInMdns)
        }
        pushStateSnapshot()
    }

    fun discoverPeers() {
        if (sinkActive.get() && lastSinkConfig.enableMice) {
            miceServer.refreshAnnouncement(lastSinkConfig.deviceName)
        }
        serviceScope.launch {
            lastWfdStatusJson = shizukuBridge.discoverPeers()
            pushStateSnapshot()
        }
    }

    fun triggerEmbeddedAdbStart(port: Int = -1) {
        serviceScope.launch {
            shizukuBridge.startViaWirelessAdb(port)
            lastWfdStatusJson = shizukuBridge.getSummaryJson()
            pushStateSnapshot()
        }
    }

    fun pairWirelessAdb(code: String, port: Int = -1) {
        val cleanCode = code.trim()
        if (cleanCode.isEmpty()) {
            pushLog("WARN", "Enter the 6-digit Wireless Debugging pairing code first")
            return
        }
        serviceScope.launch {
            shizukuBridge.pairWirelessAdb(cleanCode, port)
            lastWfdStatusJson = shizukuBridge.getSummaryJson()
            pushStateSnapshot()
        }
    }

    fun startPairingNotification(openSettings: Boolean = true) {
        shizukuBridge.startPairingNotification()
        if (openSettings) {
            shizukuBridge.openDeveloperOptions()
        }
    }

    fun openDeveloperOptions() {
        shizukuBridge.openDeveloperOptions()
    }

    fun startViaRoot() {
        serviceScope.launch {
            shizukuBridge.startViaRoot()
            lastWfdStatusJson = shizukuBridge.getSummaryJson()
            pushStateSnapshot()
        }
    }

    fun connectDirect(rawIp: String, defaultPort: Int = RTSP_PORT) {
        val parsed = RtspSessionEngine.parseDirectConnectTarget(
            rawInput = rawIp.trim(),
            defaultPort = defaultPort,
            localLanIp = getLocalWifiIpv4(),
            wirelessAdbPort = shizukuBridge.getDiscoveredWirelessAdbPort(),
            adbTcpPort = shizukuBridge.getCurrentAdbTcpPort()
        )
        if (!parsed.isValid) {
            pushLog("WARN", parsed.error)
            uiHostCallbacks?.onToast(parsed.error)
            return
        }
        demuxer.start()
        rtspEngine.allowDirectIp(parsed.ip)
        demuxer.setAllowedSourceIp(parsed.ip)
        rtspEngine.startServer()
        rtspEngine.connectToSource(parsed.ip, parsed.port, 0L)
    }

    fun disconnectActiveSession(reason: String = "Disconnected from UI") {
        rtspEngine.closeActiveSession(reason)
    }

    fun copyAdbCommandToClipboard(): Boolean {
        val adbCmd = shizukuBridge.buildAdbLaunchCommand()
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        return runCatching {
            cm.setPrimaryClip(ClipData.newPlainText("Miracast ADB Shell Command", adbCmd))
            uiHostCallbacks?.onToast("ADB launch command copied to clipboard")
            true
        }.getOrDefault(false)
    }

    private fun buildUiStateSnapshot(): UiStateSnapshot {
        val bridge = runCatching { JSONObject(lastWfdStatusJson) }.getOrElse { JSONObject() }
        val cfg = lastSinkConfig
        val daemonConnected = bridge.optBoolean("shellDaemonConnected", false) ||
            bridge.optBoolean("shellBinderConnected", false) ||
            bridge.optBoolean("standaloneConnected", false)
        return UiStateSnapshot(
            sinkActive = sinkActive.get(),
            sessionState = sessionState,
            activeSourceIp = activeSourceIp,
            uibcConnected = uibcClient.isConnected,
            uibcHidc = uibcClient.useHidc,
            uibcInputAllowed = uibcClient.isConnected && uibcClient.inputEnabledBySource,
            uibcSummary = if (uibcClient.isConnected) uibcClient.diagnosticsSummary() else "",
            audioEnabled = audioEnabled,
            nativeFps = nativeFps,
            activeDecoderCodec = activeDecoderCodec,
            negotiatedStreamProfile = negotiatedStreamProfile,
            videoWidth = currentVideoWidth(),
            videoHeight = currentVideoHeight(),
            rtspPort = RTSP_PORT,
            rtpPort = RTP_PORT,
            micePort = MICE_PORT,
            localLanIp = getLocalWifiIpv4(),
            edidWidth = rtspEngine.config.edidWidth,
            edidHeight = rtspEngine.config.edidHeight,
            edidRefreshHz = rtspEngine.config.edidRefreshHz,
            audioCodecPref = rtspEngine.config.audioCodecPref,
            streamPreset = rtspEngine.config.streamPreset,
            startWithInputEnabled = rtspEngine.config.startWithInputEnabled,
            videoCodecProfile = rtspEngine.config.videoCodecProfile,
            rtcpFeedbackMode = rtspEngine.config.rtcpFeedbackMode,
            pendingM3Restart = pendingM3Restart,
            pendingM3ChangesSummary = pendingM3ChangesSummary,
            framePacingMode = cfg.framePacingMode,
            audioLatencyMode = cfg.audioLatencyMode,
            liveBitrateMbps = liveBitrateMbps,
            livePacketLossPercent = livePacketLossPercent,
            activePeerName = activePeerName,
            activePeerMac = activePeerMac,
            vrrEnabled = rtspEngine.config.vrrEnabled,
            kbdMouseMode = uibcClient.kbdMouseMode,
            controllerMode = uibcClient.controllerMode,
            p2pBand = bridge.optString("p2pBand", cfg.p2pBand).ifBlank { cfg.p2pBand },
            enableMice = cfg.enableMice,
            preferBuiltInMdns = cfg.preferBuiltInMdns,
            configuredDeviceName = cfg.deviceName,
            reportedDeviceName = bridge.optString("reportedDeviceName", ""),
            backendMode = bridge.optString("backendMode", shizukuBridge.backendMode.name),
            strategy = bridge.optString("strategy", "NONE"),
            error = bridge.optString("error", ""),
            shellDaemonConnected = daemonConnected,
            shellUid = bridge.optInt("shellUid", -1),
            daemonVersion = bridge.optInt("daemonVersion", -1),
            expectedDaemonVersion = bridge.optInt("expectedDaemonVersion", 0),
            daemonOutdated = bridge.optBoolean("daemonOutdated", false),
            staleApkOnDisk = bridge.optBoolean("staleApkOnDisk", false),
            wirelessAdbPort = bridge.optInt("wirelessAdbPort", -1),
            pairingAdbPort = bridge.optInt("pairingAdbPort", -1),
            wirelessPairingRequired = bridge.optBoolean("wirelessPairingRequired", false),
            adbWifiEnabled = bridge.optBoolean("adbWifiEnabled", false),
            wirelessAdbReachable = bridge.optBoolean("wirelessAdbReachable", false),
            sleepRecoveryWarning = bridge.optString("sleepRecoveryWarning", ""),
            adbTcpPort = bridge.optInt("adbTcpPort", -1),
            isRooted = bridge.optBoolean("isRooted", false),
            supportsWirelessDebugging = bridge.optBoolean("supportsWirelessDebugging", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R),
            lowLatencyBoostActive = bridge.optBoolean("lowLatencyBoostActive", false),
            adbCommand = bridge.optString("adbCommand", "").ifBlank { shizukuBridge.buildAdbLaunchCommand() },
            appSdk = bridge.optInt("appSdk", Build.VERSION.SDK_INT),
            deviceModel = bridge.optString("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
        )
    }

    fun respondConnectionApproval(requestId: Int, allow: Boolean, remember: Boolean) {
        val pending = pendingApprovalsById[requestId] ?: return
        pending.allowed = allow
        if (remember && pending.trustId.isNotEmpty()) {
            runCatching {
                val store = SinkPreferences(this)
                val cur = store.load()
                val entry = PeerTrustEntry(
                    id = pending.trustId,
                    name = pending.name.ifBlank { pending.trustId },
                    addedAtMs = System.currentTimeMillis()
                )
                var nextAllowed = ConnectionAccessStore.parse(cur.allowedPeersData)
                var nextDenied = ConnectionAccessStore.parse(cur.deniedPeersData)
                if (allow) {
                    nextDenied = ConnectionAccessStore.removeById(nextDenied, pending.trustId)
                    nextAllowed = ConnectionAccessStore.addOrUpdate(nextAllowed, entry)
                } else {
                    nextAllowed = ConnectionAccessStore.removeById(nextAllowed, pending.trustId)
                    nextDenied = ConnectionAccessStore.addOrUpdate(nextDenied, entry)
                }
                val allowedStr = ConnectionAccessStore.serialize(nextAllowed)
                val deniedStr = ConnectionAccessStore.serialize(nextDenied)
                store.save(cur.copy(allowedPeersData = allowedStr, deniedPeersData = deniedStr))
                lastSinkConfig = lastSinkConfig.copy(allowedPeersData = allowedStr, deniedPeersData = deniedStr)
                uiHostCallbacks?.onAccessControlListsUpdated(allowedStr, deniedStr)
            }
        }
        pending.latch.countDown()
    }

    private fun resolvePeerMetaForAccess(sourceIp: String): Pair<String, String> {
        val name = activePeerName
        val mac = activePeerMac
        return mac to name.ifBlank { sourceIp }
    }

    private fun evaluateOrPromptPeerAccess(mac: String, name: String, ip: String): Boolean {
        val prefsSnap = runCatching { SinkPreferences(this).load() }.getOrNull()
        val enabled = prefsSnap?.connectionAccessControlEnabled ?: lastSinkConfig.connectionAccessControlEnabled
        if (!enabled) return true

        val allowed = ConnectionAccessStore.parse(prefsSnap?.allowedPeersData ?: lastSinkConfig.allowedPeersData)
        val denied = ConnectionAccessStore.parse(prefsSnap?.deniedPeersData ?: lastSinkConfig.deniedPeersData)
        val displayName = name.trim().takeIf { it.isNotEmpty() && it != "?" }
            ?: mac.trim().takeIf { it.isNotEmpty() }
            ?: ip.ifBlank { "Windows PC" }

        return when (ConnectionAccessStore.evaluate(true, allowed, denied, mac, name, ip)) {
            AccessDecision.ALLOW -> true
            AccessDecision.DENY -> {
                pushLog("WARN", "Connection blocked by Access Control Deny List: '$displayName' ($mac / $ip)")
                false
            }
            AccessDecision.ASK -> {
                val cb = uiHostCallbacks
                if (cb == null) {
                    pushLog("WARN", "Connection blocked from unknown PC '$displayName' ($mac / $ip): no UI available to prompt")
                    return false
                }
                val trustKey = ConnectionAccessStore.normalizeId(mac, displayName, ip).ifEmpty { ip.ifBlank { displayName } }
                val newPending = PendingApproval(trustId = trustKey, mac = mac, name = displayName, ip = ip)
                val existing = pendingApprovalsByKey.putIfAbsent(trustKey, newPending)
                if (existing != null) {
                    runCatching { existing.latch.await(25L, TimeUnit.SECONDS) }
                    return existing.allowed
                }
                val reqId = approvalReqSeq.getAndIncrement()
                pendingApprovalsById[reqId] = newPending
                try {
                    pushLog("INFO", "Requesting user approval for unknown PC '$displayName' ($mac / $ip)...")
                    cb.onConnectionApprovalRequested(reqId, displayName, mac, ip)
                    val answered = runCatching { newPending.latch.await(25L, TimeUnit.SECONDS) }.getOrDefault(false)
                    if (!answered) {
                        pushLog("WARN", "Approval prompt timed out for '$displayName' ($ip); rejecting connection")
                    }
                    newPending.allowed
                } finally {
                    pendingApprovalsById.remove(reqId)
                    pendingApprovalsByKey.remove(trustKey, newPending)
                }
            }
        }
    }

    private fun rememberConnectedPc(ip: String, port: Int, friendlyName: String) {
        val cleanIp = ip.trim()
        if (cleanIp.isBlank() || cleanIp == "127.0.0.1" || cleanIp.startsWith("192.168.137.") || cleanIp.startsWith("192.168.49.")) {
            return
        }
        runCatching {
            val store = SinkPreferences(this)
            val snap = store.load()
            if (!snap.rememberLastPc) return
            val cleanName = friendlyName.trim().ifBlank {
                if (snap.lastPcIp == cleanIp) snap.lastPcName else ""
            }
            val cleanPort = if (port in 1..65535) port else 7236
            if (snap.lastPcIp != cleanIp || snap.lastPcPort != cleanPort || (cleanName.isNotEmpty() && snap.lastPcName != cleanName)) {
                store.save(snap.copy(lastPcIp = cleanIp, lastPcName = cleanName, lastPcPort = cleanPort))
            }
        }
    }

    private fun pushStateSnapshot() {
        uiHostCallbacks?.onStateSnapshot(buildUiStateSnapshot())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching {
                android.service.quicksettings.TileService.requestListeningState(
                    this,
                    android.content.ComponentName(this, MiracastTileService::class.java)
                )
            }
        }
    }

    private fun pushLog(level: String, message: String) {
        when (level.uppercase(Locale.US)) {
            "ERROR" -> Log.e(TAG, message)
            "WARN" -> Log.w(TAG, message)
            "DEBUG" -> Log.d(TAG, message)
            else -> Log.i(TAG, message)
        }
        val ts = TIME_FORMAT.get()?.format(Date()) ?: "00:00:00"
        val seq = logSeq.incrementAndGet()
        val entry = LogEntry(seq, ts, level, message)
        synchronized(logHistoryLock) {
            while (recentLogs.size >= 500) recentLogs.removeFirst()
            recentLogs.addLast(entry)
        }
        uiHostCallbacks?.onLogEntry(entry)
    }

    private val appP2pMonitorReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_USER_PRESENT) {
                refreshStateAsync(verifyHealth = true)
                return
            }
            if (!sinkActive.get()) return
            val isDirectApp = (shizukuBridge.backendMode == ShizukuBridgeManager.BackendMode.DIRECT_APP)

            when (action) {
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    val peerList = getParcelableExtraCompat(intent, WifiP2pManager.EXTRA_P2P_DEVICE_LIST, WifiP2pDeviceList::class.java)
                    val devices = peerList?.deviceList?.sortedBy { it.deviceAddress.orEmpty() }.orEmpty()
                    val summary = devices.joinToString(", ") { dev ->
                        val st = peerStatusLabel(dev.status)
                        val name = dev.deviceName?.ifBlank { "?" } ?: "?"
                        "$name(${dev.deviceAddress})=$st"
                    }
                    if (summary != lastAppPeersKey) {
                        lastAppPeersKey = summary
                        if (summary.isNotEmpty() && !isDirectApp) {
                            pushLog("INFO", "OS P2P peers: $summary")
                        }
                    }
                    if (devices.any { it.status == WifiP2pDevice.INVITED || it.status == WifiP2pDevice.CONNECTED }) {
                        sawConnectingInApp = true
                    }
                    if (!isDirectApp) {
                        val hasFailed = devices.any { it.status == WifiP2pDevice.FAILED }
                        serviceScope.launch {
                            shizukuBridge.pokeP2p(discoveryStopped = false, connectionFailed = hasFailed)
                        }
                    }
                }

                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val info = getParcelableExtraCompat(intent, WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
                    val netInfo = getParcelableExtraCompat(intent, WifiP2pManager.EXTRA_NETWORK_INFO, NetworkInfo::class.java)
                    val group = getParcelableExtraCompat(intent, WifiP2pManager.EXTRA_WIFI_P2P_GROUP, WifiP2pGroup::class.java)
                    val formed = info?.groupFormed == true
                    val isGo = info?.isGroupOwner == true
                    val detailed = netInfo?.detailedState?.name.orEmpty()
                    val iface = group?.`interface`.orEmpty()
                    val goIp = info?.groupOwnerAddress?.hostAddress.orEmpty()
                    val isTransitionalState =
                        detailed == "CONNECTING" ||
                            detailed == "AUTHENTICATING" ||
                            detailed == "OBTAINING_IPADDR" ||
                            detailed == "SCANNING" ||
                            detailed == "VERIFYING_POOR_LINK" ||
                            detailed == "CAPTIVE_PORTAL_CHECK"

                    if (isTransitionalState) {
                        sawConnectingInApp = true
                    }
                    val prevFormed = lastAppGroupFormed
                    lastAppGroupFormed = formed

                    if (formed) {
                        sawConnectingInApp = false
                        if (prevFormed != true) {
                            val targetPeer = if (isGo) group?.clientList?.firstOrNull() else group?.owner
                            if (targetPeer != null) {
                                targetPeer.deviceName?.takeIf { it.isNotBlank() }?.let { activePeerName = it }
                                targetPeer.deviceAddress?.takeIf { it.isNotBlank() }?.let { activePeerMac = it }
                            }
                            val peerDesc = targetPeer?.let {
                                "${it.deviceName?.ifBlank { "?" } ?: "?"}(${it.deviceAddress.orEmpty()})"
                            }.orEmpty()
                            val peerWfdPort = extractPeerWfdPort(targetPeer)
                            val dialPort = if (peerWfdPort in 1..65535) peerWfdPort else RTSP_PORT
                            val (hasP2pIpv4, p2pSummary) = describeP2pNetworkInterfaces(iface)

                            if (sessionState == "ADVERTISING") {
                                sessionState = "CONNECTING"
                                pushStateSnapshot()
                            }

                            if (!isDirectApp) {
                                val peerSuffix = if (peerDesc.isNotEmpty()) " peer=$peerDesc" else ""
                                val portSuffix = if (peerWfdPort > 0) " peerWfdPort=$peerWfdPort" else ""
                                val localSuffix = " local=${p2pSummary.ifEmpty { "pending DHCP" }}"
                                pushLog(
                                    "INFO",
                                    "OS P2P group formed: iface=$iface isGO=$isGo goIp=$goIp net=$detailed$peerSuffix$portSuffix$localSuffix"
                                )
                            }

                            val epoch = p2pGroupEpoch.incrementAndGet()
                            p2pWatchdogJob?.cancel()
                            if (!isGo && goIp.isNotBlank() && activeSourceIp.isBlank()) {
                                rtspEngine.connectToSource(goIp, dialPort, delayMs = 450L)
                            }
                            p2pWatchdogJob = serviceScope.launch {
                                var hadIpv4 = hasP2pIpv4
                                if (!hadIpv4) {
                                    delay(1100L)
                                    if (p2pGroupEpoch.get() != epoch || !sinkActive.get() || lastAppGroupFormed != true) {
                                        return@launch
                                    }
                                    val (nowHasIpv4, updatedSummary) = describeP2pNetworkInterfaces(iface)
                                    hadIpv4 = nowHasIpv4
                                    pushLog(
                                        "INFO",
                                        "P2P interface addresses after DHCP: ${updatedSummary.ifEmpty { "none yet" }}"
                                    )
                                }
                                if (isGo && activeSourceIp.isBlank()) {
                                    for (attempt in 1..6) {
                                        if (p2pGroupEpoch.get() != epoch || !sinkActive.get() || lastAppGroupFormed != true || activeSourceIp.isNotBlank()) {
                                            break
                                        }
                                        val resolvedIp = shizukuBridge.resolvePeerIp(iface)
                                        if (resolvedIp.isNotBlank() && resolvedIp != goIp) {
                                            pushLog("INFO", "Resolved P2P client IP on '$iface': $resolvedIp; dialing RTSP :$dialPort")
                                            rtspEngine.connectToSource(resolvedIp, dialPort, delayMs = 0L)
                                            break
                                        }
                                        delay(450L)
                                    }
                                }
                                delay(4200L)
                                if (p2pGroupEpoch.get() == epoch && sinkActive.get() && lastAppGroupFormed == true && activeSourceIp.isBlank()) {
                                    val (_, finalSummary) = describeP2pNetworkInterfaces(iface)
                                    pushLog(
                                        "WARN",
                                        "P2P link '$iface' is connected (${finalSummary.ifEmpty { "no P2P IPv4 yet" }}), but no RTSP connection succeeded on :$dialPort. Check Windows Firewall / Wireless Display, or try 'Autonomous Wi-Fi P2P Group Owner'"
                                    )
                                    if (!isDirectApp) {
                                        shizukuBridge.pokeP2p(discoveryStopped = false, connectionFailed = true)
                                    }
                                }
                            }
                        }
                        if (!isDirectApp) {
                            serviceScope.launch { shizukuBridge.pokeP2p() }
                        }
                    } else {
                        p2pGroupEpoch.incrementAndGet()
                        p2pWatchdogJob?.cancel()
                        p2pWatchdogJob = null
                        val droppedOrFailed = !isTransitionalState && ((prevFormed == true) || sawConnectingInApp || detailed == "FAILED")
                        if (!isTransitionalState) {
                            sawConnectingInApp = false
                            if (sinkActive.get() && sessionState == "CONNECTING" && activeSourceIp.isBlank()) {
                                sessionState = "ADVERTISING"
                                pushStateSnapshot()
                            }
                        }
                        if (droppedOrFailed && !isDirectApp) {
                            pushLog(
                                "WARN",
                                "OS P2P connection did not complete (net=${detailed.ifEmpty { "DISCONNECTED" }})"
                            )
                            serviceScope.launch {
                                shizukuBridge.pokeP2p(discoveryStopped = false, connectionFailed = true)
                            }
                        }
                    }
                }

                WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1)
                    if (state != lastAppDiscoveryState) {
                        lastAppDiscoveryState = state
                        if (state == WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED && !isDirectApp) {
                            serviceScope.launch { shizukuBridge.pokeP2p(discoveryStopped = true) }
                        }
                    }
                }

                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        pushLog("WARN", "Android Wi-Fi Direct reported DISABLED (keep Wi-Fi turned ON)")
                    }
                }
            }
        }
    }

    private fun registerAppP2pMonitor() {
        if (appP2pReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(appP2pMonitorReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(appP2pMonitorReceiver, filter)
            }
            appP2pReceiverRegistered = true
        }.onFailure { err ->
            Log.w(TAG, "Failed registering app P2P monitor: ${err.message}")
        }
    }

    private fun unregisterAppP2pMonitor() {
        if (!appP2pReceiverRegistered) return
        appP2pReceiverRegistered = false
        runCatching { unregisterReceiver(appP2pMonitorReceiver) }
    }

    @Suppress("DEPRECATION")
    private fun <T : Parcelable> getParcelableExtraCompat(intent: Intent, key: String, clazz: Class<T>): T? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(key, clazz)
            } else {
                intent.getParcelableExtra(key)
            }
        }.getOrNull()
    }

    private fun peerStatusLabel(status: Int): String = when (status) {
        WifiP2pDevice.CONNECTED -> "CONNECTED"
        WifiP2pDevice.INVITED -> "INVITED"
        WifiP2pDevice.FAILED -> "FAILED"
        WifiP2pDevice.AVAILABLE -> "AVAILABLE"
        WifiP2pDevice.UNAVAILABLE -> "UNAVAILABLE"
        else -> "STATUS($status)"
    }

    private fun extractPeerWfdPort(dev: WifiP2pDevice?): Int {
        if (dev == null) return -1
        return runCatching {
            val wfdInfo = dev.javaClass.getMethod("getWfdInfo").invoke(dev) ?: return -1
            val cls = wfdInfo.javaClass
            val enabled = runCatching { cls.getMethod("isEnabled").invoke(wfdInfo) as? Boolean }.getOrNull()
                ?: runCatching { cls.getMethod("isWfdEnabled").invoke(wfdInfo) as? Boolean }.getOrNull()
                ?: false
            if (!enabled) return -1
            val port = runCatching { cls.getMethod("getControlPort").invoke(wfdInfo) as? Int }.getOrNull() ?: -1
            if (port in 1..65535) port else -1
        }.getOrDefault(-1)
    }

    private fun describeP2pNetworkInterfaces(ifaceHint: String): Pair<Boolean, String> {
        var hasIpv4 = false
        val entries = ArrayList<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                val rawName = ni.name.orEmpty()
                val lower = rawName.lowercase(Locale.US)
                val matches = (ifaceHint.isNotBlank() && rawName.equals(ifaceHint, ignoreCase = true)) ||
                    lower.startsWith("p2p")
                if (!matches) continue

                val addrLabels = ArrayList<String>()
                val ifAddrs = runCatching { ni.interfaceAddresses }.getOrNull()
                if (!ifAddrs.isNullOrEmpty()) {
                    for (ia in ifAddrs) {
                        val a = ia.address ?: continue
                        if (a.isLoopbackAddress || a.isMulticastAddress) continue
                        val host = a.hostAddress?.substringBefore('%').orEmpty()
                        if (host.isBlank()) continue
                        if (a is Inet4Address) {
                            hasIpv4 = true
                            addrLabels.add("$host/${ia.networkPrefixLength}")
                        } else if (a is Inet6Address) {
                            addrLabels.add(host)
                        }
                    }
                } else {
                    val addrs = ni.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val a = addrs.nextElement()
                        if (a.isLoopbackAddress || a.isMulticastAddress) continue
                        val host = a.hostAddress?.substringBefore('%').orEmpty()
                        if (host.isBlank()) continue
                        if (a is Inet4Address) hasIpv4 = true
                        if (a is Inet4Address || a is Inet6Address) addrLabels.add(host)
                    }
                }
                val stateTag = if (ni.isUp) "" else "(down)"
                entries.add("$rawName$stateTag=[${addrLabels.joinToString(",")}]")
            }
        }
        return hasIpv4 to entries.joinToString("; ")
    }

    private fun startForegroundCompat() {
        val intent = Intent(this, MainActivity::class.java)
        val pendingFlags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val pending = PendingIntent.getActivity(this, 0, intent, pendingFlags)
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(R.drawable.ic_notif_cast)
            .setContentIntent(pending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val hasWifiPerm =
                    ContextCompat.checkSelfPermission(this, Manifest.permission.CHANGE_WIFI_STATE) == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CHANGE_NETWORK_STATE) == PackageManager.PERMISSION_GRANTED ||
                        ContextCompat.checkSelfPermission(this, Manifest.permission.CHANGE_WIFI_MULTICAST_STATE) == PackageManager.PERMISSION_GRANTED
                if (hasWifiPerm) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
            } else {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            types
        } else {
            0
        }

        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notif, fgsType)
        } catch (t: Throwable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && ServiceStartNotAllowedCompat.isStartNotAllowed(t)) {
                Log.w(TAG, "Foreground service start not allowed in current app state", t)
                stopSelf()
            } else {
                throw t
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            mgr.createNotificationChannel(channel)
        }
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AndroidMiracast::CpuLock")?.apply {
                setReferenceCounted(false)
                acquire(12L * 60L * 60L * 1000L)
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(lockMode, "AndroidMiracast::WifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    private fun getLocalWifiIpv4(): String {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            var secondaryWifiOrEth = ""
            var fallback = ""
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.orEmpty().lowercase(Locale.US)
                if (name.startsWith("tun") ||
                    name.startsWith("tap") ||
                    name.startsWith("ppp") ||
                    name.startsWith("rmnet") ||
                    name.startsWith("ccmni") ||
                    name.startsWith("v4-") ||
                    name.startsWith("dummy") ||
                    name.startsWith("p2p")
                ) {
                    continue
                }
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress && !addr.isMulticastAddress) {
                        val ip = addr.hostAddress.orEmpty()
                        if (ip.isBlank()) continue
                        when {
                            name.startsWith("wlan") -> return ip
                            name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("eth") -> {
                                if (secondaryWifiOrEth.isEmpty()) secondaryWifiOrEth = ip
                            }
                            else -> if (fallback.isEmpty()) fallback = ip
                        }
                    }
                }
            }
            secondaryWifiOrEth.ifEmpty { fallback }
        }.getOrDefault("")
    }

    companion object {
        @Volatile
        var activeInstance: MiracastForegroundService? = null
            private set
        private const val TAG = "MiracastFgService"
        private const val CHANNEL_ID = "android_miracast_channel"
        private const val NOTIF_ID = 7236
        const val RTSP_PORT = 7236
        const val RTP_PORT = 19000
        const val MICE_PORT = 7250
        private val TIME_FORMAT = object : ThreadLocal<SimpleDateFormat>() {
            override fun initialValue(): SimpleDateFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
        }
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private object ServiceStartNotAllowedCompat {
    fun isStartNotAllowed(t: Throwable): Boolean = t is ForegroundServiceStartNotAllowedException
}

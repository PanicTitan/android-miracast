package io.github.panictitan.miracast.shizuku

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.provider.Settings
import io.github.panictitan.miracast.adb.AdbClient
import io.github.panictitan.miracast.adb.AdbIdentityProvider
import io.github.panictitan.miracast.adb.AdbMdns
import io.github.panictitan.miracast.adb.AdbPairingClient
import io.github.panictitan.miracast.adb.AdbPairingService
import io.github.panictitan.miracast.adb.AdbTlsAuthRejectedException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException

/**
 * Self-contained Shizuku-compatible privilege & shell daemon manager.
 * Requires ZERO external Shizuku Manager APK:
 *
 *   1. Embedded Shell Binder Daemon (`UID 2000` ADB or `UID 0` root) delivered natively over
 *      Binder via [ShellBinderProvider] (works under strict Android 8–15 SELinux).
 *   2. Embedded Shizuku ADB Starter:
 *      - Android 11+ (API 30+): `AdbMdns` + `AdbPairingClient` (TLSv1.3 + SPAKE2-Ed25519) +
 *        `AdbClient` (`A_STLS`) launches [StandaloneShellEntry] without a PC or root.
 *      - Android 6–10 (API 23–29): Legacy `AdbClient` (`A_AUTH`) to `service.adb.tcp.port` /
 *        `127.0.0.1:5555`, OR root (`su`), OR manual 1-line `adb shell app_process` command.
 *   3. Direct in-app controller fallback (works on permissive OEM ROMs; triggers MS-MICE / Direct RTSP).
 */
class ShizukuBridgeManager(
    private val context: Context,
    private val callbacks: BridgeCallbacks
) {
    interface BridgeCallbacks {
        fun onLog(level: String, message: String)
        fun onBridgeStatusChanged(statusJson: String)
        fun onPrivilegedShellReady(uid: Int, mode: BackendMode, daemonBuildTag: String = "") {}
        fun onPeerConnected(
            peerIp: String,
            peerMac: String,
            deviceName: String,
            controlPort: Int,
            isGroupOwner: Boolean
        )
    }

    enum class BackendMode {
        NONE,
        EMBEDDED_SHELL_BINDER,
        STANDALONE_SOCKET,
        DIRECT_APP
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reqCounter = AtomicInteger(1)
    private val binderLock = Any()

    @Volatile
    var backendMode: BackendMode = BackendMode.NONE
        private set

    @Volatile
    private var shellBinderService: IWfdShellService? = null

    @Volatile
    private var standaloneSocket: LocalSocket? = null

    @Volatile
    private var standaloneWriter: BufferedWriter? = null

    @Volatile
    private var discoveredWirelessPort: Int = -1

    @Volatile
    private var discoveredPairingPort: Int = -1

    @Volatile
    private var lastShellUid: Int = -1

    @Volatile
    private var lastDaemonVersion: Int = -1

    @Volatile
    private var lastDaemonBuildTag: String = ""

    @Volatile
    private var daemonOutdated: Boolean = false

    @Volatile
    private var lastControllerStatusJson: String = "{}"

    @Volatile
    private var wirelessPairingRequired: Boolean = false

    @Volatile
    private var lastWirelessAdbReachable: Boolean = false

    @Volatile
    private var lastHealthCheckHadUnreachableAdb: Boolean = false

    @Volatile
    private var lastAutoAdbAttemptedPort: Int = -1

    @Volatile
    private var lastOutdatedReplaceTriggerMs: Long = 0L

    @Volatile
    private var staleApkOnDisk: Boolean = false

    @Volatile
    private var attemptedReplaceTag: String = ""

    @Volatile
    private var replaceInFlight: Boolean = false

    @Volatile
    private var lastAttachedPid: Int = -1

    @Volatile
    private var activeReplacePrePid: Int = -1

    @Volatile
    private var lastLaunchedPid: Int = -1

    @Volatile
    private var lastShellStarterOutput: String = ""

    @Volatile
    private var connectMdns: AdbMdns? = null

    @Volatile
    private var pairingMdns: AdbMdns? = null

    private val expectedDaemonTag: String by lazy { computeExpectedDaemonTag() }
    private val adbStartMutex = Mutex()
    private val pendingStandaloneRequests = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val directReleaseLock = Any()
    private var directController: WfdPrivilegedController? = null
    private var appP2pListenFallback: AppP2pListenFallback? = null

    private val binderCallback = object : IWfdShellCallback.Stub() {
        override fun onLog(level: String?, message: String?) {
            callbacks.onLog(level ?: "INFO", message.orEmpty())
        }

        override fun onP2pStateChanged(stateJson: String?) {
            if (!stateJson.isNullOrBlank()) {
                callbacks.onBridgeStatusChanged(recordAndEnrichStatus(stateJson))
            }
        }

        override fun onPeerConnected(
            peerIp: String?,
            peerMac: String?,
            deviceName: String?,
            controlPort: Int,
            isGroupOwner: Boolean
        ) {
            callbacks.onPeerConnected(
                peerIp.orEmpty(),
                peerMac.orEmpty(),
                deviceName.orEmpty(),
                controlPort,
                isGroupOwner
            )
        }
    }

    fun init() {
        HiddenApiCompat.exemptAll()

        ShellBinderProvider.listener = { binder ->
            if (binder != null && binder.pingBinder()) {
                attachShellBinder(binder)
            } else {
                detachShellBinder()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AdbPairingService.callback = AdbPairingService.PairingCallback { success, msg ->
                callbacks.onLog(if (success) "INFO" else "WARN", msg)
                if (success) {
                    wirelessPairingRequired = false
                    lastAutoAdbAttemptedPort = -1
                    scope.launch {
                        startViaWirelessAdb()
                    }
                } else {
                    callbacks.onBridgeStatusChanged(getSummaryJson())
                }
            }
            startWirelessMdnsDiscovery()
        }

        scope.launch {
            val aliveBinder = ShellBinderProvider.getAliveBinder()
            if (aliveBinder != null) {
                attachShellBinder(aliveBinder)
            } else {
                tryConnectStandaloneDaemon()
            }
            callbacks.onBridgeStatusChanged(getSummaryJson())
        }
    }

    fun shutdown(disableWfdFirst: Boolean = false) {
        ShellBinderProvider.listener = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            AdbPairingService.callback = null
            stopWirelessMdnsDiscovery()
        }
        val prevBinder: IWfdShellService?
        val prevMode: BackendMode
        synchronized(binderLock) {
            prevBinder = shellBinderService
            prevMode = backendMode
            shellBinderService = null
            backendMode = BackendMode.NONE
        }
        val prevDirect = synchronized(this) {
            val d = directController
            directController = null
            d
        }
        val prevWriter = standaloneWriter
        val prevSock = standaloneSocket
        standaloneWriter = null
        standaloneSocket = null
        for ((_, d) in pendingStandaloneRequests) {
            d.cancel()
        }
        pendingStandaloneRequests.clear()
        scope.cancel()

        // Offload blocking Binder IPC / socket teardown off the Service.onDestroy() main thread
        kotlin.concurrent.thread(name = "ShizukuBridgeShutdown", isDaemon = true) {
            stopAppP2pListenFallback(shutdownThread = true)
            if (disableWfdFirst) {
                runCatching {
                    when {
                        prevBinder != null && prevBinder.asBinder().pingBinder() ->
                            prevBinder.disableWfdSink()
                        prevWriter != null -> {
                            val req = JSONObject().put("id", "shutdown-disable").put("cmd", "disable").toString()
                            synchronized(prevWriter) {
                                prevWriter.write(req)
                                prevWriter.newLine()
                                prevWriter.flush()
                            }
                        }
                        prevMode == BackendMode.DIRECT_APP || prevDirect != null ->
                            prevDirect?.disableWfdSink()
                    }
                }
            }
            if (prevBinder != null) {
                runCatching { prevBinder.unregisterCallback(binderCallback) }
            }
            runCatching { prevSock?.close() }
            runCatching { prevDirect?.shutdown() }
        }
    }

    private fun attachShellBinder(binder: IBinder) {
        val svc = IWfdShellService.Stub.asInterface(binder) ?: return
        val prevToUnregister: IWfdShellService?
        synchronized(binderLock) {
            val existing = shellBinderService
            if (existing?.asBinder() === binder && binder.pingBinder()) return
            prevToUnregister = existing
            shellBinderService = svc
            backendMode = BackendMode.EMBEDDED_SHELL_BINDER
        }
        if (prevToUnregister != null) {
            runCatching { prevToUnregister.unregisterCallback(binderCallback) }
        }
        runCatching { svc.registerCallback(binderCallback) }
        val rawStatus = runCatching { svc.statusJson }.getOrNull() ?: "{}"
        val parsed = runCatching { JSONObject(rawStatus) }.getOrNull()
        val uid = parsed?.optInt("uid", -1) ?: -1
        val pid = parsed?.optInt("pid", -1) ?: -1
        lastAttachedPid = pid
        lastShellUid = uid
        evaluateDaemonFreshness(parsed)
        val isOutdated = isShellDaemonOutdated()
        detectAndMarkStaleApkIfJustLaunched(pid, uid, isOutdated)
        wirelessPairingRequired = false
        callbacks.onLog("INFO", "Connected to Embedded Shell Binder Daemon (uid=$uid)")
        callbacks.onBridgeStatusChanged(recordAndEnrichStatus(rawStatus))

        if (isOutdated && (uid == 0 || uid == 2000)) {
            if (staleApkOnDisk) {
                callbacks.onLog(
                    "WARN",
                    "Newly launched shell daemon (pid=$pid, ver=$lastDaemonVersion) is still on an older build (expected ver=${StandaloneShellEntry.DAEMON_CODE_VERSION}). Android Studio Apply Changes does not reinstall base.apk, so click Stop and do a full Run in Android Studio to install the updated helper. Using connected uid=$uid helper for now."
                )
            } else {
                callbacks.onLog(
                    "WARN",
                    "Attached background shell daemon (pid=$pid, ver=$lastDaemonVersion) is from an earlier build; updating automatically when ADB is available..."
                )
                val canAutoReplace = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && discoveredWirelessPort in 1..65535) ||
                    getAdbTcpPort() in 1..65535
                if (canAutoReplace && shouldAutoReplaceOutdatedDaemon()) {
                    lastAutoAdbAttemptedPort = -1
                    scope.launch {
                        startViaWirelessAdb(-1, silentNoDaemonHint = true)
                    }
                }
            }
        }
        val hasInitError = !parsed?.optString("error").isNullOrBlank() && parsed?.optString("strategy") == "NONE"
        if ((uid == 0 || uid == 2000) && (!isOutdated || !hasInitError)) {
            callbacks.onPrivilegedShellReady(uid, BackendMode.EMBEDDED_SHELL_BINDER, lastDaemonBuildTag)
        }
    }

    private fun detachShellBinder() {
        val prev = synchronized(binderLock) {
            val old = shellBinderService
            shellBinderService = null
            if (backendMode == BackendMode.EMBEDDED_SHELL_BINDER) {
                backendMode = if (standaloneWriter != null) BackendMode.STANDALONE_SOCKET else BackendMode.NONE
            }
            if (standaloneWriter == null) {
                lastAttachedPid = -1
                lastShellUid = -1
                lastDaemonVersion = -1
                lastDaemonBuildTag = ""
                daemonOutdated = false
            }
            old
        }
        if (prev != null) {
            runCatching { prev.unregisterCallback(binderCallback) }
        }
        callbacks.onBridgeStatusChanged(getSummaryJson())
    }

    fun isShellDaemonConnected(): Boolean {
        val svc = shellBinderService
        if (svc != null && svc.asBinder().pingBinder()) return true
        return standaloneWriter != null && standaloneSocket?.isConnected == true
    }

    fun isShellDaemonOutdated(): Boolean = isShellDaemonConnected() && daemonOutdated

    fun getDiscoveredWirelessAdbPort(): Int = discoveredWirelessPort

    fun getCurrentAdbTcpPort(): Int = getAdbTcpPort()

    fun isWirelessDebuggingSettingEnabled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
        }.getOrDefault(false)
    }

    /**
     * Lightweight resume/wake health check: verifies the privileged shell binder/socket is still alive,
     * checks whether Wireless Debugging (`adb_wifi_enabled`) & loopback ADB ports survived tablet sleep,
     * restarts mDNS discovery if stale, auto-reconnects when ADB is reachable, and flags when the user
     * needs to toggle Wireless Debugging OFF & ON in Developer Options.
     */
    suspend fun verifyHealthAfterResume(sinkActive: Boolean): String = withContext(Dispatchers.IO) {
        val binderSvc = shellBinderService
        if (binderSvc != null && !binderSvc.asBinder().pingBinder()) {
            detachShellBinder()
        }
        val sock = standaloneSocket
        if (sock != null && (!sock.isConnected || runCatching { sock.fileDescriptor == null }.getOrDefault(true))) {
            closeStandaloneSocket()
        }

        if (!isShellDaemonConnected()) {
            val aliveBinder = ShellBinderProvider.getAliveBinder()
            if (aliveBinder != null) {
                attachShellBinder(aliveBinder)
            } else {
                tryConnectStandaloneDaemon()
            }
        }

        val currentBinder = shellBinderService
        if (currentBinder != null && currentBinder.asBinder().pingBinder()) {
            val freshRaw = runCatching { currentBinder.statusJson }.getOrNull()
            if (!freshRaw.isNullOrBlank() && freshRaw != "{}") {
                lastControllerStatusJson = freshRaw
                evaluateDaemonFreshness(runCatching { JSONObject(freshRaw) }.getOrNull())
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val adbWifiOn = isWirelessDebuggingSettingEnabled()
            val prevPort = discoveredWirelessPort
            val prevPortAlive = prevPort in 1..65535 && isLoopbackPortReachable(prevPort)
            if (prevPort > 0 && !prevPortAlive) {
                discoveredWirelessPort = -1
                lastAutoAdbAttemptedPort = -1
                stopWirelessMdnsDiscovery()
                startWirelessMdnsDiscovery()
                if (adbWifiOn) delay(550L)
            } else if (!isShellDaemonConnected()) {
                stopWirelessMdnsDiscovery()
                startWirelessMdnsDiscovery()
                if (adbWifiOn) delay(450L)
            }
        }

        val port = discoveredWirelessPort
        val sysPort = getAdbTcpPort()
        val adbReachable = (port in 1..65535 && isLoopbackPortReachable(port)) ||
            (sysPort in 1..65535 && isLoopbackPortReachable(sysPort))
        lastWirelessAdbReachable = adbReachable

        if (!isShellDaemonConnected() && adbReachable && !wirelessPairingRequired) {
            callbacks.onLog("INFO", "Wake health check: helper disconnected after sleep, reconnecting via Wireless ADB...")
            startViaWirelessAdb(
                manualPort = if (port in 1..65535) port else -1,
                silentNoDaemonHint = true
            )
        }

        val daemonNowAlive = isShellDaemonConnected()
        val parsed = runCatching { JSONObject(lastControllerStatusJson) }.getOrNull()
        val strat = parsed?.optString("strategy", "NONE").orEmpty()
        val wfdOk = strat == "SHELL_SET_WFD_INFO" ||
            strat == "ROOT_SET_WFD_INFO" ||
            strat == "DIRECT_SET_WFD_INFO" ||
            strat == "SHELL_VENDOR_ELEMENTS_WFD_IE"
        lastHealthCheckHadUnreachableAdb =
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) &&
                ((!daemonNowAlive && !adbReachable) || (sinkActive && !wfdOk && !adbReachable))

        getSummaryJson()
    }

    fun startWirelessMdnsDiscovery() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (connectMdns == null) {
            connectMdns = AdbMdns(context, AdbMdns.TLS_CONNECT) { port ->
                discoveredWirelessPort = port
                if (port > 0) {
                    callbacks.onLog("INFO", "Wireless Debugging ADB port detected: $port")
                    val shouldAutoReplace = shouldAutoReplaceOutdatedDaemon()
                    if ((!isShellDaemonConnected() && port != lastAutoAdbAttemptedPort) || shouldAutoReplace) {
                        lastAutoAdbAttemptedPort = port
                        scope.launch {
                            startViaWirelessAdb(port, silentNoDaemonHint = true)
                        }
                    }
                }
                callbacks.onBridgeStatusChanged(getSummaryJson())
            }.also { it.start() }
        }
        if (pairingMdns == null) {
            pairingMdns = AdbMdns(context, AdbMdns.TLS_PAIRING) { port ->
                discoveredPairingPort = port
                if (port > 0) {
                    callbacks.onLog("INFO", "Wireless Debugging Pairing port detected: $port")
                }
                callbacks.onBridgeStatusChanged(getSummaryJson())
            }.also { it.start() }
        }
    }

    private fun stopWirelessMdnsDiscovery() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            connectMdns?.stop()
            pairingMdns?.stop()
        }
        connectMdns = null
        pairingMdns = null
    }

    /**
     * Opens the Android Developer Options screen scrolled near Wireless Debugging when supported.
     */
    fun openDeveloperOptions() {
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            }
        }
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            if (it is ActivityNotFoundException) {
                callbacks.onLog("WARN", "Developer Options not enabled yet on this device (tap Build Number 7x in About Tablet)")
            } else {
                callbacks.onLog("WARN", "Could not open Developer Options: ${it.message}")
            }
        }
    }

    /**
     * Starts the Android 11+ foreground pairing notification with inline RemoteInput reply.
     */
    fun startPairingNotification(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callbacks.onLog("WARN", "Wireless Debugging pairing requires Android 11+ (API 30+)")
            return false
        }
        startWirelessMdnsDiscovery()
        val intent = AdbPairingService.startIntent(context)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            callbacks.onLog("INFO", "Pairing notification started; open Developer Options -> Wireless Debugging -> Pair device with pairing code")
            true
        }.getOrElse { t ->
            callbacks.onLog("ERROR", "Failed starting AdbPairingService: ${t.message}")
            false
        }
    }

    /**
     * Performs Android 11+ Wireless Debugging pairing directly using embedded SPAKE2-Ed25519.
     */
    suspend fun pairWirelessAdb(code: String, manualPort: Int = -1): Boolean = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callbacks.onLog("WARN", "Wireless Debugging pairing requires Android 11+ (API 30+)")
            return@withContext false
        }
        val cleanCode = code.trim()
        if (cleanCode.isEmpty()) {
            callbacks.onLog("WARN", "Enter the 6-digit Wireless Debugging pairing code first")
            return@withContext false
        }

        startWirelessMdnsDiscovery()
        var targetPort = if (manualPort in 1..65535) manualPort else discoveredPairingPort
        if (targetPort !in 1..65535) {
            callbacks.onLog("INFO", "Searching for Wireless Debugging pairing service via mDNS...")
            val deadline = System.currentTimeMillis() + 4000L
            while (System.currentTimeMillis() < deadline && discoveredPairingPort !in 1..65535) {
                delay(150L)
            }
            targetPort = discoveredPairingPort
        }
        if (targetPort !in 1..65535) {
            callbacks.onLog("ERROR", "No pairing port found. Keep 'Pair device with pairing code' dialog open or enter the port manually.")
            return@withContext false
        }

        val ok = runCatching {
            val key = AdbIdentityProvider.getKey(context)
            AdbPairingClient("127.0.0.1", targetPort, cleanCode, key).use { it.start() }
        }.getOrElse { t ->
            callbacks.onLog("ERROR", "Wireless ADB pairing failed on port $targetPort: ${t.message}")
            false
        }

        if (ok) {
            wirelessPairingRequired = false
            lastAutoAdbAttemptedPort = -1
            callbacks.onLog("INFO", "Wireless Debugging paired on port $targetPort! Starting embedded shell daemon...")
            startViaWirelessAdb()
        } else {
            callbacks.onLog("WARN", "Wireless Debugging pairing failed; verify 6-digit code and port")
        }
        ok
    }

    /**
     * Automatically starts [StandaloneShellEntry] (`uid=2000`) through our embedded ADB client:
     *   - API 30+: discovers `_adb-tls-connect._tcp` via mDNS (TLSv1.3) or uses [manualPort]
     *   - API 23–29 (or fallback): uses `service.adb.tcp.port` / `persist.adb.tcp.port` / loopback `:5555` (`A_AUTH`)
     */
    suspend fun startViaWirelessAdb(
        manualPort: Int = -1,
        silentNoDaemonHint: Boolean = false,
        forceRestart: Boolean = false
    ): Boolean = withContext(Dispatchers.IO) {
        adbStartMutex.withLock {
            val outdated = isShellDaemonOutdated()
            if (!forceRestart && outdated && (staleApkOnDisk || attemptedReplaceTag == expectedDaemonTag)) {
                if (!staleApkOnDisk) {
                    staleApkOnDisk = true
                    callbacks.onBridgeStatusChanged(getSummaryJson())
                }
                if (!silentNoDaemonHint) {
                    callbacks.onLog(
                        "WARN",
                        "Shell helper APK on disk is still from an earlier build (Android Studio Apply Changes skips reinstalling base.apk). Click Stop and do a full Run in Android Studio to install ver=${StandaloneShellEntry.DAEMON_CODE_VERSION}; using existing helper for now."
                    )
                }
                return@withLock isShellDaemonConnected()
            }
            val replacing = forceRestart || outdated
            if (isShellDaemonConnected() && !replacing) {
                if (!silentNoDaemonHint) {
                    callbacks.onLog("INFO", "Embedded shell daemon is already connected")
                }
                return@withLock true
            }

            var port = if (manualPort in 1..65535) manualPort else -1

            if (port !in 1..65535 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startWirelessMdnsDiscovery()
                val verified = connectMdns?.verifyActivePort() ?: -1
                if (verified in 1..65535) {
                    discoveredWirelessPort = verified
                } else if (discoveredWirelessPort > 0 && !isLoopbackPortReachable(discoveredWirelessPort)) {
                    discoveredWirelessPort = -1
                }
                port = discoveredWirelessPort
                if (port !in 1..65535) {
                    val deadline = System.currentTimeMillis() + 3500L
                    while (System.currentTimeMillis() < deadline && discoveredWirelessPort !in 1..65535) {
                        delay(150L)
                    }
                    port = discoveredWirelessPort
                }
            }

            if (port !in 1..65535) {
                val sysPort = getAdbTcpPort()
                if (sysPort in 1..65535) {
                    port = sysPort
                } else if (isLoopbackPortReachable(5555)) {
                    port = 5555
                }
            }

            if (port !in 1..65535) {
                if (!silentNoDaemonHint) {
                    val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        "Enable Wireless Debugging in Developer Options (and pair once) or specify the ADB port."
                    } else {
                        "On Android 6–10, run 'adb tcpip 5555' once from PC (or use Root / copy the 1-line ADB shell command)."
                    }
                    callbacks.onLog("WARN", "No local ADB daemon port found. $hint")
                }
                return@withLock false
            }

            if (replacing) {
                activeReplacePrePid = lastAttachedPid
                lastLaunchedPid = -1
                attemptedReplaceTag = expectedDaemonTag
                replaceInFlight = true
                lastOutdatedReplaceTriggerMs = System.currentTimeMillis()
                callbacks.onLog("INFO", "Replacing outdated shell daemon with current build ($expectedDaemonTag)...")
            } else {
                lastLaunchedPid = -1
            }
            callbacks.onLog("INFO", "Connecting embedded ADB client to 127.0.0.1:$port...")
            val staleBinder = if (replacing) shellBinderService?.asBinder() else null
            if (replacing && standaloneWriter != null) {
                closeStandaloneSocket()
            }
            val cmd = buildInternalDaemonLaunchCommand()
            lastShellStarterOutput = ""
            val launched = runCatching {
                val key = AdbIdentityProvider.getKey(context)
                AdbClient("127.0.0.1", port, key).use { client ->
                    client.connect()
                    val outBuf = StringBuilder()
                    client.shellCommand(cmd) { chunk ->
                        outBuf.append(String(chunk, Charsets.UTF_8))
                    }
                    val text = outBuf.toString().trim()
                    lastShellStarterOutput = text
                    if (text.isNotEmpty()) {
                        val hasFailure = text.contains("alive=0") ||
                            text.contains("Exception", ignoreCase = true) ||
                            text.contains("failed", ignoreCase = true) ||
                            text.contains("Error", ignoreCase = true)
                        val level = if (hasFailure) "WARN" else "DEBUG"
                        for (line in text.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.take(25)) {
                            callbacks.onLog(level, "ADB daemon: $line")
                        }
                    }
                }
                true
            }.getOrElse { t ->
                val msg = t.message.orEmpty()
                if (t is AdbTlsAuthRejectedException ||
                    t is SSLException ||
                    msg.contains("SSL", ignoreCase = true) ||
                    msg.contains("alert", ignoreCase = true) ||
                    msg.contains("handshake", ignoreCase = true) ||
                    msg.contains("TLS", ignoreCase = true)
                ) {
                    wirelessPairingRequired = true
                    callbacks.onLog(
                        "WARN",
                        "ADB port $port rejected TLS (not paired yet); tap 'Pair via Notification + Settings' once to pair"
                    )
                } else {
                    callbacks.onLog("ERROR", "Embedded ADB start failed on 127.0.0.1:$port: $msg")
                }
                callbacks.onBridgeStatusChanged(getSummaryJson())
                false
            }

            replaceInFlight = false
            if (!launched || lastShellStarterOutput.contains("alive=0")) {
                if (replacing) attemptedReplaceTag = ""
            } else {
                lastLaunchedPid = parseLaunchedPid(lastShellStarterOutput)
            }
            if (!launched) return@withLock false
            if (staleBinder != null) {
                ShellBinderProvider.invalidateBinder(staleBinder)
                if (shellBinderService?.asBinder() === staleBinder) {
                    detachShellBinder()
                }
            }
            wirelessPairingRequired = false
            waitForDaemonConnection(previousBinder = staleBinder)
        }
    }

    /**
     * Starts [StandaloneShellEntry] (`uid=0`) on rooted tablets via `su` without requiring any external manager app.
     */
    suspend fun startViaRoot(forceRestart: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        adbStartMutex.withLock {
            val outdated = isShellDaemonOutdated()
            if (!forceRestart && outdated && (staleApkOnDisk || attemptedReplaceTag == expectedDaemonTag)) {
                if (!staleApkOnDisk) {
                    staleApkOnDisk = true
                    callbacks.onBridgeStatusChanged(getSummaryJson())
                }
                callbacks.onLog(
                    "WARN",
                    "Shell helper APK on disk is still from an earlier build (Android Studio Apply Changes skips reinstalling base.apk). Click Stop and do a full Run in Android Studio to install ver=${StandaloneShellEntry.DAEMON_CODE_VERSION}; using existing helper for now."
                )
                return@withLock isShellDaemonConnected()
            }
            val replacing = forceRestart || outdated
            if (isShellDaemonConnected() && !replacing) return@withLock true
            if (!isRooted()) {
                callbacks.onLog("WARN", "No 'su' binary found; tablet is not rooted")
                return@withLock false
            }

            if (replacing) {
                activeReplacePrePid = lastAttachedPid
                lastLaunchedPid = -1
                attemptedReplaceTag = expectedDaemonTag
                replaceInFlight = true
                lastOutdatedReplaceTriggerMs = System.currentTimeMillis()
            } else {
                lastLaunchedPid = -1
            }
            val staleBinder = if (replacing) shellBinderService?.asBinder() else null
            if (replacing && standaloneWriter != null) {
                closeStandaloneSocket()
            }
            val cmd = buildInternalDaemonLaunchCommand()
            lastShellStarterOutput = ""
            val ok = runCatching {
                val proc = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
                val out = proc.inputStream.bufferedReader().readText().trim()
                val err = proc.errorStream.bufferedReader().readText().trim()
                val exitCode = proc.waitFor()
                val combined = listOf(out, err).filter { it.isNotEmpty() }.joinToString("\n")
                lastShellStarterOutput = combined
                if (combined.isNotEmpty()) {
                    val lvl = if (combined.contains("alive=0") || exitCode != 0) "WARN" else "DEBUG"
                    for (line in combined.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.take(25)) {
                        callbacks.onLog(lvl, "Root daemon: $line")
                    }
                }
                exitCode == 0
            }.getOrElse { t ->
                callbacks.onLog("ERROR", "Root launch failed: ${t.message}")
                false
            }
            replaceInFlight = false
            if (!ok || lastShellStarterOutput.contains("alive=0")) {
                if (replacing) attemptedReplaceTag = ""
            } else {
                lastLaunchedPid = parseLaunchedPid(lastShellStarterOutput)
            }
            if (!ok) return@withLock false
            if (staleBinder != null) {
                ShellBinderProvider.invalidateBinder(staleBinder)
                if (shellBinderService?.asBinder() === staleBinder) {
                    detachShellBinder()
                }
            }
            waitForDaemonConnection(previousBinder = staleBinder)
        }
    }

    private suspend fun waitForDaemonConnection(previousBinder: IBinder? = null): Boolean {
        val exitedImmediately = lastShellStarterOutput.contains("alive=0")
        val deadline = System.currentTimeMillis() + if (exitedImmediately) 1500L else 6500L
        while (System.currentTimeMillis() < deadline) {
            val existingBinder = shellBinderService?.asBinder()
            if (existingBinder != null && existingBinder !== previousBinder && existingBinder.pingBinder() && (!daemonOutdated || staleApkOnDisk)) {
                return true
            }
            val alive = ShellBinderProvider.getAliveBinder()
            if (alive != null && alive !== previousBinder) {
                attachShellBinder(alive)
                if (!daemonOutdated || staleApkOnDisk || previousBinder != null) {
                    return true
                }
            }
            if (tryConnectStandaloneDaemon() && (!daemonOutdated || staleApkOnDisk)) {
                callbacks.onBridgeStatusChanged(getSummaryJson())
                return true
            }
            delay(200L)
        }
        val msg = if (exitedImmediately) {
            "Embedded shell daemon exited on launch (alive=0); inspect the 'ADB daemon:' lines above"
        } else {
            "Launched shell process, waiting for Binder handshake (tap 'Refresh' or inspect 'ADB daemon:' lines)"
        }
        callbacks.onLog("WARN", msg)
        return false
    }

    suspend fun probeAndEnableWfd(
        deviceName: String,
        ctrlPort: Int,
        maxThroughputMbps: Int,
        createGroup: Boolean,
        p2pBand: String = "auto_5ghz",
        preservePersistentGroups: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        val binderSvc = shellBinderService ?: ShellBinderProvider.getAliveBinder()?.also { attachShellBinder(it) }?.let { shellBinderService }
        if (binderSvc != null && binderSvc.asBinder().pingBinder()) {
            // Cleanly stop/unregister any unprivileged in-app WifiP2pManager channel before
            // the privileged shell daemon configures WFD IEs + P2P listen on the same service.
            stopAppP2pListenFallback(shutdownThread = false)
            releaseDirectControllerSync()
            backendMode = BackendMode.EMBEDDED_SHELL_BINDER
            if (lastDaemonVersion !in 1..9) {
                runCatching { binderSvc.setPreservePersistentP2pGroup(preservePersistentGroups) }
            }
            val canTryWithBand = lastDaemonVersion !in 1..7
            var raw = if (canTryWithBand) {
                runCatching {
                    binderSvc.enableWfdSinkWithBand(deviceName, ctrlPort, maxThroughputMbps, createGroup, p2pBand)
                }.getOrNull()
            } else {
                null
            }
            if (raw.isNullOrBlank()) {
                raw = runCatching {
                    binderSvc.enableWfdSink(deviceName, ctrlPort, maxThroughputMbps, createGroup)
                }.getOrNull()
            }
            if (!raw.isNullOrBlank()) {
                maybeActivateAppP2pListenFallback(raw, createGroup)
                return@withContext recordAndEnrichStatus(raw)
            }
            detachShellBinder()
        }

        if (tryConnectStandaloneDaemon()) {
            stopAppP2pListenFallback(shutdownThread = false)
            releaseDirectControllerSync()
            backendMode = BackendMode.STANDALONE_SOCKET
            val resp = sendStandaloneCommand(JSONObject().apply {
                put("cmd", "enable")
                put("deviceName", deviceName)
                put("ctrlPort", ctrlPort)
                put("maxThroughputMbps", maxThroughputMbps)
                put("createGroup", createGroup)
                put("p2pBand", p2pBand)
                put("preservePersistentGroups", preservePersistentGroups)
            })
            if (resp != null) {
                val raw = resp.optJSONObject("data")?.toString() ?: "{}"
                maybeActivateAppP2pListenFallback(raw, createGroup)
                return@withContext recordAndEnrichStatus(raw)
            }
        }

        stopAppP2pListenFallback(shutdownThread = false)
        backendMode = BackendMode.DIRECT_APP
        val direct = getOrCreateDirectController()
        direct.setPreservePersistentGroups(preservePersistentGroups)
        val raw = direct.enableWfdSink(deviceName, ctrlPort, maxThroughputMbps, createGroup, p2pBand)
        return@withContext recordAndEnrichStatus(raw)
    }

    suspend fun setPreservePersistentP2pGroup(preserve: Boolean): String = withContext(Dispatchers.IO) {
        val binderSvc = shellBinderService
        val raw = when {
            binderSvc != null && binderSvc.asBinder().pingBinder() -> {
                if (lastDaemonVersion in 1..9) {
                    lastControllerStatusJson
                } else {
                    runCatching {
                        binderSvc.setPreservePersistentP2pGroup(preserve)
                    }.getOrNull() ?: lastControllerStatusJson
                }
            }
            standaloneWriter != null -> {
                if (lastDaemonVersion in 1..9) {
                    lastControllerStatusJson
                } else {
                    sendStandaloneCommand(JSONObject().apply {
                        put("cmd", "setPreservePersistentP2pGroup")
                        put("preserve", preserve)
                    })?.optJSONObject("data")?.toString() ?: lastControllerStatusJson
                }
            }
            else -> {
                directController?.let {
                    it.setPreservePersistentGroups(preserve)
                    it.getStatusJson()
                } ?: lastControllerStatusJson
            }
        }
        recordAndEnrichStatus(raw)
    }

    suspend fun setLowLatencyBoost(active: Boolean): String = withContext(Dispatchers.IO) {
        val pkg = context.packageName
        val appUid = Process.myUid()
        val binderSvc = shellBinderService
        val raw = when {
            binderSvc != null && binderSvc.asBinder().pingBinder() -> {
                if (lastDaemonVersion in 1..7) {
                    lastControllerStatusJson
                } else {
                    runCatching {
                        binderSvc.setLowLatencySessionBoost(active, pkg, appUid)
                    }.getOrNull() ?: lastControllerStatusJson
                }
            }
            standaloneWriter != null -> {
                if (lastDaemonVersion in 1..7) {
                    lastControllerStatusJson
                } else {
                    sendStandaloneCommand(JSONObject().apply {
                        put("cmd", "boost")
                        put("active", active)
                        put("appPackage", pkg)
                        put("appUid", appUid)
                    })?.optJSONObject("data")?.toString() ?: lastControllerStatusJson
                }
            }
            else -> directController?.setLowLatencySessionBoost(active, pkg, appUid) ?: lastControllerStatusJson
        }
        recordAndEnrichStatus(raw)
    }

    suspend fun disableWfd(): String = withContext(Dispatchers.IO) {
        stopAppP2pListenFallback(shutdownThread = false)
        val raw = when (backendMode) {
            BackendMode.EMBEDDED_SHELL_BINDER -> runCatching { shellBinderService?.disableWfdSink() }.getOrNull() ?: "{}"
            BackendMode.STANDALONE_SOCKET -> sendStandaloneCommand(JSONObject().put("cmd", "disable"))
                ?.optJSONObject("data")?.toString() ?: "{}"
            BackendMode.DIRECT_APP -> directController?.disableWfdSink() ?: "{}"
            BackendMode.NONE -> "{}"
        }
        recordAndEnrichStatus(raw)
    }

    suspend fun discoverPeers(): String = withContext(Dispatchers.IO) {
        val binderSvc = shellBinderService
        val raw = when {
            binderSvc != null && binderSvc.asBinder().pingBinder() -> {
                releaseDirectControllerSync()
                val res = runCatching { binderSvc.discoverPeers() }.getOrNull() ?: "{}"
                maybeActivateAppP2pListenFallback(res, createGroup = false)
                res
            }
            standaloneWriter != null -> {
                releaseDirectControllerSync()
                val res = sendStandaloneCommand(JSONObject().put("cmd", "discover"))
                    ?.optJSONObject("data")?.toString() ?: "{}"
                maybeActivateAppP2pListenFallback(res, createGroup = false)
                res
            }
            else -> {
                stopAppP2pListenFallback(shutdownThread = false)
                getOrCreateDirectController().discoverPeers()
            }
        }
        recordAndEnrichStatus(raw)
    }

    suspend fun resolvePeerIp(interfaceHint: String = ""): String = withContext(Dispatchers.IO) {
        val binderSvc = shellBinderService
        when {
            binderSvc != null && binderSvc.asBinder().pingBinder() -> {
                releaseDirectControllerSync()
                runCatching { binderSvc.resolvePeerIp(interfaceHint) }.getOrNull().orEmpty()
            }
            standaloneWriter != null -> {
                releaseDirectControllerSync()
                sendStandaloneCommand(
                    JSONObject().put("cmd", "resolvePeerIp").put("interfaceHint", interfaceHint)
                )?.optJSONObject("data")?.optString("peerIp").orEmpty()
            }
            else -> getOrCreateDirectController().resolvePeerIp(interfaceHint)
        }
    }

    suspend fun pokeP2p(
        discoveryStopped: Boolean = false,
        connectionFailed: Boolean = false
    ): Unit = withContext(Dispatchers.IO) {
        val binderSvc = shellBinderService
        when {
            binderSvc != null && binderSvc.asBinder().pingBinder() -> {
                runCatching { binderSvc.pokeP2p(discoveryStopped, connectionFailed) }
                if (discoveryStopped && isAppP2pListenFallbackActive()) {
                    getOrCreateAppP2pListenFallback().resumeIfNeeded()
                }
            }
            standaloneWriter != null -> {
                sendStandaloneCommand(
                    JSONObject()
                        .put("cmd", "poke")
                        .put("discoveryStopped", discoveryStopped)
                        .put("connectionFailed", connectionFailed)
                )
                if (discoveryStopped && isAppP2pListenFallbackActive()) {
                    getOrCreateAppP2pListenFallback().resumeIfNeeded()
                }
            }
            else -> {
                directController?.pokeP2p(
                    discoveryStopped = discoveryStopped,
                    connectionFailed = connectionFailed
                )
            }
        }
    }

    fun getSummaryJson(): String {
        val binderSvc = shellBinderService
        val raw = when {
            binderSvc != null && binderSvc.asBinder().pingBinder() ->
                runCatching { binderSvc.statusJson }.getOrNull()
            standaloneWriter != null ->
                lastControllerStatusJson
            else ->
                directController?.getStatusJson() ?: lastControllerStatusJson
        }
        val effective = if (!raw.isNullOrBlank() && raw != "{}") raw else lastControllerStatusJson
        return enrichStatusJson(effective)
    }

    private fun recordAndEnrichStatus(rawJson: String): String {
        val trimmed = rawJson.trim()
        if (trimmed.isNotEmpty() && trimmed != "{}") {
            val parsed = runCatching { JSONObject(trimmed) }.getOrNull()
            if (parsed != null && (parsed.has("strategy") || parsed.has("uid"))) {
                lastControllerStatusJson = trimmed
                evaluateDaemonFreshness(parsed)
            }
        }
        val effective = if (trimmed.isNotEmpty() && trimmed != "{}") trimmed else lastControllerStatusJson
        return enrichStatusJson(effective)
    }

    private fun evaluateDaemonFreshness(obj: JSONObject?) {
        if (obj == null) return
        val uid = obj.optInt("uid", -1)
        if (uid != 0 && uid != 2000) return
        val ver = obj.optInt("daemonVersion", 0)
        val tag = obj.optString("daemonBuildTag", "")
        lastDaemonVersion = ver
        lastDaemonBuildTag = tag
        daemonOutdated = (ver != StandaloneShellEntry.DAEMON_CODE_VERSION) || (tag != expectedDaemonTag)
    }

    private fun shouldAutoReplaceOutdatedDaemon(): Boolean {
        return isShellDaemonOutdated() &&
            !staleApkOnDisk &&
            !adbStartMutex.isLocked &&
            attemptedReplaceTag != expectedDaemonTag &&
            (System.currentTimeMillis() - lastOutdatedReplaceTriggerMs > 8000L)
    }

    private fun parseLaunchedPid(output: String): Int {
        val m = Regex("""MIRACAST_SHELL_LAUNCHED\s+pid=\[([0-9\s]+)\]""").find(output) ?: return -1
        val tokens = m.groupValues[1].trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return tokens.firstOrNull()?.toIntOrNull() ?: -1
    }

    private fun detectAndMarkStaleApkIfJustLaunched(pid: Int, uid: Int, isOutdated: Boolean): Boolean {
        if (!isOutdated) {
            staleApkOnDisk = false
            attemptedReplaceTag = ""
            return false
        }
        if (uid != 0 && uid != 2000) return false
        val matchesJustLaunched = pid > 0 && lastLaunchedPid > 0 && pid == lastLaunchedPid
        val pidChangedFromPre = pid > 0 && activeReplacePrePid > 0 && pid != activeReplacePrePid
        val attachedDuringLaunch = replaceInFlight && pid > 0 && pid != activeReplacePrePid
        if (attemptedReplaceTag == expectedDaemonTag && (matchesJustLaunched || pidChangedFromPre || attachedDuringLaunch)) {
            staleApkOnDisk = true
        }
        return staleApkOnDisk
    }

    @Suppress("DEPRECATION")
    private fun computeExpectedDaemonTag(): String {
        val pkgInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        val updateTime = pkgInfo?.lastUpdateTime ?: 0L
        val cpHash = buildApkClasspath().hashCode().toUInt().toString(16)
        return "${StandaloneShellEntry.DAEMON_CODE_VERSION}_${updateTime}_$cpHash"
    }

    private fun buildApkClasspath(): String {
        val info = context.applicationInfo
        val splits = info.splitSourceDirs?.filter { it.isNotBlank() }.orEmpty()
        return (listOfNotNull(info.sourceDir) + splits).distinct().joinToString(":")
    }

    fun buildAdbLaunchCommand(): String {
        val pkg = context.packageName
        val cp = buildApkClasspath()
        val appUid = Process.myUid()
        return "adb shell \"nohup /system/bin/app_process -Djava.class.path=$cp /system/bin --nice-name=miracast_wfd ${StandaloneShellEntry::class.java.name} $appUid $pkg $expectedDaemonTag </dev/null >$SHELL_DAEMON_LOG_PATH 2>&1 &\""
    }

    private fun buildInternalDaemonLaunchCommand(): String {
        val cp = buildApkClasspath()
        val uid = Process.myUid()
        val pkg = context.packageName
        val cls = StandaloneShellEntry::class.java.name
        val logFile = SHELL_DAEMON_LOG_PATH
        return "trap '' HUP; LOGF=$logFile; if [ -e \"\$LOGF\" ] && [ ! -w \"\$LOGF\" ]; then LOGF=${logFile}.\$(id -u); fi; rm -f \"\$LOGF\" 2>/dev/null || true; " +
            "OLD_P=\$(pidof miracast_wfd 2>/dev/null || pgrep -x miracast_wfd 2>/dev/null || true); " +
            "if [ -n \"\$OLD_P\" ]; then kill \$OLD_P 2>/dev/null || true; sleep 0.25; " +
            "OLD_P2=\$(pidof miracast_wfd 2>/dev/null || pgrep -x miracast_wfd 2>/dev/null || true); " +
            "if [ -n \"\$OLD_P2\" ]; then kill -9 \$OLD_P2 2>/dev/null || true; sleep 0.1; fi; fi; " +
            "if command -v setsid >/dev/null 2>&1; then S='setsid'; else S='nohup'; fi; " +
            "CLASSPATH=\"$cp\" \$S /system/bin/app_process -Djava.class.path=\"$cp\" /system/bin --nice-name=miracast_wfd $cls $uid $pkg $expectedDaemonTag </dev/null >\"\$LOGF\" 2>&1 & " +
            "SP=\$!; P=\"\"; i=0; while [ \$i -lt 14 ]; do " +
            "P=\$(pidof miracast_wfd 2>/dev/null || pgrep -x miracast_wfd 2>/dev/null || true); " +
            "if [ -n \"\$P\" ]; then break; fi; " +
            "sleep 0.12; i=\$((i + 1)); done; " +
            "if [ -z \"\$P\" ] && [ -n \"\$SP\" ] && kill -0 \"\$SP\" 2>/dev/null; then P=\"\$SP\"; fi; " +
            "if [ -n \"\$P\" ]; then A=1; else A=0; fi; " +
            "echo \"MIRACAST_SHELL_LAUNCHED pid=[\$P] alive=\$A\"; " +
            "tail -n 40 \"\$LOGF\" 2>/dev/null || true"
    }

    private fun enrichStatusJson(rawJson: String): String {
        val obj = runCatching { JSONObject(rawJson) }.getOrElse { JSONObject() }
        evaluateDaemonFreshness(obj)
        val binderAlive = shellBinderService?.asBinder()?.pingBinder() == true
        val standaloneAlive = standaloneWriter != null && standaloneSocket?.isConnected == true
        val daemonAlive = binderAlive || standaloneAlive
        val outdatedNow = daemonAlive && daemonOutdated
        val adbWifiOn = isWirelessDebuggingSettingEnabled()
        val strat = obj.optString("strategy", "NONE")
        val wfdOk = strat == "SHELL_SET_WFD_INFO" ||
            strat == "ROOT_SET_WFD_INFO" ||
            strat == "DIRECT_SET_WFD_INFO" ||
            strat == "SHELL_VENDOR_ELEMENTS_WFD_IE"
        val sleepRecoveryWarning = when {
            Build.VERSION.SDK_INT < Build.VERSION_CODES.R -> ""
            !daemonAlive && !adbWifiOn ->
                "Wireless Debugging is OFF (common after tablet sleep) and the Miracast helper disconnected. Open Developer Options, toggle Wireless Debugging OFF & ON, then return here."
            !daemonAlive && !lastWirelessAdbReachable && (discoveredWirelessPort <= 0 || lastHealthCheckHadUnreachableAdb) ->
                "Wireless Debugging / Miracast helper is unreachable (common after tablet sleep). Open Developer Options, toggle Wireless Debugging OFF and back ON, then tap Reconnect Helper."
            daemonAlive && !wfdOk && !adbWifiOn && lastHealthCheckHadUnreachableAdb ->
                "Miracast Wi-Fi Direct beacon is unreachable after sleep. Open Developer Options, toggle Wireless Debugging OFF & ON, then tap Restart Receiver."
            else -> ""
        }
        obj.put("backendMode", backendMode.name)
        obj.put("shellBinderConnected", binderAlive)
        obj.put("standaloneConnected", standaloneAlive)
        obj.put("shellDaemonConnected", daemonAlive)
        obj.put("daemonVersion", if (daemonAlive) lastDaemonVersion else -1)
        obj.put("expectedDaemonVersion", StandaloneShellEntry.DAEMON_CODE_VERSION)
        obj.put("daemonBuildTag", if (daemonAlive) lastDaemonBuildTag else "")
        obj.put("daemonOutdated", outdatedNow)
        obj.put("staleApkOnDisk", daemonAlive && outdatedNow && staleApkOnDisk)
        obj.put("shellUid", if (daemonAlive) lastShellUid else -1)
        obj.put("wirelessAdbPort", discoveredWirelessPort)
        obj.put("pairingAdbPort", discoveredPairingPort)
        obj.put("wirelessPairingRequired", wirelessPairingRequired)
        obj.put("adbWifiEnabled", adbWifiOn)
        obj.put("wirelessAdbReachable", lastWirelessAdbReachable)
        obj.put("sleepRecoveryWarning", sleepRecoveryWarning)
        obj.put("adbTcpPort", getAdbTcpPort())
        obj.put("isRooted", isRooted())
        obj.put("supportsWirelessDebugging", Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        obj.put("adbCommand", buildAdbLaunchCommand())
        obj.put("appSdk", Build.VERSION.SDK_INT)
        obj.put("deviceModel", "${Build.MANUFACTURER} ${Build.MODEL}")
        obj.put("appP2pListenFallback", isAppP2pListenFallbackActive())
        return obj.toString()
    }

    @SuppressLint("PrivateApi")
    private fun getAdbTcpPort(): Int {
        return runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            val getInt = sp.getMethod("getInt", String::class.java, Int::class.javaPrimitiveType)
            var port = (getInt.invoke(null, "service.adb.tcp.port", -1) as? Int) ?: -1
            if (port <= 0) {
                port = (getInt.invoke(null, "persist.adb.tcp.port", -1) as? Int) ?: -1
            }
            port
        }.getOrDefault(-1)
    }

    private fun isRooted(): Boolean {
        val candidates = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su", "/vendor/bin/su")
        if (candidates.any { File(it).exists() }) return true
        val path = System.getenv("PATH") ?: return false
        return path.split(File.pathSeparatorChar).any { dir ->
            dir.isNotEmpty() && File(dir, "su").exists()
        }
    }

    private fun isLoopbackPortReachable(port: Int): Boolean {
        return try {
            Socket().use {
                it.connect(InetSocketAddress("127.0.0.1", port), 200)
                true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun releaseDirectControllerSync() {
        synchronized(directReleaseLock) {
            val prev = synchronized(this) {
                val d = directController
                directController = null
                d
            } ?: return
            runCatching { prev.disableWfdSink() }
            runCatching { prev.shutdown() }
        }
    }

    private fun getOrCreateDirectController(): WfdPrivilegedController {
        directController?.let { return it }
        return synchronized(this) {
            directController ?: WfdPrivilegedController(
                context.applicationContext,
                object : WfdPrivilegedController.Listener {
                    override fun onLog(level: String, message: String) {
                        callbacks.onLog(level, message)
                    }

                    override fun onP2pStateChanged(stateJson: String) {
                        callbacks.onBridgeStatusChanged(recordAndEnrichStatus(stateJson))
                    }

                    override fun onPeerConnected(
                        peerIp: String,
                        peerMac: String,
                        deviceName: String,
                        controlPort: Int,
                        isGroupOwner: Boolean
                    ) {
                        callbacks.onPeerConnected(peerIp, peerMac, deviceName, controlPort, isGroupOwner)
                    }
                }
            ).also { directController = it }
        }
    }

    @Synchronized
    private fun tryConnectStandaloneDaemon(): Boolean {
        if (standaloneWriter != null && standaloneSocket?.isConnected == true) return true
        closeStandaloneSocket()
        return try {
            val sock = LocalSocket()
            sock.connect(LocalSocketAddress(StandaloneShellEntry.SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
            val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, Charsets.UTF_8))
            val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.UTF_8))
            standaloneSocket = sock
            standaloneWriter = writer
            if (shellBinderService == null) {
                backendMode = BackendMode.STANDALONE_SOCKET
            }
            callbacks.onLog("INFO", "Connected to standalone ADB socket (@${StandaloneShellEntry.SOCKET_NAME})")

            scope.launch {
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) continue
                        val msg = JSONObject(line)
                        val reqId = msg.optString("id", "")
                        if (reqId.isNotEmpty()) {
                            pendingStandaloneRequests.remove(reqId)?.complete(msg)
                        } else {
                            when (msg.optString("event", "")) {
                                "log" -> callbacks.onLog(
                                    msg.optString("level", "INFO"),
                                    msg.optString("message", "")
                                )
                                "state" -> {
                                    val stateObj = msg.optJSONObject("state")
                                    val stateStr = stateObj?.toString() ?: "{}"
                                    val uid = stateObj?.optInt("uid", -1) ?: -1
                                    val pid = stateObj?.optInt("pid", -1) ?: -1
                                    if (uid == 0 || uid == 2000) {
                                        lastAttachedPid = pid
                                    }
                                    evaluateDaemonFreshness(stateObj)
                                    detectAndMarkStaleApkIfJustLaunched(pid, uid, isShellDaemonOutdated())
                                    if (uid == 0 || uid == 2000) {
                                        val firstAttach = (lastShellUid != uid)
                                        lastShellUid = uid
                                        wirelessPairingRequired = false
                                        callbacks.onBridgeStatusChanged(recordAndEnrichStatus(stateStr))
                                        if (firstAttach && (!isShellDaemonOutdated() || staleApkOnDisk)) {
                                            callbacks.onPrivilegedShellReady(uid, BackendMode.STANDALONE_SOCKET, lastDaemonBuildTag)
                                        }
                                    } else {
                                        callbacks.onBridgeStatusChanged(recordAndEnrichStatus(stateStr))
                                    }
                                }
                                "peer" -> callbacks.onPeerConnected(
                                    msg.optString("peerIp", ""),
                                    msg.optString("peerMac", ""),
                                    msg.optString("deviceName", ""),
                                    msg.optInt("controlPort", 7236),
                                    msg.optBoolean("isGroupOwner", false)
                                )
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    closeStandaloneSocket()
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private suspend fun sendStandaloneCommand(payload: JSONObject): JSONObject? {
        val writer = standaloneWriter ?: return null
        val id = reqCounter.getAndIncrement().toString()
        payload.put("id", id)
        val deferred = CompletableDeferred<JSONObject>()
        pendingStandaloneRequests[id] = deferred
        val ok = runCatching {
            synchronized(writer) {
                writer.write(payload.toString())
                writer.newLine()
                writer.flush()
            }
        }.isSuccess
        if (!ok) {
            pendingStandaloneRequests.remove(id)
            return null
        }
        return withTimeoutOrNull(5000L) { deferred.await() }
    }

    private fun closeStandaloneSocket() {
        standaloneWriter = null
        runCatching { standaloneSocket?.close() }
        standaloneSocket = null
        for ((_, d) in pendingStandaloneRequests) {
            d.cancel()
        }
        pendingStandaloneRequests.clear()
        if (backendMode == BackendMode.STANDALONE_SOCKET) {
            backendMode = BackendMode.NONE
        }
        if (shellBinderService == null) {
            lastAttachedPid = -1
            lastShellUid = -1
            lastDaemonVersion = -1
            lastDaemonBuildTag = ""
            daemonOutdated = false
        }
    }

    private fun getOrCreateAppP2pListenFallback(): AppP2pListenFallback {
        return synchronized(this) {
            appP2pListenFallback ?: AppP2pListenFallback().also { appP2pListenFallback = it }
        }
    }

    private fun stopAppP2pListenFallback(shutdownThread: Boolean = false) {
        val prev = synchronized(this) {
            val current = appP2pListenFallback
            if (shutdownThread) {
                appP2pListenFallback = null
            }
            current
        }
        prev?.stop(shutdownThread = shutdownThread)
    }

    private fun isAppP2pListenFallbackActive(): Boolean {
        val current = synchronized(this) { appP2pListenFallback }
        return current?.isActive == true
    }

    private fun maybeActivateAppP2pListenFallback(rawStatusJson: String, createGroup: Boolean) {
        val obj = runCatching { JSONObject(rawStatusJson) }.getOrNull()
        val strategy = obj?.optString("strategy", "NONE").orEmpty()
        val hasWfdBeacon = strategy != "NONE" && strategy != "UNSUPPORTED_STOCK_WFD_BEACON"
        val shellDiscoverable = if (obj != null && obj.has("p2pDiscoverable")) {
            obj.optBoolean("p2pDiscoverable", true)
        } else {
            true
        }
        if (!createGroup && hasWfdBeacon && !shellDiscoverable) {
            getOrCreateAppP2pListenFallback().start(useVendorIeMode = (strategy == "SHELL_VENDOR_ELEMENTS_WFD_IE"))
        } else {
            stopAppP2pListenFallback(shutdownThread = false)
        }
    }

    /**
     * Fallback P2P listen/discovery helper using the app's own NEARBY_WIFI_DEVICES permission
     * when the privileged shell daemon (com.android.shell) successfully sets WFD IEs / channels
     * but fails startListening/discoverPeers with ERROR(0) (e.g., Android 14 Motorola firmware).
     * Never calls setWfdInfo, setMiracastMode, setDeviceName, setWifiP2pChannels, removeGroup,
     * or clearPersistentGroups; those remain owned by the shell daemon.
     */
    @SuppressLint("MissingPermission", "PrivateApi")
    private inner class AppP2pListenFallback {
        private val stateLock = Any()
        private var thread: HandlerThread? = null
        private var handler: Handler? = null
        private var p2pManager: WifiP2pManager? = null
        private var channel: WifiP2pManager.Channel? = null

        @Volatile
        var isActive: Boolean = false
            private set

        @Volatile
        private var usedPassiveListen: Boolean = false

        @Volatile
        private var vendorIeMode: Boolean = false

        @Volatile
        private var loggedFallbackBanner: Boolean = false

        private val refreshRunnable: Runnable = object : Runnable {
            override fun run() {
                if (!isActive) return
                val mgr = p2pManager
                val ch = channel
                if (mgr != null && ch != null) {
                    runCatching {
                        mgr.requestConnectionInfo(ch) { info ->
                            if (!isActive) return@requestConnectionInfo
                            if (info == null || !info.groupFormed) {
                                reapplyAsync(mgr, ch, logResume = false)
                            }
                        }
                    }
                }
                if (isActive) {
                    handler?.postDelayed(this, APP_P2P_REFRESH_INTERVAL_MS)
                }
            }
        }

        fun start(useVendorIeMode: Boolean): Boolean {
            val (mgr, ch) = ensureInitialized() ?: return false
            synchronized(stateLock) {
                handler?.removeCallbacks(refreshRunnable)
                vendorIeMode = useVendorIeMode
                usedPassiveListen = false
            }
            if (!loggedFallbackBanner) {
                loggedFallbackBanner = true
                callbacks.onLog(
                    "INFO",
                    "Shell P2P listen/discover failed; falling back to app-context P2P listen (uid=${Process.myUid()})"
                )
            }
            val started = if (useVendorIeMode) {
                val res = awaitAction { l -> mgr.discoverPeers(ch, l) }
                if (res.first) {
                    callbacks.onLog("INFO", "App-context P2P peer discovery active (advertising Shell WFD beacon)")
                    true
                } else {
                    callbacks.onLog("WARN", "App-context P2P peer discovery failed: ${res.second}")
                    false
                }
            } else {
                val listenRes = awaitAction { l -> invokeStartListening(mgr, ch, l) }
                if (listenRes.first) {
                    usedPassiveListen = true
                    callbacks.onLog("INFO", "App-context P2P passive listen enabled (advertising Shell WFD beacon)")
                    true
                } else {
                    callbacks.onLog("DEBUG", "App-context startListening note: ${listenRes.second}")
                    val discRes = awaitAction { l -> mgr.discoverPeers(ch, l) }
                    if (discRes.first) {
                        callbacks.onLog("INFO", "App-context P2P peer discovery active (advertising Shell WFD beacon)")
                        true
                    } else {
                        callbacks.onLog(
                            "WARN",
                            "App-context P2P listen and discovery failed: listen=${listenRes.second}, discover=${discRes.second}"
                        )
                        false
                    }
                }
            }
            synchronized(stateLock) {
                isActive = started
                handler?.removeCallbacks(refreshRunnable)
                if (started) {
                    handler?.postDelayed(refreshRunnable, APP_P2P_REFRESH_INTERVAL_MS)
                }
            }
            return started
        }

        fun resumeIfNeeded() {
            if (!isActive) return
            val h = synchronized(stateLock) { handler } ?: return
            h.post {
                if (!isActive) return@post
                val mgr = p2pManager ?: return@post
                val ch = channel ?: return@post
                runCatching {
                    mgr.requestConnectionInfo(ch) { info ->
                        if (!isActive) return@requestConnectionInfo
                        if (info == null || !info.groupFormed) {
                            reapplyAsync(mgr, ch, logResume = true)
                        }
                    }
                }
            }
        }

        fun stop(shutdownThread: Boolean = false) {
            isActive = false
            usedPassiveListen = false
            loggedFallbackBanner = false
            synchronized(stateLock) {
                handler?.removeCallbacks(refreshRunnable)
                val mgr = p2pManager
                val ch = channel
                if (mgr != null && ch != null) {
                    runCatching { mgr.stopPeerDiscovery(ch, null) }
                    runCatching { invokeStopListening(mgr, ch, null) }
                }
                if (shutdownThread) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && ch != null) {
                        runCatching { ch.close() }
                    }
                    channel = null
                    p2pManager = null
                    handler = null
                    runCatching { thread?.quitSafely() }
                    thread = null
                }
            }
        }

        private fun ensureInitialized(): Pair<WifiP2pManager, WifiP2pManager.Channel>? {
            val (targetHandler, existingPair) = synchronized(stateLock) {
                HiddenApiCompat.exemptAll()
                val t = thread ?: HandlerThread("AppP2pListenFallback").apply { start() }.also { thread = it }
                val h = handler ?: Handler(t.looper).also { handler = it }
                val mgr = p2pManager
                val ch = channel
                h to if (mgr != null && ch != null) (mgr to ch) else null
            }
            if (existingPair != null) return existingPair

            if (Looper.myLooper() == targetHandler.looper) {
                return initializeOnFallbackHandler(targetHandler)
            }
            val latch = CountDownLatch(1)
            var result: Pair<WifiP2pManager, WifiP2pManager.Channel>? = null
            if (!targetHandler.post {
                    try {
                        result = initializeOnFallbackHandler(targetHandler)
                    } finally {
                        latch.countDown()
                    }
                }
            ) {
                return null
            }
            runCatching { latch.await(5000L, TimeUnit.MILLISECONDS) }
            return result
        }

        private fun initializeOnFallbackHandler(targetHandler: Handler): Pair<WifiP2pManager, WifiP2pManager.Channel>? {
            return synchronized(stateLock) {
                val existingMgr = p2pManager
                val existingCh = channel
                if (existingMgr != null && existingCh != null) {
                    return@synchronized existingMgr to existingCh
                }
                val appCtx = context.applicationContext
                val mgr = (appCtx.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager)
                    ?: return@synchronized null
                val ch = runCatching {
                    mgr.initialize(appCtx, targetHandler.looper) {
                        channel = null
                        isActive = false
                    }
                }.getOrNull() ?: return@synchronized null
                p2pManager = mgr
                channel = ch
                mgr to ch
            }
        }

        private fun reapplyAsync(
            mgr: WifiP2pManager,
            ch: WifiP2pManager.Channel,
            logResume: Boolean
        ) {
            if (vendorIeMode) {
                runCatching { mgr.discoverPeers(ch, null) }
            } else if (usedPassiveListen) {
                runCatching {
                    invokeStartListening(mgr, ch, null)
                    if (logResume) {
                        callbacks.onLog("DEBUG", "App-context P2P passive listen resumed after discovery window stopped")
                    }
                }
            }
        }

        private fun invokeStartListening(
            mgr: WifiP2pManager,
            ch: WifiP2pManager.Channel,
            listener: WifiP2pManager.ActionListener?
        ) {
            val m = mgr.javaClass.getMethod(
                "startListening",
                WifiP2pManager.Channel::class.java,
                WifiP2pManager.ActionListener::class.java
            )
            m.invoke(mgr, ch, listener)
        }

        private fun invokeStopListening(
            mgr: WifiP2pManager,
            ch: WifiP2pManager.Channel,
            listener: WifiP2pManager.ActionListener?
        ) {
            val m = mgr.javaClass.getMethod(
                "stopListening",
                WifiP2pManager.Channel::class.java,
                WifiP2pManager.ActionListener::class.java
            )
            m.invoke(mgr, ch, listener)
        }

        private fun awaitAction(invoke: (WifiP2pManager.ActionListener) -> Unit): Pair<Boolean, String> {
            val latch = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            var detail = "ok"
            val actionListener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    ok.set(true)
                    detail = "onSuccess"
                    latch.countDown()
                }

                override fun onFailure(reason: Int) {
                    ok.set(false)
                    detail = when (reason) {
                        WifiP2pManager.ERROR -> "ERROR(0)"
                        WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED(1)"
                        WifiP2pManager.BUSY -> "BUSY(2)"
                        WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS(3)"
                        else -> "FAILURE($reason)"
                    }
                    latch.countDown()
                }
            }
            return try {
                invoke(actionListener)
                if (Looper.myLooper() == handler?.looper) {
                    true to "dispatched-async"
                } else if (!latch.await(2500L, TimeUnit.MILLISECONDS)) {
                    false to "timeout"
                } else {
                    ok.get() to detail
                }
            } catch (t: Throwable) {
                val root = t.cause ?: t
                false to "${root.javaClass.simpleName}: ${root.message}"
            }
        }
    }

    companion object {
        private const val SHELL_DAEMON_LOG_PATH = "/data/local/tmp/miracast_wfd_shell.log"
        private const val APP_P2P_REFRESH_INTERVAL_MS = 90_000L
    }
}

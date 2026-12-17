package io.github.panictitan.miracast.shizuku

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.MacAddress
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.system.Os
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.lang.reflect.Proxy
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Core privileged Wi-Fi Direct / WFD Sink controller usable identically from:
 * 1) Shizuku UserService (UID 2000 Shell or UID 0 Root)
 * 2) Standalone ADB `app_process` daemon (UID 2000 Shell without Shizuku APK)
 * 3) Direct app process (OEM custom ROMs / privileged install fallback)
 */
@SuppressLint("MissingPermission", "PrivateApi")
class WfdPrivilegedController(
    private val rawContext: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onLog(level: String, message: String)
        fun onP2pStateChanged(stateJson: String)
        fun onPeerConnected(
            peerIp: String,
            peerMac: String,
            deviceName: String,
            controlPort: Int,
            isGroupOwner: Boolean
        )
    }

    private val shellContext = ShellContextWrapper.wrap(rawContext)
    private val handlerThread = HandlerThread("WfdPrivilegedController").apply { start() }
    private val handler = Handler(handlerThread.looper)

    private var p2pManager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private val initLock = Any()
    private val initialized = AtomicBoolean(false)
    private var receiverRegistered = false
    private var usedPassiveListen = false

    @Volatile
    private var p2pDiscoverable: Boolean = false

    @Volatile
    private var activeStrategy: String = "NONE"

    @Volatile
    private var configuredDeviceName: String = "Miracast-Tablet"

    @Volatile
    private var lastReportedDeviceName: String = ""

    @Volatile
    private var lastNameReapplyMs: Long = 0L

    @Volatile
    private var nameReapplyCount: Int = 0

    @Volatile
    private var configuredCtrlPort: Int = 7236

    @Volatile
    private var configuredMaxThroughputMbps: Int = 300

    @Volatile
    private var wfdActive: Boolean = false

    @Volatile
    private var createGroupMode: Boolean = false

    @Volatile
    private var preservePersistentGroups: Boolean = false

    private val persistentSweepInFlight = AtomicBoolean(false)

    private data class DumpPersistentGroups(
        val dumpSucceeded: Boolean,
        val networkNames: List<String>,
        val netIds: List<Int>
    )

    @Volatile
    private var configuredP2pBand: String = "auto_5ghz"

    @Volatile
    private var lastStaFreqMhz: Int = 0

    @Volatile
    private var lastStaChannel: Int = 0

    @Volatile
    private var lowLatencyBoostActive: Boolean = false

    @Volatile
    private var savedWifiScanAlwaysEnabled: String? = null

    private val boostLock = Any()

    @Volatile
    private var lastGroupInterface: String = ""

    @Volatile
    private var lastGroupOwnerIp: String = ""

    @Volatile
    private var lastPeerIp: String = ""

    @Volatile
    private var lastPeerMac: String = ""

    @Volatile
    private var lastPeerName: String = ""

    @Volatile
    private var isGroupOwner: Boolean = false

    @Volatile
    private var groupFormed: Boolean = false

    @Volatile
    private var lastError: String = ""

    private val approvedMacs = Collections.synchronizedSet(HashSet<String>())
    // Prevents re-attaching ExternalApprover every 1.5s poll loop after FAILURE(1) until peer leaves or WFD restarts
    private val approverFailedMacs = Collections.synchronizedSet(HashSet<String>())
    private val peerTrackLock = Any()
    private val lastPeerStateByMac = HashMap<String, String>()
    private val lastPeerStatusByMac = HashMap<String, Int>()
    private val invitedAtMsByMac = HashMap<String, Long>()
    private val invitedNameByMac = HashMap<String, String>()

    @Volatile
    private var lastDiagDumpMs: Long = 0L

    @Volatile
    private var groupFormedAtMs: Long = 0L

    @Volatile
    private var peerIpResolvedAtMs: Long = 0L

    private fun hasActivePeerNegotiation(): Boolean {
        val now = System.currentTimeMillis()
        synchronized(peerTrackLock) {
            if (lastPeerStatusByMac.values.any { it == WifiP2pDevice.INVITED || it == WifiP2pDevice.CONNECTED }) {
                return true
            }
            return invitedAtMsByMac.values.any { now - it < 12_000L }
        }
    }

    private fun scheduleNextPoll(delayMs: Long) {
        handler.removeCallbacks(p2pPollRunnable)
        if (wfdActive) {
            handler.postDelayed(p2pPollRunnable, delayMs)
        }
    }

    private val vendorIeRefreshRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!wfdActive || createGroupMode) return
            if (!groupFormed && !hasActivePeerNegotiation()) {
                val mgr = p2pManager
                val ch = channel
                if (mgr != null && ch != null) {
                    if (activeStrategy == "SHELL_VENDOR_ELEMENTS_WFD_IE") {
                        trySetVendorWfdElement(mgr, ch, configuredCtrlPort, configuredMaxThroughputMbps)
                        mgr.discoverPeers(ch, null)
                    } else if (usedPassiveListen) {
                        runCatching {
                            val m = mgr.javaClass.getMethod(
                                "startListening",
                                WifiP2pManager.Channel::class.java,
                                WifiP2pManager.ActionListener::class.java
                            )
                            m.invoke(mgr, ch, null)
                        }
                    }
                    queryPeersAndRegisterApprovers()
                }
            }
            if (wfdActive && !createGroupMode) {
                handler.postDelayed(this, VENDOR_IE_REFRESH_INTERVAL_MS)
            }
        }
    }

    private var pollTickCount = 0

    private val p2pPollRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!wfdActive) return
            pollTickCount++
            refreshConnectionState()
            if (!groupFormed || lastPeerIp.isBlank()) {
                queryPeersAndRegisterApprovers()
            }
            if (!groupFormed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val mgr = p2pManager
                val ch = channel
                val nameMismatch = lastReportedDeviceName != configuredDeviceName.trim().take(32)
                if (mgr != null && ch != null && (nameMismatch || (pollTickCount % 10 == 0)) && nameReapplyCount < 4) {
                    queryThisDeviceNameAsync(mgr, ch) { reported ->
                        verifyAndReapplyDeviceNameIfNeeded(mgr, ch, reported, "poll")
                    }
                }
            }
            val delayMs = when {
                groupFormed && lastPeerIp.isNotBlank() -> 10_000L
                groupFormed -> P2P_POLL_INTERVAL_MS
                else -> P2P_DISCOVERY_POLL_INTERVAL_MS
            }
            scheduleNextPoll(delayMs)
        }
    }

    private val postNameVerifyRunnable: Runnable = Runnable {
        if (!wfdActive || groupFormed) return@Runnable
        val mgr = p2pManager ?: return@Runnable
        val ch = channel ?: return@Runnable
        val uid = shellContext.effectiveUid
        if (uid != 0 && uid != 2000 && uid != 1000) return@Runnable
        queryThisDeviceNameAsync(mgr, ch) { reported ->
            verifyAndReapplyDeviceNameIfNeeded(mgr, ch, reported, "post-enable-1200ms")
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val info = extractConnectionInfo(intent)
                    if (info != null && info.groupFormed) {
                        handleGroupFormed(info)
                    } else {
                        groupFormed = false
                        lastPeerIp = ""
                        listener.onLog("INFO", "Wi-Fi P2P group disconnected")
                        listener.onP2pStateChanged(buildStatusJson())
                        if (wfdActive && !createGroupMode && !preservePersistentGroups) {
                            val mgr = p2pManager
                            val ch = channel
                            if (mgr != null && ch != null) {
                                clearPersistentGroupsCompat(mgr, ch)
                            }
                        }
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    queryPeersAndRegisterApprovers()
                }
                WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                    val thisDev = extractThisDevice(intent)
                    val devName = thisDev?.deviceName.orEmpty()
                    if (devName.isNotBlank() && devName != lastReportedDeviceName) {
                        lastReportedDeviceName = devName
                        listener.onLog("DEBUG", "OS reported P2P device name: '$devName'")
                    }
                    val mgr = p2pManager
                    val ch = channel
                    if (mgr != null && ch != null) {
                        verifyAndReapplyDeviceNameIfNeeded(mgr, ch, devName, "THIS_DEVICE_CHANGED")
                    }
                    listener.onP2pStateChanged(buildStatusJson())
                }
            }
        }
    }

    init {
        HiddenApiCompat.exemptAll()
        if (Looper.getMainLooper() == null) {
            runCatching { Looper.prepareMainLooper() }
        }
        ensureInitialized()
    }

    private fun ensureInitialized(): Boolean {
        if (initialized.get() && channel != null && p2pManager != null) return true
        // Android's ContextImpl/WifiP2pManager (and OEM SemWifiP2p extensions) may construct internal
        // Handlers during getSystemService/initialize; always run initialization on our HandlerThread Looper.
        if (Looper.myLooper() == handlerThread.looper) {
            return ensureInitializedOnHandler()
        }
        val latch = CountDownLatch(1)
        val okRef = AtomicBoolean(false)
        val errRef = AtomicReference<Throwable?>(null)
        val posted = handler.post {
            try {
                okRef.set(ensureInitializedOnHandler())
            } catch (t: Throwable) {
                errRef.set(t)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return false
        if (!latch.await(5000L, TimeUnit.MILLISECONDS)) {
            lastError = "Timed out initializing WifiP2pManager on controller Looper"
            listener.onLog("ERROR", lastError)
            return false
        }
        errRef.get()?.let { throw it }
        return okRef.get()
    }

    private fun ensureInitializedOnHandler(): Boolean {
        if (initialized.get() && channel != null && p2pManager != null) return true
        return synchronized(initLock) {
            if (initialized.get() && channel != null && p2pManager != null) return@synchronized true
            val mgr = shellContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
                ?: rawContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
            if (mgr == null) {
                lastError = "WifiP2pManager unavailable on this device"
                listener.onLog("ERROR", lastError)
                return@synchronized false
            }
            p2pManager = mgr
            channel = mgr.initialize(shellContext, handlerThread.looper) {
                initialized.set(false)
                approvedMacs.clear()
                listener.onLog("WARN", "WifiP2pManager channel disconnected")
            }
            registerReceiverIfNeeded()
            initialized.set(channel != null)
            initialized.get()
        }
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                shellContext.registerReceiver(p2pReceiver, filter, null, handler, Context.RECEIVER_EXPORTED)
            } else {
                shellContext.registerReceiver(p2pReceiver, filter, null, handler)
            }
            receiverRegistered = true
        }.onFailure { err ->
            listener.onLog("WARN", "BroadcastReceiver registration skipped in shell context: ${err.message}")
        }
    }

    fun enableWfdSink(
        deviceName: String,
        ctrlPort: Int,
        maxThroughputMbps: Int,
        createGroup: Boolean,
        p2pBand: String
    ): String {
        handler.removeCallbacks(vendorIeRefreshRunnable)
        handler.removeCallbacks(p2pPollRunnable)
        handler.removeCallbacks(postNameVerifyRunnable)
        configuredDeviceName = deviceName.ifBlank { "Miracast-Tablet" }
        configuredCtrlPort = ctrlPort.coerceIn(1024, 65535)
        configuredMaxThroughputMbps = maxThroughputMbps.coerceIn(50, 500)
        createGroupMode = createGroup
        configuredP2pBand = normalizeP2pBand(p2pBand)
        wfdActive = true
        p2pDiscoverable = false
        lastError = ""
        lastReportedDeviceName = ""
        lastNameReapplyMs = 0L
        nameReapplyCount = 0
        groupFormedAtMs = 0L
        peerIpResolvedAtMs = 0L
        synchronized(peerTrackLock) {
            lastPeerStateByMac.clear()
            lastPeerStatusByMac.clear()
            invitedAtMsByMac.clear()
            invitedNameByMac.clear()
        }

        if (!ensureInitialized()) {
            return buildStatusJson()
        }
        val mgr = p2pManager!!
        val ch = channel!!
        val uid = shellContext.effectiveUid

        listener.onLog(
            "INFO",
            "Configuring WFD Sink as uid=$uid (${shellContext.effectivePackageName}) on Android SDK ${Build.VERSION.SDK_INT} (band=$configuredP2pBand)"
        )

        val isPrivilegedUid = (uid == 0 || uid == 2000 || uid == 1000)
        if (uid == 0) {
            trySetRootP2pDeviceType()
        }
        var nameOk = false
        var channelsOk = false
        if (isPrivilegedUid) {
            // Step 1: Set friendly Wi-Fi Direct device name (requires NETWORK_SETTINGS or OVERRIDE_WIFI_CONFIG)
            nameOk = setDeviceNameCompat(mgr, ch, configuredDeviceName)

            // Step 2: Set Miracast sink mode if OS grants CONNECTIVITY_INTERNAL / system perm
            setMiracastModeCompat(mgr, 2)
        }

        // If a stale live P2P group is still open (GroupCreatedState), remove the temporary group interface
        // first and wait until WifiP2pService reaches InactiveState before calling setWfdInfo (preserves persistent pairing).
        if (groupFormed) {
            runCatching { awaitActionListener { l -> mgr.removeGroup(ch, l) } }
            groupFormed = false
            lastPeerIp = ""
            waitForGroupRemoved(mgr, ch)
        }

        // Step 3: Strategy 1 -> WifiP2pWfdInfo via setWfdInfo / setWFDInfo
        var wfdRes = trySetWfdInfo(mgr, ch, configuredCtrlPort, configuredMaxThroughputMbps)
        if (!wfdRes.success && isTransientP2pFailure(wfdRes.detail)) {
            runCatching { Thread.sleep(250L) }
            wfdRes = trySetWfdInfo(mgr, ch, configuredCtrlPort, configuredMaxThroughputMbps)
        }
        if (wfdRes.success) {
            activeStrategy = if (uid == 0) "ROOT_SET_WFD_INFO" else if (uid == 2000) "SHELL_SET_WFD_INFO" else "DIRECT_SET_WFD_INFO"
            listener.onLog("INFO", "WFD IE enabled via ${wfdRes.detail}")
            if (!isPrivilegedUid) {
                setDeviceNameCompat(mgr, ch, configuredDeviceName)
                setMiracastModeCompat(mgr, 2)
            }
            if (isPrivilegedUid) {
                channelsOk = applyP2pBandPreference(mgr, ch, configuredP2pBand)
            }
        } else {
            listener.onLog("WARN", "setWfdInfo rejected (${wfdRes.detail}), attempting Android 13+ setVendorElements fallback...")
            // Step 4: Strategy 2 -> WifiP2pManager.setVendorElements (Android 13+ Shell has OVERRIDE_WIFI_CONFIG!)
            val vendorRes = trySetVendorWfdElement(mgr, ch, configuredCtrlPort, configuredMaxThroughputMbps)
            if (vendorRes.success) {
                activeStrategy = "SHELL_VENDOR_ELEMENTS_WFD_IE"
                listener.onLog("INFO", "WFD IE injected via setVendorElements!")
                if (isPrivilegedUid) {
                    channelsOk = applyP2pBandPreference(mgr, ch, configuredP2pBand)
                }
            } else {
                listener.onLog("DEBUG", "setVendorElements note: ${vendorRes.detail}")
                activeStrategy = "UNSUPPORTED_STOCK_WFD_BEACON"
                lastError = buildLegacyLimitationMessage(uid, wfdRes.detail, vendorRes.detail)
                listener.onLog("WARN", lastError)
            }
        }

        // Step 5: Autonomous Group (GO), Vendor-IE P2P discovery (startListening calls p2pStopFind & clears vendor IEs), or passive listen
        usedPassiveListen = false
        p2pDiscoverable = false
        if (createGroup) {
            createGroupCompat(mgr, ch)
            p2pDiscoverable = true
        } else {
            if (isPrivilegedUid && !groupFormed && !preservePersistentGroups) {
                clearPersistentGroupsCompat(mgr, ch)
            }
            if (activeStrategy == "SHELL_VENDOR_ELEMENTS_WFD_IE") {
                discoverPeers(alsoStartListening = false)
                handler.postDelayed(vendorIeRefreshRunnable, VENDOR_IE_REFRESH_INTERVAL_MS)
            } else {
                val listening = startListeningCompat(mgr, ch)
                if (!listening) {
                    discoverPeers(alsoStartListening = false)
                } else {
                    usedPassiveListen = true
                    p2pDiscoverable = true
                    queryPeersAndRegisterApprovers()
                }
                if (activeStrategy != "NONE") {
                    handler.postDelayed(vendorIeRefreshRunnable, VENDOR_IE_REFRESH_INTERVAL_MS)
                }
            }
        }

        // Step 6: On Android 14 (WifiP2pServiceImpl), SET_MIRACAST_MODE is ignored in DefaultState and
        // SET_DEVICE_NAME / SET_WIFI_P2P_CHANNELS can fail or be reverted while p2p-dev-wlan0 finishes init.
        var needBeaconRefreshAfterName = false
        if (isPrivilegedUid && Looper.myLooper() != handlerThread.looper) {
            runCatching { Thread.sleep(180L) }
            setMiracastModeCompat(mgr, 2)
            val expectedShortName = configuredDeviceName.trim().take(32)
            val reportedBefore = requestThisDeviceNameCompat(mgr, ch)
            if (reportedBefore.isNotBlank()) {
                lastReportedDeviceName = reportedBefore
            }
            if (!nameOk || reportedBefore.isBlank() || reportedBefore != expectedShortName) {
                if (setDeviceNameCompat(mgr, ch, configuredDeviceName)) {
                    needBeaconRefreshAfterName = true
                    runCatching { Thread.sleep(80L) }
                    val reportedAfter = requestThisDeviceNameCompat(mgr, ch)
                    if (reportedAfter.isNotBlank()) {
                        lastReportedDeviceName = reportedAfter
                    }
                }
            }
            if (!wfdRes.success &&
                activeStrategy != "SHELL_VENDOR_ELEMENTS_WFD_IE" &&
                isTransientP2pFailure(wfdRes.detail)
            ) {
                val retryWfd = trySetWfdInfo(mgr, ch, configuredCtrlPort, configuredMaxThroughputMbps)
                if (retryWfd.success) {
                    activeStrategy = if (uid == 0) "ROOT_SET_WFD_INFO" else if (uid == 2000) "SHELL_SET_WFD_INFO" else "DIRECT_SET_WFD_INFO"
                    lastError = ""
                    listener.onLog("INFO", "WFD IE enabled after P2P activation via ${retryWfd.detail}")
                    needBeaconRefreshAfterName = true
                }
            }
            val refreshedChannels = !channelsOk && applyP2pBandPreference(mgr, ch, configuredP2pBand)
            if (!createGroup && (refreshedChannels || needBeaconRefreshAfterName)) {
                if (activeStrategy == "SHELL_VENDOR_ELEMENTS_WFD_IE") {
                    trySetVendorWfdElement(mgr, ch, configuredCtrlPort, configuredMaxThroughputMbps)
                    mgr.discoverPeers(ch, null)
                } else if (usedPassiveListen) {
                    startListeningCompat(mgr, ch)
                }
            }
        }

        if (isPrivilegedUid) {
            handler.postDelayed(postNameVerifyRunnable, 1200L)
        }

        // Always poll peers/connection while active: app_process UID 2000 shell contexts often do not
        // receive system broadcasts from AMS even when registerReceiver() returns without throwing.
        scheduleNextPoll(150L)
        return buildStatusJson()
    }

    fun setLowLatencySessionBoost(
        active: Boolean,
        appPackage: String = "",
        appUid: Int = -1
    ): String = synchronized(boostLock) {
        val uid = shellContext.effectiveUid
        if (uid != 0 && uid != 2000 && uid != 1000) {
            return buildStatusJson()
        }
        val cleanPkg = appPackage.trim()
            .takeIf { it.isNotEmpty() && PKG_NAME_REGEX.matches(it) }
            .orEmpty()
        if (active) {
            if (!lowLatencyBoostActive && savedWifiScanAlwaysEnabled == null) {
                val prevScan = runCatching {
                    runCommandWithTimeout(listOf("settings", "get", "global", "wifi_scan_always_enabled"), 1200L)
                        .trim()
                }.getOrDefault("")
                if (prevScan == "0" || prevScan == "1") {
                    savedWifiScanAlwaysEnabled = prevScan
                }
            }
            runCatching {
                runCommandWithTimeout(listOf("settings", "put", "global", "wifi_scan_always_enabled", "0"), 1200L)
            }
            if (cleanPkg.isNotEmpty()) {
                runCatching {
                    runCommandWithTimeout(listOf("dumpsys", "deviceidle", "whitelist", "+$cleanPkg"), 1500L)
                }
                runCatching {
                    runCommandWithTimeout(listOf("cmd", "activity", "set-standby-bucket", cleanPkg, "active"), 1500L)
                }
            }
            runCatching {
                runCommandWithTimeout(listOf("cmd", "wifi", "force-low-latency-mode", "enabled"), 1200L)
            }
            val wasActive = lowLatencyBoostActive
            lowLatencyBoostActive = true
            if (!wasActive) {
                listener.onLog(
                    "INFO",
                    "Applied UID $uid low-latency Wi-Fi/power session boost (pkg=${cleanPkg.ifEmpty { shellContext.effectivePackageName }}, appUid=$appUid)"
                )
            }
        } else {
            val prev = savedWifiScanAlwaysEnabled
            if (prev != null) {
                runCatching {
                    runCommandWithTimeout(listOf("settings", "put", "global", "wifi_scan_always_enabled", prev), 1200L)
                }
                savedWifiScanAlwaysEnabled = null
            }
            if (lowLatencyBoostActive) {
                runCatching {
                    runCommandWithTimeout(listOf("cmd", "wifi", "force-low-latency-mode", "disabled"), 1200L)
                }
                lowLatencyBoostActive = false
                listener.onLog("INFO", "Restored Wi-Fi scan setting after session boost")
            }
        }
        return buildStatusJson()
    }

    fun disableWfdSink(): String {
        wfdActive = false
        createGroupMode = false
        handler.removeCallbacks(vendorIeRefreshRunnable)
        handler.removeCallbacks(p2pPollRunnable)
        handler.removeCallbacks(postNameVerifyRunnable)
        groupFormedAtMs = 0L
        peerIpResolvedAtMs = 0L
        synchronized(peerTrackLock) {
            lastPeerStateByMac.clear()
            lastPeerStatusByMac.clear()
            invitedAtMsByMac.clear()
            invitedNameByMac.clear()
        }
        val mgr = p2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            runCatching { mgr.stopPeerDiscovery(ch, null) }
            runCatching {
                val m = mgr.javaClass.getMethod("stopListening", WifiP2pManager.Channel::class.java, WifiP2pManager.ActionListener::class.java)
                m.invoke(mgr, ch, null)
            }
            runCatching {
                val m = mgr.javaClass.getMethod(
                    "setWifiP2pChannels",
                    WifiP2pManager.Channel::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    WifiP2pManager.ActionListener::class.java
                )
                m.invoke(mgr, ch, 0, 0, null)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                runCatching {
                    val m = mgr.javaClass.getMethod("setVendorElements", WifiP2pManager.Channel::class.java, List::class.java, WifiP2pManager.ActionListener::class.java)
                    m.invoke(mgr, ch, emptyList<Any>(), null)
                }
            }
            tryDisableWfdInfo(mgr, ch)
            setMiracastModeCompat(mgr, 0)
            runCatching { mgr.removeGroup(ch, null) }
        }
        approvedMacs.clear()
        activeStrategy = "NONE"
        usedPassiveListen = false
        p2pDiscoverable = false
        groupFormed = false
        lastPeerIp = ""
        if (lowLatencyBoostActive || savedWifiScanAlwaysEnabled != null) {
            runCatching { setLowLatencySessionBoost(false, "", -1) }
        }
        listener.onLog("INFO", "WFD Sink stopped and P2P group cleaned up")
        return buildStatusJson()
    }

    fun discoverPeers(): String = discoverPeers(alsoStartListening = false)

    fun discoverPeers(alsoStartListening: Boolean): String {
        val mgr = p2pManager ?: return buildStatusJson()
        val ch = channel ?: return buildStatusJson()
        val res = awaitActionListener { actionListener ->
            mgr.discoverPeers(ch, actionListener)
        }
        val hasWfdBeacon = activeStrategy != "NONE" && activeStrategy != "UNSUPPORTED_STOCK_WFD_BEACON"
        val vendorIeMode = (activeStrategy == "SHELL_VENDOR_ELEMENTS_WFD_IE")
        if (res.success) {
            p2pDiscoverable = true
            if (hasWfdBeacon) {
                listener.onLog("INFO", "P2P peer discovery active (advertising WFD beacon via $activeStrategy)")
            } else {
                listener.onLog("INFO", "P2P peer discovery active (no WFD beacon under uid=${shellContext.effectiveUid}; using MS-MICE / Shell pending)")
            }
        } else {
            listener.onLog("WARN", "discoverPeers failed: ${res.detail}")
            if (!vendorIeMode && startListeningCompat(mgr, ch)) {
                usedPassiveListen = true
                p2pDiscoverable = true
            }
        }
        if (alsoStartListening && !vendorIeMode && startListeningCompat(mgr, ch)) {
            usedPassiveListen = true
            p2pDiscoverable = true
        }
        refreshConnectionState()
        queryPeersAndRegisterApprovers()
        return buildStatusJson()
    }

    fun pokeP2p(discoveryStopped: Boolean = false, connectionFailed: Boolean = false): String {
        if (!wfdActive) return buildStatusJson()
        handler.post {
            if (!wfdActive) return@post
            refreshConnectionState()
            queryPeersAndRegisterApprovers()
            if (discoveryStopped &&
                !createGroupMode &&
                !groupFormed &&
                !hasActivePeerNegotiation() &&
                activeStrategy != "SHELL_VENDOR_ELEMENTS_WFD_IE" &&
                usedPassiveListen
            ) {
                val mgr = p2pManager
                val ch = channel
                if (mgr != null && ch != null) {
                    if (!preservePersistentGroups) {
                        clearPersistentGroupsCompat(mgr, ch)
                    }
                    runCatching {
                        val m = mgr.javaClass.getMethod(
                            "startListening",
                            WifiP2pManager.Channel::class.java,
                            WifiP2pManager.ActionListener::class.java
                        )
                        m.invoke(mgr, ch, null)
                        listener.onLog("DEBUG", "P2P discovery window stopped; resumed passive WFD listen")
                    }
                }
            }
            val formedLongEnough = groupFormed && groupFormedAtMs > 0L &&
                (System.currentTimeMillis() - groupFormedAtMs >= 3500L)
            if (connectionFailed && (!groupFormed || formedLongEnough)) {
                val reason = if (groupFormed) {
                    "P2P link formed without RTSP session on :$configuredCtrlPort"
                } else {
                    "OS reported P2P connection failure/drop"
                }
                dumpP2pDiagnosticsAsync(reason)
            }
        }
        return buildStatusJson()
    }

    fun resolvePeerIp(interfaceHint: String?): String {
        val hint = interfaceHint?.takeIf { it.isNotBlank() } ?: lastGroupInterface
        val candidates = ArrayList<String>()

        // 1. `ip neigh` works in uid=2000 Shell & uid=0 Root on Android 10+ where /proc/net/arp is SELinux-blocked
        runCatching {
            val cmd = if (hint.isNotBlank()) arrayOf("ip", "neigh", "show", "dev", hint) else arrayOf("ip", "neigh", "show")
            val proc = Runtime.getRuntime().exec(cmd)
            val out = BufferedReader(InputStreamReader(proc.inputStream)).readLines()
            proc.waitFor()
            for (line in out) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.isEmpty()) continue
                val ip = parts[0].substringBefore('%')
                if (!isUsableIpv4(ip)) continue
                if (line.contains("FAILED", ignoreCase = true) || line.contains("INCOMPLETE", ignoreCase = true)) continue
                val isP2p = line.contains("p2p") ||
                    (hint.isNotBlank() && line.contains(hint)) ||
                    ip.startsWith("192.168.49.") ||
                    ip.startsWith("192.168.137.")
                if (isP2p && ip != lastGroupOwnerIp) {
                    candidates.add(0, ip)
                } else if ((ip.startsWith("192.168.49.") || ip.startsWith("192.168.137.")) && ip != lastGroupOwnerIp) {
                    candidates.add(ip)
                }
            }
        }

        // 2. Fallback: `/proc/net/arp` works on older Android (< 10) or root
        if (candidates.isEmpty()) {
            runCatching {
                val arpFile = File("/proc/net/arp")
                if (arpFile.canRead()) {
                    arpFile.readLines().drop(1).forEach { line ->
                        val cols = line.trim().split(Regex("\\s+"))
                        if (cols.size >= 6) {
                            val ip = cols[0]
                            val flags = cols[2]
                            val dev = cols[5]
                            if (flags != "0x0" && isUsableIpv4(ip) && ip != lastGroupOwnerIp &&
                                (dev.startsWith("p2p") || ip.startsWith("192.168.49."))
                            ) {
                                candidates.add(ip)
                            }
                        }
                    }
                }
            }
        }

        val resolved = candidates.firstOrNull().orEmpty()
        if (resolved.isNotBlank()) {
            lastPeerIp = resolved
        }
        return resolved
    }

    fun setPreservePersistentGroups(preserve: Boolean) {
        val changed = (preservePersistentGroups != preserve)
        preservePersistentGroups = preserve
        if (changed) {
            listener.onLog(
                "INFO",
                "Persistent Wi-Fi P2P group policy: ${
                    if (preserve) "PRESERVE (Windows remembers Allow input checkbox)"
                    else "CLEAR (fresh pairing for high-bitrate quality mode)"
                }"
            )
            if (!preserve && wfdActive && !createGroupMode && !groupFormed) {
                val mgr = p2pManager
                val ch = channel
                if (mgr != null && ch != null) {
                    handler.post {
                        if (!preservePersistentGroups && !groupFormed) {
                            clearPersistentGroupsCompat(mgr, ch)
                        }
                    }
                }
            }
        }
    }

    fun getStatusJson(): String = buildStatusJson()

    fun shutdown() {
        wfdActive = false
        createGroupMode = false
        approvedMacs.clear()
        approverFailedMacs.clear()
        handler.removeCallbacks(vendorIeRefreshRunnable)
        handler.removeCallbacks(p2pPollRunnable)
        handler.removeCallbacks(postNameVerifyRunnable)
        if (lowLatencyBoostActive || savedWifiScanAlwaysEnabled != null) {
            runCatching { setLowLatencySessionBoost(false, "", -1) }
        }
        runCatching {
            if (receiverRegistered) {
                shellContext.unregisterReceiver(p2pReceiver)
                receiverRegistered = false
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            runCatching { channel?.close() }
        }
        channel = null
        runCatching { handlerThread.quitSafely() }
    }

    private fun refreshConnectionState() {
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        mgr.requestConnectionInfo(ch) { info ->
            if (info != null && info.groupFormed) {
                val goIpNow = info.groupOwnerAddress?.hostAddress.orEmpty()
                if (!groupFormed || lastGroupOwnerIp != goIpNow) {
                    handleGroupFormed(info)
                }
            } else if (groupFormed) {
                val formedAt = groupFormedAtMs
                val resolvedAt = peerIpResolvedAtMs
                groupFormed = false
                groupFormedAtMs = 0L
                peerIpResolvedAtMs = 0L
                lastPeerIp = ""
                listener.onLog("INFO", "Wi-Fi P2P group disconnected")
                listener.onP2pStateChanged(buildStatusJson())
                if (resolvedAt == 0L && formedAt > 0L && System.currentTimeMillis() - formedAt < 15_000L) {
                    dumpP2pDiagnosticsAsync("P2P group disconnected before peer IP/RTSP")
                }
                if (wfdActive && !createGroupMode) {
                    handler.removeCallbacks(vendorIeRefreshRunnable)
                    handler.postDelayed(vendorIeRefreshRunnable, 350L)
                    scheduleNextPoll(P2P_DISCOVERY_POLL_INTERVAL_MS)
                }
            }
        }
    }

    private fun handleGroupFormed(info: WifiP2pInfo) {
        groupFormed = info.groupFormed
        groupFormedAtMs = System.currentTimeMillis()
        isGroupOwner = info.isGroupOwner
        lastGroupOwnerIp = info.groupOwnerAddress?.hostAddress.orEmpty()
        listener.onLog("INFO", "P2P Group formed: isGO=$isGroupOwner goIp=$lastGroupOwnerIp")

        val mgr = p2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            // Stop active P2P discovery & off-channel 2.4 GHz listen once the P2P group is formed
            // so wpa_supplicant never leaves the 5 GHz operating channel during high-bitrate streaming.
            if (!createGroupMode) {
                runCatching { mgr.stopPeerDiscovery(ch, null) }
                if (usedPassiveListen) {
                    runCatching {
                        val stopListen = mgr.javaClass.getMethod(
                            "stopListening",
                            WifiP2pManager.Channel::class.java,
                            WifiP2pManager.ActionListener::class.java
                        )
                        stopListen.invoke(mgr, ch, null)
                    }
                }
            }
            mgr.requestGroupInfo(ch) { group: WifiP2pGroup? ->
                if (group != null) {
                    lastGroupInterface = group.`interface`.orEmpty()
                    val firstClient = group.clientList.firstOrNull()
                    val targetDevice = if (isGroupOwner) firstClient else group.owner
                    if (targetDevice != null) {
                        lastPeerMac = targetDevice.deviceAddress.orEmpty()
                        lastPeerName = targetDevice.deviceName.orEmpty()
                    }
                }
                val peerIp = if (!isGroupOwner && lastGroupOwnerIp.isNotBlank()) {
                    lastGroupOwnerIp
                } else {
                    resolvePeerIp(lastGroupInterface)
                }
                lastPeerIp = peerIp
                if (peerIp.isNotBlank()) {
                    peerIpResolvedAtMs = System.currentTimeMillis()
                }
                listener.onLog("INFO", "Resolved Miracast peer: name='$lastPeerName' mac=$lastPeerMac ip='$peerIp' iface='$lastGroupInterface'")
                listener.onP2pStateChanged(buildStatusJson())
                listener.onPeerConnected(peerIp, lastPeerMac, lastPeerName, configuredCtrlPort, isGroupOwner)

                // If Android is GO and Windows hasn't finished DHCP / ARP yet, retry ip neigh shortly
                if (isGroupOwner && peerIp.isBlank()) {
                    scheduleIpResolutionRetry(0)
                }
            }
        }
    }

    private fun scheduleIpResolutionRetry(attempt: Int) {
        if (attempt >= 20 || !groupFormed) return
        val delayMs = if (attempt == 0) 250L else 500L
        handler.postDelayed({
            if (!groupFormed || lastPeerIp.isNotBlank()) return@postDelayed
            if (isGroupOwner && attempt in 0..7) {
                thread(name = "P2pArpProbe-$attempt", isDaemon = true) {
                    if (groupFormed && lastPeerIp.isBlank()) {
                        probeP2pSubnetArp()
                        runCatching { Thread.sleep(80L) }
                    }
                    if (!groupFormed || lastPeerIp.isNotBlank()) return@thread
                    val ip = resolvePeerIp(lastGroupInterface)
                    if (ip.isNotBlank()) {
                        peerIpResolvedAtMs = System.currentTimeMillis()
                        listener.onLog("INFO", "Delayed ARP resolution found Windows peer IP: $ip")
                        listener.onP2pStateChanged(buildStatusJson())
                        listener.onPeerConnected(ip, lastPeerMac, lastPeerName, configuredCtrlPort, isGroupOwner)
                    } else {
                        scheduleIpResolutionRetry(attempt + 1)
                    }
                }
            } else {
                val ip = resolvePeerIp(lastGroupInterface)
                if (ip.isNotBlank()) {
                    peerIpResolvedAtMs = System.currentTimeMillis()
                    listener.onLog("INFO", "Delayed ARP resolution found Windows peer IP: $ip")
                    listener.onP2pStateChanged(buildStatusJson())
                    listener.onPeerConnected(ip, lastPeerMac, lastPeerName, configuredCtrlPort, isGroupOwner)
                } else {
                    scheduleIpResolutionRetry(attempt + 1)
                }
            }
        }, delayMs)
    }

    private fun probeP2pSubnetArp() {
        val goIp = lastGroupOwnerIp.ifBlank { "192.168.49.1" }
        val parts = goIp.split('.')
        val prefix = if (parts.size == 4) "${parts[0]}.${parts[1]}.${parts[2]}" else "192.168.49"
        val selfHost = parts.getOrNull(3)?.toIntOrNull() ?: 1
        val payload = byteArrayOf(0)
        // Fire lightweight 1-byte UDP probes across .2..254 to trigger kernel ARP resolution
        // regardless of which randomized DHCP address Android assigns across the /24 subnet.
        val sock = runCatching {
            DatagramSocket(0, InetAddress.getByName(goIp))
        }.getOrElse {
            runCatching { DatagramSocket() }.getOrNull()
        } ?: return

        sock.use { s ->
            for (host in 2..254) {
                if (host == selfHost) continue
                if (!groupFormed || lastPeerIp.isNotBlank()) break
                val candidate = "$prefix.$host"
                runCatching {
                    val addr = InetAddress.getByName(candidate)
                    s.send(DatagramPacket(payload, payload.size, addr, 9))
                }
            }
        }
    }

    private fun queryPeersAndRegisterApprovers() {
        val mgr = p2pManager ?: return
        val ch = channel ?: return
        mgr.requestPeers(ch) { peers: WifiP2pDeviceList? ->
            val devices = peers?.deviceList ?: return@requestPeers
            val currentMacs = HashSet<String>(devices.size)
            var diagReason: String? = null
            val now = System.currentTimeMillis()

            for (dev in devices) {
                val mac = dev.deviceAddress?.takeIf { it.isNotBlank() } ?: continue
                currentMacs.add(mac)
                val name = dev.deviceName?.ifBlank { "?" } ?: "?"
                val statusCode = dev.status
                val statusName = peerStatusLabel(statusCode)
                val wfdTag = describePeerWfd(dev)
                val signature = "$statusName|$name|$wfdTag"

                var prevSignature: String?
                var prevStatus: Int?
                var wasRecentlyInvited: Boolean
                synchronized(peerTrackLock) {
                    prevSignature = lastPeerStateByMac.put(mac, signature)
                    prevStatus = lastPeerStatusByMac.put(mac, statusCode)
                    val invAt = invitedAtMsByMac[mac]
                    wasRecentlyInvited = invAt != null && (now - invAt < 45_000L)
                    if (statusCode == WifiP2pDevice.INVITED) {
                        invitedAtMsByMac[mac] = now
                        invitedNameByMac[mac] = name
                    } else if (statusCode != WifiP2pDevice.CONNECTED) {
                        invitedAtMsByMac.remove(mac)
                    }
                }

                if (prevSignature != signature) {
                    val wfdSuffix = if (wfdTag.isNotEmpty()) " [$wfdTag]" else ""
                    when {
                        statusCode == WifiP2pDevice.FAILED -> {
                            listener.onLog("WARN", "P2P peer FAILED: '$name' ($mac)$wfdSuffix")
                            if (!groupFormed) diagReason = "Peer '$name' ($mac) entered FAILED"
                        }
                        wasRecentlyInvited && (statusCode == WifiP2pDevice.AVAILABLE || statusCode == WifiP2pDevice.UNAVAILABLE) && !groupFormed -> {
                            listener.onLog(
                                "WARN",
                                "P2P connection attempt with '$name' ($mac) reverted to $statusName without forming group"
                            )
                            diagReason = "Peer '$name' ($mac) reverted INVITED -> $statusName"
                        }
                        statusCode == WifiP2pDevice.INVITED -> {
                            listener.onLog("INFO", "P2P peer INVITED/connecting: '$name' ($mac)$wfdSuffix")
                        }
                        statusCode == WifiP2pDevice.CONNECTED -> {
                            listener.onLog("INFO", "P2P peer CONNECTED: '$name' ($mac)$wfdSuffix")
                        }
                        prevStatus == null || prevStatus != statusCode -> {
                            listener.onLog("INFO", "P2P peer seen: '$name' ($mac) status=$statusName$wfdSuffix")
                        }
                    }
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !groupFormed) {
                    if (mac !in approverFailedMacs && approvedMacs.add(mac)) {
                        Api33ExternalApproverCompat.register(mgr, ch, mac, listener) { removedMac, permanentFailure ->
                            approvedMacs.remove(removedMac)
                            if (permanentFailure) {
                                approverFailedMacs.add(removedMac)
                            }
                        }
                    }
                }
            }

            // Detect peers that vanished mid-INVITED without forming a P2P group
            approverFailedMacs.retainAll(currentMacs)
            synchronized(peerTrackLock) {
                val goneMacs = lastPeerStateByMac.keys.filter { it !in currentMacs }
                for (gone in goneMacs) {
                    val oldStatus = lastPeerStatusByMac.remove(gone)
                    lastPeerStateByMac.remove(gone)
                    val invAt = invitedAtMsByMac.remove(gone)
                    val oldName = invitedNameByMac.remove(gone).orEmpty().ifBlank { gone }
                    if (!groupFormed && (oldStatus == WifiP2pDevice.INVITED || (invAt != null && now - invAt < 45_000L))) {
                        listener.onLog("WARN", "P2P peer '$oldName' ($gone) disappeared after INVITED without forming group")
                        diagReason = "Peer '$oldName' ($gone) vanished after INVITED"
                    }
                }
            }

            if (diagReason != null && !groupFormed) {
                dumpP2pDiagnosticsAsync(diagReason!!)
            }
        }
    }

    private fun peerStatusLabel(status: Int): String = when (status) {
        WifiP2pDevice.CONNECTED -> "CONNECTED"
        WifiP2pDevice.INVITED -> "INVITED"
        WifiP2pDevice.FAILED -> "FAILED"
        WifiP2pDevice.AVAILABLE -> "AVAILABLE"
        WifiP2pDevice.UNAVAILABLE -> "UNAVAILABLE"
        else -> "STATUS($status)"
    }

    private fun describePeerWfd(dev: WifiP2pDevice): String {
        return runCatching {
            val wfdInfo = dev.javaClass.getMethod("getWfdInfo").invoke(dev) ?: return ""
            val cls = wfdInfo.javaClass
            val enabled = runCatching { cls.getMethod("isEnabled").invoke(wfdInfo) as? Boolean }.getOrNull()
                ?: runCatching { cls.getMethod("isWfdEnabled").invoke(wfdInfo) as? Boolean }.getOrNull()
                ?: false
            if (!enabled) return ""
            val type = runCatching { cls.getMethod("getDeviceType").invoke(wfdInfo) as? Int }.getOrNull() ?: -1
            val port = runCatching { cls.getMethod("getControlPort").invoke(wfdInfo) as? Int }.getOrNull() ?: -1
            val typeLabel = when (type) {
                0 -> "WFD-Source"
                1 -> "WFD-PrimarySink"
                2 -> "WFD-SecondarySink"
                3 -> "WFD-DualRole"
                else -> "WFD-Type($type)"
            }
            if (port > 0) "$typeLabel:$port" else typeLabel
        }.getOrDefault("")
    }

    private data class ActionResult(val success: Boolean, val detail: String)

    private fun trySetWfdInfo(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        ctrlPort: Int,
        maxThroughput: Int
    ): ActionResult {
        return try {
            val wfdInfoClass = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            val wfdInfo = wfdInfoClass.getConstructor().newInstance()
            // API 34+ public `setEnabled(boolean)` vs API < 34 hidden `setWfdEnabled(boolean)`
            val setEnabledMethod = runCatching {
                wfdInfoClass.getMethod("setEnabled", Boolean::class.javaPrimitiveType)
            }.getOrNull() ?: wfdInfoClass.getMethod("setWfdEnabled", Boolean::class.javaPrimitiveType)
            setEnabledMethod.invoke(wfdInfo, true)

            wfdInfoClass.getMethod("setDeviceType", Int::class.javaPrimitiveType)
                .invoke(wfdInfo, 1) // DEVICE_TYPE_PRIMARY_SINK = 1
            wfdInfoClass.getMethod("setSessionAvailable", Boolean::class.javaPrimitiveType)
                .invoke(wfdInfo, true)
            wfdInfoClass.getMethod("setControlPort", Int::class.javaPrimitiveType)
                .invoke(wfdInfo, ctrlPort)
            wfdInfoClass.getMethod("setMaxThroughput", Int::class.javaPrimitiveType)
                .invoke(wfdInfo, maxThroughput)
            runCatching {
                wfdInfoClass.getMethod("setContentProtectionSupported", Boolean::class.javaPrimitiveType)
                    .invoke(wfdInfo, false)
            }
            runCatching {
                wfdInfoClass.getMethod("setR2DeviceType", Int::class.javaPrimitiveType)
                    .invoke(wfdInfo, 1) // WFD R2 Primary Sink
            }.onFailure {
                runCatching {
                    wfdInfoClass.getMethod("setR2DeviceInfo", Int::class.javaPrimitiveType)
                        .invoke(wfdInfo, 1)
                }
            }

            val setWfdMethod = runCatching {
                mgr.javaClass.getMethod(
                    "setWfdInfo",
                    WifiP2pManager.Channel::class.java,
                    wfdInfoClass,
                    WifiP2pManager.ActionListener::class.java
                )
            }.getOrNull() ?: mgr.javaClass.getMethod(
                "setWFDInfo",
                WifiP2pManager.Channel::class.java,
                wfdInfoClass,
                WifiP2pManager.ActionListener::class.java
            )

            awaitActionListener { listener ->
                setWfdMethod.invoke(mgr, ch, wfdInfo, listener)
            }
        } catch (t: Throwable) {
            val rootCause = t.cause ?: t
            ActionResult(false, "${rootCause.javaClass.simpleName}: ${rootCause.message}")
        }
    }

    private fun tryDisableWfdInfo(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        runCatching {
            val wfdInfoClass = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            val wfdInfo = wfdInfoClass.getConstructor().newInstance()
            val setEnabled = runCatching {
                wfdInfoClass.getMethod("setEnabled", Boolean::class.javaPrimitiveType)
            }.getOrNull() ?: wfdInfoClass.getMethod("setWfdEnabled", Boolean::class.javaPrimitiveType)
            setEnabled.invoke(wfdInfo, false)
            val setWfd = runCatching {
                mgr.javaClass.getMethod("setWfdInfo", WifiP2pManager.Channel::class.java, wfdInfoClass, WifiP2pManager.ActionListener::class.java)
            }.getOrNull() ?: mgr.javaClass.getMethod("setWFDInfo", WifiP2pManager.Channel::class.java, wfdInfoClass, WifiP2pManager.ActionListener::class.java)
            setWfd.invoke(mgr, ch, wfdInfo, null)
        }
    }

    /**
     * Injects raw IEEE 802.11 WFA WFD Information Element (EID = 221 / 0xDD, OUI 50:6F:9A, Type 0x0A)
     * via `WifiP2pManager.setVendorElements`. Works on Android 13 (API 33) under `com.android.shell` (UID 2000)
     * even though Android 13 shell does not yet have `CONFIGURE_WIFI_DISPLAY`!
     */
    private fun trySetVendorWfdElement(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        ctrlPort: Int,
        maxThroughput: Int
    ): ActionResult {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                return ActionResult(false, "Requires API 33+ for setVendorElements")
            }
            val setVendorMethod = mgr.javaClass.getMethod(
                "setVendorElements",
                WifiP2pManager.Channel::class.java,
                List::class.java,
                WifiP2pManager.ActionListener::class.java
            )
            // Payload bytes inside ScanResult.InformationElement (id=221, idExt=0):
            // [WFA OUI 50 6F 9A] [WFD OUI Type 0A]
            // [Subelem 0: Device Info] id=00, len=00 06, devInfo=00 11 (Primary Sink + Session Available),
            // ctrlPort (2B BE), maxThroughput (2B BE)
            val payload = byteArrayOf(
                0x50, 0x6F.toByte(), 0x9A.toByte(), 0x0A,
                0x00, 0x00, 0x06,
                0x00, 0x11,
                ((ctrlPort ushr 8) and 0xFF).toByte(), (ctrlPort and 0xFF).toByte(),
                ((maxThroughput ushr 8) and 0xFF).toByte(), (maxThroughput and 0xFF).toByte()
            )
            val ieClass = Class.forName("android.net.wifi.ScanResult\$InformationElement")
            val ctor = ieClass.getConstructor(
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                ByteArray::class.java
            )
            val wfdIe = ctor.newInstance(221, 0, payload)
            awaitActionListener { listener ->
                setVendorMethod.invoke(mgr, ch, listOf(wfdIe), listener)
            }
        } catch (t: Throwable) {
            val rootCause = t.cause ?: t
            ActionResult(false, "${rootCause.javaClass.simpleName}: ${rootCause.message}")
        }
    }

    private fun setDeviceNameCompat(mgr: WifiP2pManager, ch: WifiP2pManager.Channel, name: String): Boolean {
        return runCatching {
            val m = mgr.javaClass.getMethod(
                "setDeviceName",
                WifiP2pManager.Channel::class.java,
                String::class.java,
                WifiP2pManager.ActionListener::class.java
            )
            val res = awaitActionListener { l -> m.invoke(mgr, ch, name, l) }
            if (res.success) {
                listener.onLog("INFO", "Wi-Fi Direct device name set to '$name'")
                true
            } else {
                listener.onLog("DEBUG", "setDeviceName note: ${res.detail}")
                false
            }
        }.getOrDefault(false)
    }

    private fun setMiracastModeCompat(mgr: WifiP2pManager, mode: Int) {
        runCatching {
            val m = mgr.javaClass.getMethod("setMiracastMode", Int::class.javaPrimitiveType)
            m.invoke(mgr, mode)
            listener.onLog("DEBUG", "setMiracastMode($mode) invoked")
        }.onFailure { err ->
            listener.onLog("DEBUG", "setMiracastMode($mode) skipped: ${(err.cause ?: err).message}")
        }
    }

    private fun clearPersistentGroupsCompat(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        runCatching {
            val deleteMethod = mgr.javaClass.getMethod(
                "deletePersistentGroup",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java
            )
            val reqPersistent = runCatching {
                val infoIface = Class.forName("android.net.wifi.p2p.WifiP2pManager\$PersistentGroupInfoListener")
                mgr.javaClass.getMethod(
                    "requestPersistentGroupInfo",
                    WifiP2pManager.Channel::class.java,
                    infoIface
                ) to infoIface
            }.getOrNull()

            if (reqPersistent != null) {
                val (reqMethod, infoIface) = reqPersistent
                val callbackFired = AtomicBoolean(false)
                val proxy = Proxy.newProxyInstance(
                    infoIface.classLoader,
                    arrayOf(infoIface)
                ) { proxyObj, method, args ->
                    when (method.name) {
                        "equals" -> proxyObj === args?.getOrNull(0)
                        "hashCode" -> System.identityHashCode(proxyObj)
                        "toString" -> "PersistentGroupClearProxy"
                        "onPersistentGroupInfoAvailable" -> {
                            callbackFired.set(true)
                            val groupListObj = args?.getOrNull(0)
                            val groups = runCatching {
                                @Suppress("UNCHECKED_CAST")
                                groupListObj?.javaClass?.getMethod("getGroupList")?.invoke(groupListObj) as? Collection<WifiP2pGroup>
                            }.getOrNull().orEmpty()
                            for (g in groups) {
                                val netId = runCatching {
                                    g.javaClass.getMethod("getNetworkId").invoke(g) as? Int
                                }.getOrNull() ?: continue
                                runCatching { deleteMethod.invoke(mgr, ch, netId, null) }
                            }
                            if (groups.isNotEmpty()) {
                                listener.onLog(
                                    "INFO",
                                    "Cleared ${groups.size} cached persistent Wi-Fi P2P group(s) for fresh GO negotiation"
                                )
                            } else if (!preservePersistentGroups && !groupFormed) {
                                sweepPersistentGroupsFallback(mgr, ch, deleteMethod, "empty-list-callback")
                            }
                            null
                        }
                        else -> null
                    }
                }
                reqMethod.invoke(mgr, ch, proxy)
                handler.postDelayed({
                    if (!preservePersistentGroups && !groupFormed && callbackFired.compareAndSet(false, true)) {
                        sweepPersistentGroupsFallback(mgr, ch, deleteMethod, "callback-timeout")
                    }
                }, 450L)
            } else if (!preservePersistentGroups && !groupFormed) {
                sweepPersistentGroupsFallback(mgr, ch, deleteMethod, "no-requestPersistentGroupInfo")
            }
        }.onFailure { err ->
            listener.onLog("DEBUG", "clearPersistentGroups skipped: ${(err.cause ?: err).message}")
        }
    }

    private fun parsePersistentGroupNetIdsFromDump(): DumpPersistentGroups {
        val uid = shellContext.effectiveUid
        if (uid != 0 && uid != 2000) {
            return DumpPersistentGroups(false, emptyList(), emptyList())
        }
        var dumpOut = runCatching { runCommandWithTimeout(listOf("dumpsys", "wifip2p"), 1500L) }.getOrDefault("")
        if (dumpOut.isBlank() || dumpOut.contains("Can't find service", ignoreCase = true)) {
            dumpOut = runCatching { runCommandWithTimeout(listOf("dumpsys", "wifi", "p2p"), 1500L) }.getOrDefault("")
        }
        if (dumpOut.isBlank()) {
            return DumpPersistentGroups(false, emptyList(), emptyList())
        }

        val networkNames = LinkedHashSet<String>()
        val netIds = LinkedHashSet<Int>()
        val topKeyRegex = Regex("^m[A-Z][A-Za-z0-9_]*\\b")
        val networkRegex = Regex("network:\\s*(\\S+)")
        val netIdRegex = Regex("(?:networkId|netId)\\s*[:=]\\s*(\\d+)")
        var inGroups = false

        for (raw in dumpOut.lineSequence()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith("mGroups")) {
                inGroups = true
            } else if (
                inGroups &&
                (
                    trimmed.startsWith("curState=") ||
                        trimmed.startsWith("rec[") ||
                        trimmed.startsWith("WifiP2p") ||
                        topKeyRegex.containsMatchIn(trimmed)
                    )
            ) {
                inGroups = false
            }
            if (!inGroups) continue

            networkRegex.find(trimmed)?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }?.let {
                networkNames.add(it)
            }
            netIdRegex.findAll(trimmed).forEach { match ->
                val parsed = match.groupValues.getOrNull(1)?.toIntOrNull()
                if (parsed != null && parsed >= 0) {
                    netIds.add(parsed)
                }
            }
        }
        return DumpPersistentGroups(
            dumpSucceeded = true,
            networkNames = networkNames.toList(),
            netIds = netIds.toList()
        )
    }

    private fun sweepPersistentGroupsFallback(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        deleteMethod: java.lang.reflect.Method,
        reason: String
    ) {
        if (preservePersistentGroups || groupFormed) return
        if (!persistentSweepInFlight.compareAndSet(false, true)) return

        thread(name = "WfdClearPersistentGroups", isDaemon = true) {
            try {
                if (preservePersistentGroups || groupFormed) return@thread
                val dump = parsePersistentGroupNetIdsFromDump()
                if (dump.dumpSucceeded && dump.networkNames.isEmpty() && dump.netIds.isEmpty()) {
                    listener.onLog("DEBUG", "Persistent Wi-Fi P2P group list already empty ($reason)")
                    return@thread
                }

                val candidates = LinkedHashSet<Int>()
                candidates.addAll(dump.netIds)
                if (dump.netIds.isEmpty() || dump.netIds.size < dump.networkNames.size) {
                    for (netId in 0..31) {
                        candidates.add(netId)
                    }
                }
                if (candidates.isEmpty()) return@thread

                val deletedIds = Collections.synchronizedList(ArrayList<Int>())
                val failedReasons = Collections.synchronizedSet(LinkedHashSet<String>())
                val latch = CountDownLatch(candidates.size)

                for (netId in candidates) {
                    if (preservePersistentGroups || groupFormed) {
                        latch.countDown()
                        continue
                    }
                    val invoked = runCatching {
                        val actionListener = object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                deletedIds.add(netId)
                                latch.countDown()
                            }

                            override fun onFailure(code: Int) {
                                failedReasons.add(p2pFailureReasonLabel(code))
                                latch.countDown()
                            }
                        }
                        deleteMethod.invoke(mgr, ch, netId, actionListener)
                    }
                    invoked.onFailure { err ->
                        val root = err.cause ?: err
                        failedReasons.add("${root.javaClass.simpleName}:${root.message}")
                        latch.countDown()
                    }
                }

                latch.await(1800L, TimeUnit.MILLISECONDS)
                if (deletedIds.isNotEmpty()) {
                    listener.onLog(
                        "INFO",
                        "Cleared ${deletedIds.size} cached persistent Wi-Fi P2P group(s) via fallback ($reason, ids=${deletedIds.sorted()}, dumpNetworks=${dump.networkNames})"
                    )
                    if (dump.networkNames.isNotEmpty()) {
                        runCatching { Thread.sleep(120L) }
                        val after = parsePersistentGroupNetIdsFromDump()
                        listener.onLog(
                            "DEBUG",
                            "Post-clear persistent P2P mGroups: ${after.networkNames.ifEmpty { listOf("none") }}"
                        )
                    }
                } else {
                    listener.onLog(
                        "WARN",
                        "Fallback deletePersistentGroup did not clear saved P2P group(s) ($reason, dumpNetworks=${dump.networkNames}, tried=$candidates, failures=$failedReasons)"
                    )
                }
            } finally {
                persistentSweepInFlight.set(false)
            }
        }
    }

    private fun setWifiP2pChannelsCompat(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        listenChannel: Int,
        operatingChannel: Int
    ): Boolean {
        return runCatching {
            val m = mgr.javaClass.getMethod(
                "setWifiP2pChannels",
                WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType,
                WifiP2pManager.ActionListener::class.java
            )
            val res = awaitActionListener { l -> m.invoke(mgr, ch, listenChannel, operatingChannel, l) }
            if (res.success) {
                val opLabel = if (operatingChannel == 0) "auto" else "$operatingChannel"
                listener.onLog("INFO", "Configured Wi-Fi P2P channels: listen=$listenChannel op=$opLabel")
                true
            } else {
                listener.onLog("DEBUG", "setWifiP2pChannels($listenChannel,$operatingChannel) note: ${res.detail}")
                false
            }
        }.onFailure { err ->
            listener.onLog("DEBUG", "setWifiP2pChannels skipped: ${(err.cause ?: err).message}")
        }.getOrDefault(false)
    }

    private fun isTransientP2pFailure(detail: String): Boolean {
        return detail.startsWith("ERROR(") || detail.startsWith("BUSY(") || detail == "timeout"
    }

    private fun trySetRootP2pDeviceType() {
        runCatching {
            for (iface in listOf("p2p-dev-wlan0", "p2p0", "wlan0")) {
                val proc = ProcessBuilder("wpa_cli", "-i", iface, "set", "device_type", "7-0050F204-1")
                    .redirectErrorStream(true)
                    .start()
                val out = BufferedReader(InputStreamReader(proc.inputStream)).readText().trim()
                val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    proc.waitFor(1000L, TimeUnit.MILLISECONDS)
                } else {
                    run {
                        proc.waitFor()
                        true
                    }
                }
                if (!finished) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        proc.destroyForcibly()
                    } else {
                        proc.destroy()
                    }
                    continue
                }
                if (proc.exitValue() == 0 && out.contains("OK", ignoreCase = true)) {
                    listener.onLog("INFO", "Root wpa_cli set device_type=7-0050F204-1 on $iface")
                    return
                }
            }
        }.onFailure { err ->
            listener.onLog("DEBUG", "wpa_cli device_type skipped: ${err.message}")
        }
    }

    private fun startListeningCompat(mgr: WifiP2pManager, ch: WifiP2pManager.Channel): Boolean {
        return runCatching {
            val m = mgr.javaClass.getMethod(
                "startListening",
                WifiP2pManager.Channel::class.java,
                WifiP2pManager.ActionListener::class.java
            )
            val res = awaitActionListener { l -> m.invoke(mgr, ch, l) }
            if (res.success) {
                listener.onLog("INFO", "P2P passive listen enabled")
                true
            } else {
                listener.onLog("DEBUG", "startListening note: ${res.detail}")
                false
            }
        }.getOrDefault(false)
    }

    private fun normalizeP2pBand(band: String?): String = when (band?.trim()?.lowercase()) {
        "5ghz_ch36" -> "5ghz_ch36"
        "24ghz_ch6" -> "24ghz_ch6"
        else -> "auto_5ghz"
    }

    @Suppress("DEPRECATION")
    private fun getActiveSta5GhzNonDfsChannel(): Pair<Int, Int> {
        var freqMhz = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val cm = (shellContext.getSystemService(Context.CONNECTIVITY_SERVICE)
                    ?: rawContext.getSystemService(Context.CONNECTIVITY_SERVICE)) as? ConnectivityManager
                val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    val info = caps.transportInfo as? WifiInfo
                    if (info != null && info.frequency > 0) {
                        freqMhz = info.frequency
                    }
                }
            }
        }
        if (freqMhz <= 0) {
            runCatching {
                val wm = (shellContext.applicationContext.getSystemService(Context.WIFI_SERVICE)
                    ?: rawContext.applicationContext.getSystemService(Context.WIFI_SERVICE)) as? WifiManager
                val info = wm?.connectionInfo
                if (info != null && info.frequency > 0) {
                    freqMhz = info.frequency
                }
            }
        }
        val ch = frequencyToWifiChannel(freqMhz)
        lastStaFreqMhz = freqMhz
        lastStaChannel = ch
        val nonDfsOpCh = if (ch in NON_DFS_5GHZ_CHANNELS) ch else 0
        return freqMhz to nonDfsOpCh
    }

    private fun frequencyToWifiChannel(freqMhz: Int): Int = when (freqMhz) {
        2484 -> 14
        in 2412..2472 -> (freqMhz - 2407) / 5
        in 5180..5885 -> (freqMhz - 5000) / 5
        else -> 0
    }

    private fun applyP2pBandPreference(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        band: String
    ): Boolean {
        return when (normalizeP2pBand(band)) {
            "5ghz_ch36" -> {
                if (setWifiP2pChannelsCompat(mgr, ch, 0, 36)) {
                    true
                } else if (setWifiP2pChannelsCompat(mgr, ch, 6, 36)) {
                    true
                } else {
                    listener.onLog("WARN", "5 GHz Ch 36 rejected by Wi-Fi P2P driver; falling back to auto channel selection")
                    setWifiP2pChannelsCompat(mgr, ch, 0, 0)
                }
            }
            "24ghz_ch6" -> {
                if (setWifiP2pChannelsCompat(mgr, ch, 6, 6)) {
                    true
                } else {
                    setWifiP2pChannelsCompat(mgr, ch, 6, 0)
                }
            }
            else -> {
                val (staFreq, staOpCh) = getActiveSta5GhzNonDfsChannel()
                if (staOpCh > 0) {
                    listener.onLog(
                        "INFO",
                        "Matching Wi-Fi P2P operating channel ($staOpCh, ${staFreq}MHz) to active STA Wi-Fi channel for low-jitter coexistence"
                    )
                    if (setWifiP2pChannelsCompat(mgr, ch, 0, staOpCh)) {
                        true
                    } else {
                        listener.onLog("DEBUG", "Co-channel P2P opCh=$staOpCh declined by driver; falling back to auto channel selection")
                        setWifiP2pChannelsCompat(mgr, ch, 0, 0)
                    }
                } else {
                    setWifiP2pChannelsCompat(mgr, ch, 0, 0)
                }
            }
        }
    }

    private fun createGroupCompat(mgr: WifiP2pManager, ch: WifiP2pManager.Channel) {
        runCatching { awaitActionListener { l -> mgr.stopPeerDiscovery(ch, l) } }
        runCatching {
            val stopListen = mgr.javaClass.getMethod(
                "stopListening",
                WifiP2pManager.Channel::class.java,
                WifiP2pManager.ActionListener::class.java
            )
            awaitActionListener { l -> stopListen.invoke(mgr, ch, l) }
        }
        val prefer5GhzGroup = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && configuredP2pBand != "24ghz_ch6"
        if (prefer5GhzGroup) {
            val cfgRes = runCatching {
                val cfg = Api29GroupConfigHelper.build5GhzGroupConfig(configuredDeviceName)
                awaitActionListener { l -> mgr.createGroup(ch, cfg, l) }
            }.getOrNull()
            if (cfgRes != null && cfgRes.success) {
                listener.onLog("INFO", "Autonomous P2P Group started (5 GHz GO mode)")
                return
            }
            if (cfgRes != null) {
                listener.onLog("DEBUG", "5 GHz GO createGroup note (${cfgRes.detail}); falling back to standard createGroup")
                if (isTransientP2pFailure(cfgRes.detail)) {
                    awaitActionListener { l -> mgr.removeGroup(ch, l) }
                    if (Looper.myLooper() != handlerThread.looper) {
                        runCatching { Thread.sleep(250L) }
                    }
                }
            }
        }

        var res = awaitActionListener { l -> mgr.createGroup(ch, l) }
        if (!res.success && isTransientP2pFailure(res.detail)) {
            listener.onLog("DEBUG", "createGroup initial attempt (${res.detail}); removing stale group & retrying...")
            awaitActionListener { l -> mgr.removeGroup(ch, l) }
            if (Looper.myLooper() != handlerThread.looper) {
                runCatching { Thread.sleep(250L) }
            }
            res = awaitActionListener { l -> mgr.createGroup(ch, l) }
        }
        if (res.success) {
            listener.onLog("INFO", "Autonomous P2P Group started (GO mode)")
        } else {
            listener.onLog("WARN", "createGroup failed: ${res.detail}")
        }
    }

    private fun dumpP2pDiagnosticsAsync(triggerReason: String) {
        val uid = shellContext.effectiveUid
        if (uid != 0 && uid != 2000) return
        val now = System.currentTimeMillis()
        if (now - lastDiagDumpMs < 8000L) return
        lastDiagDumpMs = now

        thread(name = "WfdP2pDiag", isDaemon = true) {
            listener.onLog("WARN", "[P2P-Diag] Capturing Wi-Fi Direct diagnostic snapshot ($triggerReason)...")
            runCatching {
                var dumpOut = runCommandWithTimeout(listOf("dumpsys", "wifip2p"), 2000L)
                if (dumpOut.isBlank() || dumpOut.contains("Can't find service", ignoreCase = true)) {
                    dumpOut = runCommandWithTimeout(listOf("dumpsys", "wifi", "p2p"), 2000L)
                }
                if (dumpOut.isNotBlank()) {
                    val keyLines = ArrayList<String>()
                    val recLines = ArrayList<String>()
                    for (raw in dumpOut.lineSequence()) {
                        val trimmed = raw.trim()
                        if (trimmed.isEmpty()) continue
                        if (trimmed.startsWith("rec[")) {
                            recLines.add(trimmed)
                        } else if (
                            trimmed.startsWith("curState=") ||
                            trimmed.startsWith("mGroup") ||
                            trimmed.startsWith("networkId:") ||
                            trimmed.startsWith("netId:") ||
                            trimmed.startsWith("mSavedPeerConfig") ||
                            trimmed.startsWith("mAutonomousGroup") ||
                            trimmed.startsWith("mWfdInfo") ||
                            trimmed.startsWith("mMiracastMode") ||
                            trimmed.startsWith("mExternalApprover") ||
                            trimmed.startsWith("mThisDevice") ||
                            trimmed.startsWith("Device:") ||
                            trimmed.startsWith("status:") ||
                            trimmed.contains("Approver", ignoreCase = true) ||
                            trimmed.contains("WFD", ignoreCase = false)
                        ) {
                            keyLines.add(trimmed)
                        }
                    }
                    for (line in keyLines.take(12)) {
                        listener.onLog("DEBUG", "[P2P-State] $line")
                    }
                    for (rec in recLines.takeLast(12)) {
                        listener.onLog("DEBUG", "[P2P-Rec] $rec")
                    }
                }
            }

            runCatching {
                val logOut = runCommandWithTimeout(listOf("logcat", "-d", "-t", "150", "-v", "time"), 2000L)
                if (logOut.isNotBlank()) {
                    val matched = logOut.lineSequence()
                        .map { it.trim() }
                        .filter { line ->
                            line.isNotEmpty() &&
                                !line.contains("MiracastFgService") &&
                                !line.contains("[P2P-") &&
                                (
                                    line.contains("WifiP2p", ignoreCase = true) ||
                                        line.contains("SemWifiP2p", ignoreCase = true) ||
                                        line.contains("SupplicantP2p", ignoreCase = true) ||
                                        line.contains("wpa_supplicant", ignoreCase = true) ||
                                        line.contains("P2P-", ignoreCase = false) ||
                                        line.contains("GO_NEG", ignoreCase = false) ||
                                        line.contains("PROV_DISC", ignoreCase = false)
                                    )
                        }
                        .toList()
                        .takeLast(14)
                    for (line in matched) {
                        listener.onLog("DEBUG", "[OS-Log] $line")
                    }
                }
            }

            runCatching {
                val ipOut = runCommandWithTimeout(listOf("ip", "-4", "-o", "addr", "show"), 1000L)
                for (line in ipOut.lineSequence().map { it.trim() }.filter {
                    it.contains("p2p") || it.contains("192.168.49.") || it.contains("192.168.137.")
                }) {
                    listener.onLog("DEBUG", "[P2P-IP] $line")
                }
            }
            runCatching {
                val neighOut = runCommandWithTimeout(listOf("ip", "neigh", "show"), 1000L)
                for (line in neighOut.lineSequence().map { it.trim() }.filter {
                    it.contains("p2p") || it.contains("192.168.49.") || it.contains("192.168.137.")
                }.take(10)) {
                    listener.onLog("DEBUG", "[P2P-Neigh] $line")
                }
            }
            runCatching {
                val routeOut = runCommandWithTimeout(listOf("ip", "route", "show", "table", "all"), 1000L)
                for (line in routeOut.lineSequence().map { it.trim() }.filter {
                    it.contains("p2p") || it.contains("192.168.49.") || it.contains("192.168.137.")
                }.take(10)) {
                    listener.onLog("DEBUG", "[P2P-Route] $line")
                }
            }
        }
    }

    private fun runCommandWithTimeout(cmd: List<String>, timeoutMs: Long): String {
        val proc = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        val buf = StringBuilder()
        val readerThread = thread(name = "P2pCmdRead", isDaemon = true) {
            runCatching {
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                    var count = 0
                    for (line in lines) {
                        buf.append(line).append('\n')
                        count++
                        if (count >= 1200) break
                    }
                }
            }
        }
        val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } else {
            run {
                proc.waitFor()
                true
            }
        }
        if (!finished) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                proc.destroyForcibly()
            } else {
                proc.destroy()
            }
        }
        runCatching { readerThread.join(250L) }
        return buf.toString()
    }

    private fun waitForGroupRemoved(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel
    ) {
        if (Looper.myLooper() == handlerThread.looper) return
        val deadline = System.currentTimeMillis() + 950L
        while (System.currentTimeMillis() < deadline) {
            val latch = CountDownLatch(1)
            var stillFormed = false
            mgr.requestConnectionInfo(ch) { info ->
                stillFormed = (info != null && info.groupFormed)
                latch.countDown()
            }
            runCatching { latch.await(300L, TimeUnit.MILLISECONDS) }
            if (!stillFormed) {
                runCatching { Thread.sleep(180L) }
                return
            }
            runCatching { Thread.sleep(75L) }
        }
    }

    private fun p2pFailureReasonLabel(reason: Int): String = when (reason) {
        WifiP2pManager.ERROR -> "ERROR(0)"
        WifiP2pManager.P2P_UNSUPPORTED -> "P2P_UNSUPPORTED(1)"
        WifiP2pManager.BUSY -> "BUSY(2)"
        WifiP2pManager.NO_SERVICE_REQUESTS -> "NO_SERVICE_REQUESTS(3)"
        else -> "FAILURE($reason)"
    }

    private fun awaitActionListener(invoke: (WifiP2pManager.ActionListener) -> Unit): ActionResult {
        val latch = CountDownLatch(1)
        var ok = false
        var detail = "ok"
        val actionListener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                ok = true
                detail = "onSuccess"
                latch.countDown()
            }

            override fun onFailure(reason: Int) {
                ok = false
                detail = p2pFailureReasonLabel(reason)
                latch.countDown()
            }
        }
        return try {
            invoke(actionListener)
            // WifiP2pManager delivers callbacks on handlerThread.looper; never block that looper itself.
            if (Looper.myLooper() == handlerThread.looper) {
                return ActionResult(true, "dispatched-async")
            }
            if (!latch.await(2500L, TimeUnit.MILLISECONDS)) {
                return ActionResult(false, "timeout")
            }
            ActionResult(ok, detail)
        } catch (t: Throwable) {
            val root = t.cause ?: t
            ActionResult(false, "${root.javaClass.simpleName}: ${root.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun extractConnectionInfo(intent: Intent): WifiP2pInfo? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO, WifiP2pInfo::class.java)
        } else {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
        }
    }

    @Suppress("DEPRECATION")
    private fun extractThisDevice(intent: Intent): WifiP2pDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE, WifiP2pDevice::class.java)
        } else {
            intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
        }
    }

    private fun queryThisDeviceNameAsync(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onResult: (String) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            onResult(lastReportedDeviceName)
            return
        }
        runCatching {
            Api29DeviceInfoHelper.requestDeviceNameAsync(mgr, ch) { devName ->
                if (devName.isNotBlank()) {
                    lastReportedDeviceName = devName
                }
                onResult(devName)
            }
        }.onFailure {
            onResult(lastReportedDeviceName)
        }
    }

    private fun requestThisDeviceNameCompat(mgr: WifiP2pManager, ch: WifiP2pManager.Channel): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return lastReportedDeviceName
        if (Looper.myLooper() == handlerThread.looper) return lastReportedDeviceName
        val latch = CountDownLatch(1)
        var resolved = ""
        val dispatched = runCatching {
            Api29DeviceInfoHelper.requestDeviceNameAsync(mgr, ch) { devName ->
                resolved = devName
                latch.countDown()
            }
            true
        }.getOrDefault(false)
        if (!dispatched) return lastReportedDeviceName
        runCatching { latch.await(500L, TimeUnit.MILLISECONDS) }
        return resolved.ifBlank { lastReportedDeviceName }
    }

    private fun verifyAndReapplyDeviceNameIfNeeded(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        reportedRaw: String,
        reason: String
    ) {
        if (!wfdActive || groupFormed || createGroupMode) return
        val uid = shellContext.effectiveUid
        if (uid != 0 && uid != 2000 && uid != 1000) return

        val reported = reportedRaw.trim()
        val expected = configuredDeviceName.trim().take(32)
        if (expected.isEmpty() || reported.isEmpty() || reported == expected) return

        val now = System.currentTimeMillis()
        if (now - lastNameReapplyMs < 800L || nameReapplyCount >= 4) return
        lastNameReapplyMs = now
        nameReapplyCount++

        runCatching {
            val m = mgr.javaClass.getMethod(
                "setDeviceName",
                WifiP2pManager.Channel::class.java,
                String::class.java,
                WifiP2pManager.ActionListener::class.java
            )
            val actionListener = object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    lastReportedDeviceName = expected
                    listener.onLog("INFO", "Re-applied Wi-Fi Direct device name '$expected' ($reason, was '$reported')")
                    listener.onP2pStateChanged(buildStatusJson())
                    if (wfdActive && !groupFormed && !createGroupMode) {
                        if (activeStrategy == "SHELL_VENDOR_ELEMENTS_WFD_IE") {
                            trySetVendorWfdElement(mgr, ch, configuredCtrlPort, configuredMaxThroughputMbps)
                            runCatching { mgr.discoverPeers(ch, null) }
                        } else if (usedPassiveListen) {
                            startListeningCompat(mgr, ch)
                        }
                    }
                }

                override fun onFailure(code: Int) {
                    listener.onLog("DEBUG", "Re-apply setDeviceName($reason) failed: code=$code")
                }
            }
            m.invoke(mgr, ch, configuredDeviceName, actionListener)
        }.onFailure { err ->
            listener.onLog("DEBUG", "Re-apply setDeviceName($reason) skipped: ${(err.cause ?: err).message}")
        }
    }

    private fun buildLegacyLimitationMessage(uid: Int, wfdErr: String, vendorErr: String): String {
        return when {
            uid !in listOf(0, 2000) ->
                "Running unprivileged (uid=$uid). Start the embedded ADB/Root shell daemon (or run the 1-line ADB helper) for Win+K WFD beacons, or use Wi-Fi LAN MS-MICE / Direct IP."
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ->
                "Stock Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) restricts CONFIGURE_WIFI_DISPLAY even for ADB shell (setWfdInfo=$wfdErr). Root (su) unlocks native Win+K beacons on older Android; without root, use MS-MICE LAN mode or Direct RTSP!"
            else ->
                "WFD beacon rejected by firmware/OS (setWfdInfo=$wfdErr, setVendorElements=$vendorErr). Use MS-MICE / Direct IP fallback."
        }
    }

    private fun buildStatusJson(): String {
        val uid = runCatching { Os.getuid() }.getOrDefault(-1)
        val obj = JSONObject()
        obj.put("uid", uid)
        obj.put("pid", runCatching { Os.getpid() }.getOrDefault(-1))
        obj.put("sdk", Build.VERSION.SDK_INT)
        obj.put("androidVersion", Build.VERSION.RELEASE ?: "")
        obj.put("packageIdentity", shellContext.effectivePackageName)
        obj.put("strategy", activeStrategy)
        obj.put("deviceName", configuredDeviceName)
        obj.put("reportedDeviceName", lastReportedDeviceName)
        obj.put("ctrlPort", configuredCtrlPort)
        obj.put("p2pBand", configuredP2pBand)
        obj.put("staFreqMhz", lastStaFreqMhz)
        obj.put("staChannel", lastStaChannel)
        obj.put("lowLatencyBoostActive", lowLatencyBoostActive)
        obj.put("preservePersistentGroups", preservePersistentGroups)
        obj.put("p2pDiscoverable", p2pDiscoverable)
        obj.put("usedPassiveListen", usedPassiveListen)
        obj.put("groupFormed", groupFormed)
        obj.put("isGroupOwner", isGroupOwner)
        obj.put("groupInterface", lastGroupInterface)
        obj.put("goIp", lastGroupOwnerIp)
        obj.put("peerIp", lastPeerIp)
        obj.put("peerMac", lastPeerMac)
        obj.put("peerName", lastPeerName)
        obj.put("error", lastError)
        return obj.toString()
    }

    private fun isUsableIpv4(ip: String): Boolean {
        if (!ip.contains('.')) return false
        return runCatching {
            val addr = InetAddress.getByName(ip)
            addr is Inet4Address && !addr.isLoopbackAddress && !addr.isMulticastAddress
        }.getOrDefault(false)
    }

    companion object {
        private const val VENDOR_IE_REFRESH_INTERVAL_MS = 90_000L
        private const val P2P_POLL_INTERVAL_MS = 1_500L
        private const val P2P_DISCOVERY_POLL_INTERVAL_MS = 350L
        private val PKG_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")
        private val NON_DFS_5GHZ_CHANNELS = setOf(36, 40, 44, 48, 149, 153, 157, 161, 165)
    }
}

@SuppressLint("MissingPermission")
@RequiresApi(Build.VERSION_CODES.Q)
private object Api29DeviceInfoHelper {
    fun requestDeviceNameAsync(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onResult: (String) -> Unit
    ) {
        mgr.requestDeviceInfo(ch) { dev ->
            onResult(dev?.deviceName.orEmpty())
        }
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
private object Api29GroupConfigHelper {
    fun build5GhzGroupConfig(deviceName: String): WifiP2pConfig {
        val clean = deviceName.replace(Regex("[^a-zA-Z0-9_-]"), "").take(16).ifEmpty { "Miracast" }
        return WifiP2pConfig.Builder()
            .setNetworkName("DIRECT-MW-$clean")
            .setPassphrase("Miracast5G")
            .enablePersistentMode(false)
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
            .build()
    }
}

@SuppressLint("PrivateApi")
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33ExternalApproverCompat {
    private const val DETACH_REASON_REPLACE = 3

    fun register(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        macStr: String,
        listener: WfdPrivilegedController.Listener,
        onDetachedOrFailed: (String, Boolean) -> Unit
    ) {
        runCatching {
            val mac = MacAddress.fromString(macStr)
            val listenerIface = Class.forName("android.net.wifi.p2p.WifiP2pManager\$ExternalApproverRequestListener")
            val replaceReasonCode = readConstInt(listenerIface, "APPROVER_DETACH_REASON_REPLACE")
                ?: readConstInt(WifiP2pManager::class.java, "APPROVER_DETACH_REASON_REPLACE")
                ?: DETACH_REASON_REPLACE
            val failureReasonCode = readConstInt(listenerIface, "APPROVER_DETACH_REASON_FAILURE")
                ?: readConstInt(WifiP2pManager::class.java, "APPROVER_DETACH_REASON_FAILURE")
                ?: 1

            val proxy = Proxy.newProxyInstance(
                listenerIface.classLoader,
                arrayOf(listenerIface)
            ) { proxyObj, method, args ->
                when (method.name) {
                    "equals" -> proxyObj === args?.getOrNull(0)
                    "hashCode" -> System.identityHashCode(proxyObj)
                    "toString" -> "ExternalApproverProxy($macStr)"
                    "onAttached" -> {
                        val attachedMac = (args?.getOrNull(0) as? MacAddress)?.toString() ?: macStr
                        listener.onLog("INFO", "ExternalApprover attached for $attachedMac (auto-accept ready)")
                        null
                    }
                    "onDetached" -> {
                        val detachedMac = (args?.getOrNull(0) as? MacAddress)?.toString() ?: macStr
                        val reason = (args?.getOrNull(1) as? Int) ?: -1
                        val reasonLabel = detachReasonLabel(listenerIface, reason)
                        val isFailure = (reason == failureReasonCode)
                        val level = if (reason == replaceReasonCode || reason == 0 || isFailure) "DEBUG" else "WARN"
                        listener.onLog(
                            level,
                            "ExternalApprover detached for $detachedMac (reason=$reasonLabel)" +
                                if (isFailure) "; pausing approver retries for this peer" else ""
                        )
                        if (reason != replaceReasonCode) {
                            onDetachedOrFailed(macStr, isFailure)
                        }
                        null
                    }
                    "onPinGenerated" -> {
                        val pinMac = (args?.getOrNull(0) as? MacAddress)?.toString() ?: macStr
                        val pin = args?.getOrNull(1) as? String
                        listener.onLog("INFO", "ExternalApprover PIN generated for $pinMac: $pin")
                        null
                    }
                    "onConnectionRequested" -> {
                        val reqType = (args?.getOrNull(0) as? Int) ?: -1
                        val cfg = args?.getOrNull(1) as? WifiP2pConfig
                        val dev = args?.getOrNull(2) as? WifiP2pDevice
                        val targetMac = runCatching {
                            dev?.deviceAddress?.takeIf { it.isNotBlank() }?.let { MacAddress.fromString(it) }
                        }.getOrNull() ?: mac
                        val reqLabel = requestTypeLabel(listenerIface, reqType)
                        val wpsLabel = wpsSetupLabel(cfg?.wps?.setup ?: -1)
                        val devName = dev?.deviceName?.ifBlank { "?" } ?: "?"
                        listener.onLog(
                            "INFO",
                            "ExternalApprover: incoming $reqLabel from '$devName' ($targetMac) [wps=$wpsLabel] -> auto-accepting!"
                        )
                        runCatching {
                            val acceptConst = readConstInt(WifiP2pManager::class.java, "CONNECTION_REQUEST_ACCEPT")
                                ?: readConstInt(listenerIface, "CONNECTION_REQUEST_ACCEPT")
                                ?: 0
                            val actionListener = object : WifiP2pManager.ActionListener {
                                override fun onSuccess() {
                                    listener.onLog("INFO", "ExternalApprover accepted connection for $targetMac")
                                }

                                override fun onFailure(reason: Int) {
                                    listener.onLog("WARN", "ExternalApprover setConnectionRequestResult($targetMac) failed: reason=$reason")
                                }
                            }
                            val setResMethod4 = runCatching {
                                mgr.javaClass.getMethod(
                                    "setConnectionRequestResult",
                                    WifiP2pManager.Channel::class.java,
                                    MacAddress::class.java,
                                    Int::class.javaPrimitiveType,
                                    WifiP2pManager.ActionListener::class.java
                                )
                            }.getOrNull()
                            if (setResMethod4 != null) {
                                setResMethod4.invoke(mgr, ch, targetMac, acceptConst, actionListener)
                            } else {
                                val setResMethod5 = mgr.javaClass.getMethod(
                                    "setConnectionRequestResult",
                                    WifiP2pManager.Channel::class.java,
                                    MacAddress::class.java,
                                    Int::class.javaPrimitiveType,
                                    String::class.java,
                                    WifiP2pManager.ActionListener::class.java
                                )
                                setResMethod5.invoke(mgr, ch, targetMac, acceptConst, null, actionListener)
                            }
                        }.onFailure { err ->
                            val root = err.cause ?: err
                            listener.onLog("WARN", "setConnectionRequestResult($targetMac) error: ${root.javaClass.simpleName}: ${root.message}")
                        }
                        null
                    }
                    else -> null
                }
            }
            val addMethod = mgr.javaClass.getMethod(
                "addExternalApprover",
                WifiP2pManager.Channel::class.java,
                MacAddress::class.java,
                listenerIface
            )
            addMethod.invoke(mgr, ch, mac, proxy)
        }.onFailure { err ->
            onDetachedOrFailed(macStr, true)
            val root = err.cause ?: err
            listener.onLog("WARN", "addExternalApprover($macStr) failed: ${root.javaClass.simpleName}: ${root.message}")
        }
    }

    private fun readConstInt(clazz: Class<*>, fieldName: String): Int? = runCatching {
        clazz.getField(fieldName).getInt(null)
    }.getOrNull()

    private fun detachReasonLabel(listenerIface: Class<*>, reason: Int): String {
        val candidates = listOf(
            "APPROVER_DETACH_REASON_REMOVE",
            "APPROVER_DETACH_REASON_FAILURE",
            "APPROVER_DETACH_REASON_CLOSE",
            "APPROVER_DETACH_REASON_REPLACE"
        )
        for (name in candidates) {
            val v = readConstInt(listenerIface, name) ?: readConstInt(WifiP2pManager::class.java, name)
            if (v == reason) return "${name.removePrefix("APPROVER_DETACH_REASON_")}($reason)"
        }
        return "UNKNOWN($reason)"
    }

    private fun requestTypeLabel(listenerIface: Class<*>, reqType: Int): String {
        val candidates = listOf(
            "REQUEST_TYPE_NEGOTIATION",
            "REQUEST_TYPE_INVITATION",
            "REQUEST_TYPE_JOIN"
        )
        for (name in candidates) {
            val v = readConstInt(listenerIface, name) ?: readConstInt(WifiP2pManager::class.java, name)
            if (v == reqType) return "${name.removePrefix("REQUEST_TYPE_")}($reqType)"
        }
        return "TYPE($reqType)"
    }

    private fun wpsSetupLabel(setup: Int): String = when (setup) {
        WpsInfo.PBC -> "PBC"
        WpsInfo.DISPLAY -> "DISPLAY"
        WpsInfo.KEYPAD -> "KEYPAD"
        WpsInfo.LABEL -> "LABEL"
        WpsInfo.INVALID -> "INVALID"
        else -> "WPS($setup)"
    }
}

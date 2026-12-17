package io.github.panictitan.miracast.miracast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.InputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * [MS-MICE] (Miracast over Infrastructure Connection Establishment) listener & mDNS responder.
 * Registers `_display._tcp` on port 7250 with `container_id={<UUID>}` via Android NsdManager and
 * listens on TCP 7250 for Windows 10/11 `SOURCE_READY` / `STOP_PROJECTION` commands.
 *
 * Enables casting over regular LAN Wi-Fi WITHOUT requiring privileged WFD P2P driver beacons,
 * serving as a critical non-root workaround for older stock Android versions (Android 6–12).
 */
class MiceServer(
    private val context: Context,
    private val tcpPort: Int = 7250,
    private val callbacks: MiceCallbacks
) {
    interface MiceCallbacks {
        fun onLog(level: String, message: String)
        fun onSourceReady(sourceIp: String, rtspPort: Int, friendlyName: String)
        fun onStopProjection(sourceIp: String)
    }

    private enum class RegState {
        UNREGISTERED,
        REGISTERING,
        REGISTERED,
        UNREGISTERING
    }

    private val running = AtomicBoolean(false)
    private val nsdLock = Any()
    private val regGeneration = AtomicInteger(0)
    private var serverSocket: ServerSocket? = null
    private var nsdManager: NsdManager? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var regState = RegState.UNREGISTERED
    private var nsdConfirmed = false
    private var forceReannounce = false
    private var currentServiceName: String = ""
    private var pendingServiceName: String? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val fallbackRunning = AtomicBoolean(false)
    private val passiveObserverRunning = AtomicBoolean(false)
    private val fallbackSendLock = Any()
    private val mdnsCooldownLock = Any()
    private val lastMulticastReplyByKey = HashMap<String, Long>()
    @Volatile
    private var preferBuiltInMdns: Boolean = false
    @Volatile
    private var loggedWinChecklist: Boolean = false
    @Volatile
    private var fallbackSocket: MulticastSocket? = null
    @Volatile
    private var passiveObserverSocket: MulticastSocket? = null
    private var fallbackSendSocket: MulticastSocket? = null
    private var lastFallbackSendIfaceName: String? = null
    private val queryLogLock = Any()
    private val lastQueryLogByKey = HashMap<String, Long>()
    private val containerGuid: String by lazy { loadOrCreateContainerGuid() }

    fun start(deviceName: String, preferBuiltInMdns: Boolean = false) {
        val cleanName = deviceName.ifBlank { "Miracast-Tablet" }
        val wasStopped = running.compareAndSet(false, true)
        if (!wasStopped) {
            val modeChanged = (this.preferBuiltInMdns != preferBuiltInMdns)
            val nameChanged = synchronized(nsdLock) { currentServiceName != cleanName }
            if (modeChanged || nameChanged) {
                this.preferBuiltInMdns = preferBuiltInMdns
                applyMdnsPreference(cleanName)
            }
            return
        }

        this.preferBuiltInMdns = preferBuiltInMdns
        acquireMulticastLock()
        applyMdnsPreference(cleanName)

        if (!loggedWinChecklist) {
            loggedWinChecklist = true
            callbacks.onLog(
                "INFO",
                "MS-MICE checklist: keep Windows Wi-Fi turned ON, set network profile to Private (not Public), and disable router AP/multicast isolation"
            )
        }

        thread(name = "MiceTcpServer", isDaemon = true) {
            try {
                var srv: ServerSocket? = null
                var lastErr: Throwable? = null
                for (attempt in 0 until 4) {
                    try {
                        srv = ServerSocket().apply {
                            reuseAddress = true
                            bind(InetSocketAddress(tcpPort), 8)
                        }
                        break
                    } catch (t: Throwable) {
                        lastErr = t
                        if (!running.get() || attempt == 3) break
                        Thread.sleep(150L)
                    }
                }
                if (srv == null) {
                    if (running.get()) {
                        callbacks.onLog("WARN", "MS-MICE TCP bind failed on :$tcpPort (${lastErr?.message})")
                    }
                    return@thread
                }
                serverSocket = srv
                callbacks.onLog("INFO", "MS-MICE TCP server listening on :$tcpPort (name='$cleanName', container_id={$containerGuid})")
                while (running.get()) {
                    val client = srv.accept()
                    thread(name = "MiceClient-${client.inetAddress.hostAddress}", isDaemon = true) {
                        handleClient(client)
                    }
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    callbacks.onLog("WARN", "MS-MICE server error: ${t.message}")
                }
            }
        }
    }

    private fun applyMdnsPreference(serviceName: String) {
        if (!running.get()) return
        if (preferBuiltInMdns) {
            stopPassiveQueryObserver()
            unregisterMdns()
            synchronized(nsdLock) {
                pendingServiceName = null
                forceReannounce = false
                currentServiceName = serviceName
            }
            callbacks.onLog("INFO", "Using built-in RFC 6762 mDNS responder for _display._tcp:$tcpPort (name='$serviceName')")
            startFallbackMdnsResponder(serviceName)
        } else {
            stopFallbackMdnsResponder()
            registerOrQueueMdns(serviceName, forceRefresh = false)
        }
    }

    fun refreshAnnouncement(deviceName: String? = null) {
        if (!running.get()) return
        val name = deviceName?.takeIf { it.isNotBlank() } ?: synchronized(nsdLock) {
            currentServiceName.ifBlank { "Miracast-Tablet" }
        }
        if (preferBuiltInMdns || fallbackRunning.get()) {
            thread(name = "MiceFallbackReannounce", isDaemon = true) {
                sendFallbackAnnouncementBurst(name, count = 2)
            }
            return
        }
        registerOrQueueMdns(name, forceRefresh = true)
    }

    fun stop() {
        running.set(false)
        regGeneration.incrementAndGet()
        synchronized(nsdLock) {
            pendingServiceName = null
            forceReannounce = false
            nsdConfirmed = false
        }
        stopPassiveQueryObserver()
        stopFallbackMdnsResponder()
        runCatching { serverSocket?.close() }
        serverSocket = null
        unregisterMdns()
        releaseMulticastLock()
    }

    private fun handleClient(client: Socket) {
        val ip = client.inetAddress.hostAddress.orEmpty()
        try {
            val input = client.getInputStream()
            while (running.get()) {
                val hdr = ByteArray(4)
                if (!readExact(input, hdr, 4)) break
                val size = ((hdr[0].toInt() and 0xFF) shl 8) or (hdr[1].toInt() and 0xFF)
                val version = hdr[2].toInt() and 0xFF
                val command = hdr[3].toInt() and 0xFF
                val bodyLen = (size - 4).coerceAtLeast(0).coerceAtMost(65536)
                val body = ByteArray(bodyLen)
                if (bodyLen > 0 && !readExact(input, body, bodyLen)) break

                var rtspPort = 7236
                var friendlyName = ip
                var pos = 0
                while (pos + 3 <= body.size) {
                    val tlvType = body[pos].toInt() and 0xFF
                    val tlvLen = ((body[pos + 1].toInt() and 0xFF) shl 8) or (body[pos + 2].toInt() and 0xFF)
                    pos += 3
                    if (pos + tlvLen > body.size) break
                    val valBytes = body.copyOfRange(pos, pos + tlvLen)
                    pos += tlvLen
                    when (tlvType) {
                        TLV_FRIENDLY_NAME -> {
                            friendlyName = decodeFriendlyName(valBytes)
                        }
                        TLV_RTSP_PORT -> {
                            if (valBytes.size >= 2) {
                                rtspPort = ((valBytes[0].toInt() and 0xFF) shl 8) or (valBytes[1].toInt() and 0xFF)
                            }
                        }
                    }
                }

                callbacks.onLog("INFO", "MS-MICE cmd=$command ver=$version from $ip ('$friendlyName', rtspPort=$rtspPort)")
                when (command) {
                    CMD_SOURCE_READY -> callbacks.onSourceReady(ip, rtspPort, friendlyName)
                    CMD_STOP_PROJECTION -> callbacks.onStopProjection(ip)
                    CMD_SECURITY_HANDSHAKE -> callbacks.onLog("WARN", "MS-MICE SECURITY_HANDSHAKE requested by $ip (DTLS/PIN pairing not enabled; disable PIN requirement in Windows projection settings)")
                    CMD_SESSION_REQUEST -> callbacks.onLog("DEBUG", "MS-MICE SESSION_REQUEST received from $ip")
                    CMD_PIN_CHALLENGE -> callbacks.onLog("WARN", "MS-MICE PIN_CHALLENGE requested by $ip (disable PIN on source or use open Wi-Fi)")
                }
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { client.close() }
        }
    }

    private fun registerOrQueueMdns(serviceName: String, forceRefresh: Boolean = false) {
        var unregisterExisting: Pair<NsdManager, NsdManager.RegistrationListener>? = null
        val startNow = synchronized(nsdLock) {
            if (!running.get()) return
            pendingServiceName = serviceName
            forceReannounce = forceReannounce || forceRefresh
            when (regState) {
                RegState.UNREGISTERED -> {
                    pendingServiceName = null
                    forceReannounce = false
                    true
                }
                RegState.REGISTERING, RegState.UNREGISTERING -> false
                RegState.REGISTERED -> {
                    if (currentServiceName == serviceName && !forceRefresh) {
                        pendingServiceName = null
                    } else {
                        val m = nsdManager
                        val l = regListener
                        if (m != null && l != null) {
                            regState = RegState.UNREGISTERING
                            nsdConfirmed = false
                            unregisterExisting = m to l
                        }
                    }
                    false
                }
            }
        }
        unregisterExisting?.let { (m, l) ->
            runCatching { m.unregisterService(l) }.onFailure {
                onUnregisterComplete()
            }
        }
        if (startNow) {
            registerMdns(serviceName)
        }
    }

    private fun onUnregisterComplete() {
        var nextName: String? = null
        synchronized(nsdLock) {
            regListener = null
            regState = RegState.UNREGISTERED
            nsdConfirmed = false
            if (running.get() && !preferBuiltInMdns && !pendingServiceName.isNullOrBlank()) {
                nextName = pendingServiceName
                pendingServiceName = null
                forceReannounce = false
            } else {
                pendingServiceName = null
                forceReannounce = false
            }
        }
        nextName?.let { registerMdns(it) }
    }

    private fun registerMdns(serviceName: String) {
        if (!running.get() || preferBuiltInMdns) return
        val mgr = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (mgr == null) {
            callbacks.onLog("WARN", "NsdManager unavailable; starting built-in mDNS responder")
            startFallbackMdnsResponder(serviceName)
            return
        }
        val listener: NsdManager.RegistrationListener
        val gen = regGeneration.incrementAndGet()
        synchronized(nsdLock) {
            if (regState != RegState.UNREGISTERED || !running.get() || preferBuiltInMdns) return
            nsdManager = mgr
            currentServiceName = serviceName
            nsdConfirmed = false
            listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {
                    val regName = serviceInfo?.serviceName ?: serviceName
                    var action = 0 // 0=done, 1=unregister(stopped/built-in), 2=unregister(rename)
                    synchronized(nsdLock) {
                        nsdConfirmed = true
                        if (!running.get() || preferBuiltInMdns) {
                            pendingServiceName = null
                            forceReannounce = false
                            regState = RegState.UNREGISTERING
                            action = 1
                        } else if (!pendingServiceName.isNullOrBlank() && (pendingServiceName != serviceName || forceReannounce)) {
                            regState = RegState.UNREGISTERING
                            action = 2
                        } else {
                            pendingServiceName = null
                            forceReannounce = false
                            regState = RegState.REGISTERED
                        }
                    }
                    if (action != 1) {
                        val lanIp = findLocalIpv4Address()?.hostAddress ?: "unknown-ip"
                        callbacks.onLog(
                            "INFO",
                            "mDNS registered: '$regName' _display._tcp:$tcpPort on LAN $lanIp (ensure Windows Wi-Fi profile is Private, not Public)"
                        )
                        stopFallbackMdnsResponder()
                        startPassiveQueryObserverIfAvailable(regName)
                    }
                    if (action != 0) {
                        runCatching { mgr.unregisterService(this) }.onFailure {
                            onUnregisterComplete()
                        }
                    }
                }

                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    callbacks.onLog("WARN", "mDNS _display._tcp registration failed (err=$errorCode); starting fallback mDNS responder")
                    onUnregisterComplete()
                    if (running.get()) {
                        startFallbackMdnsResponder(serviceName)
                    }
                }

                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {
                    onUnregisterComplete()
                }

                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                    onUnregisterComplete()
                }
            }
            regListener = listener
            regState = RegState.REGISTERING
        }

        val wifiNet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) findActiveWifiNetwork() else null
        val info = NsdServiceInfo().apply {
            this.serviceName = serviceName
            this.serviceType = "_display._tcp"
            this.port = tcpPort
            setAttribute("container_id", "{$containerGuid}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && wifiNet != null) {
                runCatching { Api33MiceNsdCompat.setNetwork(this, wifiNet) }
            }
        }
        callbacks.onLog(
            "INFO",
            "Registering mDNS _display._tcp on :$tcpPort (name='$serviceName', wifiNet=${wifiNet != null})..."
        )
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Api33MiceNsdCompat.registerService(mgr, info, Executor { cmd -> cmd.run() }, listener)
            } else {
                @Suppress("DEPRECATION")
                mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        }.onFailure {
            callbacks.onLog("WARN", "NsdManager mDNS failed (${it.message}); starting fallback mDNS responder")
            onUnregisterComplete()
            if (running.get()) {
                startFallbackMdnsResponder(serviceName)
            }
            return
        }

        // Fallback if NsdManager never fires onServiceRegistered within 2.5s
        thread(name = "MiceMdnsWatchdog-$gen", isDaemon = true) {
            runCatching { Thread.sleep(2500L) }
            if (!running.get() || regGeneration.get() != gen) return@thread
            val confirmed = synchronized(nsdLock) { nsdConfirmed }
            if (!confirmed && !fallbackRunning.get()) {
                callbacks.onLog("WARN", "NsdManager registration did not confirm within 2.5s; activating fallback mDNS responder")
                startFallbackMdnsResponder(serviceName)
            }
        }
    }

    private fun startPassiveQueryObserverIfAvailable(serviceName: String) {
        if (!running.get() || preferBuiltInMdns || fallbackRunning.get()) return
        if (!passiveObserverRunning.compareAndSet(false, true)) return
        thread(name = "MicePassiveMdnsObserver", isDaemon = true) {
            var sock: MulticastSocket? = null
            try {
                val mcastAddr = InetAddress.getByName("224.0.0.251")
                val localV4 = findLocalIpv4Address()
                val iface = localV4?.let { runCatching { NetworkInterface.getByInetAddress(it) }.getOrNull() }
                sock = MulticastSocket(5353).apply {
                    reuseAddress = true
                    if (iface != null) {
                        runCatching { networkInterface = iface }
                    }
                    @Suppress("DEPRECATION")
                    if (iface != null) {
                        joinGroup(InetSocketAddress(mcastAddr, 5353), iface)
                    } else {
                        joinGroup(mcastAddr)
                    }
                    soTimeout = 1200
                }
                passiveObserverSocket = sock
                val buf = ByteArray(4096)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get() && passiveObserverRunning.get() && !preferBuiltInMdns && !fallbackRunning.get()) {
                    try {
                        pkt.length = buf.size
                        sock.receive(pkt)
                        val parsed = MiceDnsCodec.parseQueryPacket(buf, pkt.length) ?: continue
                        val matched = MiceDnsCodec.matchQuestions(parsed.questions, serviceName, containerGuid)
                        if (matched.isNotEmpty()) {
                            val srcIp = pkt.address?.hostAddress ?: "?"
                            val key = "passive:$srcIp:" + matched.joinToString(",") { "${it.lowerName}#${it.qType}" }
                            if (shouldLogQuery(key, 15_000L)) {
                                val summary = matched.joinToString(",") { "${it.qName}(t=${it.qType})" }
                                callbacks.onLog(
                                    "DEBUG",
                                    "Observed LAN mDNS query [$summary] from $srcIp (OS NsdManager handles replies)"
                                )
                            }
                        }
                    } catch (_: java.net.SocketTimeoutException) {
                    }
                }
            } catch (_: Throwable) {
                // Expected when Android mdnsd/MdnsAdvertiser binds :5353 exclusively; ignore silently.
            } finally {
                passiveObserverRunning.set(false)
                runCatching { sock?.close() }
                passiveObserverSocket = null
            }
        }
    }

    private fun stopPassiveQueryObserver() {
        passiveObserverRunning.set(false)
        runCatching { passiveObserverSocket?.close() }
        passiveObserverSocket = null
    }

    private fun startFallbackMdnsResponder(serviceName: String) {
        if (!running.get()) return
        stopPassiveQueryObserver()
        if (!fallbackRunning.compareAndSet(false, true)) {
            thread(name = "MiceFallbackReannounce", isDaemon = true) {
                sendFallbackAnnouncementBurst(serviceName, count = 2)
            }
            return
        }
        thread(name = "MiceFallbackMdns", isDaemon = true) {
            var rxSock: MulticastSocket? = null
            try {
                val mcastAddr = InetAddress.getByName("224.0.0.251")
                val localV4 = findLocalIpv4Address()
                val iface = localV4?.let { runCatching { NetworkInterface.getByInetAddress(it) }.getOrNull() }
                rxSock = MulticastSocket(5353).apply {
                    reuseAddress = true
                    timeToLive = 255
                    if (iface != null) {
                        runCatching { networkInterface = iface }
                    }
                    @Suppress("DEPRECATION")
                    if (iface != null) {
                        joinGroup(InetSocketAddress(mcastAddr, 5353), iface)
                    } else {
                        joinGroup(mcastAddr)
                    }
                    soTimeout = 1000
                }
                fallbackSocket = rxSock
                val hostLabel = MiceDnsCodec.buildHostLabel(serviceName, containerGuid)
                callbacks.onLog(
                    "INFO",
                    "Fallback mDNS responder active on 224.0.0.251:5353 (host=$hostLabel.local, ip=${localV4?.hostAddress ?: "?"})"
                )
                sendFallbackAnnouncementBurst(serviceName, count = 3)

                val buf = ByteArray(4096)
                val pkt = DatagramPacket(buf, buf.size)
                while (running.get() && fallbackRunning.get()) {
                    try {
                        pkt.length = buf.size
                        rxSock.receive(pkt)
                        handleIncomingMdnsPacket(buf, pkt.length, pkt.address, pkt.port, serviceName)
                    } catch (_: java.net.SocketTimeoutException) {
                    }
                }
            } catch (t: Throwable) {
                // If port 5353 is exclusively bound by Android mdnsd without SO_REUSEPORT, still push periodic unsolicited multicast announcements
                if (running.get() && fallbackRunning.get()) {
                    val v4Ip = findLocalIpv4Address()?.hostAddress ?: "?"
                    callbacks.onLog("INFO", "Fallback mDNS bind(:5353) held by OS (${t.message}); running periodic multicast announcements for ip=$v4Ip")
                    sendFallbackAnnouncementBurst(serviceName, count = 3)
                    while (running.get() && fallbackRunning.get()) {
                        for (tick in 0 until 24) {
                            if (!running.get() || !fallbackRunning.get()) break
                            runCatching { Thread.sleep(500L) }
                        }
                        if (!running.get() || !fallbackRunning.get()) break
                        sendFallbackAnnouncementBurst(serviceName, count = 1)
                    }
                }
            } finally {
                fallbackRunning.set(false)
                runCatching { rxSock?.close() }
                fallbackSocket = null
            }
        }
    }

    private fun stopFallbackMdnsResponder() {
        val wasActive = fallbackRunning.getAndSet(false)
        runCatching { fallbackSocket?.close() }
        fallbackSocket = null
        synchronized(fallbackSendLock) {
            runCatching { fallbackSendSocket?.close() }
            fallbackSendSocket = null
            lastFallbackSendIfaceName = null
        }
        synchronized(mdnsCooldownLock) {
            lastMulticastReplyByKey.clear()
        }
        if (wasActive) {
            val name = synchronized(nsdLock) { currentServiceName.ifBlank { "Miracast-Tablet" } }
            thread(name = "MiceFallbackGoodbye", isDaemon = true) {
                runCatching {
                    val v4 = findLocalIpv4Address() ?: return@runCatching
                    val iface = runCatching { NetworkInterface.getByInetAddress(v4) }.getOrNull()
                    val pkt = MiceDnsCodec.buildGoodbyePacket(name, v4.address, tcpPort, containerGuid)
                    val dest = InetAddress.getByName("224.0.0.251")
                    MulticastSocket().use { s ->
                        s.timeToLive = 255
                        if (iface != null) {
                            runCatching { s.networkInterface = iface }
                        }
                        s.send(DatagramPacket(pkt, pkt.size, dest, 5353))
                    }
                }
            }
        }
    }

    private fun sendFallbackAnnouncementBurst(serviceName: String, count: Int) {
        val v4 = findLocalIpv4Address() ?: return
        val mcast = runCatching { InetAddress.getByName("224.0.0.251") }.getOrNull() ?: return
        val pkt = MiceDnsCodec.buildAnnouncementPacket(
            serviceName = serviceName,
            ipv4 = v4.address,
            tcpPort = tcpPort,
            containerGuid = containerGuid,
            ttlSeconds = 120,
            includeDnsSdMeta = true
        )
        for (i in 0 until count) {
            if (!running.get()) break
            sendMdnsDatagram(pkt, mcast, 5353, v4)
            if (i + 1 < count) {
                runCatching { Thread.sleep(300L) }
            }
        }
    }

    private fun sendMdnsDatagram(
        payload: ByteArray,
        dest: InetAddress,
        port: Int,
        localV4: Inet4Address? = null
    ) {
        runCatching {
            val mcastSock = fallbackSocket
            if (mcastSock != null && !mcastSock.isClosed) {
                mcastSock.send(DatagramPacket(payload, payload.size, dest, port))
                return
            }
            val iface = (localV4 ?: findLocalIpv4Address())?.let { addr ->
                runCatching { NetworkInterface.getByInetAddress(addr) }.getOrNull()
            }
            synchronized(fallbackSendLock) {
                val existing = fallbackSendSocket
                val sock = if (existing != null && !existing.isClosed) {
                    existing
                } else {
                    MulticastSocket().apply {
                        timeToLive = 255
                    }.also { fallbackSendSocket = it }
                }
                if (iface != null && lastFallbackSendIfaceName != iface.name) {
                    runCatching {
                        sock.networkInterface = iface
                        lastFallbackSendIfaceName = iface.name
                    }
                }
                sock.send(DatagramPacket(payload, payload.size, dest, port))
            }
        }
    }

    private fun handleIncomingMdnsPacket(
        data: ByteArray,
        len: Int,
        srcAddr: InetAddress?,
        srcPort: Int,
        serviceName: String
    ) {
        val parsed = MiceDnsCodec.parseQueryPacket(data, len) ?: return
        val matched = MiceDnsCodec.matchQuestions(parsed.questions, serviceName, containerGuid)
        if (matched.isEmpty()) return

        val isLegacyUnicast = srcPort > 0 && srcPort != 5353
        val sendUnicast = (isLegacyUnicast || parsed.anyUnicastRequested) && srcAddr != null && srcPort > 0
        val now = System.currentTimeMillis()

        val questionsToAnswer = if (sendUnicast) {
            matched
        } else {
            synchronized(mdnsCooldownLock) {
                if (lastMulticastReplyByKey.size > 64) {
                    val expiry = now - 10_000L
                    val it = lastMulticastReplyByKey.entries.iterator()
                    while (it.hasNext()) {
                        if (it.next().value < expiry) it.remove()
                    }
                }
                val fresh = matched.filter { q ->
                    val key = "${q.lowerName}#${q.qType}"
                    val prev = lastMulticastReplyByKey[key] ?: 0L
                    now - prev >= MDNS_MULTICAST_COOLDOWN_MS
                }
                for (q in fresh) {
                    lastMulticastReplyByKey["${q.lowerName}#${q.qType}"] = now
                }
                fresh
            }
        }
        if (questionsToAnswer.isEmpty()) return

        val v4 = findLocalIpv4Address() ?: return
        val resp = MiceDnsCodec.buildQueryResponse(
            questions = questionsToAnswer,
            serviceName = serviceName,
            ipv4 = v4.address,
            tcpPort = tcpPort,
            containerGuid = containerGuid,
            ttlSeconds = if (isLegacyUnicast) 10 else 120,
            transactionId = if (isLegacyUnicast) parsed.transactionId else 0,
            cacheFlush = !isLegacyUnicast
        ) ?: return

        val dest = if (sendUnicast) srcAddr!! else InetAddress.getByName("224.0.0.251")
        val destPort = if (sendUnicast) srcPort else 5353
        val srcIp = srcAddr?.hostAddress ?: "?"
        val logKey = "answered:$srcIp:$sendUnicast:" + questionsToAnswer.joinToString(",") { "${it.lowerName}#${it.qType}" }
        if (shouldLogQuery(logKey, 10_000L)) {
            val summary = questionsToAnswer.joinToString(",") { "${it.qName}(t=${it.qType})" }
            callbacks.onLog(
                "DEBUG",
                "Answered mDNS query [$summary] from $srcIp:$srcPort (unicast=$sendUnicast)"
            )
        }
        sendMdnsDatagram(resp, dest, destPort, v4)
    }

    private fun shouldLogQuery(key: String, cooldownMs: Long): Boolean {
        val now = System.currentTimeMillis()
        synchronized(queryLogLock) {
            if (lastQueryLogByKey.size > 64) {
                val expiry = now - 60_000L
                val it = lastQueryLogByKey.entries.iterator()
                while (it.hasNext()) {
                    if (it.next().value < expiry) it.remove()
                }
            }
            val prev = lastQueryLogByKey[key] ?: 0L
            if (now - prev < cooldownMs) return false
            lastQueryLogByKey[key] = now
            return true
        }
    }

    private fun findActiveWifiNetwork(): Network? {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
            val active = cm.activeNetwork
            val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
            if (active != null && activeCaps != null &&
                activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            ) {
                return active
            }
            @Suppress("DEPRECATION")
            val all = cm.allNetworks
            for (net in all) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                ) {
                    return net
                }
            }
            null
        }.getOrNull()
    }

    private fun findLocalIpv4Address(): Inet4Address? {
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var secondaryWifiOrEth: Inet4Address? = null
            var fallbackAddr: Inet4Address? = null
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
                        when {
                            name.startsWith("wlan") -> return addr
                            name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("eth") -> {
                                if (secondaryWifiOrEth == null) secondaryWifiOrEth = addr
                            }
                            else -> if (fallbackAddr == null) fallbackAddr = addr
                        }
                    }
                }
            }
            secondaryWifiOrEth ?: fallbackAddr
        }.getOrNull()
    }

    private fun unregisterMdns() {
        val (mgr, listener) = synchronized(nsdLock) {
            val m = nsdManager
            val l = regListener
            if (m == null || l == null || regState != RegState.REGISTERED) {
                return
            }
            regState = RegState.UNREGISTERING
            m to l
        }
        runCatching { mgr.unregisterService(listener) }.onFailure {
            onUnregisterComplete()
        }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            multicastLock = wm.createMulticastLock("MiracastMiceMdns").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
        multicastLock = null
    }

    private fun loadOrCreateContainerGuid(): String {
        val prefs = context.getSharedPreferences("miracast_mice", Context.MODE_PRIVATE)
        val existing = prefs.getString("container_uuid", null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString().uppercase()
        prefs.edit().putString("container_uuid", created).apply()
        return created
    }

    private fun readExact(input: InputStream, dst: ByteArray, len: Int): Boolean {
        var read = 0
        while (read < len) {
            val n = input.read(dst, read, len - read)
            if (n <= 0) return false
            read += n
        }
        return true
    }

    private fun decodeFriendlyName(bytes: ByteArray): String {
        return MiceDnsCodec.decodeFriendlyName(bytes).ifBlank { "Windows-PC" }
    }

    companion object {
        const val CMD_SOURCE_READY = 1
        const val CMD_STOP_PROJECTION = 2
        const val CMD_SECURITY_HANDSHAKE = 3
        const val CMD_SESSION_REQUEST = 4
        const val CMD_PIN_CHALLENGE = 5

        const val TLV_FRIENDLY_NAME = 0
        const val TLV_RTSP_PORT = 2
        private const val MDNS_MULTICAST_COOLDOWN_MS = 900L
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private object Api33MiceNsdCompat {
    fun setNetwork(info: NsdServiceInfo, network: Network?) {
        if (network != null) {
            info.network = network
        }
    }

    fun registerService(
        mgr: NsdManager,
        info: NsdServiceInfo,
        executor: Executor,
        listener: NsdManager.RegistrationListener
    ) {
        mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, executor, listener)
    }
}


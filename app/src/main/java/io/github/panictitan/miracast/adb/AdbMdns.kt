package io.github.panictitan.miracast.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.ArrayDeque

/**
 * Local mDNS discovery for Android 11+ Wireless Debugging (`_adb-tls-connect._tcp` and
 * `_adb-tls-pairing._tcp`), adapted directly from RikkaApps/Shizuku.
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    context: Context,
    private val serviceType: String,
    private val onPortChanged: (Int) -> Unit
) {
    private enum class DiscoveryState {
        STOPPED,
        STARTING,
        STARTED,
        STOPPING
    }

    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)
    private val listener = DiscoveryListener()
    private val stateLock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()

    private var discoveryState = DiscoveryState.STOPPED
    private var wantRunning = false
    private var resolving = false

    @Volatile
    private var activeServiceName: String? = null

    @Volatile
    private var activePort: Int = -1

    fun start() {
        synchronized(stateLock) {
            wantRunning = true
            if (discoveryState != DiscoveryState.STOPPED) return
            discoveryState = DiscoveryState.STARTING
        }
        startDiscoveryInternal()
    }

    fun stop() {
        val shouldStopNow: Boolean
        synchronized(stateLock) {
            wantRunning = false
            resolveQueue.clear()
            resolving = false
            activeServiceName = null
            activePort = -1
            when (discoveryState) {
                DiscoveryState.STARTED -> {
                    discoveryState = DiscoveryState.STOPPING
                    shouldStopNow = true
                }
                DiscoveryState.STARTING, DiscoveryState.STOPPING, DiscoveryState.STOPPED -> {
                    shouldStopNow = false
                }
            }
        }
        if (shouldStopNow) {
            runCatching { nsdManager.stopServiceDiscovery(listener) }.onFailure {
                synchronized(stateLock) { discoveryState = DiscoveryState.STOPPED }
            }
        }
    }

    private fun startDiscoveryInternal() {
        runCatching {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { err ->
            Log.w(TAG, "discoverServices($serviceType) failed: ${err.message}")
            synchronized(stateLock) { discoveryState = DiscoveryState.STOPPED }
        }
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        val next = synchronized(stateLock) {
            if (!wantRunning) return
            resolveQueue.addLast(serviceInfo)
            if (resolving) return
            resolving = true
            resolveQueue.removeFirst()
        }
        resolveSingle(next)
    }

    private fun resolveSingle(serviceInfo: NsdServiceInfo) {
        @Suppress("DEPRECATION")
        runCatching {
            nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    advanceResolveQueue()
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    this@AdbMdns.onServiceResolved(info)
                    advanceResolveQueue()
                }
            })
        }.onFailure {
            advanceResolveQueue()
        }
    }

    private fun advanceResolveQueue() {
        val next = synchronized(stateLock) {
            if (!wantRunning || resolveQueue.isEmpty()) {
                resolving = false
                return
            }
            resolveQueue.removeFirst()
        }
        resolveSingle(next)
    }

    private fun onServiceResolved(info: NsdServiceInfo) {
        val isActive = synchronized(stateLock) { wantRunning }
        if (!isActive) return
        @Suppress("DEPRECATION")
        val resolvedIp = info.host?.hostAddress ?: return
        val port = info.port
        if (port !in 1..65535) return

        val isLocalAddress = runCatching {
            NetworkInterface.getNetworkInterfaces()?.asSequence()?.any { iface ->
                iface.inetAddresses.asSequence().any { it.hostAddress == resolvedIp }
            } ?: false
        }.getOrDefault(false)

        if (isLocalAddress && isPortBoundLocally(port)) {
            val changed = (activePort != port || activeServiceName != info.serviceName)
            activeServiceName = info.serviceName
            activePort = port
            if (changed) {
                onPortChanged(port)
            }
        }
    }

    /**
     * Returns the last discovered local ADB port if `adbd` is still bound to it, or -1 otherwise.
     */
    fun verifyActivePort(): Int {
        val p = activePort
        if (p in 1..65535 && isPortBoundLocally(p)) {
            return p
        }
        if (p != -1) {
            activePort = -1
            activeServiceName = null
        }
        return -1
    }

    /**
     * Returns true when attempting to bind loopback [port] fails, confirming `adbd` owns it locally.
     */
    private fun isPortBoundLocally(port: Int): Boolean {
        return try {
            ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", port), 1)
                false
            }
        } catch (_: IOException) {
            true
        }
    }

    private inner class DiscoveryListener : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            val stopImmediately = synchronized(stateLock) {
                if (!wantRunning) {
                    discoveryState = DiscoveryState.STOPPING
                    true
                } else {
                    discoveryState = DiscoveryState.STARTED
                    false
                }
            }
            if (stopImmediately) {
                runCatching { nsdManager.stopServiceDiscovery(this) }.onFailure {
                    synchronized(stateLock) { discoveryState = DiscoveryState.STOPPED }
                }
            }
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "onStartDiscoveryFailed($serviceType, err=$errorCode)")
            synchronized(stateLock) {
                discoveryState = DiscoveryState.STOPPED
                resolveQueue.clear()
                resolving = false
            }
        }

        override fun onDiscoveryStopped(serviceType: String) {
            val restart = synchronized(stateLock) {
                resolveQueue.clear()
                resolving = false
                if (wantRunning) {
                    discoveryState = DiscoveryState.STARTING
                    true
                } else {
                    discoveryState = DiscoveryState.STOPPED
                    false
                }
            }
            if (restart) {
                startDiscoveryInternal()
            }
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            synchronized(stateLock) {
                discoveryState = DiscoveryState.STOPPED
                resolveQueue.clear()
                resolving = false
            }
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            enqueueResolve(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            if (serviceInfo.serviceName == activeServiceName) {
                val port = activePort
                if (port in 1..65535 && isPortBoundLocally(port)) {
                    // Android NsdManager can emit transient onServiceLost while adbd stays bound locally.
                    return
                }
                activeServiceName = null
                activePort = -1
                onPortChanged(-1)
            }
        }
    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        private const val TAG = "MiracastAdbMdns"
    }
}

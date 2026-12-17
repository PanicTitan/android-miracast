package io.github.panictitan.miracast.shizuku

import android.content.Context
import android.os.Build
import android.os.RemoteCallbackList
import android.system.Os
import androidx.annotation.Keep
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

/**
 * Privileged shell service running inside UID 2000 (ADB shell) or UID 0 (root).
 * Exposes Wi-Fi Direct / WFD Sink control to the UI process over Binder without root or external Shizuku APK.
 */
class WfdShellUserService : IWfdShellService.Stub {

    private val callbacks = RemoteCallbackList<IWfdShellCallback>()
    private val callbackCount = AtomicInteger(0)
    private val controllerLock = Any()
    private val providedContext: Context?

    @Volatile
    private var controllerInstance: WfdPrivilegedController? = null

    @Volatile
    private var initError: String? = null

    @Volatile
    private var localSocketForwarder: ((String, JSONPayload) -> Unit)? = null

    data class JSONPayload(
        val event: String,
        val level: String = "INFO",
        val message: String = "",
        val stateJson: String = "{}",
        val peerIp: String = "",
        val peerMac: String = "",
        val deviceName: String = "",
        val controlPort: Int = 7236,
        val isGroupOwner: Boolean = false
    )

    @Keep
    constructor() {
        providedContext = null
    }

    @Keep
    constructor(context: Context) {
        providedContext = context
    }

    internal fun setLocalSocketForwarder(forwarder: ((String, JSONPayload) -> Unit)?) {
        localSocketForwarder = forwarder
    }

    internal fun hasActiveCallbacks(): Boolean = callbackCount.get() > 0

    internal fun prewarmController() {
        getControllerOrNull()
    }

    internal fun getControllerOrNull(): WfdPrivilegedController? {
        controllerInstance?.let { return it }
        synchronized(controllerLock) {
            controllerInstance?.let { return it }
            return try {
                val ctx = providedContext?.let { ShellContextWrapper.wrap(it) }
                    ?: ShellContextWrapper.obtainSystemOrFallbackContext()
                createController(ctx).also {
                    controllerInstance = it
                    initError = null
                }
            } catch (t: Throwable) {
                val root = unwrapThrowable(t)
                val trace = root.stackTrace.take(3).joinToString(" <- ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                }
                val msg = "Shell controller init failed: ${root.javaClass.name}: ${root.message}" +
                    if (trace.isNotBlank()) " [$trace]" else ""
                initError = msg
                System.err.println(msg)
                root.printStackTrace(System.err)
                System.err.flush()
                dispatchCallbacks { it.onLog("ERROR", msg) }
                localSocketForwarder?.invoke("log", JSONPayload(event = "log", level = "ERROR", message = msg))
                null
            }
        }
    }

    private fun createController(context: Context): WfdPrivilegedController {
        val ctxNote = ShellContextWrapper.lastContextNote
        if (ctxNote.isNotBlank()) {
            dispatchCallbacks { it.onLog("DEBUG", "Shell context: $ctxNote") }
            localSocketForwarder?.invoke("log", JSONPayload(event = "log", level = "DEBUG", message = "Shell context: $ctxNote"))
        }
        return WfdPrivilegedController(context, object : WfdPrivilegedController.Listener {
            override fun onLog(level: String, message: String) {
                dispatchCallbacks { it.onLog(level, message) }
                localSocketForwarder?.invoke("log", JSONPayload(event = "log", level = level, message = message))
            }

            override fun onP2pStateChanged(stateJson: String) {
                val enriched = appendBuildMeta(stateJson)
                dispatchCallbacks { it.onP2pStateChanged(enriched) }
                localSocketForwarder?.invoke("state", JSONPayload(event = "state", stateJson = enriched))
            }

            override fun onPeerConnected(
                peerIp: String,
                peerMac: String,
                deviceName: String,
                controlPort: Int,
                isGroupOwner: Boolean
            ) {
                dispatchCallbacks {
                    it.onPeerConnected(peerIp, peerMac, deviceName, controlPort, isGroupOwner)
                }
                localSocketForwarder?.invoke(
                    "peer",
                    JSONPayload(
                        event = "peer",
                        peerIp = peerIp,
                        peerMac = peerMac,
                        deviceName = deviceName,
                        controlPort = controlPort,
                        isGroupOwner = isGroupOwner
                    )
                )
            }
        })
    }

    private inline fun dispatchCallbacks(action: (IWfdShellCallback) -> Unit) {
        synchronized(callbacks) {
            val count = callbacks.beginBroadcast()
            try {
                for (i in 0 until count) {
                    runCatching { action(callbacks.getBroadcastItem(i)) }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }

    override fun destroy() {
        runCatching { controllerInstance?.disableWfdSink() }
        runCatching { controllerInstance?.shutdown() }
        callbacks.kill()
        callbackCount.set(0)
        exitProcess(0)
    }

    override fun registerCallback(callback: IWfdShellCallback?) {
        if (callback != null) {
            if (callbacks.register(callback)) {
                callbackCount.incrementAndGet()
            }
            val ctxNote = ShellContextWrapper.lastContextNote
            if (ctxNote.isNotBlank()) {
                runCatching { callback.onLog("DEBUG", "Shell context: $ctxNote") }
            }
            val err = initError
            if (!err.isNullOrBlank()) {
                runCatching { callback.onLog("ERROR", err) }
            }
            runCatching { callback.onP2pStateChanged(getStatusJson()) }
        }
    }

    override fun unregisterCallback(callback: IWfdShellCallback?) {
        if (callback != null) {
            if (callbacks.unregister(callback)) {
                while (true) {
                    val cur = callbackCount.get()
                    val next = if (cur > 0) cur - 1 else 0
                    if (callbackCount.compareAndSet(cur, next)) break
                }
            }
        }
    }

    override fun enableWfdSink(
        deviceName: String?,
        ctrlPort: Int,
        maxThroughputMbps: Int,
        createGroup: Boolean
    ): String = enableWfdSinkWithBand(
        deviceName,
        ctrlPort,
        maxThroughputMbps,
        createGroup,
        "auto_5ghz"
    )

    override fun enableWfdSinkWithBand(
        deviceName: String?,
        ctrlPort: Int,
        maxThroughputMbps: Int,
        createGroup: Boolean,
        p2pBand: String?
    ): String {
        val ctrl = getControllerOrNull() ?: return getStatusJson()
        return appendBuildMeta(
            ctrl.enableWfdSink(
                deviceName.orEmpty(),
                ctrlPort,
                maxThroughputMbps,
                createGroup,
                p2pBand.orEmpty()
            )
        )
    }

    override fun setLowLatencySessionBoost(
        active: Boolean,
        appPackage: String?,
        appUid: Int
    ): String {
        val ctrl = controllerInstance ?: getControllerOrNull() ?: return getStatusJson()
        return appendBuildMeta(
            ctrl.setLowLatencySessionBoost(
                active = active,
                appPackage = appPackage.orEmpty(),
                appUid = appUid
            )
        )
    }

    override fun setPreservePersistentP2pGroup(preserve: Boolean): String {
        val ctrl = getControllerOrNull() ?: return getStatusJson()
        ctrl.setPreservePersistentGroups(preserve)
        return appendBuildMeta(ctrl.getStatusJson())
    }

    override fun disableWfdSink(): String {
        val ctrl = controllerInstance ?: return getStatusJson()
        return appendBuildMeta(ctrl.disableWfdSink())
    }

    override fun discoverPeers(): String {
        val ctrl = getControllerOrNull() ?: return getStatusJson()
        return appendBuildMeta(ctrl.discoverPeers())
    }

    override fun getStatusJson(): String {
        val ctrl = getControllerOrNull()
        if (ctrl != null) {
            return appendBuildMeta(ctrl.getStatusJson())
        }
        return JSONObject().apply {
            put("uid", runCatching { Os.getuid() }.getOrDefault(-1))
            put("pid", runCatching { Os.getpid() }.getOrDefault(-1))
            put("sdk", Build.VERSION.SDK_INT)
            put("androidVersion", Build.VERSION.RELEASE ?: "")
            put("daemonVersion", StandaloneShellEntry.DAEMON_CODE_VERSION)
            put("daemonBuildTag", StandaloneShellEntry.daemonBuildTag)
            put("strategy", "NONE")
            put("error", initError ?: "Initializing shell WFD controller...")
        }.toString()
    }

    override fun resolvePeerIp(interfaceHint: String?): String {
        return getControllerOrNull()?.resolvePeerIp(interfaceHint).orEmpty()
    }

    override fun pokeP2p(discoveryStopped: Boolean, connectionFailed: Boolean): String {
        val ctrl = controllerInstance ?: return getStatusJson()
        return appendBuildMeta(
            ctrl.pokeP2p(discoveryStopped = discoveryStopped, connectionFailed = connectionFailed)
        )
    }

    private fun unwrapThrowable(t: Throwable): Throwable {
        var cur: Throwable = t
        var hops = 0
        while (hops < 8) {
            val next = (cur as? InvocationTargetException)?.targetException ?: cur.cause
            if (next == null || next === cur) break
            cur = next
            hops++
        }
        return cur
    }

    private fun appendBuildMeta(rawJson: String): String {
        return runCatching {
            JSONObject(rawJson).apply {
                put("daemonVersion", StandaloneShellEntry.DAEMON_CODE_VERSION)
                put("daemonBuildTag", StandaloneShellEntry.daemonBuildTag)
            }.toString()
        }.getOrDefault(rawJson)
    }
}

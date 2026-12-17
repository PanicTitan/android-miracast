package io.github.panictitan.miracast.shizuku

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.AttributionSource
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.system.Os
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Self-contained Shizuku-compatible `app_process` shell server (`UID 2000` ADB or `UID 0` root).
 *
 * Works with ZERO external Shizuku Manager APK:
 *   1. Pushes `IWfdShellService` Binder to [ShellBinderProvider] via
 *      `IActivityManager.getContentProviderExternal` + `IContentProvider.call`
 *      (works reliably under strict Android 8–15 SELinux).
 *   2. Registers an `IProcessObserver` via reflection so if the UI app restarts later,
 *      the daemon automatically re-delivers the live Binder handle (matching Shizuku `BinderSender`).
 *   3. Also opens `LocalServerSocket(@android_miracast_shell_v1)` verified via kernel `SO_PEERCRED`
 *      as a legacy/replacement channel.
 */
object StandaloneShellEntry {

    const val SOCKET_NAME = "android_miracast_shell_v1"
    const val DAEMON_CODE_VERSION = 14
    private const val DEFAULT_APP_PACKAGE = "io.github.panictitan.miracast"

    @Volatile
    var daemonBuildTag: String = ""
        private set

    private val clients = CopyOnWriteArrayList<BufferedWriter>()
    private val lastBinderPushMs = AtomicLong(0L)
    private val externalProviderToken = Binder()

    private fun logOut(msg: String) {
        println(msg)
        System.out.flush()
    }

    private fun logErr(msg: String, t: Throwable? = null) {
        System.err.println(msg)
        t?.let { unwrapThrowable(it).printStackTrace(System.err) }
        System.err.flush()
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

    @JvmStatic
    fun main(args: Array<String>) {
        val selfUid = runCatching { Os.getuid() }.getOrDefault(-1)
        val selfPid = runCatching { Os.getpid() }.getOrDefault(-1)

        val prevUncaughtHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            logErr("MiracastShellDaemon uncaught exception on thread=${t.name}: ${e.message}", e)
            prevUncaughtHandler?.uncaughtException(t, e)
        }

        HiddenApiCompat.exemptAll()
        if (Looper.getMainLooper() == null) {
            Looper.prepareMainLooper()
        }

        val allowedAppUid = args.getOrNull(0)?.toIntOrNull() ?: -1
        val appPackage = args.getOrNull(1)?.takeIf { it.isNotBlank() } ?: DEFAULT_APP_PACKAGE
        daemonBuildTag = args.getOrNull(2)?.trim().orEmpty()
        logOut("MiracastShellDaemon step=enter uid=$selfUid pid=$selfPid sdk=${Build.VERSION.SDK_INT} ver=$DAEMON_CODE_VERSION tag=$daemonBuildTag")

        // Terminate any stale instance listening on our abstract socket (same shell/root SELinux domain)
        shutdownPreviousInstanceIfAny()

        // Initialize ActivityThread system/shell Context synchronously on MainLooper before spawning
        // background threads so ActivityThread.systemMain() never runs without Looper.prepare().
        runCatching {
            ShellContextWrapper.obtainSystemOrFallbackContext()
            logOut("MiracastShellDaemon step=context_ready note=${ShellContextWrapper.lastContextNote}")
        }.onFailure { err ->
            val root = unwrapThrowable(err)
            logErr("MiracastShellDaemon step=context_init_failed: ${root.javaClass.name}: ${root.message}", root)
        }

        // Create Binder service BEFORE heavy controller initialization so Binder handoff never blocks or dies silently
        val userService = WfdShellUserService()
        logOut("MiracastShellDaemon step=service_ready uid=$selfUid appUid=$allowedAppUid pkg=$appPackage")

        userService.setLocalSocketForwarder { kind, payload ->
            when (kind) {
                "log" -> broadcastEvent(JSONObject().apply {
                    put("event", "log")
                    put("level", payload.level)
                    put("message", payload.message)
                })
                "state" -> broadcastEvent(JSONObject().apply {
                    put("event", "state")
                    put("state", runCatching { JSONObject(payload.stateJson) }.getOrElse { JSONObject() })
                })
                "peer" -> broadcastEvent(JSONObject().apply {
                    put("event", "peer")
                    put("peerIp", payload.peerIp)
                    put("peerMac", payload.peerMac)
                    put("deviceName", payload.deviceName)
                    put("controlPort", payload.controlPort)
                    put("isGroupOwner", payload.isGroupOwner)
                })
            }
        }

        // Prewarm WfdPrivilegedController asynchronously after service object exists
        thread(name = "ShellWfdPrewarm", isDaemon = true) {
            userService.prewarmController()
        }

        // 1. Bind SO_PEERCRED-verified LocalServerSocket as backup IPC / replacement signal
        val server = runCatching { LocalServerSocket(SOCKET_NAME) }
            .onFailure { err ->
                logErr("MiracastShellDaemon LocalServerSocket bind note: ${err.javaClass.simpleName}: ${err.message}")
            }
            .getOrNull()
        if (server != null) {
            logOut("MiracastShellDaemon step=socket_bound name=@$SOCKET_NAME")
            thread(name = "StandaloneShellAccept", isDaemon = false) {
                while (true) {
                    val client = runCatching { server.accept() }.getOrNull() ?: break
                    val credUid = runCatching { client.peerCredentials.uid }.getOrDefault(-1)
                    if (credUid != 0 && credUid != 2000 && (allowedAppUid < 0 || credUid != allowedAppUid)) {
                        runCatching { client.close() }
                        continue
                    }
                    thread(name = "StandaloneShellClient-$credUid", isDaemon = true) {
                        handleClient(client, userService, server, appPackage, allowedAppUid)
                    }
                }
            }
        }

        // 2. Push Binder directly into ShellBinderProvider (retried until UI callback attaches) + observe process starts
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            registerProcessObserverCompat(allowedAppUid) {
                thread(name = "ShellBinderRePush", isDaemon = true) {
                    pushBinderToApp(appPackage, allowedAppUid, userService.asBinder(), bypassCooldown = false)
                }
            }
            thread(name = "ShellBinderInitialPush", isDaemon = true) {
                var pushed = false
                for (attempt in 0 until 24) {
                    if (userService.hasActiveCallbacks()) {
                        pushed = true
                        break
                    }
                    if (pushBinderToApp(appPackage, allowedAppUid, userService.asBinder(), bypassCooldown = true)) {
                        pushed = true
                        logOut("MiracastShellDaemon initial Binder push succeeded (attempt=${attempt + 1})")
                        Thread.sleep(600L)
                        if (userService.hasActiveCallbacks()) break
                    } else {
                        Thread.sleep(if (attempt < 8) 400L else 1250L)
                    }
                }
                logOut("MiracastShellDaemon initial Binder loop done ok=$pushed attached=${userService.hasActiveCallbacks()}")
            }
        }

        Looper.loop()
    }

    private fun shutdownPreviousInstanceIfAny() {
        runCatching {
            LocalSocket().use { sock ->
                sock.connect(LocalSocketAddress(SOCKET_NAME, LocalSocketAddress.Namespace.ABSTRACT))
                runCatching { sock.soTimeout = 1000 }
                val writer = BufferedWriter(OutputStreamWriter(sock.outputStream, Charsets.UTF_8))
                writer.write(JSONObject().put("id", "replace").put("cmd", "shutdown").toString())
                writer.newLine()
                writer.flush()
            }
            Thread.sleep(250L)
        }
    }

    @SuppressLint("PrivateApi")
    private fun getIActivityManager(): Any? {
        return runCatching {
            ActivityManager::class.java.getMethod("getService").invoke(null)
        }.getOrElse {
            runCatching {
                Class.forName("android.app.ActivityManagerNative")
                    .getMethod("getDefault")
                    .invoke(null)
            }.getOrNull()
        }
    }

    private fun pushBinderToApp(
        appPackage: String,
        appUid: Int,
        serviceBinder: IBinder,
        bypassCooldown: Boolean = false
    ): Boolean {
        val now = System.currentTimeMillis()
        if (!bypassCooldown && now - lastBinderPushMs.get() < 400L) return true

        val am = getIActivityManager()
        if (am == null) {
            logErr("pushBinderToApp: IActivityManager unavailable")
            return false
        }
        val authority = "$appPackage.shell"
        val userId = if (appUid >= 0) appUid / 100000 else 0
        var providerHolder: Any? = null
        return try {
            val getMethod4 = am.javaClass.methods.firstOrNull {
                it.name == "getContentProviderExternal" && it.parameterTypes.size == 4
            }
            val getMethod3 = am.javaClass.methods.firstOrNull {
                it.name == "getContentProviderExternal" && it.parameterTypes.size == 3
            }
            providerHolder = when {
                getMethod4 != null -> getMethod4.invoke(am, authority, userId, externalProviderToken, authority)
                getMethod3 != null -> getMethod3.invoke(am, authority, userId, externalProviderToken)
                else -> null
            }
            if (providerHolder == null) {
                logErr("pushBinderToApp: getContentProviderExternal($authority, user=$userId) returned null")
                return false
            }

            val provider = providerHolder.javaClass.getField("provider").get(providerHolder)
            if (provider == null) {
                logErr("pushBinderToApp: providerHolder.provider is null for $authority")
                return false
            }
            val provBinder = provider.javaClass.getMethod("asBinder").invoke(provider) as? IBinder
            if (provBinder == null || !provBinder.pingBinder()) {
                logErr("pushBinderToApp: provider binder dead/null for $authority")
                return false
            }

            val extras = Bundle().apply {
                putBinder(ShellBinderProvider.EXTRA_BINDER, serviceBinder)
            }
            val callingPkg = callingPackageForUid()
            val reply = invokeProviderCallCompat(provider, callingPkg, authority, extras)
            val ok = reply?.getBoolean("ok", false) == true
            if (ok) {
                lastBinderPushMs.set(System.currentTimeMillis())
            } else {
                logErr("pushBinderToApp: provider.call($authority, ${ShellBinderProvider.METHOD_ATTACH_BINDER}) returned reply=$reply")
            }
            ok
        } catch (t: Throwable) {
            val root = unwrapThrowable(t)
            logErr("pushBinderToApp failed: ${root.javaClass.name}: ${root.message}", root)
            false
        } finally {
            if (providerHolder != null) {
                runCatching {
                    val rem3 = am.javaClass.methods.firstOrNull {
                        it.name == "removeContentProviderExternalAsUser" && it.parameterTypes.size == 3
                    }
                    if (rem3 != null) {
                        rem3.invoke(am, authority, externalProviderToken, userId)
                    } else {
                        val rem2 = am.javaClass.methods.firstOrNull {
                            it.name == "removeContentProviderExternal" && it.parameterTypes.size == 2
                        }
                        rem2?.invoke(am, authority, externalProviderToken)
                    }
                }
            }
        }
    }

    private fun callingPackageForUid(): String {
        val uid = runCatching { Os.getuid() }.getOrDefault(2000)
        return if (uid == 0) "android" else "com.android.shell"
    }

    @SuppressLint("NewApi")
    private fun invokeProviderCallCompat(
        provider: Any,
        callingPkg: String,
        authority: String,
        extras: Bundle
    ): Bundle? {
        val callMethods = provider.javaClass.methods
            .filter { it.name == "call" }
            .sortedBy { m ->
                val params = m.parameterTypes
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        params.size == 5 &&
                        params[0].name == "android.content.AttributionSource" -> 0
                    params.size == 6 && params[0] == String::class.java -> 1
                    params.size == 5 && params[0] == String::class.java -> 2
                    params.size == 4 && params[0] == String::class.java -> 3
                    else -> 99
                }
            }
        var lastError: Throwable? = null
        for (m in callMethods) {
            val params = m.parameterTypes
            val matchedResult: Result<Bundle?> = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    params.size == 5 &&
                    params[0].name == "android.content.AttributionSource" -> runCatching {
                    val attrSource = Api31AttributionHelper.build(Os.getuid(), callingPkg)
                    m.invoke(
                        provider,
                        attrSource,
                        authority,
                        ShellBinderProvider.METHOD_ATTACH_BINDER,
                        null,
                        extras
                    ) as? Bundle
                }
                params.size == 6 && params[0] == String::class.java -> runCatching {
                    m.invoke(
                        provider,
                        callingPkg,
                        null,
                        authority,
                        ShellBinderProvider.METHOD_ATTACH_BINDER,
                        null,
                        extras
                    ) as? Bundle
                }
                params.size == 5 && params[0] == String::class.java -> runCatching {
                    m.invoke(
                        provider,
                        callingPkg,
                        authority,
                        ShellBinderProvider.METHOD_ATTACH_BINDER,
                        null,
                        extras
                    ) as? Bundle
                }
                params.size == 4 && params[0] == String::class.java -> runCatching {
                    m.invoke(
                        provider,
                        callingPkg,
                        ShellBinderProvider.METHOD_ATTACH_BINDER,
                        null,
                        extras
                    ) as? Bundle
                }
                else -> continue
            }
            if (matchedResult.isSuccess) {
                return matchedResult.getOrNull()
            }
            lastError = matchedResult.exceptionOrNull()
        }
        if (lastError != null) {
            throw lastError
        }
        return null
    }

    @SuppressLint("PrivateApi")
    private fun registerProcessObserverCompat(
        allowedAppUid: Int,
        onAppForegrounded: () -> Unit
    ) {
        runCatching {
            val am = getIActivityManager() ?: return
            val stubClass = Class.forName("android.app.IProcessObserver\$Stub")
            val ifaceClass = Class.forName("android.app.IProcessObserver")
            val descriptor = "android.app.IProcessObserver"
            val txForeground = runCatching {
                stubClass.getDeclaredField("TRANSACTION_onForegroundActivitiesChanged")
                    .apply { isAccessible = true }
                    .getInt(null)
            }.getOrDefault(IBinder.FIRST_CALL_TRANSACTION)

            val rawBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == INTERFACE_TRANSACTION) {
                        reply?.writeString(descriptor)
                        return true
                    }
                    if (code == txForeground) {
                        data.enforceInterface(descriptor)
                        data.readInt() // pid
                        val uid = data.readInt()
                        val fg = data.readInt() != 0
                        if (fg && (allowedAppUid < 0 || uid == allowedAppUid)) {
                            onAppForegrounded()
                        }
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }

            val proxy = stubClass.getMethod("asInterface", IBinder::class.java)
                .invoke(null, rawBinder)
            am.javaClass.getMethod("registerProcessObserver", ifaceClass).invoke(am, proxy)
            logOut("MiracastShellDaemon step=process_observer_registered")
        }.onFailure { err ->
            val root = unwrapThrowable(err)
            logErr("MiracastShellDaemon registerProcessObserver note: ${root.javaClass.simpleName}: ${root.message}")
        }
    }

    private fun handleClient(
        socket: LocalSocket,
        userService: WfdShellUserService,
        server: LocalServerSocket,
        appPackage: String,
        allowedAppUid: Int
    ) {
        val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
        val writer = BufferedWriter(OutputStreamWriter(socket.outputStream, Charsets.UTF_8))
        clients.add(writer)
        try {
            sendLine(writer, JSONObject().apply {
                put("event", "state")
                put("state", JSONObject(userService.getStatusJson()))
            }.toString())

            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                val req = JSONObject(line)
                val reqId = req.optString("id", "")
                val cmd = req.optString("cmd", "")
                val resultJson = when (cmd) {
                    "ping" -> JSONObject().put("pong", true).put("uid", Os.getuid()).toString()
                    "enable" -> {
                        if (req.has("preservePersistentGroups")) {
                            userService.setPreservePersistentP2pGroup(req.optBoolean("preservePersistentGroups", false))
                        }
                        userService.enableWfdSinkWithBand(
                            req.optString("deviceName", "Miracast-Tablet"),
                            req.optInt("ctrlPort", 7236),
                            req.optInt("maxThroughputMbps", 300),
                            req.optBoolean("createGroup", false),
                            req.optString("p2pBand", "auto_5ghz")
                        )
                    }
                    "setPreservePersistentP2pGroup" -> userService.setPreservePersistentP2pGroup(
                        req.optBoolean("preserve", false)
                    )
                    "boost" -> userService.setLowLatencySessionBoost(
                        req.optBoolean("active", false),
                        req.optString("appPackage", appPackage),
                        req.optInt("appUid", allowedAppUid)
                    )
                    "disable" -> userService.disableWfdSink()
                    "discover" -> userService.discoverPeers()
                    "poke" -> userService.pokeP2p(
                        req.optBoolean("discoveryStopped", false),
                        req.optBoolean("connectionFailed", false)
                    )
                    "status" -> userService.getStatusJson()
                    "resolvePeerIp" -> JSONObject()
                        .put("peerIp", userService.resolvePeerIp(req.optString("interfaceHint", "")))
                        .toString()
                    "shutdown" -> {
                        userService.disableWfdSink()
                        runCatching { server.close() }
                        exitProcess(0)
                    }
                    else -> JSONObject().put("error", "Unknown command: $cmd").toString()
                }
                val resp = JSONObject().apply {
                    put("id", reqId)
                    put("ok", true)
                    put("data", JSONObject(resultJson))
                }
                sendLine(writer, resp.toString())
            }
        } catch (_: Throwable) {
        } finally {
            clients.remove(writer)
            runCatching { socket.close() }
        }
    }

    private fun broadcastEvent(payload: JSONObject) {
        val text = payload.toString()
        for (w in clients) {
            if (!sendLine(w, text)) {
                clients.remove(w)
            }
        }
    }

    private fun sendLine(writer: BufferedWriter, line: String): Boolean {
        return try {
            synchronized(writer) {
                writer.write(line)
                writer.newLine()
                writer.flush()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31AttributionHelper {
    fun build(uid: Int, callingPkg: String): Any =
        AttributionSource.Builder(uid)
            .setPackageName(callingPkg)
            .build()
}

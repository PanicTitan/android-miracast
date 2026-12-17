package io.github.panictitan.miracast.shizuku

import android.annotation.SuppressLint
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.Os
import androidx.annotation.RequiresApi
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Spoofs package/opPackage/AttributionSource identity to match the executing Linux UID
 * (`com.android.shell` for ADB UID 2000, `android` for root UID 0).
 *
 * Shizuku's UserService receives a Context built for the host app package while running
 * under UID 2000/0; without this wrapper, WifiP2pServiceImpl's
 * AppOps / WifiPermissionsUtil checkPackage(uid, pkgName) throws SecurityException.
 */
open class ShellContextWrapper protected constructor(base: Context) : ContextWrapper(base) {

    val effectiveUid: Int = runCatching { Os.getuid() }.getOrDefault(-1)

    val effectivePackageName: String = when (effectiveUid) {
        2000 -> "com.android.shell"
        0 -> "android"
        1000 -> "android"
        else -> base.packageName
    }

    override fun getPackageName(): String = effectivePackageName

    override fun getOpPackageName(): String = effectivePackageName

    override fun getApplicationContext(): Context = this

    companion object {
        private val fallbackLock = Any()

        @Volatile
        private var cachedFallbackContext: ShellContextWrapper? = null

        @Volatile
        var lastContextNote: String = ""
            private set

        @JvmStatic
        fun wrap(base: Context): ShellContextWrapper {
            if (base is ShellContextWrapper) return base
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Api31ShellContextWrapper(base)
            } else {
                ShellContextWrapper(base)
            }
        }

        @SuppressLint("PrivateApi")
        fun obtainSystemOrFallbackContext(): Context {
            cachedFallbackContext?.let { return it }
            val mainLooper = Looper.getMainLooper()
            if (mainLooper != null && Looper.myLooper() != mainLooper) {
                val latch = CountDownLatch(1)
                var resolved: ShellContextWrapper? = null
                var failure: Throwable? = null
                Handler(mainLooper).post {
                    try {
                        resolved = resolveFallbackContextOnLooper()
                    } catch (t: Throwable) {
                        failure = t
                    } finally {
                        latch.countDown()
                    }
                }
                if (!latch.await(5L, TimeUnit.SECONDS)) {
                    throw IllegalStateException("Timed out resolving shell Context on main Looper")
                }
                failure?.let { throw it }
                return resolved!!
            }
            if (Looper.myLooper() == null) {
                if (mainLooper == null) Looper.prepareMainLooper() else Looper.prepare()
            }
            return resolveFallbackContextOnLooper()
        }

        @SuppressLint("PrivateApi")
        private fun resolveFallbackContextOnLooper(): ShellContextWrapper {
            synchronized(fallbackLock) {
                cachedFallbackContext?.let { return it }
                HiddenApiCompat.exemptAll()
                val activityThreadClass = Class.forName("android.app.ActivityThread")
                val currentApp = runCatching {
                    activityThreadClass.getMethod("currentApplication").invoke(null) as? Context
                }.getOrNull()
                if (currentApp != null) {
                    lastContextNote = "currentApplication(${currentApp.packageName})"
                    return wrap(currentApp).also { cachedFallbackContext = it }
                }
                val thread = runCatching {
                    activityThreadClass.getMethod("currentActivityThread").invoke(null)
                }.getOrNull() ?: activityThreadClass.getMethod("systemMain").invoke(null)
                val sysCtx = activityThreadClass.getMethod("getSystemContext").invoke(thread) as Context
                val effectiveUid = runCatching { Os.getuid() }.getOrDefault(-1)
                val baseCtx = if (effectiveUid == 2000) {
                    val pkgRes = runCatching {
                        sysCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
                    }
                    val pkgCtx = pkgRes.getOrNull()
                    if (pkgCtx != null) {
                        lastContextNote = "createPackageContext(com.android.shell)"
                        pkgCtx
                    } else {
                        val err = pkgRes.exceptionOrNull()
                        lastContextNote = "systemContext fallback (createPackageContext failed: ${err?.javaClass?.simpleName}: ${err?.message})"
                        sysCtx
                    }
                } else {
                    lastContextNote = "systemContext(uid=$effectiveUid)"
                    sysCtx
                }
                return wrap(baseCtx).also { cachedFallbackContext = it }
            }
        }
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private class Api31ShellContextWrapper(base: Context) : ShellContextWrapper(base) {
    override fun getAttributionSource(): AttributionSource {
        if (effectiveUid == 2000 || effectiveUid == 0 || effectiveUid == 1000) {
            runCatching {
                return AttributionSource.Builder(effectiveUid)
                    .setPackageName(effectivePackageName)
                    .build()
            }
        }
        return super.getAttributionSource()
    }
}

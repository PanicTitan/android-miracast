package io.github.panictitan.miracast.shizuku

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process

/**
 * Embedded Shizuku-compatible Binder rendezvous provider.
 *
 * `StandaloneShellEntry` (running in UID 2000 ADB shell or UID 0 root) delivers its
 * `IWfdShellService` IBinder via `IActivityManager.getContentProviderExternal` + `call()`,
 * matching RikkaApps/Shizuku's cross-SELinux Binder bootstrap without requiring the
 * external Shizuku Manager APK.
 */
class ShellBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val callingUid = Binder.getCallingUid()
        val myUid = Process.myUid()
        if (callingUid != 0 && callingUid != 2000 && callingUid != myUid) {
            throw SecurityException("Unauthorized caller uid=$callingUid for ShellBinderProvider")
        }
        if (method == METHOD_ATTACH_BINDER) {
            val binder = extras?.getBinder(EXTRA_BINDER) ?: return null
            setBinder(binder)
            return Bundle().apply { putBoolean("ok", true) }
        }
        if (method == METHOD_PING) {
            return Bundle().apply {
                putBoolean("alive", getAliveBinder() != null)
            }
        }
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        const val METHOD_ATTACH_BINDER = "attachShellService"
        const val METHOD_PING = "ping"
        const val EXTRA_BINDER = "binder"

        @Volatile
        private var currentBinder: IBinder? = null

        @Volatile
        var listener: ((IBinder?) -> Unit)? = null

        @Synchronized
        fun getAliveBinder(): IBinder? {
            val b = currentBinder
            if (b != null && b.pingBinder()) return b
            currentBinder = null
            return null
        }

        @Synchronized
        fun invalidateBinder(expectedBinder: IBinder? = null) {
            val cur = currentBinder
            if (cur != null && (expectedBinder == null || cur === expectedBinder)) {
                currentBinder = null
                listener?.invoke(null)
            }
        }

        @Synchronized
        private fun setBinder(binder: IBinder) {
            currentBinder = binder
            runCatching {
                binder.linkToDeath({
                    var cleared = false
                    synchronized(this) {
                        if (currentBinder === binder) {
                            currentBinder = null
                            cleared = true
                        }
                    }
                    if (cleared) {
                        listener?.invoke(null)
                    }
                }, 0)
            }
            listener?.invoke(binder)
        }
    }
}

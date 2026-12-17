package io.github.panictitan.miracast.shizuku

import android.os.Build
import org.lsposed.hiddenapibypass.HiddenApiBypass

/**
 * Unlocks hidden Android framework APIs (WifiP2pManager.setWFDInfo, setDeviceName,
 * setMiracastMode, ScanResult.InformationElement constructors) across API 28..35
 * inside both the app process and Shizuku / standalone app_process contexts.
 */
object HiddenApiCompat {
    @Volatile
    private var applied = false

    fun exemptAll() {
        if (applied) return
        synchronized(this) {
            if (applied) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                runCatching {
                    HiddenApiBypass.addHiddenApiExemptions("L")
                }
            }
            applied = true
        }
    }
}


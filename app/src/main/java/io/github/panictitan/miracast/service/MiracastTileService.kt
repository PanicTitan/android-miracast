package io.github.panictitan.miracast.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import io.github.panictitan.miracast.MainActivity
import io.github.panictitan.miracast.prefs.SinkPreferences
import io.github.panictitan.miracast.ui.AppStrings

/**
 * Android Quick Settings pull-down tile for checking status, stopping an idle receiver,
 * or jumping directly into the Miracast Display receiver screen.
 */
@RequiresApi(Build.VERSION_CODES.N)
class MiracastTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileState()
    }

    override fun onClick() {
        super.onClick()
        val svc = MiracastForegroundService.activeInstance
        if (svc != null && svc.isSinkActive() && !svc.isSessionConnectedOrStreaming()) {
            svc.stopMiracastSink(asyncDisableWfd = true, byUser = true)
            refreshTileState()
            return
        }
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun refreshTileState() {
        val tile = qsTile ?: return
        AppStrings.applyLanguage(SinkPreferences(this).load().appLanguage, this)
        val svc = MiracastForegroundService.activeInstance
        val active = svc?.isSinkActive() == true
        val state = svc?.getCurrentSessionState() ?: "IDLE"
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        val subtitle = when {
            state == "STREAMING" -> AppStrings.tr("Mirroring", "Espelhando")
            state == "CONNECTING" -> AppStrings.tr("Connecting", "Conectando")
            active -> AppStrings.tr("Waiting (Win+K)", "Aguardando (Win+K)")
            else -> AppStrings.tr("Off", "Desligado")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = subtitle
        }
        tile.updateTile()
    }
}

package io.github.panictitan.miracast.adb

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import io.github.panictitan.miracast.MainActivity
import io.github.panictitan.miracast.R
import io.github.panictitan.miracast.ui.AppStrings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground notification helper for Android 11+ (`API 30+`) Wireless Debugging pairing.
 * Mirrors RikkaApps/Shizuku's inline `RemoteInput` notification flow so users can copy and
 * enter the 6-digit pairing code directly inside Developer Options without leaving Settings.
 */
@RequiresApi(Build.VERSION_CODES.R)
class AdbPairingService : Service() {

    fun interface PairingCallback {
        fun onPairingFinished(success: Boolean, message: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stoppedOrTimedOut = AtomicBoolean(false)
    private var adbMdns: AdbMdns? = null

    @Volatile
    private var searching = false

    @Volatile
    private var lastDiscoveredPort = -1

    private val safetyTimeoutRunnable = Runnable {
        handleTimeout(-1)
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                AppStrings.tr("Wireless Debugging Pairing", "Pareamento Depuração sem Fio"),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                setSound(null, null)
                setShowBadge(false)
            }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                stoppedOrTimedOut.set(false)
                lastDiscoveredPort = -1
                startSearch()
                resetSafetyTimeout()
                startForegroundWithNotif(buildSearchingNotification())
            }
            ACTION_REPLY -> {
                stoppedOrTimedOut.set(false)
                val rawCode = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(EXTRA_PAIRING_CODE)
                    ?.toString()
                    .orEmpty()
                val code = rawCode.filter { it.isDigit() }.take(6)
                val port = intent.getIntExtra(EXTRA_PORT, lastDiscoveredPort)
                if (port in 1..65535 && code.length == 6) {
                    stopSearch()
                    resetSafetyTimeout()
                    startForegroundWithNotif(buildWorkingNotification(port))
                    performPairing(code, port)
                } else if (port in 1..65535) {
                    resetSafetyTimeout()
                    startForegroundWithNotif(buildInputNotification(port, invalidHint = code.isNotEmpty()))
                } else {
                    startSearch()
                    resetSafetyTimeout()
                    startForegroundWithNotif(buildSearchingNotification())
                }
            }
            ACTION_STOP -> {
                stoppedOrTimedOut.set(true)
                cancelSafetyTimeout()
                stopSearch()
                stopForegroundCompat(remove = true)
                stopSelf()
            }
            else -> {
                stopSelf()
            }
        }
        // shortService foreground services do not support sticky / redeliver restart modes.
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleTimeout(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleTimeout(startId)
    }

    private fun handleTimeout(startId: Int) {
        cancelSafetyTimeout()
        if (!stoppedOrTimedOut.compareAndSet(false, true)) {
            stopSelf()
            return
        }
        Log.w(TAG, "Pairing shortService timed out (startId=$startId); stopping service cleanly")
        stopSearch()
        stopForegroundCompat(remove = false)

        val timeoutNotif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_cast)
            .setContentTitle(AppStrings.tr("Pairing timed out", "Tempo esgotado no pareamento"))
            .setContentText(
                AppStrings.tr(
                    "Open Wireless Debugging -> Pair device with pairing code and tap Retry.",
                    "Abra Depuração sem fio -> Parear com código e toque em Tentar novamente."
                )
            )
            .setOngoing(false)
            .addAction(buildRetryAction())
            .build()
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, timeoutNotif)

        callback?.onPairingFinished(false, "Wireless Debugging pairing timed out")
        stopSelf()
    }

    private fun resetSafetyTimeout() {
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
        mainHandler.postDelayed(safetyTimeoutRunnable, SAFETY_TIMEOUT_MS)
    }

    private fun cancelSafetyTimeout() {
        mainHandler.removeCallbacks(safetyTimeoutRunnable)
    }

    private fun startSearch() {
        if (searching) return
        searching = true
        adbMdns = AdbMdns(this, AdbMdns.TLS_PAIRING) { port ->
            if (port > 0 && searching && !stoppedOrTimedOut.get()) {
                lastDiscoveredPort = port
                Log.i(TAG, "Discovered Wireless Debugging pairing port=$port")
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIF_ID, buildInputNotification(port, invalidHint = false))
            }
        }.apply { start() }
    }

    private fun stopSearch() {
        if (!searching) return
        searching = false
        adbMdns?.stop()
        adbMdns = null
    }

    private fun performPairing(code: String, port: Int) {
        scope.launch {
            var success = false
            var msg: String
            try {
                val key = AdbIdentityProvider.getKey(applicationContext)
                AdbPairingClient("127.0.0.1", port, code, key).use { client ->
                    success = client.start()
                }
                msg = if (success) {
                    AppStrings.tr(
                        "Wireless Debugging paired cleanly on port :$port; starting Win + K helper.",
                        "Depuração sem fio pareada na porta :$port; iniciando o auxiliar Win + K."
                    )
                } else {
                    AppStrings.tr(
                        "Pairing rejected by tablet. Check the 6-digit code and tap Retry.",
                        "Pareamento recusado. Confira o código de 6 dígitos e tente novamente."
                    )
                }
            } catch (e: AdbInvalidPairingCodeException) {
                msg = AppStrings.tr(
                    "Incorrect 6-digit pairing code. Keep the popup open and tap Retry.",
                    "Código de 6 dígitos incorreto; mantenha a janela aberta e toque em Tentar."
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Pairing failed", t)
                msg = t.message ?: t.javaClass.simpleName
            }
            handleResult(success, msg)
        }
    }

    private fun handleResult(success: Boolean, message: String) {
        cancelSafetyTimeout()
        stopSearch()
        if (!stoppedOrTimedOut.compareAndSet(false, true)) {
            stopSelf()
            return
        }
        stopForegroundCompat(remove = false)

        val title = if (success) {
            AppStrings.tr("Paired! Win + K Helper Ready", "Pareado! Auxiliar Win + K Pronto")
        } else {
            AppStrings.tr("Pairing Failed", "Falha no Pareamento")
        }

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_cast)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setOngoing(false)

        if (success) {
            val openPending = buildOpenAppPendingIntent()
            builder.setAutoCancel(true)
            builder.setContentIntent(openPending)
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    AppStrings.tr("Open App", "Abrir App"),
                    openPending
                ).build()
            )
        } else {
            builder.addAction(buildRetryAction())
        }
        getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, builder.build())

        callback?.onPairingFinished(success, message)
        stopSelf()
    }

    private fun buildOpenAppPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        return PendingIntent.getActivity(this, REQ_OPEN_APP, openIntent, immutableFlags())
    }

    private fun startForegroundWithNotif(notification: Notification) {
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
        } else {
            0
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, notification, fgsType)
        } catch (t: Throwable) {
            Log.e(TAG, "ServiceCompat.startForeground failed", t)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Api31StartNotAllowedHelper.isStartNotAllowed(t)) {
                getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification)
            }
            cancelSafetyTimeout()
            stopSearch()
            stopSelf()
        }
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat(remove: Boolean) {
        stopForeground(if (remove) STOP_FOREGROUND_REMOVE else STOP_FOREGROUND_DETACH)
    }

    private fun buildStopAction(): Notification.Action {
        val stopPending = PendingIntent.getService(
            this,
            REQ_STOP,
            Intent(this, AdbPairingService::class.java).setAction(ACTION_STOP),
            immutableFlags()
        )
        return Notification.Action.Builder(
            null,
            AppStrings.tr("Cancel", "Cancelar"),
            stopPending
        ).build()
    }

    private fun buildSearchingNotification(): Notification {
        val body = AppStrings.tr(
            "Open Developer Options -> Wireless debugging -> \"Pair device with pairing code\" (do not close the popup).",
            "Abra Opções do Desenv. -> Depuração sem fio -> \"Parear dispositivo com código\" (não feche o popup)."
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_cast)
            .setContentTitle(AppStrings.tr("Listening for Wireless Debugging...", "Aguardando Depuração sem Fio..."))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setProgress(0, 0, true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(buildStopAction())
            .build()
    }

    private fun buildInputNotification(port: Int, invalidHint: Boolean): Notification {
        val remoteInput = RemoteInput.Builder(EXTRA_PAIRING_CODE)
            .setLabel(AppStrings.tr("6-digit code (e.g. 482910)", "Código 6 dígitos (ex.: 482910)"))
            .build()

        val replyIntent = Intent(this, AdbPairingService::class.java)
            .setAction(ACTION_REPLY)
            .putExtra(EXTRA_PORT, port)

        val replyPending = PendingIntent.getForegroundService(
            this,
            REQ_REPLY,
            replyIntent,
            mutableUpdateFlags()
        )

        val replyAction = Notification.Action.Builder(
            null,
            AppStrings.tr("Enter 6-digit code", "Digitar código 6 dígitos"),
            replyPending
        )
            .addRemoteInput(remoteInput)
            .build()

        val body = if (invalidHint) {
            AppStrings.tr(
                "Please enter all 6 digits shown on screen (port :$port).",
                "Digite todos os 6 dígitos mostrados na tela (porta :$port)."
            )
        } else {
            AppStrings.tr(
                "Port :$port active! Keep the popup open, tap \"Enter 6-digit code\" and send.",
                "Porta :$port ativa! Mantenha o popup aberto, toque em \"Digitar código 6 dígitos\" e envie."
            )
        }

        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_cast)
            .setContentTitle(AppStrings.tr("Pairing Ready (Port :$port)", "Pareamento Pronto (Porta :$port)"))
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setOnlyAlertOnce(false)
            .setOngoing(true)
            .addAction(replyAction)
            .addAction(buildStopAction())
            .build()
    }

    private fun buildWorkingNotification(port: Int): Notification {
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_cast)
            .setContentTitle(AppStrings.tr("Pairing with Tablet...", "Pareando com o Tablet..."))
            .setContentText(AppStrings.tr("Authenticating Wireless Debugging on :$port", "Autenticando Depuração sem fio na porta :$port"))
            .setProgress(0, 0, true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun buildRetryAction(): Notification.Action {
        val retryPending = PendingIntent.getForegroundService(
            this,
            REQ_RETRY,
            startIntent(this),
            immutableFlags()
        )
        return Notification.Action.Builder(
            null,
            AppStrings.tr("Retry", "Tentar novamente"),
            retryPending
        ).build()
    }

    private fun immutableFlags(): Int = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun mutableUpdateFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
    }

    override fun onDestroy() {
        cancelSafetyTimeout()
        stopSearch()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "miracast_adb_pairing"
        private const val TAG = "MiracastAdbPairSvc"
        private const val NOTIF_ID = 7237
        private const val SAFETY_TIMEOUT_MS = 170_000L

        private const val REQ_REPLY = 101
        private const val REQ_STOP = 102
        private const val REQ_RETRY = 103
        private const val REQ_OPEN_APP = 104

        private const val ACTION_START = "io.github.panictitan.miracast.adb.START"
        private const val ACTION_STOP = "io.github.panictitan.miracast.adb.STOP"
        private const val ACTION_REPLY = "io.github.panictitan.miracast.adb.REPLY"
        private const val EXTRA_PAIRING_CODE = "pairing_code"
        private const val EXTRA_PORT = "pairing_port"

        @Volatile
        var callback: PairingCallback? = null

        fun startIntent(context: Context): Intent =
            Intent(context, AdbPairingService::class.java).setAction(ACTION_START)
    }
}

@RequiresApi(Build.VERSION_CODES.S)
private object Api31StartNotAllowedHelper {
    fun isStartNotAllowed(t: Throwable): Boolean = t is ForegroundServiceStartNotAllowedException
}

package io.github.panictitan.miracast

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import io.github.panictitan.miracast.miracast.UibcClient
import io.github.panictitan.miracast.prefs.SinkPreferences
import io.github.panictitan.miracast.service.MiracastForegroundService
import io.github.panictitan.miracast.ui.AppStrings
import io.github.panictitan.miracast.ui.CustomCommandStore
import io.github.panictitan.miracast.ui.FlowWrapLayout
import io.github.panictitan.miracast.ui.FloatingStatsBar
import io.github.panictitan.miracast.ui.FloatingToolbarView
import io.github.panictitan.miracast.ui.HidKeyMapper
import io.github.panictitan.miracast.ui.IconType
import io.github.panictitan.miracast.ui.MiracastInputView
import io.github.panictitan.miracast.ui.NativeDashboardView
import io.github.panictitan.miracast.ui.ShortcutDockConfig
import io.github.panictitan.miracast.ui.UiTheme
import io.github.panictitan.miracast.ui.createDockChipView
import io.github.panictitan.miracast.ui.createPinnedCloseChip
import io.github.panictitan.miracast.ui.createPinnedMoreChip
import kotlin.math.cos
import kotlin.math.sin

/**
 * 100% Pure Native Android Miracast Sink Host:
 *  - Hardware MediaCodec zero-copy SurfaceView video renderer + AudioTrack output
 *  - MiracastInputView for S-Pen (pressure/tilt/eraser + palm rejection), 10-finger Multi-Touch, Mouse, and Gamepad
 *  - Starts on a clean "Ready for Windows Win + K" discovery screen with Settings closed by default
 *  - Floating toolbar with hover tooltips, dedicated Virtual Keyboard button (closes on touch outside), and Shortcuts
 *  - Floating stats bar with independent toggles for FPS, Encoder/Decoder, and Battery
 *  - OLED Burn-In Guard (periodic pixel-shift + automatic idle dimming)
 */
class MainActivity : AppCompatActivity() {

    private lateinit var rootLayout: FrameLayout
    private lateinit var idleWaitingContainer: LinearLayout
    private lateinit var idleTitleText: TextView
    private lateinit var idleSubtitleText: TextView
    private lateinit var idleMetaText: TextView
    private lateinit var idleWarningBox: LinearLayout
    private lateinit var idleWarningText: TextView
    private lateinit var idleLastPcBtn: Button
    private lateinit var nativeSurfaceView: SurfaceView
    private lateinit var blackScreenOverlay: View
    private lateinit var blackScreenExitPill: TextView
    private lateinit var miracastInputView: MiracastInputView
    private lateinit var imeBridgeInput: ImeBridgeEditText
    private lateinit var shortcutDock: LinearLayout
    private lateinit var shortcutMoreCard: LinearLayout
    private lateinit var shortcutMoreFlow: FlowWrapLayout
    private lateinit var shortcutMainCard: LinearLayout
    private lateinit var shortcutMainFlow: FlowWrapLayout
    private lateinit var brightnessPanel: LinearLayout
    private lateinit var brightnessSeekBar: SeekBar
    private lateinit var brightnessValueLabel: TextView
    private lateinit var brightnessBlackBtn: Button
    private lateinit var volumeOsdPill: TextView
    private lateinit var dashboardView: NativeDashboardView

    private lateinit var floatingToolbar: FloatingToolbarView
    private lateinit var statsBar: FloatingStatsBar

    private lateinit var prefsStore: SinkPreferences
    private var currentPrefs = SinkPreferences.Snapshot()

    private var batteryReceiverRegistered = false
    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            applyBatteryIntent(intent)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var boundService: MiracastForegroundService? = null
    private var isBound = false
    private var autoStoppedOnBackground = false

    private var isLandscapeLocked = true
    private var isFullscreen = false
    // Start with settings closed so the tablet immediately presents the clean "Ready for Windows Win + K" screen
    private var dashboardOpen = false
    private var dashboardHiddenAuto = false
    private var dockOpen = false
    private var dockMoreExpanded = false
    private var imeOpen = false

    private var currentSessionState = "IDLE"
    private var prevSessionState = "IDLE"
    private var currentFps = 0
    private var currentBitrateMbps = 0.0
    private var currentPacketLossPercent = 0.0
    private var currentCodecLabel = ""
    private var currentStreamProfile = "H.264 High"
    private var currentUibcInputAllowed = false
    private var brightnessPanelOpen = false
    private var blackScreenDrawingPadActive = false
    private var manualBrightnessFrac: Float = -1f
    private val hideVolumeOsdRunnable = Runnable {
        if (::volumeOsdPill.isInitialized) {
            volumeOsdPill.animate().alpha(0f).setDuration(180L).withEndAction {
                volumeOsdPill.visibility = View.GONE
            }.start()
        }
    }
    private var shownMouseCaptureHint = false
    private var currentVideoWidth = 0
    private var currentVideoHeight = 0
    private var loggedFirstBtKeyDiagnostic = false
    private var loggedUnmappedKeyCount = 0
    private var loggedImeDiagCount = 0
    private var syntheticTapCursorMs = 0L
    private var lastAttachedSurface: android.view.Surface? = null
    private val lastActionClickMs = HashMap<String, Long>()

    // OLED Burn-In Guard & Idle Dimming state
    private var lastUserInteractionMs = SystemClock.elapsedRealtime()
    private var oledShiftStep = 0
    private var oledDimmed = false

    private val oledGuardRunnable = object : Runnable {
        override fun run() {
            runOledBurnInGuardTick()
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    private var openNotifSettingsOnPermResult = false
    private var openWifiSettingsOnPermResult = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        val notifGranted = hasNotificationPermission()
        val wifiGranted = hasWifiDiscoveryPermission()
        if (openNotifSettingsOnPermResult) {
            openNotifSettingsOnPermResult = false
            if (!notifGranted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                openAppNotificationSettings()
            }
        }
        if (openWifiSettingsOnPermResult) {
            openWifiSettingsOnPermResult = false
            val wifiPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                Manifest.permission.ACCESS_FINE_LOCATION
            }
            if (!wifiGranted && !shouldShowRequestPermissionRationale(wifiPerm)) {
                openAppDetailsSettings()
            }
        }
        syncPermissionStatesToDashboard()
        tryAutoStartSinkIfReady()
        boundService?.refreshStateAsync()
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val svc = (service as? MiracastForegroundService.LocalBinder)?.getService() ?: return
            boundService = svc
            isBound = true
            svc.uiHostCallbacks = hostCallbacks
            Log.i(TAG, "Service connected (state=${svc.getCurrentSessionState()})")

            tryAutoStartSinkIfReady()

            val snap = svc.getCurrentUiState(refreshBridge = false)
            applyStateSnapshotToUi(snap)
            dashboardView.setLogs(svc.getRecentLogsSnapshot())
            svc.refreshStateAsync(verifyHealth = true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            boundService = null
        }
    }

    private val hostCallbacks = object : MiracastForegroundService.UiHostCallbacks {
        override fun onStateSnapshot(snapshot: MiracastForegroundService.UiStateSnapshot) {
            runOnUiThread {
                applyStateSnapshotToUi(snapshot)
            }
        }

        override fun onLogEntry(entry: MiracastForegroundService.LogEntry) {
            runOnUiThread {
                if (::dashboardView.isInitialized) {
                    dashboardView.appendLog(entry)
                }
            }
        }

        override fun onNativeVideoSizeChanged(width: Int, height: Int) {
            runOnUiThread {
                if (width > 16 && height > 16) {
                    currentVideoWidth = width
                    currentVideoHeight = height
                    miracastInputView.setVideoSize(width, height)
                    updateNativeSurfaceLayout()
                }
            }
        }

        override fun onNativeStatsChanged(fps: Int, codecName: String, sessionState: String) {
            runOnUiThread {
                currentFps = fps
                currentCodecLabel = codecName
                handleSessionStateTransition(sessionState)
                updateNativeHudStatus()
                syncUiLayers()
            }
        }

        override fun onLiveNetworkStats(bitrateMbps: Double, packetLossPercent: Double) {
            runOnUiThread {
                currentBitrateMbps = bitrateMbps
                currentPacketLossPercent = packetLossPercent
                updateNativeHudStatus()
            }
        }

        override fun onConnectionApprovalRequested(requestId: Int, deviceName: String, mac: String, ip: String) {
            runOnUiThread {
                val idDetail = listOf(mac.takeIf { it.isNotBlank() }, ip.takeIf { it.isNotBlank() })
                    .filterNotNull()
                    .joinToString(" • ")
                val msg = AppStrings.tr(
                    "Allow \"$deviceName\" to connect and cast to this screen?" +
                        if (idDetail.isNotEmpty()) "\n\nDevice: $idDetail\nAllowing saves it to your Allowed PCs list; Denying blocks future connections." else "",
                    "Permitir que \"$deviceName\" conecte e transmita para esta tela?" +
                        if (idDetail.isNotEmpty()) "\n\nDispositivo: $idDetail\nPermitir salva nos PCs Permitidos; Bloquear recusa próximas conexões." else ""
                )
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle(AppStrings.tr("Incoming Miracast Connection", "Conexão Miracast Recebida"))
                    .setMessage(msg)
                    .setCancelable(false)
                    .setPositiveButton(AppStrings.tr("Allow & Remember", "Permitir e Salvar")) { _, _ ->
                        boundService?.respondConnectionApproval(requestId, allow = true, remember = true)
                    }
                    .setNegativeButton(AppStrings.tr("Deny & Block", "Negar e Bloquear")) { _, _ ->
                        boundService?.respondConnectionApproval(requestId, allow = false, remember = true)
                    }
                    .setNeutralButton(AppStrings.tr("Ignore", "Ignorar")) { _, _ ->
                        boundService?.respondConnectionApproval(requestId, allow = false, remember = false)
                    }
                    .show()
            }
        }

        override fun onAccessControlListsUpdated(allowedData: String, deniedData: String) {
            runOnUiThread {
                currentPrefs = currentPrefs.copy(allowedPeersData = allowedData, deniedPeersData = deniedData)
                if (::dashboardView.isInitialized) {
                    dashboardView.applyPrefs(currentPrefs)
                }
            }
        }

        override fun onAudioStateChanged(enabled: Boolean) {
            runOnUiThread {
                currentPrefs = currentPrefs.copy(
                    savedAudioEnabled = if (currentPrefs.persistSoundEnabled) enabled else false
                )
                updateSoundButtonUi(enabled)
            }
        }

        override fun onRequestAndroidPermissions() {
            runOnUiThread { requestMissingRuntimePermissions(forcePrompt = true) }
        }

        override fun onToast(message: String) {
            runOnUiThread { Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefsStore = SinkPreferences(this)
        currentPrefs = prefsStore.load()
        AppStrings.applyLanguage(currentPrefs.appLanguage, this)
        UiTheme.applyTheme(currentPrefs.appTheme, this)
        syncAppCompatNightMode(currentPrefs.appTheme)
        if (reopenDashboardAfterRecreate) {
            reopenDashboardAfterRecreate = false
            dashboardOpen = true
            dashboardHiddenAuto = true
        }

        rootLayout = object : FrameLayout(this) {
            override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                    currentSessionState == "STREAMING" &&
                    !dashboardOpen &&
                    !currentPrefs.showAndroidMouseCursor
                ) {
                    return PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
                }
                return super.onResolvePointerIcon(event, pointerIndex)
            }
        }.apply {
            setBackgroundColor(if (UiTheme.isLight) UiTheme.screenBg else BG_COLOR)
            isFocusable = false
            isFocusableInTouchMode = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                    updateNativeSurfaceLayout()
                    val (pw, ph) = getPhysicalDisplaySize()
                    if (::dashboardView.isInitialized) {
                        dashboardView.updatePhysicalScreenSize(pw, ph)
                    }
                }
            }
        }

        idleWaitingContainer = buildIdleWaitingContainer()
        rootLayout.addView(
            idleWaitingContainer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        nativeSurfaceView = SurfaceView(this).apply {
            visibility = View.GONE
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    val w = boundService?.currentVideoWidth() ?: boundService?.currentEdidWidth() ?: 2000
                    val h = boundService?.currentVideoHeight() ?: boundService?.currentEdidHeight() ?: 1200
                    updateNativeSurfaceLayout()
                    if (lastAttachedSurface !== holder.surface) {
                        lastAttachedSurface = holder.surface
                        boundService?.attachNativeSurface(holder.surface, w, h)
                    }
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    lastAttachedSurface = null
                    boundService?.attachNativeSurface(null, 0, 0)
                }
            })
        }
        rootLayout.addView(
            nativeSurfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
        )

        blackScreenOverlay = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
            isClickable = false
            isFocusable = false
        }
        rootLayout.addView(
            blackScreenOverlay,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        miracastInputView = buildMiracastInputView()
        rootLayout.addView(
            miracastInputView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        blackScreenExitPill = makeHudPillButton(
            label = AppStrings.tr(
                "Drawing Pad Active \u2022 Tap Here to Show Screen",
                "Mesa Digitalizadora Ativa \u2022 Toque para Exibir a Tela"
            ),
            bgColor = Color.argb(115, 20, 22, 28),
            strokeColor = Color.argb(65, 255, 255, 255),
            textColor = Color.argb(180, 226, 232, 240)
        ) {
            setBlackScreenDrawingPad(false)
        }.apply {
            visibility = View.GONE
            textSize = 11.5f
        }
        rootLayout.addView(
            blackScreenExitPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(18) }
        )

        brightnessPanel = buildBrightnessPanel()
        rootLayout.addView(
            brightnessPanel,
            FrameLayout.LayoutParams(
                dp(300),
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        volumeOsdPill = TextView(this).apply {
            visibility = View.GONE
            setTextColor(UiTheme.onSurface)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                setColor(UiTheme.overlayBg)
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), UiTheme.primary)
            }
            elevation = dp(6).toFloat()
        }
        rootLayout.addView(
            volumeOsdPill,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(24) }
        )

        imeBridgeInput = ImeBridgeEditText(this).apply {
            visibility = View.INVISIBLE
            alpha = 0f
        }
        rootLayout.addView(imeBridgeInput, FrameLayout.LayoutParams(dp(1), dp(1), Gravity.BOTTOM or Gravity.START))

        shortcutDock = buildShortcutDock()
        rootLayout.addView(
            shortcutDock,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(14)
                marginStart = dp(12)
                marginEnd = dp(12)
            }
        )

        dashboardView = buildDashboardView()
        dashboardView.setDefaultDeviceName(prefsStore.getDefaultDeviceName())
        val (physW, physH) = getPhysicalDisplaySize()
        dashboardView.updatePhysicalScreenSize(physW, physH)
        dashboardView.applyPrefs(currentPrefs)
        val pendingRestorePage = restoreDashboardPageAfterRecreate
        val pendingRestoreCat = restoreSettingsCategoryAfterRecreate
        restoreDashboardPageAfterRecreate = null
        restoreSettingsCategoryAfterRecreate = null
        if (pendingRestorePage != null) {
            dashboardView.restoreNavigationState(pendingRestorePage, pendingRestoreCat)
        }
        applyInputPrefs(currentPrefs)
        rootLayout.addView(
            dashboardView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        statsBar = FloatingStatsBar(this, prefsStore)
        rootLayout.addView(
            statsBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            )
        )

        floatingToolbar = buildFloatingToolbar()
        rootLayout.addView(
            floatingToolbar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        applyOverlayPrefs(currentPrefs)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { _, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            floatingToolbar.setInsets(insets.left, insets.top, insets.right, insets.bottom)
            statsBar.setInsets(insets.left, insets.top, insets.right, insets.bottom)
            (shortcutDock.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = maxOf(dp(14), insets.bottom + dp(8))
                shortcutDock.layoutParams = lp
            }
            dashboardView.applySafeInsets(insets.top, insets.bottom, insets.left, insets.right)
            windowInsets
        }

        setContentView(rootLayout)
        syncPermissionStatesToDashboard()
        syncUiLayers()

        val svcIntent = Intent(this, MiracastForegroundService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE)

        requestMissingRuntimePermissions(forcePrompt = true)
    }

    override fun onPause() {
        mainHandler.removeCallbacks(oledGuardRunnable)
        restoreOledBrightnessIfDimmed()
        unregisterBatteryReceiver()
        closeSoftIme()
        if (::miracastInputView.isInitialized) {
            miracastInputView.setMouseCapture(false)
            miracastInputView.resetAllLocalInputState(notifyRelease = true)
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        noteUserInteraction()
        registerBatteryReceiver()
        syncPermissionStatesToDashboard()
        mainHandler.removeCallbacks(oledGuardRunnable)
        mainHandler.postDelayed(oledGuardRunnable, 15_000L)
        if (autoStoppedOnBackground) {
            autoStoppedOnBackground = false
            val svcIntent = Intent(this, MiracastForegroundService::class.java)
            ContextCompat.startForegroundService(this, svcIntent)
            if (!isBound) {
                bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE)
            }
            tryAutoStartSinkIfReady()
        } else if (hasWifiDiscoveryPermission()) {
            tryAutoStartSinkIfReady()
        }
        if (::miracastInputView.isInitialized) {
            syncUiLayers()
        }
        boundService?.refreshStateAsync(verifyHealth = true)
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            val svc = boundService
            if (svc != null && !svc.isSessionConnectedOrStreaming()) {
                val msg = if (isFinishing) "App closed while not connected" else "App backgrounded while not connected"
                autoStoppedOnBackground = svc.stopServerIfIdle(msg)
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(oledGuardRunnable)
        mainHandler.removeCallbacks(hideVolumeOsdRunnable)
        boundService?.uiHostCallbacks = null
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onDestroy()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::prefsStore.isInitialized && currentPrefs.appTheme == UiTheme.THEME_SYSTEM) {
            if (UiTheme.applyTheme(UiTheme.THEME_SYSTEM, this)) {
                recreatePreservingDashboard(forceOpen = false)
            }
        }
    }

    private fun recreatePreservingDashboard(forceOpen: Boolean) {
        reopenDashboardAfterRecreate = forceOpen || dashboardOpen
        if (::dashboardView.isInitialized) {
            val (p, c) = dashboardView.getNavigationState()
            restoreDashboardPageAfterRecreate = p
            restoreSettingsCategoryAfterRecreate = c
        }
        recreate()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            if (isFullscreen) {
                setImmersiveMode(true)
            }
            if (currentSessionState == "STREAMING" && !dashboardOpen && !imeOpen && ::miracastInputView.isInitialized) {
                if (!miracastInputView.hasFocus()) {
                    miracastInputView.requestFocus()
                }
                miracastInputView.post {
                    if (currentSessionState == "STREAMING" && !dashboardOpen && !imeOpen) {
                        miracastInputView.maybeAutoCaptureMouse(force = true)
                    }
                }
            }
        }
    }

    override fun onPointerCaptureChanged(hasCapture: Boolean) {
        super.onPointerCaptureChanged(hasCapture)
        val hasInputFocus = ::miracastInputView.isInitialized && miracastInputView.hasFocus()
        boundService?.appendUiLog(
            "INFO",
            "Activity onPointerCaptureChanged(hasCapture=$hasCapture), inputFocus=$hasInputFocus"
        )
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            noteUserInteraction()
        }
        val svc = boundService
        if (svc != null &&
            currentSessionState == "STREAMING" &&
            !dashboardOpen &&
            !dockOpen &&
            ::floatingToolbar.isInitialized &&
            !floatingToolbar.isExpanded() &&
            ::miracastInputView.isInitialized &&
            !miracastInputView.hasMouseCapture()
        ) {
            val relMouse = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                ev.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
            val isMouseTouch = ev.isFromSource(InputDevice.SOURCE_MOUSE) ||
                relMouse ||
                ev.isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
                (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
            if (isMouseTouch && miracastInputView.handleActivityMouseTouchEvent(ev)) {
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        noteUserInteraction()
        if (event.keyCode == KeyEvent.KEYCODE_M &&
            event.isCtrlPressed &&
            event.isAltPressed &&
            event.isShiftPressed
        ) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 && ::miracastInputView.isInitialized) {
                toggleNativeMouseCapture()
            }
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return true
        }
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (imeOpen) {
                if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                    closeSoftIme()
                }
                return true
            }
            if (!dashboardOpen && dockOpen) {
                if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                    dockOpen = false
                    syncUiLayers()
                }
                return true
            }
            if (dashboardOpen) {
                if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                    dashboardOpen = false
                    syncUiLayers()
                }
                return true
            }
            if (currentSessionState == "STREAMING") {
                if (event.action == KeyEvent.ACTION_UP && event.repeatCount == 0) {
                    dashboardOpen = true
                    syncUiLayers()
                }
                return true
            }
        }

        val svc = boundService
        if (svc != null && currentSessionState == "STREAMING" && !dashboardOpen) {
            if (currentPrefs.overrideVolumeButtons &&
                (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)
            ) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    val isUp = (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP)
                    sendConsumerShortcut(if (isUp) 0x00E9 else 0x00EA)
                    showVolumeOsd(if (isUp) AppStrings.tr("PC Volume +", "Volume PC +") else AppStrings.tr("PC Volume \u2212", "Volume PC \u2212"))
                }
                return true
            }
            val dev = event.device
            val isPhysicalOrNull = (dev == null || !dev.isVirtual)
            if (isPhysicalOrNull) {
                if (dispatchHidOrConsumerKey(svc, event)) return true
            } else if (imeOpen && imeBridgeInput.hasFocus()) {
                if (dispatchHidOrConsumerKey(svc, event)) return true
                if (super.dispatchKeyEvent(event)) return true
            } else {
                if (dispatchHidOrConsumerKey(svc, event)) return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        noteUserInteraction()
        val svc = boundService
        if (svc != null && currentSessionState == "STREAMING" && !dashboardOpen && ::miracastInputView.isInitialized) {
            val src = ev.source
            val isJoystickOrGamepad = (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                (src and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
            if (isJoystickOrGamepad && miracastInputView.handleJoystickMotionEvent(ev)) {
                return true
            }
            val uiMenusClosed = !dockOpen && (!::floatingToolbar.isInitialized || !floatingToolbar.isExpanded())
            val relMouse = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                (src and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE
            val isMouseOrTouchpad = (src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                relMouse ||
                (src and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD ||
                (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
            if (uiMenusClosed && isMouseOrTouchpad && miracastInputView.handleActivityMouseMotionEvent(ev)) {
                return true
            }
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun dispatchHidOrConsumerKey(svc: MiracastForegroundService, event: KeyEvent): Boolean {
        // Ignore Samsung One UI internal vendor IME/Sip keycode 1102
        if (event.keyCode == 1102) return false
        val dev = event.device
        val src = event.source
        val isGamepadKey = KeyEvent.isGamepadButton(event.keyCode) ||
            (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            ((src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK &&
                event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_CENTER)
        if (isGamepadKey && currentPrefs.controllerMode != "off") {
            if (event.action == KeyEvent.ACTION_DOWN || event.action == KeyEvent.ACTION_UP) {
                val mapped = HidKeyMapper.mapGamepadKeyCode(event.keyCode)
                if (mapped != null) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) return true
                    svc.dispatchGamepadButton(
                        buttonBit = mapped.first,
                        emulatedHidUsage = mapped.second,
                        pressed = (event.action == KeyEvent.ACTION_DOWN)
                    )
                    return true
                }
            }
        }

        val isExternalOrAlphaKbd = (dev != null) && (
            dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC ||
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && dev.isExternal)
            )
        if (isExternalOrAlphaKbd && svc.isUibcHidcRemoteControl()) {
            val consumerUsage = HidKeyMapper.mapKeyCodeToConsumerUsage(event.keyCode)
            if (consumerUsage != 0) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    svc.dispatchConsumerKeyInput(consumerUsage)
                }
                return true
            }
        }

        if (event.action == KeyEvent.ACTION_MULTIPLE) {
            if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
                val chars = event.characters
                if (!chars.isNullOrEmpty()) {
                    maybeAutoEnableUibcInput(svc, "Physical keyboard key")
                    logImeDiagLimited(svc, "KeyEvent.ACTION_MULTIPLE chars len=${chars.length}")
                    for (ch in chars) {
                        val pair = HidKeyMapper.mapCharToHidKey(ch)
                        if (pair != null) {
                            scheduleSyntheticTap(svc, pair.first, pair.second, ch.code)
                        } else {
                            scheduleSyntheticTap(svc, 0, 0, ch.code)
                        }
                    }
                    return true
                }
            }
            val mapped = HidKeyMapper.mapKeyCodeToHidUsage(event.keyCode).let {
                if (it != 0) it else HidKeyMapper.scanCodeToHidUsage(event.scanCode)
            }
            if (mapped != 0) {
                maybeAutoEnableUibcInput(svc, "Physical keyboard key")
                val mods = HidKeyMapper.modifierMaskFromMetaState(event.metaState)
                val count = event.repeatCount.coerceIn(1, 10)
                repeat(count) {
                    scheduleSyntheticTap(svc, mods, mapped, 0)
                }
                return true
            }
            return false
        }

        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) {
            return false
        }

        val isDown = (event.action == KeyEvent.ACTION_DOWN)
        if (isDown && event.repeatCount > 0) {
            return true
        }

        var hidUsage = HidKeyMapper.mapKeyCodeToHidUsage(event.keyCode)
        if (hidUsage == 0 && event.scanCode > 0 && (dev == null || !dev.isVirtual)) {
            hidUsage = HidKeyMapper.scanCodeToHidUsage(event.scanCode)
        }

        var charMods = 0
        val genericCode = HidKeyMapper.genericAsciiFromKeyEvent(event.keyCode, event.unicodeChar)
        if (hidUsage == 0) {
            val uni = event.unicodeChar and 0x7FFFFFFF
            if (uni in 1..127) {
                HidKeyMapper.mapCharToHidKey(uni.toChar())?.let { (m, u) ->
                    charMods = m
                    hidUsage = u
                }
            }
        }

        if (hidUsage != 0 || genericCode != 0) {
            val mods = HidKeyMapper.modifierMaskFromMetaState(event.metaState) or charMods
            if (!loggedFirstBtKeyDiagnostic && (dev == null || !dev.isVirtual)) {
                loggedFirstBtKeyDiagnostic = true
                svc.appendUiLog(
                    "INFO",
                    "Physical keyboard active ('${dev?.name ?: "unknown"}', code=${event.keyCode}, scan=${event.scanCode} -> hid=0x${hidUsage.toString(16)})"
                )
            }
            if (isDown) {
                maybeAutoEnableUibcInput(svc, "Physical keyboard key")
            }
            svc.dispatchKeyboardInput(mods, hidUsage, isDown, genericCode)
            return true
        }

        if (isDown && loggedUnmappedKeyCount < 6 && (dev == null || !dev.isVirtual)) {
            loggedUnmappedKeyCount++
            svc.appendUiLog(
                "DEBUG",
                "Unmapped physical key: code=${event.keyCode} scan=${event.scanCode} uni=0x${event.unicodeChar.toString(16)} dev='${dev?.name ?: "?"}'"
            )
        }
        return false
    }

    private fun applyStateSnapshotToUi(snapshot: MiracastForegroundService.UiStateSnapshot) {
        currentFps = snapshot.nativeFps
        currentBitrateMbps = snapshot.liveBitrateMbps
        currentPacketLossPercent = snapshot.livePacketLossPercent
        currentCodecLabel = snapshot.activeDecoderCodec
        currentUibcInputAllowed = snapshot.uibcInputAllowed
        if (snapshot.negotiatedStreamProfile.isNotBlank()) {
            currentStreamProfile = snapshot.negotiatedStreamProfile
        }
        syncPermissionStatesToDashboard()
        if (snapshot.videoWidth > 16 && snapshot.videoHeight > 16) {
            val dimChanged = (snapshot.videoWidth != currentVideoWidth || snapshot.videoHeight != currentVideoHeight)
            currentVideoWidth = snapshot.videoWidth
            currentVideoHeight = snapshot.videoHeight
            miracastInputView.setVideoSize(currentVideoWidth, currentVideoHeight)
            if (dimChanged) updateNativeSurfaceLayout()
        } else {
            miracastInputView.setVideoSize(snapshot.edidWidth, snapshot.edidHeight)
        }
        handleSessionStateTransition(snapshot.sessionState)
        updateSoundButtonUi(snapshot.audioEnabled)
        if (!dashboardOpen && currentSessionState != "STREAMING" && currentSessionState != "CONNECTING") {
            updateIdleWaitingCard(snapshot)
        }
        dashboardView.renderState(snapshot)
        if (currentPrefs.statsBarEnabled || statsBar.visibility == View.VISIBLE) {
            updateNativeHudStatus()
        }
        syncUiLayers()
    }

    private fun buildIdleWaitingContainer(): LinearLayout {
        val cardBg = GradientDrawable().apply {
            setColor(if (UiTheme.isLight) UiTheme.surface else Color.argb(210, 15, 21, 32))
            cornerRadius = dp(24).toFloat()
            setStroke(dp(1), UiTheme.outlineSoft)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = cardBg
            setPadding(dp(28), dp(22), dp(28), dp(22))
            isClickable = true
            setOnClickListener {
                noteUserInteraction()
                if (imeOpen) closeSoftIme()
            }

            idleTitleText = TextView(this@MainActivity).apply {
                text = AppStrings.tr("Ready for Windows Win + K", "Pronto para Windows Win + K")
                setTextColor(UiTheme.onSurface)
                textSize = 20f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
            }
            addView(idleTitleText)

            idleSubtitleText = TextView(this@MainActivity).apply {
                val dName = prefsStore.getDefaultDeviceName()
                text = AppStrings.tr(
                    "Press Win + K on your Windows 11 PC and select \"$dName\"",
                    "Pressione Win + K no PC Windows 11 e selecione \"$dName\""
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 14f
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(4))
            }
            addView(idleSubtitleText)

            idleMetaText = TextView(this@MainActivity).apply {
                val (initPw, initPh) = getPhysicalDisplaySize()
                val (initW, initH) = currentPrefs.resolveTargetResolution(initPw, initPh)
                text = AppStrings.tr(
                    "Native EDID ${initW}×${initH} • VFR 24–120 Hz (60/90/120 Hz) • Hardware Codec2",
                    "EDID Nativo ${initW}×${initH} • VFR 24–120 Hz (60/90/120 Hz) • Codec2 Hardware"
                )
                setTextColor(UiTheme.onSurfaceDim)
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(14))
            }
            addView(idleMetaText)

            idleWarningBox = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                visibility = View.GONE
                background = GradientDrawable().apply {
                    setColor(UiTheme.warnContainer)
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), UiTheme.warn)
                }
                setPadding(dp(14), dp(10), dp(14), dp(10))

                idleWarningText = TextView(this@MainActivity).apply {
                    setTextColor(UiTheme.warn)
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, dp(8))
                }
                addView(idleWarningText)

                val warnBtnRow = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                }
                val devOptsBtn = makeHudPillButton(
                    label = AppStrings.tr("Developer Options", "Opções do Desenvolvedor"),
                    bgColor = UiTheme.warn,
                    strokeColor = UiTheme.warn,
                    textColor = if (UiTheme.isLight) Color.WHITE else Color.parseColor("#1E1B16")
                ) {
                    noteUserInteraction()
                    boundService?.openDeveloperOptions()
                }.apply {
                    textSize = 12.5f
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                }
                val reconnectBtn = makeHudPillButton(
                    label = AppStrings.tr("Reconnect Helper", "Reconectar Auxiliar"),
                    bgColor = UiTheme.surfaceHigh,
                    strokeColor = UiTheme.outline,
                    textColor = UiTheme.onSurface
                ) {
                    noteUserInteraction()
                    boundService?.triggerEmbeddedAdbStart()
                }.apply {
                    textSize = 12.5f
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                }
                warnBtnRow.addView(devOptsBtn)
                warnBtnRow.addView(reconnectBtn, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) })
                addView(warnBtnRow)
            }
            addView(idleWarningBox, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) })

            val btnRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            val openSettingsBtn = makeHudPillButton(
                label = AppStrings.tr("Open Settings", "Abrir Configurações"),
                bgColor = UiTheme.surfaceHigh,
                strokeColor = UiTheme.outline,
                textColor = UiTheme.onSurface
            ) {
                noteUserInteraction()
                dashboardOpen = true
                closeSoftIme()
                syncUiLayers()
            }.apply {
                textSize = 13f
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            val refreshBtn = makeHudPillButton(
                label = AppStrings.tr("Restart Receiver", "Reiniciar Receptor"),
                bgColor = UiTheme.surfaceHigh,
                strokeColor = UiTheme.outline,
                textColor = UiTheme.onSurface
            ) {
                noteUserInteraction()
                val (pw, ph) = getPhysicalDisplaySize()
                val (targetW, targetH) = currentPrefs.resolveTargetResolution(pw, ph)
                val targetHz = currentPrefs.resolveTargetRefreshHz()
                boundService?.startMiracastSink(
                    deviceName = currentPrefs.deviceName,
                    width = targetW,
                    height = targetH,
                    refreshHz = targetHz,
                    streamPreset = currentPrefs.streamPreset,
                    lowLatencyBaseline = currentPrefs.lowLatencyBaseline,
                    videoCodecProfile = currentPrefs.videoCodecProfile,
                    framePacingMode = currentPrefs.framePacingMode,
                    audioLatencyMode = currentPrefs.audioLatencyMode,
                    kbdMouseMode = currentPrefs.kbdMouseMode,
                    controllerMode = currentPrefs.controllerMode,
                    audioCodecPref = currentPrefs.audioCodecPref,
                    p2pBand = currentPrefs.p2pBand,
                    createGroup = currentPrefs.createGroup,
                    enableMice = currentPrefs.enableMice,
                    preferBuiltInMdns = currentPrefs.preferBuiltInMdns,
                    customPrefs = currentPrefs
                )
            }.apply {
                textSize = 13f
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            btnRow.addView(openSettingsBtn)
            btnRow.addView(refreshBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(10) })
            addView(btnRow)

            idleLastPcBtn = makeHudPillButton(
                label = AppStrings.tr("Reconnect Last PC", "Reconectar Último PC"),
                bgColor = UiTheme.primaryContainer,
                strokeColor = UiTheme.primary,
                textColor = UiTheme.onPrimaryContainer
            ) {
                noteUserInteraction()
                if (currentPrefs.lastPcIp.isNotBlank()) {
                    boundService?.connectDirect(currentPrefs.lastPcIp, currentPrefs.lastPcPort)
                }
            }.apply {
                visibility = View.GONE
                textSize = 12.5f
                setPadding(dp(16), dp(8), dp(16), dp(8))
            }
            addView(idleLastPcBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) })
        }
    }

    private fun updateIdleWaitingCard(snapshot: MiracastForegroundService.UiStateSnapshot) {
        if (!::idleTitleText.isInitialized) return
        val devName = currentPrefs.deviceName.ifBlank {
            snapshot.configuredDeviceName.ifBlank { prefsStore.getDefaultDeviceName() }
        }
        val wfdBeaconActive = snapshot.strategy == "SHELL_SET_WFD_INFO" ||
            snapshot.strategy == "ROOT_SET_WFD_INFO" ||
            snapshot.strategy == "DIRECT_SET_WFD_INFO" ||
            snapshot.strategy == "SHELL_VENDOR_ELEMENTS_WFD_IE" ||
            (snapshot.strategy == "UNSUPPORTED_STOCK_WFD_BEACON" && snapshot.shellDaemonConnected && snapshot.sinkActive)
        val (pw, ph) = getPhysicalDisplaySize()

        when {
            snapshot.sessionState == "CONNECTING" -> {
                idleTitleText.text = AppStrings.tr("Connecting to Windows PC...", "Conectando ao PC Windows...")
                idleSubtitleText.text = AppStrings.tr(
                    "Negotiating RTSP video & UIBC input channels for \"$devName\"",
                    "Negociando canais de vídeo RTSP e entrada UIBC para \"$devName\""
                )
            }
            wfdBeaconActive -> {
                idleTitleText.text = AppStrings.tr("Ready for Windows Win + K", "Pronto para Windows Win + K")
                idleSubtitleText.text = AppStrings.tr(
                    "Press Win + K on your PC and choose \"$devName\" (check \"Allow input\")",
                    "Pressione Win + K no PC e escolha \"$devName\" (marque \"Permitir entrada\")"
                )
            }
            snapshot.sinkActive -> {
                idleTitleText.text = AppStrings.tr("Advertising \"$devName\"", "Anunciando \"$devName\"")
                idleSubtitleText.text = if (snapshot.localLanIp.isNotBlank()) {
                    AppStrings.tr(
                        "LAN IP ${snapshot.localLanIp} • Press Win + K on Windows or open Settings for pairing",
                        "IP LAN ${snapshot.localLanIp} • Pressione Win + K no Windows ou abra Config. para parear"
                    )
                } else {
                    AppStrings.tr(
                        "Waiting for Wi-Fi Direct / LAN discovery • Open Settings if Win + K needs setup",
                        "Aguardando descoberta Wi-Fi Direct / LAN • Abra Configurações se precisar parear"
                    )
                }
            }
            else -> {
                idleTitleText.text = AppStrings.tr("Miracast Receiver Idle", "Receptor Miracast Inativo")
                idleSubtitleText.text = AppStrings.tr(
                    "Tap \"Restart Receiver\" or \"Open Settings\" to begin",
                    "Toque em \"Reiniciar Receptor\" ou \"Abrir Configurações\" para iniciar"
                )
            }
        }
        val (targetW, targetH) = currentPrefs.resolveTargetResolution(pw, ph)
        val targetHz = currentPrefs.resolveTargetRefreshHz()
        val vrrTag = if (currentPrefs.vrrEnabled) "VRR 24–120 Hz" else "$targetHz Hz"
        idleMetaText.text =
            "EDID ${targetW}×${targetH} $vrrTag • ${formatPresetShortLabel(currentPrefs.streamPreset)} • ${formatCodecShortLabel(currentPrefs)}"
        if (::idleWarningBox.isInitialized) {
            val warnMsg = snapshot.sleepRecoveryWarning
            val showWarn = warnMsg.isNotBlank() &&
                snapshot.sessionState != "STREAMING" &&
                snapshot.sessionState != "CONNECTING"
            idleWarningBox.visibility = if (showWarn) View.VISIBLE else View.GONE
            if (showWarn) {
                idleWarningText.text = warnMsg
            }
        }
        if (::idleLastPcBtn.isInitialized) {
            val canReconnect = currentPrefs.rememberLastPc &&
                currentPrefs.lastPcIp.isNotBlank() &&
                snapshot.sessionState != "STREAMING" &&
                snapshot.sessionState != "CONNECTING"
            idleLastPcBtn.visibility = if (canReconnect) View.VISIBLE else View.GONE
            if (canReconnect) {
                val label = currentPrefs.lastPcName.ifBlank { currentPrefs.lastPcIp }
                idleLastPcBtn.text = AppStrings.tr("Reconnect LAN ($label)", "Reconectar LAN ($label)")
            }
        }
    }

    private fun handleSessionStateTransition(newState: String) {
        val old = prevSessionState
        currentSessionState = newState
        if (newState == "STREAMING") {
            noteUserInteraction()
            if (old != "STREAMING") {
                if (!isFullscreen) {
                    isFullscreen = true
                    setImmersiveMode(true)
                }
                if (::floatingToolbar.isInitialized) {
                    floatingToolbar.flashReveal()
                }
            }
            if (!dashboardHiddenAuto) {
                dashboardHiddenAuto = true
                dashboardOpen = false
            }
        } else {
            if (old == "STREAMING") {
                if (isFullscreen) {
                    isFullscreen = false
                    setImmersiveMode(false)
                }
                dashboardHiddenAuto = false
                // Return to the clean Ready for Discovery waiting screen when disconnecting
                dashboardOpen = false
                dockOpen = false
                brightnessPanelOpen = false
                setBlackScreenDrawingPad(false)
                currentVideoWidth = 0
                currentVideoHeight = 0
                currentBitrateMbps = 0.0
                currentPacketLossPercent = 0.0
                currentUibcInputAllowed = false
                loggedFirstBtKeyDiagnostic = false
                loggedUnmappedKeyCount = 0
                closeSoftIme()
            } else if (newState == "IDLE") {
                if (isFullscreen) {
                    isFullscreen = false
                    setImmersiveMode(false)
                }
                dashboardHiddenAuto = false
                brightnessPanelOpen = false
                setBlackScreenDrawingPad(false)
                currentVideoWidth = 0
                currentVideoHeight = 0
                currentBitrateMbps = 0.0
                currentPacketLossPercent = 0.0
            }
        }
        prevSessionState = newState
    }

    private fun syncUiLayers() {
        if (!::miracastInputView.isInitialized || !::floatingToolbar.isInitialized) return

        val showVideoSurface = (currentSessionState == "CONNECTING" || currentSessionState == "STREAMING")
        if (showVideoSurface) {
            if (nativeSurfaceView.visibility != View.VISIBLE) {
                nativeSurfaceView.visibility = View.VISIBLE
                updateNativeSurfaceLayout()
                val s = nativeSurfaceView.holder.surface
                if (s != null && s.isValid && lastAttachedSurface !== s) {
                    val w = boundService?.currentVideoWidth() ?: boundService?.currentEdidWidth() ?: 2000
                    val h = boundService?.currentVideoHeight() ?: boundService?.currentEdidHeight() ?: 1200
                    lastAttachedSurface = s
                    boundService?.attachNativeSurface(s, w, h)
                }
            }
        } else if (nativeSurfaceView.visibility != View.GONE) {
            lastAttachedSurface = null
            boundService?.attachNativeSurface(null, 0, 0)
            nativeSurfaceView.visibility = View.GONE
        }

        val inputActive = (currentSessionState == "STREAMING" && !dashboardOpen)
        val dashWasVisible = (dashboardView.visibility == View.VISIBLE)
        dashboardView.visibility = if (dashboardOpen) View.VISIBLE else View.GONE
        if (dashWasVisible != dashboardOpen) {
            dashboardView.onDashboardVisibilityChanged(dashboardOpen)
        }
        if (dockOpen && currentSessionState == "STREAMING" && !dashboardOpen) {
            shortcutDock.visibility = View.VISIBLE
        } else {
            dockMoreExpanded = false
            if (::shortcutMoreCard.isInitialized) shortcutMoreCard.visibility = View.GONE
            shortcutDock.visibility = View.GONE
        }
        idleWaitingContainer.visibility = if (!dashboardOpen && !showVideoSurface) View.VISIBLE else View.GONE

        if (inputActive) {
            if (miracastInputView.visibility != View.VISIBLE) {
                miracastInputView.visibility = View.VISIBLE
            }
            miracastInputView.streamInteractive = true
            if (!imeOpen && !miracastInputView.hasFocus()) {
                miracastInputView.requestFocus()
            }
        } else {
            if (miracastInputView.hasMouseCapture()) {
                miracastInputView.setMouseCapture(false)
            }
            if (miracastInputView.visibility == View.VISIBLE) {
                miracastInputView.resetAllLocalInputState(notifyRelease = true)
            }
            miracastInputView.streamInteractive = false
            miracastInputView.visibility = View.GONE
        }

        val isStreaming = (currentSessionState == "STREAMING")
        if (::blackScreenOverlay.isInitialized) {
            val showBlack = blackScreenDrawingPadActive && isStreaming && !dashboardOpen
            blackScreenOverlay.visibility = if (showBlack) View.VISIBLE else View.GONE
            if (::blackScreenExitPill.isInitialized) {
                blackScreenExitPill.visibility = if (showBlack && !dockOpen) View.VISIBLE else View.GONE
            }
        }
        if (::brightnessPanel.isInitialized) {
            brightnessPanel.visibility = if (brightnessPanelOpen && currentPrefs.enableBrightnessTools && !dashboardOpen) {
                View.VISIBLE
            } else {
                View.GONE
            }
        }
        floatingToolbar.setActionVisible("ime", !dashboardOpen)
        floatingToolbar.setActionVisible("keys", isStreaming && !dashboardOpen)
        floatingToolbar.setActionVisible("brightness", currentPrefs.enableBrightnessTools && !dashboardOpen)
        floatingToolbar.setActionActive("brightness", brightnessPanelOpen || blackScreenDrawingPadActive)
        floatingToolbar.setActionActive("ime", imeOpen)
        floatingToolbar.setActionDescription(
            "ime",
            if (imeOpen) {
                AppStrings.tr("Close Virtual Keyboard", "Fechar Teclado Virtual")
            } else {
                AppStrings.tr("Open Virtual Keyboard (Tap outside to close)", "Abrir Teclado Virtual (Toque fora para fechar)")
            }
        )
        floatingToolbar.setActionIcon("menu", if (dashboardOpen) IconType.CLOSE else IconType.TUNE)
        floatingToolbar.setActionDescription(
            "menu",
            if (dashboardOpen) {
                AppStrings.tr("Close Settings", "Fechar Configurações")
            } else {
                AppStrings.tr("Open Settings", "Abrir Configurações")
            }
        )
        floatingToolbar.setActionActive("keys", dockOpen && !dashboardOpen)
        floatingToolbar.setActionDescription(
            "keys",
            if (dockOpen && !dashboardOpen) {
                AppStrings.tr("Hide PC Shortcuts & Tools", "Ocultar Atalhos e Ferramentas")
            } else {
                AppStrings.tr("PC Shortcuts & Tools", "Atalhos e Ferramentas do PC")
            }
        )
        floatingToolbar.setActionIcon("full", if (isFullscreen) IconType.FULLSCREEN_EXIT else IconType.FULLSCREEN)
        floatingToolbar.setActionActive("full", isFullscreen)
        floatingToolbar.setActionDescription(
            "full",
            if (isFullscreen) {
                AppStrings.tr("Exit Fullscreen", "Sair da Tela Cheia")
            } else {
                AppStrings.tr("Enter Fullscreen", "Entrar em Tela Cheia")
            }
        )
        floatingToolbar.setForceVisible(dashboardOpen || !isStreaming)
        floatingToolbar.ignoreMouseHover = (isStreaming && !dashboardOpen && !floatingToolbar.isExpanded())
        updateRootPointerIcon()
        updateNativeHudStatus()
        syncSystemBarAppearance()
    }

    private fun buildDashboardView(): NativeDashboardView {
        return NativeDashboardView(this).apply {
            callbacks = object : NativeDashboardView.Callbacks {
                override fun onPrefsChanged(prefs: SinkPreferences.Snapshot, applyInputNow: Boolean) {
                    val prev = currentPrefs
                    val synced = if (prev.persistSoundEnabled != prefs.persistSoundEnabled) {
                        prefs.copy(
                            savedAudioEnabled = if (prefs.persistSoundEnabled) {
                                boundService?.isAudioEnabled() == true
                            } else {
                                false
                            }
                        )
                    } else {
                        prefs
                    }
                    currentPrefs = synced
                    prefsStore.save(synced)
                    if (applyInputNow) {
                        applyInputPrefs(synced)
                    }
                    applyOverlayPrefs(synced)
                    updateNativeSurfaceLayout()
                    val (pw, ph) = getPhysicalDisplaySize()
                    boundService?.applyLiveStreamTuning(synced, pw, ph, isPortrait = !isLandscapeLocked)
                    boundService?.getCurrentUiState(refreshBridge = false)?.let { updateIdleWaitingCard(it) }
                    logPrefsDiff(prev, synced)
                }

                override fun onStartSink(prefs: SinkPreferences.Snapshot) {
                    currentPrefs = prefs
                    prefsStore.save(prefs)
                    applyInputPrefs(prefs)
                    applyOverlayPrefs(prefs)
                    val (pw, ph) = getPhysicalDisplaySize()
                    val (targetW, targetH) = prefs.resolveTargetResolution(pw, ph, isPortrait = !isLandscapeLocked)
                    val targetHz = prefs.resolveTargetRefreshHz()
                    boundService?.appendUiLog(
                        "INFO",
                        "Starting receiver from UI: name='${prefs.deviceName}', EDID=${targetW}x${targetH}@${targetHz}Hz(vrr=${prefs.vrrEnabled}), preset=${prefs.streamPreset}, lossRecovery=${prefs.packetLossRecoveryMode}, codec=${prefs.customCodecMask}"
                    )
                    boundService?.startMiracastSink(
                        deviceName = prefs.deviceName,
                        width = targetW,
                        height = targetH,
                        refreshHz = targetHz,
                        streamPreset = prefs.streamPreset,
                        lowLatencyBaseline = prefs.lowLatencyBaseline,
                        videoCodecProfile = prefs.videoCodecProfile,
                        framePacingMode = prefs.framePacingMode,
                        audioLatencyMode = prefs.audioLatencyMode,
                        kbdMouseMode = prefs.kbdMouseMode,
                        controllerMode = prefs.controllerMode,
                        audioCodecPref = prefs.audioCodecPref,
                        p2pBand = prefs.p2pBand,
                        createGroup = prefs.createGroup,
                        enableMice = prefs.enableMice,
                        preferBuiltInMdns = prefs.preferBuiltInMdns,
                        customPrefs = prefs
                    )
                }

                override fun onRestartSink(prefs: SinkPreferences.Snapshot) {
                    currentPrefs = prefs
                    prefsStore.save(prefs)
                    applyInputPrefs(prefs)
                    applyOverlayPrefs(prefs)
                    val (pw, ph) = getPhysicalDisplaySize()
                    val (targetW, targetH) = prefs.resolveTargetResolution(pw, ph, isPortrait = !isLandscapeLocked)
                    val targetHz = prefs.resolveTargetRefreshHz()
                    boundService?.appendUiLog(
                        "INFO",
                        "Restarting receiver from UI (disconnect -> stop -> start): name='${prefs.deviceName}', EDID=${targetW}x${targetH}@${targetHz}Hz(vrr=${prefs.vrrEnabled}), preset=${prefs.streamPreset}"
                    )
                    boundService?.restartMiracastSink(
                        deviceName = prefs.deviceName,
                        width = targetW,
                        height = targetH,
                        refreshHz = targetHz,
                        streamPreset = prefs.streamPreset,
                        lowLatencyBaseline = prefs.lowLatencyBaseline,
                        videoCodecProfile = prefs.videoCodecProfile,
                        framePacingMode = prefs.framePacingMode,
                        audioLatencyMode = prefs.audioLatencyMode,
                        kbdMouseMode = prefs.kbdMouseMode,
                        controllerMode = prefs.controllerMode,
                        audioCodecPref = prefs.audioCodecPref,
                        p2pBand = prefs.p2pBand,
                        createGroup = prefs.createGroup,
                        enableMice = prefs.enableMice,
                        preferBuiltInMdns = prefs.preferBuiltInMdns,
                        customPrefs = prefs
                    )
                }

                override fun onStopSink() {
                    boundService?.appendUiLog("INFO", "Stopping Miracast receiver from UI")
                    boundService?.stopMiracastSink()
                }

                override fun onRequestFreshDiagnostics() {
                    boundService?.getCurrentUiState(refreshBridge = true)?.let { snap ->
                        dashboardView.renderState(snap)
                    }
                }

                override fun onToggleAudio(enable: Boolean) {
                    currentPrefs = currentPrefs.copy(
                        savedAudioEnabled = if (currentPrefs.persistSoundEnabled) enable else false
                    )
                    boundService?.setAudioEnabled(enable)
                }

                override fun onDisconnectSession() {
                    boundService?.disconnectActiveSession("Disconnected from UI")
                }

                override fun onCloseDashboard() {
                    dashboardOpen = false
                    syncUiLayers()
                }

                override fun onStartHelper() {
                    boundService?.triggerEmbeddedAdbStart()
                }

                override fun onPairWithCode(code: String, port: Int) {
                    boundService?.pairWirelessAdb(code, port)
                }

                override fun onStartPairingNotification() {
                    if (!hasNotificationPermission()) {
                        Toast.makeText(
                            this@MainActivity,
                            AppStrings.tr(
                                "Allow notification permission first so the 6-digit pairing prompt can appear.",
                                "Permita as notificações primeiro para que o aviso de pareamento possa aparecer."
                            ),
                            Toast.LENGTH_LONG
                        ).show()
                        requestNotificationPermissionOrOpenSettings()
                        return
                    }
                    boundService?.startPairingNotification(openSettings = true)
                }

                override fun onOpenDevOptions() {
                    boundService?.openDeveloperOptions()
                }

                override fun onRequestNotificationPermission() {
                    requestNotificationPermissionOrOpenSettings()
                }

                override fun onRequestWifiPermission() {
                    requestWifiPermissionOrOpenSettings()
                }

                override fun onStartViaRoot() {
                    boundService?.startViaRoot()
                }

                override fun onSetMiceMdns(preferBuiltInMdns: Boolean) {
                    boundService?.setMiceMdnsMode(preferBuiltInMdns)
                }

                override fun onConnectDirect(ip: String) {
                    if (ip.isBlank()) {
                        boundService?.appendUiLog("WARN", "Enter the source PC IPv4 address first (not the tablet IP)")
                        Toast.makeText(
                            this@MainActivity,
                            AppStrings.tr("Enter source PC IPv4 first", "Digite primeiro o IPv4 do PC"),
                            Toast.LENGTH_SHORT
                        ).show()
                        return
                    }
                    boundService?.connectDirect(ip)
                }

                override fun onCopyAdbCommand() {
                    boundService?.copyAdbCommandToClipboard()
                }

                override fun onCopyDiagnostics(payload: String) {
                    copyTextToClipboard(payload)
                }

                override fun onClearLogs() {
                    boundService?.clearLogs()
                }

                override fun onResetOverlayPositions() {
                    floatingToolbar.resetPosition()
                    statsBar.resetPosition()
                    boundService?.appendUiLog("INFO", "Reset floating toolbar and stats bar positions")
                    Toast.makeText(
                        this@MainActivity,
                        AppStrings.tr("Floating controls reset", "Controles flutuantes redefinidos"),
                        Toast.LENGTH_SHORT
                    ).show()
                }

                override fun onResendHidDescriptors() {
                    boundService?.resendUibcHidDescriptors()
                    Toast.makeText(
                        this@MainActivity,
                        AppStrings.tr("Re-sent USB HID descriptors to Windows", "Descritores USB HID reenviados ao Windows"),
                        Toast.LENGTH_SHORT
                    ).show()
                }

                override fun onRenegotiateStream(forceFullReconnect: Boolean) {
                    boundService?.renegotiateActiveStream(forceFullReconnect)
                    val msg = if (forceFullReconnect) {
                        AppStrings.tr(
                            "Re-negotiating RTSP M1–M7 session with Windows...",
                            "Renegociando sessão RTSP M1–M7 com o Windows..."
                        )
                    } else {
                        AppStrings.tr(
                            "Sent live PAUSE/SET_PARAMETER/PLAY renegotiation to Windows",
                            "Renegociação ao vivo PAUSE/SET_PARAMETER/PLAY enviada ao Windows"
                        )
                    }
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                }

                override fun onOpenVirtualKeyboard() {
                    dashboardOpen = false
                    if (!imeOpen) {
                        toggleSoftIme()
                    }
                    syncUiLayers()
                }

                override fun onLanguageChanged() {
                    AppStrings.applyLanguage(currentPrefs.appLanguage, this@MainActivity)
                    recreatePreservingDashboard(forceOpen = true)
                }

                override fun onThemeChanged() {
                    UiTheme.applyTheme(currentPrefs.appTheme, this@MainActivity)
                    syncAppCompatNightMode(currentPrefs.appTheme)
                    recreatePreservingDashboard(forceOpen = true)
                }

                override fun onResetAllSettings() {
                    val fresh = prefsStore.resetToDefaults()
                    val langChanged = AppStrings.applyLanguage(fresh.appLanguage, this@MainActivity)
                    val themeChanged = UiTheme.applyTheme(fresh.appTheme, this@MainActivity)
                    syncAppCompatNightMode(fresh.appTheme)
                    currentPrefs = fresh
                    manualBrightnessFrac = -1f
                    setBlackScreenDrawingPad(false)
                    floatingToolbar.resetPosition()
                    statsBar.resetPosition()
                    if (langChanged || themeChanged) {
                        Toast.makeText(
                            this@MainActivity,
                            AppStrings.tr("All settings reset to defaults", "Todas as configurações foram restauradas"),
                            Toast.LENGTH_SHORT
                        ).show()
                        recreatePreservingDashboard(forceOpen = true)
                        return
                    }
                    dashboardView.applyPrefs(fresh)
                    applyInputPrefs(fresh)
                    applyOverlayPrefs(fresh)
                    updateNativeSurfaceLayout()
                    val (pw, ph) = getPhysicalDisplaySize()
                    boundService?.applyLiveStreamTuning(fresh, pw, ph, isPortrait = !isLandscapeLocked)
                    boundService?.getCurrentUiState(refreshBridge = false)?.let { updateIdleWaitingCard(it) }
                    boundService?.appendUiLog("INFO", "All settings reset to factory defaults")
                    Toast.makeText(
                        this@MainActivity,
                        AppStrings.tr("All settings reset to defaults", "Todas as configurações foram restauradas"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun logPrefsDiff(prev: SinkPreferences.Snapshot, next: SinkPreferences.Snapshot) {
        val svc = boundService ?: return
        val changes = mutableListOf<String>()
        if (prev.deviceName != next.deviceName) changes.add("name=${next.deviceName}")
        if (prev.streamPreset != next.streamPreset) changes.add("preset=${next.streamPreset}")
        if (prev.startWithInputEnabled != next.startWithInputEnabled) changes.add("startWithInput=${next.startWithInputEnabled}")
        if (prev.framePacingMode != next.framePacingMode) changes.add("pacing=${next.framePacingMode}")
        if (prev.idrKeepAliveMs != next.idrKeepAliveMs) changes.add("idrMs=${next.idrKeepAliveMs}")
        if (prev.maxAudioQuality != next.maxAudioQuality) changes.add("maxAudio=${next.maxAudioQuality}")
        if (prev.strictSingleOptionMode != next.strictSingleOptionMode) changes.add("strictSingleOption=${next.strictSingleOptionMode}")
        if (prev.resPreset != next.resPreset) changes.add("res=${next.resPreset}")
        if (prev.refreshHzPreset != next.refreshHzPreset) changes.add("hz=${next.refreshHzPreset}")
        if (prev.vrrEnabled != next.vrrEnabled) changes.add("vrr=${next.vrrEnabled}")
        if (prev.packetLossRecoveryMode != next.packetLossRecoveryMode) changes.add("lossRecovery=${next.packetLossRecoveryMode}")
        if (prev.preferredDecoder != next.preferredDecoder) changes.add("decoder=${next.preferredDecoder}")
        if (prev.customCodecMask != next.customCodecMask) changes.add("codecMask=${next.customCodecMask}")
        if (prev.customMsLatencyMode != next.customMsLatencyMode) changes.add("msLat=${next.customMsLatencyMode}")
        if (prev.customMaxBitrateMbps != next.customMaxBitrateMbps) changes.add("bitrate=${next.customMaxBitrateMbps}M")
        if (prev.customWfdLatencyHex != next.customWfdLatencyHex) changes.add("wfdLat=${next.customWfdLatencyHex}")
        if (prev.customSliceEncoding != next.customSliceEncoding) changes.add("slice=${next.customSliceEncoding}")
        if (prev.customVfrFpsCtl != next.customVfrFpsCtl) changes.add("vfr=${next.customVfrFpsCtl}")
        if (prev.audioLatencyMode != next.audioLatencyMode) changes.add("audioLatency=${next.audioLatencyMode}")
        if (prev.audioCodecPref != next.audioCodecPref) changes.add("audioCodec=${next.audioCodecPref}")
        if (prev.inputMode != next.inputMode) changes.add("inputMode=${next.inputMode}")
        if (prev.showAndroidMouseCursor != next.showAndroidMouseCursor) changes.add("showAndroidMouse=${next.showAndroidMouseCursor}")
        if (prev.overrideVolumeButtons != next.overrideVolumeButtons) changes.add("overrideVol=${next.overrideVolumeButtons}")
        if (prev.kbdMouseMode != next.kbdMouseMode) {
            changes.add("kbdMouse=${next.kbdMouseMode}")
            if (currentSessionState == "STREAMING") {
                Toast.makeText(
                    this,
                    AppStrings.tr(
                        "Keyboard/Mouse protocol changed. Reconnect Win + K to apply",
                        "Protocolo Teclado/Mouse alterado; reconecte via Win + K para aplicar"
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (prev.controllerMode != next.controllerMode) changes.add("controller=${next.controllerMode}")
        if (prev.statsBarEnabled != next.statsBarEnabled ||
            prev.statsShowFps != next.statsShowFps ||
            prev.statsShowProfile != next.statsShowProfile ||
            prev.statsShowPreset != next.statsShowPreset ||
            prev.statsShowCodec != next.statsShowCodec ||
            prev.statsShowBattery != next.statsShowBattery
        ) {
            changes.add("statsBar(on=${next.statsBarEnabled},fps=${next.statsShowFps},prof=${next.statsShowProfile},preset=${next.statsShowPreset},dec=${next.statsShowCodec},bat=${next.statsShowBattery})")
        }
        if (prev.oledBurnInGuard != next.oledBurnInGuard) changes.add("oledGuard=${next.oledBurnInGuard}")
        if (changes.isNotEmpty()) {
            svc.appendUiLog("INFO", "Settings updated: ${changes.joinToString(", ")}")
        }
    }

    private fun buildMiracastInputView(): MiracastInputView {
        return MiracastInputView(this).apply {
            visibility = View.GONE
            callbacks = object : MiracastInputView.InputCallbacks {
                override fun onStylus(
                    flags: Int,
                    x: Int,
                    y: Int,
                    pressure: Int,
                    tiltX: Int,
                    tiltY: Int,
                    scanTime100Us: Int
                ) {
                    boundService?.dispatchStylusInput(flags, x, y, pressure, tiltX, tiltY, scanTime100Us)
                }

                override fun onMultiTouch(points: List<UibcClient.TouchPoint>, scanTime100Us: Int) {
                    boundService?.dispatchMultiTouchInput(points, scanTime100Us)
                }

                override fun onMouse(buttons: Int, dx: Int, dy: Int, vWheel: Int, hWheel: Int) {
                    boundService?.dispatchMouseInput(buttons, dx, dy, vWheel, hWheel)
                }

                override fun onMouseCursorNorm(normX: Int, normY: Int) {
                    boundService?.dispatchMouseCursorNorm(normX, normY)
                }

                override fun onMouseIdleReleasePenHover() {
                    boundService?.releaseMouseHoverBridge()
                }

                override fun onGamepadAxes(
                    lx: Float,
                    ly: Float,
                    rx: Float,
                    ry: Float,
                    l2: Float,
                    r2: Float,
                    hatX: Float,
                    hatY: Float
                ) {
                    boundService?.dispatchGamepadAxes(lx, ly, rx, ry, l2, r2, hatX, hatY)
                }

                override fun onShortcutCombo(mods: Int, hidUsage: Int) {
                    sendShortcutCombo(mods, hidUsage)
                }

                override fun onReleaseAllInputs() {
                    boundService?.releaseAllRemoteInputs()
                }

                override fun onPointerCaptureChanged(captured: Boolean) {
                    if (captured && !shownMouseCaptureHint) {
                        shownMouseCaptureHint = true
                        Toast.makeText(
                            this@MainActivity,
                            AppStrings.tr(
                                "Mouse captured. Press Ctrl+Alt+Shift+M to release",
                                "Mouse capturado; pressione Ctrl+Alt+Shift+M para liberar"
                            ),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                override fun onInputLog(level: String, message: String) {
                    boundService?.appendUiLog(level, message)
                }

                override fun onSurfaceTouched() {
                    noteUserInteraction()
                    // Automatically close the virtual keyboard when touching the stream outside of the keyboard
                    if (imeOpen) {
                        closeSoftIme()
                    }
                }

                override fun onUserInteraction() {
                    noteUserInteraction()
                }
            }
        }
    }

    private fun buildFloatingToolbar(): FloatingToolbarView {
        return FloatingToolbarView(this, prefsStore).apply {
            addAction("sound", IconType.SOUND_OFF, AppStrings.tr("Toggle Audio", "Alternar Áudio")) {
                noteUserInteraction()
                val svc = boundService ?: return@addAction
                svc.setAudioEnabled(!svc.isAudioEnabled())
            }
            addAction("ime", IconType.KEYBOARD, AppStrings.tr("Open Virtual Keyboard (Tap outside to close)", "Abrir Teclado Virtual (Toque fora para fechar)")) {
                noteUserInteraction()
                if (dashboardOpen) {
                    dashboardOpen = false
                }
                toggleSoftIme()
                syncUiLayers()
            }
            addAction("keys", IconType.SHORTCUTS, AppStrings.tr("PC Shortcuts & Tools", "Atalhos e Ferramentas do PC")) {
                noteUserInteraction()
                dockOpen = !dockOpen
                brightnessPanelOpen = false
                if (dockOpen && currentSessionState == "STREAMING") {
                    dashboardOpen = false
                }
                syncUiLayers()
            }
            addAction("brightness", IconType.BRIGHTNESS, AppStrings.tr("Brightness & Drawing Pad", "Brilho e Mesa Digitalizadora")) {
                noteUserInteraction()
                brightnessPanelOpen = !brightnessPanelOpen
                if (brightnessPanelOpen) {
                    dashboardOpen = false
                    dockOpen = false
                }
                syncUiLayers()
            }
            addAction("rotate", IconType.ROTATE, AppStrings.tr("Rotate Orientation", "Girar Orientação")) {
                noteUserInteraction()
                performToggleOrientation()
            }
            addAction("full", IconType.FULLSCREEN, AppStrings.tr("Toggle Fullscreen", "Alternar Tela Cheia")) {
                noteUserInteraction()
                isFullscreen = !isFullscreen
                setImmersiveMode(isFullscreen)
                syncUiLayers()
            }
            addAction("menu", IconType.TUNE, AppStrings.tr("Open Settings", "Abrir Configurações")) {
                noteUserInteraction()
                dashboardOpen = !dashboardOpen
                if (dashboardOpen) {
                    dockOpen = false
                    closeSoftIme()
                }
                syncUiLayers()
                collapse()
            }
        }
    }

    private fun buildShortcutDock(): LinearLayout {
        val drawerBg = GradientDrawable().apply {
            setColor(UiTheme.overlayBg)
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), UiTheme.overlayStroke)
        }
        val stripBg = GradientDrawable().apply {
            setColor(UiTheme.overlayBg)
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), UiTheme.overlayStroke)
        }
        shortcutMoreFlow = FlowWrapLayout(this, dp(5), dp(5))
        shortcutMoreCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = drawerBg
            elevation = dp(8).toFloat()
            visibility = View.GONE
            setPadding(dp(10), dp(7), dp(10), dp(7))
            addView(
                shortcutMoreFlow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        shortcutMainFlow = FlowWrapLayout(this, dp(5), dp(5))
        shortcutMainCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = stripBg
            elevation = dp(8).toFloat()
            setPadding(dp(10), dp(6), dp(10), dp(6))
            addView(
                shortcutMainFlow,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            addView(
                shortcutMoreCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            )
            addView(
                shortcutMainCard,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        rebuildShortcutDock()
        return container
    }

    private fun rebuildShortcutDock() {
        if (!::shortcutMainFlow.isInitialized || !::shortcutMoreFlow.isInitialized) return
        val customCmds = CustomCommandStore.parse(currentPrefs.customCommandsData)
        val layout = ShortcutDockConfig.parse(currentPrefs.shortcutDockLayout, customCmds)
        val soundOn = boundService?.isAudioEnabled() == true
        val audioSafe = (currentPrefs.audioLatencyMode == "safe")

        val visibleMain = layout.mainIds.filter { id ->
            val def = ShortcutDockConfig.findItem(id, customCmds) ?: return@filter false
            soundOn || !def.isAudioOnly
        }
        val visibleMore = layout.moreIds.filter { id ->
            val def = ShortcutDockConfig.findItem(id, customCmds) ?: return@filter false
            soundOn || !def.isAudioOnly
        }

        if (visibleMore.isEmpty()) dockMoreExpanded = false

        shortcutMoreFlow.removeAllViews()
        for (id in visibleMore) {
            val def = ShortcutDockConfig.findItem(id, customCmds) ?: continue
            shortcutMoreFlow.addView(
                createDockChipView(this, def, audioSafe, compact = false) {
                    dispatchShortcutDockAction(id)
                }
            )
        }
        shortcutMoreCard.visibility = if (dockMoreExpanded && visibleMore.isNotEmpty()) View.VISIBLE else View.GONE

        shortcutMainFlow.removeAllViews()
        for (id in visibleMain) {
            val def = ShortcutDockConfig.findItem(id, customCmds) ?: continue
            shortcutMainFlow.addView(
                createDockChipView(this, def, audioSafe, compact = false) {
                    dispatchShortcutDockAction(id)
                }
            )
        }
        if (visibleMore.isNotEmpty()) {
            shortcutMainFlow.addView(
                createPinnedMoreChip(this, expanded = dockMoreExpanded, compact = false) {
                    dockMoreExpanded = !dockMoreExpanded
                    rebuildShortcutDock()
                }
            )
        }
        shortcutMainFlow.addView(
            createPinnedCloseChip(this, compact = false) {
                dockOpen = false
                dockMoreExpanded = false
                syncUiLayers()
            }
        )
    }

    private fun dispatchShortcutDockAction(itemId: String) {
        noteUserInteraction()
        if (CustomCommandStore.isCustomId(itemId)) {
            val customCmds = CustomCommandStore.parse(currentPrefs.customCommandsData)
            val cmd = CustomCommandStore.findById(customCmds, itemId) ?: return
            if (cmd.mods != 0 || cmd.hidUsage != 0) {
                sendShortcutCombo(cmd.mods, cmd.hidUsage)
            }
            return
        }
        when (itemId) {
            "win" -> sendShortcutCombo(0x08, 0x00)
            "ctrl_c" -> sendShortcutCombo(0x01, 0x06)
            "ctrl_v" -> sendShortcutCombo(0x01, 0x19)
            "enter" -> sendShortcutCombo(0x00, 0x28)
            "prtsc" -> sendShortcutCombo(0x00, 0x46)
            "esc" -> sendShortcutCombo(0x00, 0x29)
            "keyboard" -> if (!isActionDebounced("dock_ime")) toggleSoftIme()
            "win_k" -> sendShortcutCombo(0x08, 0x0E)
            "alt_tab" -> sendShortcutCombo(0x04, 0x2B)
            "win_d" -> sendShortcutCombo(0x08, 0x07)
            "ctrl_z" -> sendShortcutCombo(0x01, 0x1D)
            "ctrl_y" -> sendShortcutCombo(0x01, 0x1C)
            "ctrl_s" -> sendShortcutCombo(0x01, 0x16)
            "alt_f4" -> sendShortcutCombo(0x04, 0x3D)
            "paste" -> if (!isActionDebounced("dock_paste")) pasteTabletClipboardToWindows()
            "vol_down" -> sendConsumerShortcut(0x00EA)
            "vol_up" -> sendConsumerShortcut(0x00E9)
            "mute" -> sendConsumerShortcut(0x00E2)
            "audio_mode" -> {
                val nextMode = if (currentPrefs.audioLatencyMode == "safe") "ultra_low" else "safe"
                val nextSnap = currentPrefs.copy(
                    audioLatencyMode = nextMode,
                    maxAudioQuality = (currentPrefs.audioCodecPref == "lpcm" && nextMode == "safe")
                )
                currentPrefs = nextSnap
                prefsStore.save(nextSnap)
                dashboardView.applyPrefs(nextSnap)
                boundService?.setAudioLatencyModeLive(nextMode)
                updateSoundButtonUi(boundService?.isAudioEnabled() == true)
            }
            "fix_input" -> if (!isActionDebounced("dock_fix_input")) {
                boundService?.resendUibcHidDescriptors()
                Toast.makeText(
                    this,
                    AppStrings.tr("Re-sent USB HID descriptors", "Descritores USB HID reenviados"),
                    Toast.LENGTH_SHORT
                ).show()
            }
            "fix_frame" -> if (!isActionDebounced("dock_fix_frame")) {
                boundService?.requestIdr()
                Toast.makeText(
                    this,
                    AppStrings.tr("Requested keyframe", "Quadro-chave (IDR) solicitado"),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun formatPresetShortLabel(preset: String): String = when (preset) {
        "max_quality" -> AppStrings.tr("Mode: Quality", "Modo: Qualidade")
        "mid_balanced" -> AppStrings.tr("Mode: Balanced", "Modo: Equilibrado")
        "game_mode" -> AppStrings.tr("Mode: Fast Input", "Modo: Resposta Rápida")
        "custom" -> AppStrings.tr("Mode: Custom", "Modo: Personalizado")
        else -> AppStrings.tr("Mode: Balanced", "Modo: Equilibrado")
    }

    private fun formatCodecShortLabel(prefs: SinkPreferences.Snapshot): String = when (prefs.customCodecMask) {
        "cbp_only" -> "H.264 CBP ${prefs.customMaxBitrateMbps}M"
        "hevc_chp_cbp", "hevc_only" -> "HEVC+H.264 ${prefs.customMaxBitrateMbps}M"
        else -> "H.264 High ${prefs.customMaxBitrateMbps}M"
    }

    private fun sendConsumerShortcut(usage16: Int) {
        val svc = boundService ?: return
        maybeAutoEnableUibcInput(svc, "Volume shortcut")
        svc.dispatchConsumerKeyInput(usage16)
    }

    private fun maybeAutoEnableUibcInput(svc: MiracastForegroundService?, reason: String) {
        if (svc != null && svc.enableUibcInputIfPaused(reason)) {
            Toast.makeText(
                this,
                AppStrings.tr(
                    "Input enabled (Quality Mode paused it at start). If keys still don't type, check 'Allow input' in Windows Win+K or use Fast Mode.",
                    "Entrada ativada (o Modo Qualidade pausou ao iniciar). Se não digitar, marque 'Permitir entrada' no Win+K do Windows ou use o Modo Rápido."
                ),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun sendShortcutCombo(mods: Int, key: Int) {
        val svc = boundService ?: return
        maybeAutoEnableUibcInput(svc, "Shortcut dock button")
        svc.appendUiLog("DEBUG", "Sent keyboard shortcut: mods=0x${mods.toString(16)} key=0x${key.toString(16)}")
        if (mods != 0 && key != 0) {
            // Windows Shell hotkeys (Win+K, Alt+Tab, Ctrl+Z/Y) require modifier-down before key-down
            // and key-up before modifier-up so win32k/kbdhid registers the chord reliably.
            svc.dispatchKeyboardInput(mods, 0, true)
            mainHandler.postDelayed({
                boundService?.dispatchKeyboardInput(mods, key, true)
            }, 18L)
            mainHandler.postDelayed({
                boundService?.dispatchKeyboardInput(mods, key, false)
            }, 48L)
            mainHandler.postDelayed({
                boundService?.dispatchKeyboardInput(0, 0, false)
            }, 66L)
        } else {
            svc.dispatchKeyboardInput(mods, key, true)
            mainHandler.postDelayed({
                if (key != 0) {
                    boundService?.dispatchKeyboardInput(0, key, false)
                } else {
                    boundService?.dispatchKeyboardInput(0, 0, false)
                }
            }, 40L)
        }
    }

    private fun toggleSoftIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        if (imeOpen) {
            closeSoftIme()
        } else {
            if (::miracastInputView.isInitialized && miracastInputView.hasMouseCapture()) {
                miracastInputView.setMouseCapture(false)
            }
            maybeAutoEnableUibcInput(boundService, "Virtual Keyboard opened")
            imeOpen = true
            imeBridgeInput.visibility = View.VISIBLE
            imeBridgeInput.isFocusable = true
            imeBridgeInput.isFocusableInTouchMode = true
            imeBridgeInput.requestFocus()
            imeBridgeInput.post {
                if (imeOpen) {
                    WindowInsetsControllerCompat(window, imeBridgeInput).show(WindowInsetsCompat.Type.ime())
                    if (!imm.showSoftInput(imeBridgeInput, InputMethodManager.SHOW_IMPLICIT)) {
                        @Suppress("DEPRECATION")
                        imm.showSoftInput(imeBridgeInput, InputMethodManager.SHOW_FORCED)
                    }
                }
            }
            if (::floatingToolbar.isInitialized) {
                floatingToolbar.setActionActive("ime", true)
                floatingToolbar.setActionDescription("ime", "Close Virtual Keyboard")
            }
            boundService?.appendUiLog("INFO", "Opened virtual keyboard (tap stream outside keyboard to close)")
        }
    }

    private fun closeSoftIme() {
        val wasOpen = imeOpen
        imeOpen = false
        if (::imeBridgeInput.isInitialized) {
            WindowInsetsControllerCompat(window, imeBridgeInput).hide(WindowInsetsCompat.Type.ime())
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(imeBridgeInput.windowToken, 0)
            imeBridgeInput.clearFocus()
            imeBridgeInput.isFocusable = false
            imeBridgeInput.isFocusableInTouchMode = false
            imeBridgeInput.visibility = View.INVISIBLE
        }
        if (::floatingToolbar.isInitialized) {
            floatingToolbar.setActionActive("ime", false)
            floatingToolbar.setActionDescription("ime", "Open Virtual Keyboard (Tap outside to close)")
        }
        if (::miracastInputView.isInitialized && miracastInputView.visibility == View.VISIBLE && !dashboardOpen) {
            miracastInputView.requestFocus()
        }
        if (wasOpen) {
            boundService?.appendUiLog("DEBUG", "Closed virtual keyboard")
        }
    }

    private fun noteUserInteraction() {
        lastUserInteractionMs = SystemClock.elapsedRealtime()
        if (oledDimmed) {
            restoreOledBrightnessIfDimmed()
        }
    }

    private fun restoreOledBrightnessIfDimmed() {
        oledDimmed = false
        if (::idleWaitingContainer.isInitialized) {
            idleWaitingContainer.alpha = 1f
        }
        val lp = window.attributes
        val targetBrightness = when {
            blackScreenDrawingPadActive -> 0.01f
            manualBrightnessFrac in 0.01f..1.0f -> manualBrightnessFrac
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        if (lp.screenBrightness != targetBrightness) {
            lp.screenBrightness = targetBrightness
            window.attributes = lp
        }
    }

    private fun showVolumeOsd(label: String) {
        if (!currentPrefs.showVolumeOsd || !::volumeOsdPill.isInitialized) return
        mainHandler.removeCallbacks(hideVolumeOsdRunnable)
        volumeOsdPill.animate().cancel()
        volumeOsdPill.text = label
        volumeOsdPill.alpha = 1f
        volumeOsdPill.visibility = View.VISIBLE
        mainHandler.postDelayed(hideVolumeOsdRunnable, 950L)
    }

    private fun pasteTabletClipboardToWindows() {
        val svc = boundService ?: return
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = cm.primaryClip
        val raw = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else {
            ""
        }
        if (raw.isEmpty()) {
            Toast.makeText(this, AppStrings.tr("Tablet clipboard is empty", "Área de transferência do tablet vazia"), Toast.LENGTH_SHORT).show()
            return
        }
        maybeAutoEnableUibcInput(svc, "Clipboard paste")
        val textToType = raw.take(500)
        for (ch in textToType) {
            val pair = HidKeyMapper.mapCharToHidKey(ch)
            if (pair != null) {
                scheduleSyntheticTap(svc, pair.first, pair.second, ch.code)
            } else {
                scheduleSyntheticTap(svc, 0, 0, ch.code)
            }
        }
        Toast.makeText(
            this,
            AppStrings.tr(
                "Typed ${textToType.length} clipboard char${if (textToType.length == 1) "" else "s"} to Windows",
                "Digitados ${textToType.length} caracteres no Windows"
            ),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setBlackScreenDrawingPad(active: Boolean) {
        if (blackScreenDrawingPadActive == active) return
        blackScreenDrawingPadActive = active
        val lp = window.attributes
        lp.screenBrightness = when {
            active -> 0.01f
            manualBrightnessFrac in 0.01f..1.0f -> manualBrightnessFrac
            else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        window.attributes = lp
        if (::brightnessBlackBtn.isInitialized) {
            brightnessBlackBtn.text = if (active) {
                AppStrings.tr("Exit Black Screen (Show Video)", "Sair da Tela Preta (Mostrar Vídeo)")
            } else {
                AppStrings.tr("Black Screen (Drawing Pad Mode)", "Tela Preta (Modo Mesa Digitalizadora)")
            }
        }
        syncUiLayers()
    }

    private fun buildBrightnessPanel(): LinearLayout {
        val bg = GradientDrawable().apply {
            setColor(UiTheme.overlayBg)
            cornerRadius = dp(20).toFloat()
            setStroke(dp(1), UiTheme.overlayStroke)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            elevation = dp(10).toFloat()
            visibility = View.GONE
            isClickable = true
            setPadding(dp(18), dp(14), dp(18), dp(14))

            val hdr = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            hdr.addView(TextView(this@MainActivity).apply {
                text = AppStrings.tr("Display Brightness", "Brilho da Tela")
                setTextColor(UiTheme.onSurface)
                textSize = 14.5f
                typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            brightnessValueLabel = TextView(this@MainActivity).apply {
                text = AppStrings.tr("Auto", "Auto")
                setTextColor(UiTheme.primary)
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
            }
            hdr.addView(brightnessValueLabel)
            addView(hdr)

            brightnessSeekBar = SeekBar(this@MainActivity).apply {
                max = 95
                progress = 45
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val pct = progress + 5
                        manualBrightnessFrac = (pct / 100f).coerceIn(0.05f, 1.0f)
                        brightnessValueLabel.text = "$pct%"
                        if (!blackScreenDrawingPadActive) {
                            val lp = window.attributes
                            lp.screenBrightness = manualBrightnessFrac
                            window.attributes = lp
                        }
                    }

                    override fun onStartTrackingTouch(seekBar: SeekBar?) { noteUserInteraction() }
                    override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
                })
            }
            addView(brightnessSeekBar, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            })

            brightnessBlackBtn = makeHudPillButton(
                label = AppStrings.tr("Black Screen (Drawing Pad Mode)", "Tela Preta (Modo Mesa Digitalizadora)"),
                bgColor = UiTheme.surfaceHigh,
                strokeColor = UiTheme.outline,
                textColor = UiTheme.onSurface
            ) {
                noteUserInteraction()
                val next = !blackScreenDrawingPadActive
                brightnessPanelOpen = false
                setBlackScreenDrawingPad(next)
            }
            addView(brightnessBlackBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) })

            val foot = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            foot.addView(makeHudPillButton(
                label = AppStrings.tr("Auto", "Auto"),
                bgColor = UiTheme.surfaceHigh,
                strokeColor = UiTheme.outline,
                textColor = UiTheme.onSurface
            ) {
                noteUserInteraction()
                manualBrightnessFrac = -1f
                brightnessValueLabel.text = AppStrings.tr("Auto", "Auto")
                if (!blackScreenDrawingPadActive) {
                    val lp = window.attributes
                    lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                    window.attributes = lp
                }
            })
            foot.addView(makeHudPillButton(
                label = AppStrings.tr("Done", "Fechar"),
                bgColor = UiTheme.primaryContainer,
                strokeColor = UiTheme.primary,
                textColor = UiTheme.onPrimaryContainer
            ) {
                brightnessPanelOpen = false
                syncUiLayers()
            }, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) })
            addView(foot)
        }
    }

    private fun runOledBurnInGuardTick() {
        if (!currentPrefs.oledBurnInGuard) {
            if (::statsBar.isInitialized) statsBar.applyBurnInShift(0f, 0f)
            if (::floatingToolbar.isInitialized) floatingToolbar.applyBurnInShift(0f, 0f)
            if (::idleWaitingContainer.isInitialized) {
                idleWaitingContainer.translationX = 0f
                idleWaitingContainer.translationY = 0f
            }
            restoreOledBrightnessIfDimmed()
            return
        }

        oledShiftStep = (oledShiftStep + 1) % 12
        val angle = (oledShiftStep * 30.0) * (Math.PI / 180.0)
        val radiusPx = dp(5).toFloat()
        val dx = (cos(angle) * radiusPx).toFloat()
        val dy = (sin(angle) * radiusPx).toFloat()

        if (::statsBar.isInitialized && statsBar.visibility == View.VISIBLE) {
            statsBar.applyBurnInShift(dx, dy)
        }
        if (::floatingToolbar.isInitialized &&
            (floatingToolbar.isExpanded() || currentPrefs.toolbarIdle != "hidden" || currentSessionState != "STREAMING" || dashboardOpen)
        ) {
            floatingToolbar.applyBurnInShift(-dx, dy)
        }
        if (::idleWaitingContainer.isInitialized && idleWaitingContainer.visibility == View.VISIBLE) {
            idleWaitingContainer.translationX = dx * 1.4f
            idleWaitingContainer.translationY = dy * 1.4f
        }

        val idleMs = SystemClock.elapsedRealtime() - lastUserInteractionMs
        val isWaitingScreen = (currentSessionState != "STREAMING" && !dashboardOpen)
        if (isWaitingScreen && idleMs >= 60_000L && !oledDimmed) {
            oledDimmed = true
            if (::idleWaitingContainer.isInitialized) {
                idleWaitingContainer.alpha = 0.42f
            }
            val lp = window.attributes
            lp.screenBrightness = 0.08f
            window.attributes = lp
        }
    }

    private fun updateRootPointerIcon() {
        if (!::rootLayout.isInitialized || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val hideCursor = (currentSessionState == "STREAMING" && !dashboardOpen && !currentPrefs.showAndroidMouseCursor)
        rootLayout.pointerIcon = if (hideCursor) {
            PointerIcon.getSystemIcon(this, PointerIcon.TYPE_NULL)
        } else {
            null
        }
    }

    private fun applyInputPrefs(prefs: SinkPreferences.Snapshot) {
        if (!::miracastInputView.isInitialized) return
        miracastInputView.inputMode = prefs.inputMode
        miracastInputView.screenFitMode = prefs.screenFitMode
        miracastInputView.spenButtonAction = prefs.spenButtonAction
        val spenCustom = if (CustomCommandStore.isCustomId(prefs.spenButtonAction)) {
            CustomCommandStore.findById(CustomCommandStore.parse(prefs.customCommandsData), prefs.spenButtonAction)
        } else {
            null
        }
        miracastInputView.spenCustomCommandMods = spenCustom?.mods ?: 0
        miracastInputView.spenCustomCommandHidUsage = spenCustom?.hidUsage ?: 0
        miracastInputView.spenPressureCurve = prefs.spenPressureCurve
        miracastInputView.showPenCursor = prefs.showPenCursor
        miracastInputView.showAndroidMouseCursor = prefs.showAndroidMouseCursor
        miracastInputView.autoCaptureMouse = prefs.autoCaptureMouse
        miracastInputView.sendAbsoluteMouseNorm =
            (prefs.kbdMouseMode == "stylus_mouse_hidc" || prefs.kbdMouseMode == "generic_uibc")
        if (!prefs.autoCaptureMouse && miracastInputView.hasMouseCapture()) {
            miracastInputView.setMouseCapture(false)
        }
        updateRootPointerIcon()
    }

    private fun applyOverlayPrefs(prefs: SinkPreferences.Snapshot) {
        if (!::floatingToolbar.isInitialized || !::statsBar.isInitialized) return
        floatingToolbar.setStyle(
            if (prefs.toolbarStyle == "edge") FloatingToolbarView.Style.EDGE else FloatingToolbarView.Style.FLOATING
        )
        floatingToolbar.setIdleLook(
            if (prefs.toolbarIdle == "hidden") FloatingToolbarView.IdleLook.HIDDEN else FloatingToolbarView.IdleLook.TRANSPARENT
        )
        floatingToolbar.setActionVisible("brightness", prefs.enableBrightnessTools && !dashboardOpen)
        rebuildShortcutDock()
        statsBar.visibility = if (prefs.statsBarEnabled) View.VISIBLE else View.GONE
        statsBar.setDisplayOptions(
            showFps = prefs.statsShowFps,
            showCodec = prefs.statsShowCodec,
            showBattery = prefs.statsShowBattery,
            showProfile = prefs.statsShowProfile,
            showPreset = prefs.statsShowPreset,
            showBitrate = prefs.statsShowBitrate,
            showLoss = prefs.statsShowLoss,
            showInput = prefs.statsShowInput
        )
        updateNativeHudStatus()
        runOledBurnInGuardTick()
    }

    private fun registerBatteryReceiver() {
        if (batteryReceiverRegistered) return
        val sticky = ContextCompat.registerReceiver(
            this,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        batteryReceiverRegistered = true
        applyBatteryIntent(sticky)
    }

    private fun unregisterBatteryReceiver() {
        if (!batteryReceiverRegistered) return
        batteryReceiverRegistered = false
        runCatching { unregisterReceiver(batteryReceiver) }
    }

    private fun applyBatteryIntent(intent: Intent?) {
        if (intent == null || !::statsBar.isInitialized) return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            plugged != 0
        val pct = level * 100 / scale
        statsBar.setBattery(pct, charging)
        if (::dashboardView.isInitialized) {
            dashboardView.setBatteryState(pct, charging)
        }
    }

    private fun makeHudPillButton(
        label: String,
        bgColor: Int = Color.argb(30, 255, 255, 255),
        strokeColor: Int = Color.argb(46, 255, 255, 255),
        textColor: Int = Color.parseColor("#F1F5F9"),
        onClick: () -> Unit
    ): Button {
        val r = dp(999).toFloat()
        val content = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = r
            setStroke(dp(1), strokeColor)
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = r
        }
        return Button(this).apply {
            text = label
            isAllCaps = false
            isFocusable = false
            isFocusableInTouchMode = false
            setTextColor(textColor)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(32)
            minWidth = 0
            minimumHeight = dp(32)
            minimumWidth = 0
            stateListAnimator = null
            background = RippleDrawable(ColorStateList.valueOf(Color.argb(56, 255, 255, 255)), content, mask)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { onClick() }
        }
    }

    private fun updateSoundButtonUi(enabled: Boolean) {
        rebuildShortcutDock()
        if (!::floatingToolbar.isInitialized) return
        floatingToolbar.setActionIcon("sound", if (enabled) IconType.SOUND_ON else IconType.SOUND_OFF)
        floatingToolbar.setActionActive("sound", enabled)
        floatingToolbar.setActionDescription(
            "sound",
            if (enabled) AppStrings.tr("Audio: On (Tap to Mute)", "Áudio: Ligado (Toque p/ Silenciar)")
            else AppStrings.tr("Audio: Muted (Tap to Unmute)", "Áudio: Mudo (Toque p/ Ativar)")
        )
    }

    private fun updateNativeHudStatus() {
        if (!::statsBar.isInitialized) return
        if (!currentPrefs.statsBarEnabled && statsBar.visibility != View.VISIBLE) return
        statsBar.setStream(
            state = currentSessionState,
            fps = currentFps,
            codec = currentCodecLabel,
            profile = currentStreamProfile,
            preset = currentPrefs.streamPreset,
            bitrateMbps = currentBitrateMbps,
            packetLossPercent = currentPacketLossPercent,
            uibcInputAllowed = currentUibcInputAllowed
        )
    }

    private fun toggleNativeMouseCapture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Toast.makeText(this, AppStrings.tr("Pointer capture requires Android 8.0+", "Captura de ponteiro requer Android 8.0+"), Toast.LENGTH_SHORT).show()
            return
        }
        if (miracastInputView.visibility != View.VISIBLE) {
            Toast.makeText(this, AppStrings.tr("Start mirroring first to capture mouse", "Inicie o espelhamento antes de capturar o mouse"), Toast.LENGTH_SHORT).show()
            return
        }
        val target = !miracastInputView.hasMouseCapture()
        miracastInputView.setMouseCapture(target)
        boundService?.appendUiLog("INFO", "Mouse pointer capture toggled: captured=${miracastInputView.hasMouseCapture()}")
    }

    private fun performToggleOrientation() {
        isLandscapeLocked = !isLandscapeLocked
        requestedOrientation = if (isLandscapeLocked) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        val isPortraitNow = !isLandscapeLocked
        if (currentPrefs.portraitEdidEnabled) {
            val (pw, ph) = getPhysicalDisplaySize()
            boundService?.applyLiveStreamTuning(currentPrefs, pw, ph, isPortrait = isPortraitNow)
        }
        val label = if (isLandscapeLocked) {
            AppStrings.tr("Landscape monitor orientation", "Orientação Paisagem")
        } else {
            AppStrings.tr("Portrait monitor orientation", "Orientação Retrato")
        }
        boundService?.appendUiLog("INFO", "Changed screen orientation: $label")
        Toast.makeText(this@MainActivity, label, Toast.LENGTH_SHORT).show()
    }

    private fun updateNativeSurfaceLayout() {
        val containerW = rootLayout.width
        val containerH = rootLayout.height
        if (containerW <= 0 || containerH <= 0) return

        val srcW = when {
            currentVideoWidth > 16 -> currentVideoWidth
            (boundService?.currentEdidWidth() ?: 0) > 16 -> boundService!!.currentEdidWidth()
            else -> 2000
        }
        val srcH = when {
            currentVideoHeight > 16 -> currentVideoHeight
            (boundService?.currentEdidHeight() ?: 0) > 16 -> boundService!!.currentEdidHeight()
            else -> 1200
        }
        val drawW: Int
        val drawH: Int
        when (currentPrefs.screenFitMode) {
            "stretch" -> {
                drawW = containerW
                drawH = containerH
            }
            "fill" -> {
                val scale = maxOf(containerW.toFloat() / srcW.toFloat(), containerH.toFloat() / srcH.toFloat())
                drawW = (srcW * scale).toInt().coerceAtLeast(1)
                drawH = (srcH * scale).toInt().coerceAtLeast(1)
            }
            else -> {
                val scale = minOf(containerW.toFloat() / srcW.toFloat(), containerH.toFloat() / srcH.toFloat())
                drawW = (srcW * scale).toInt().coerceIn(1, containerW)
                drawH = (srcH * scale).toInt().coerceIn(1, containerH)
            }
        }

        val lp = (nativeSurfaceView.layoutParams as? FrameLayout.LayoutParams)
            ?: FrameLayout.LayoutParams(drawW, drawH, Gravity.CENTER)
        if (lp.width != drawW || lp.height != drawH || lp.gravity != Gravity.CENTER) {
            lp.width = drawW
            lp.height = drawH
            lp.gravity = Gravity.CENTER
            nativeSurfaceView.layoutParams = lp
        }
    }

    private fun setImmersiveMode(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = window.attributes
            lp.layoutInDisplayCutoutMode = if (enabled) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
            window.attributes = lp
        }
        WindowCompat.setDecorFitsSystemWindows(window, !enabled)
        val controller = WindowInsetsControllerCompat(window, rootLayout)
        if (enabled) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        syncSystemBarAppearance()
        ViewCompat.requestApplyInsets(rootLayout)
    }

    private fun syncAppCompatNightMode(themePref: String) {
        val target = when (UiTheme.normalizeTheme(themePref)) {
            UiTheme.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            UiTheme.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        if (AppCompatDelegate.getDefaultNightMode() != target) {
            AppCompatDelegate.setDefaultNightMode(target)
        }
    }

    private fun syncSystemBarAppearance() {
        if (!::rootLayout.isInitialized) return
        val bg = if (currentSessionState == "STREAMING") {
            Color.BLACK
        } else if (UiTheme.isLight) {
            UiTheme.screenBg
        } else {
            BG_COLOR
        }
        rootLayout.setBackgroundColor(bg)
        val useLightBars = UiTheme.isLight && (dashboardOpen || currentSessionState != "STREAMING")
        val controller = WindowInsetsControllerCompat(window, rootLayout)
        controller.isAppearanceLightStatusBars = useLightBars
        controller.isAppearanceLightNavigationBars = useLightBars
    }

    private fun hasWifiDiscoveryPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasNotificationPermission(): Boolean {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun syncPermissionStatesToDashboard() {
        if (::dashboardView.isInitialized) {
            dashboardView.setPermissionStates(
                notificationsGranted = hasNotificationPermission(),
                wifiGranted = hasWifiDiscoveryPermission()
            )
        }
    }

    private fun openAppNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            }
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = android.net.Uri.fromParts("package", packageName, null)
            }
        }
        runCatching { startActivity(intent) }.onFailure { openAppDetailsSettings() }
    }

    private fun openAppDetailsSettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = android.net.Uri.fromParts("package", packageName, null)
                }
            )
        }
    }

    private fun requestNotificationPermissionOrOpenSettings() {
        if (hasNotificationPermission()) {
            syncPermissionStatesToDashboard()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            openNotifSettingsOnPermResult = true
            permLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS))
        } else {
            openAppNotificationSettings()
        }
    }

    private fun requestWifiPermissionOrOpenSettings() {
        if (hasWifiDiscoveryPermission()) {
            syncPermissionStatesToDashboard()
            tryAutoStartSinkIfReady()
            return
        }
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        openWifiSettingsOnPermResult = true
        permLauncher.launch(perms)
    }

    private fun getPhysicalDisplaySize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = windowManager.maximumWindowMetrics.bounds
            val w = maxOf(b.width(), b.height())
            val h = minOf(b.width(), b.height())
            if (w >= 640 && h >= 480) return w to h
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay?.getRealMetrics(dm)
        val w = maxOf(dm.widthPixels, dm.heightPixels).takeIf { it >= 640 }
            ?: maxOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        val h = minOf(dm.widthPixels, dm.heightPixels).takeIf { it >= 480 }
            ?: minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        return w to h
    }

    private fun tryAutoStartSinkIfReady() {
        val svc = boundService ?: return
        val (pw, ph) = getPhysicalDisplaySize()
        svc.autoStartIfPermitted(hasWifiDiscoveryPermission(), width = pw, height = ph)
    }

    private fun requestMissingRuntimePermissions(forcePrompt: Boolean) {
        val needed = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasFine || !hasCoarse) {
                if (!hasFine) needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
                if (!hasCoarse) needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
        }

        if (needed.isEmpty()) return

        if (forcePrompt || !prefsStore.initialPermissionPrompted) {
            prefsStore.initialPermissionPrompted = true
            permLauncher.launch(needed.toTypedArray())
        }
    }

    private fun copyTextToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        runCatching {
            cm.setPrimaryClip(ClipData.newPlainText("Android Miracast Logs", text))
            Toast.makeText(
                this,
                AppStrings.tr(
                    "Copied logs to clipboard (${text.length} chars)",
                    "Logs copiados para a área de transferência (${text.length} caracteres)"
                ),
                Toast.LENGTH_SHORT
            ).show()
        }.onFailure { err ->
            Log.w(TAG, "Clipboard copy failed: ${err.message}")
        }
    }

    private fun isActionDebounced(actionKey: String, cooldownMs: Long = 450L): Boolean {
        val now = SystemClock.elapsedRealtime()
        val prev = lastActionClickMs[actionKey] ?: 0L
        if (now - prev < cooldownMs) return true
        lastActionClickMs[actionKey] = now
        return false
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Hidden 1dp soft-keyboard IME bridge forwarding Android IME text commits, composing updates,
     * Enter actions, and Backspace directly to the remote Windows host over UIBC HID Keyboard.
     */
    private inner class ImeBridgeEditText(context: Context) : EditText(context) {
        private var lastComposingText: String = ""

        init {
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.TRANSPARENT)
            isCursorVisible = false
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            isFocusable = false
            isFocusableInTouchMode = false
        }

        override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
            val base = super.onCreateInputConnection(outAttrs) ?: return null
            outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            outAttrs.imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            lastComposingText = ""
            return object : InputConnectionWrapper(base, true) {
                override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
                    // Always report non-empty preceding text so Samsung HoneyBoard / Gboard
                    // always invokes deleteSurroundingText(1, 0) when Backspace is tapped.
                    return " ".repeat(n.coerceIn(1, 32))
                }

                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    val committed = text?.toString().orEmpty()
                    if (lastComposingText.isNotEmpty()) {
                        applyTextDelta(lastComposingText, committed)
                        lastComposingText = ""
                    } else {
                        dispatchCommittedText(committed)
                    }
                    return true
                }

                override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    val composing = text?.toString().orEmpty()
                    applyTextDelta(lastComposingText, composing)
                    lastComposingText = composing
                    return true
                }

                override fun finishComposingText(): Boolean {
                    lastComposingText = ""
                    return true
                }

                override fun performEditorAction(editorAction: Int): Boolean {
                    lastComposingText = ""
                    val svc = boundService
                    if (svc != null) {
                        logImeDiagLimited(svc, "IME performEditorAction($editorAction) -> Enter(0x28)")
                        scheduleSyntheticTap(svc, 0, 0x28, 0x0D)
                    }
                    return true
                }

                override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                    lastComposingText = ""
                    val count = beforeLength.coerceIn(1, 8)
                    val svc = boundService
                    if (svc != null) {
                        logImeDiagLimited(svc, "IME deleteSurroundingText(before=$beforeLength) -> Backspace x$count")
                        repeat(count) {
                            scheduleSyntheticTap(svc, 0, 0x2A, 0x08)
                        }
                    }
                    return true
                }

                override fun sendKeyEvent(event: KeyEvent): Boolean {
                    val svc = boundService
                    if (svc != null && dispatchHidOrConsumerKey(svc, event)) {
                        return true
                    }
                    return super.sendKeyEvent(event)
                }
            }
        }

        private fun applyTextDelta(previous: String, current: String) {
            var common = 0
            val maxCommon = minOf(previous.length, current.length)
            while (common < maxCommon && previous[common] == current[common]) {
                common++
            }
            val backspaces = previous.length - common
            val svc = boundService ?: return
            if (backspaces > 0 || common < current.length) {
                logImeDiagLimited(svc, "IME composing delta: bs=$backspaces, add=${current.length - common}")
            }
            repeat(backspaces) {
                scheduleSyntheticTap(svc, 0, 0x2A, 0x08)
            }
            if (common < current.length) {
                dispatchCommittedText(current.substring(common))
            }
        }

        private fun dispatchCommittedText(text: CharSequence?) {
            if (text.isNullOrEmpty()) return
            val svc = boundService ?: return
            logImeDiagLimited(svc, "IME commitText len=${text.length}")
            for (i in text.indices) {
                val ch = text[i]
                val pair = HidKeyMapper.mapCharToHidKey(ch)
                if (pair != null) {
                    scheduleSyntheticTap(svc, pair.first, pair.second, ch.code)
                } else {
                    scheduleSyntheticTap(svc, 0, 0, ch.code)
                }
            }
        }
    }

    private fun logImeDiagLimited(svc: MiracastForegroundService, msg: String) {
        if (loggedImeDiagCount < 8) {
            loggedImeDiagCount++
            svc.appendUiLog("DEBUG", msg)
        }
    }

    /**
     * Serializes synthetic key taps (IME / ACTION_MULTIPLE) with a 20 ms key-down hold so
     * Windows USB/HID polling and UWP Miracast input always observe the rising and falling edges.
     */
    private fun scheduleSyntheticTap(
        svc: MiracastForegroundService,
        modifiersMask: Int,
        hidUsageId: Int,
        genericKeyCode: Int
    ) {
        val now = SystemClock.uptimeMillis()
        val startAt = maxOf(now, syntheticTapCursorMs)
        if (modifiersMask != 0 && hidUsageId != 0) {
            val keyDownAt = startAt + 8L
            val keyUpAt = keyDownAt + 20L
            val modUpAt = keyUpAt + 8L
            syntheticTapCursorMs = modUpAt + 6L
            val modDownDelay = (startAt - now).coerceAtLeast(0L)
            if (modDownDelay == 0L) {
                svc.dispatchKeyboardInput(modifiersMask, 0, true, 0)
            } else {
                mainHandler.postDelayed({
                    boundService?.dispatchKeyboardInput(modifiersMask, 0, true, 0)
                }, modDownDelay)
            }
            mainHandler.postDelayed({
                boundService?.dispatchKeyboardInput(modifiersMask, hidUsageId, true, genericKeyCode)
            }, (keyDownAt - now).coerceAtLeast(1L))
            mainHandler.postDelayed({
                boundService?.dispatchKeyboardInput(modifiersMask, hidUsageId, false, genericKeyCode)
            }, (keyUpAt - now).coerceAtLeast(2L))
            mainHandler.postDelayed({
                boundService?.dispatchKeyboardInput(0, 0, false, 0)
            }, (modUpAt - now).coerceAtLeast(3L))
        } else {
            val upAt = startAt + 20L
            syntheticTapCursorMs = startAt + 24L
            val downDelay = (startAt - now).coerceAtLeast(0L)
            val upDelay = (upAt - now).coerceAtLeast(1L)
            if (downDelay == 0L) {
                svc.dispatchKeyboardInput(modifiersMask, hidUsageId, true, genericKeyCode)
            } else {
                mainHandler.postDelayed({
                    boundService?.dispatchKeyboardInput(modifiersMask, hidUsageId, true, genericKeyCode)
                }, downDelay)
            }
            mainHandler.postDelayed({
                boundService?.dispatchKeyboardInput(0, hidUsageId, false, genericKeyCode)
            }, upDelay)
        }
    }

    companion object {
        private const val TAG = "MiracastMainActivity"
        private val BG_COLOR = Color.parseColor("#07090E")
        private var reopenDashboardAfterRecreate = false
        private var restoreDashboardPageAfterRecreate: String? = null
        private var restoreSettingsCategoryAfterRecreate: String? = null
    }
}

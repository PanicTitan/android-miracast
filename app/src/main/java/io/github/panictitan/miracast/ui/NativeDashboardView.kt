package io.github.panictitan.miracast.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.SystemClock
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import io.github.panictitan.miracast.miracast.RtspSessionEngine
import io.github.panictitan.miracast.prefs.SinkPreferences
import io.github.panictitan.miracast.service.MiracastForegroundService
import java.util.Locale

/**
 * 100% Pure Native Android Dashboard & Settings UI.
 * Organized into 4 clean navigation tabs:
 *  - Stream (Simple Mode): 4 Modes (Quality / Balanced (Default) / Fast / Custom), Resolution, Max Audio Quality
 *  - Custom: Full tunable stream, pacing, IDR keepalive, RTSP codec/latency/bitrate, and audio parameters
 *  - Settings: Searchable Android-style category home + lazy sub-screens
 *  - Pairing: Guided notification-first Wireless Debugging setup for Windows Win + K
 */
class NativeDashboardView(context: Context) : FrameLayout(context) {

    interface Callbacks {
        fun onPrefsChanged(prefs: SinkPreferences.Snapshot, applyInputNow: Boolean)
        fun onStartSink(prefs: SinkPreferences.Snapshot)
        fun onRestartSink(prefs: SinkPreferences.Snapshot) {}
        fun onStopSink()
        fun onToggleAudio(enable: Boolean)
        fun onDisconnectSession()
        fun onCloseDashboard()
        fun onStartHelper()
        fun onPairWithCode(code: String, port: Int)
        fun onStartPairingNotification()
        fun onOpenDevOptions()
        fun onRequestNotificationPermission() {}
        fun onRequestWifiPermission()
        fun onStartViaRoot()
        fun onSetMiceMdns(preferBuiltInMdns: Boolean)
        fun onConnectDirect(ip: String)
        fun onCopyAdbCommand()
        fun onCopyDiagnostics(payload: String)
        fun onClearLogs()
        fun onResetOverlayPositions()
        fun onResendHidDescriptors()
        fun onRenegotiateStream(forceFullReconnect: Boolean) {}
        fun onOpenVirtualKeyboard()
        fun onRequestFreshDiagnostics() {}
        fun onResetAllSettings() {}
        fun onLanguageChanged() {}
        fun onThemeChanged() {}
    }

    var callbacks: Callbacks? = null

    private var defaultDeviceName: String = SinkPreferences.resolveDefaultDeviceName(context)
    private var currentPrefs = SinkPreferences.Snapshot(deviceName = defaultDeviceName)
    private var latestState: MiracastForegroundService.UiStateSnapshot? = null
    private var physWidth = 1920
    private var physHeight = 1080
    private var hasPhysicalSize = false
    private var suppressUiSync = false
    private var checklistExpanded = false
    private var notifPermGranted = true
    private var wifiPermGranted = true
    private var batteryPercent = -1
    private var batteryCharging = false
    private var statsDrawerExpanded = false
    private var detailsExpandedOnOtherTab = false
    private var backupPairExpanded = false
    private var receiverPopupWindow: PopupWindow? = null

    private enum class DashboardPage {
        SIMPLE,
        CUSTOM,
        SETTINGS,
        PAIRING
    }

    private enum class SettingsCategory {
        GENERAL,
        STYLUS,
        PERIPHERALS,
        INTERFACE,
        NETWORK,
        DIAGNOSTICS
    }

    private data class SettingsSearchItem(
        val id: String,
        val titleEn: String,
        val titlePt: String,
        val descEn: String,
        val descPt: String,
        val keywords: String,
        val category: SettingsCategory?,
        val customMode: Boolean = false
    )

    private var currentPage: DashboardPage = DashboardPage.SIMPLE
    private var pageBeforePairing: DashboardPage = DashboardPage.SIMPLE
    private var activeSettingsCategory: SettingsCategory? = null
    private var currentSearchQuery = ""
    private var customPageBuilt = false
    private var settingsPageBuilt = false
    private var pairingPageBuilt = false
    private val builtSettingsCategories = HashSet<SettingsCategory>()
    private val settingsCategoryContainers = HashMap<SettingsCategory, LinearLayout>()
    private val searchTargetViews = HashMap<String, View>()

    @Volatile
    private var pendingStateRender = false
    private var latestSetupReady = false
    private var logsDirty = false
    private var logRefreshScheduled = false
    private var diagRefreshScheduled = false
    private val diagRefreshRunnable = Runnable {
        diagRefreshScheduled = false
        if (isDiagnosticsVisible() || isStatsDrawerVisible()) {
            callbacks?.onRequestFreshDiagnostics()
            scheduleDiagnosticsRefresh()
        }
    }

    private val logEntries = ArrayList<MiracastForegroundService.LogEntry>(320)
    private var lastLogSeq = 0L

    // Top navigation & page containers (Stream, Custom, Settings, Pairing)
    private lateinit var btnNavSimple: Button
    private lateinit var btnNavCustom: Button
    private lateinit var btnNavSettings: Button
    private lateinit var btnNavPairing: Button
    private lateinit var statusCardContainer: LinearLayout
    private lateinit var simpleModeContainer: LinearLayout
    private lateinit var simpleSetupNeededBanner: LinearLayout
    private lateinit var simpleBannerTitle: TextView
    private lateinit var simpleBannerBody: TextView
    private lateinit var simpleBannerSleepBtnsRow: LinearLayout
    private lateinit var simpleBannerPairingBtn: Button
    private lateinit var chkSimpleAllowWinResHz: SwitchRow
    private lateinit var chkSimpleMaxAudioQuality: SwitchRow
    private lateinit var selSimpleResolutionPreset: ChoiceRow
    private lateinit var customModeContainer: LinearLayout
    private lateinit var settingsModeContainer: LinearLayout
    private lateinit var pairingScreenContainer: LinearLayout
    private lateinit var simpleModeCards: Map<String, SimpleModeCardViews>

    private data class SimpleModeCardViews(
        val root: LinearLayout,
        val badge: TextView,
        val title: TextView,
        val summary: TextView
    )

    // Collapsible Category Card controller
    private class CollapsibleCategory(
        val root: LinearLayout,
        val subtitleView: TextView,
        val chevronView: TextView,
        val bodyContainer: LinearLayout,
        var expanded: Boolean
    ) {
        fun setExpandedState(open: Boolean) {
            expanded = open
            bodyContainer.visibility = if (open) View.VISIBLE else View.GONE
            chevronView.text = if (open) "▴" else "▾"
        }
    }

    // Custom Mode categories
    private lateinit var catCustomCore: CollapsibleCategory
    private lateinit var catCustomRtsp: CollapsibleCategory
    private lateinit var catCustomAudio: CollapsibleCategory

    // Persistent Top Status Card (1B + 1D + FloatingStatsBar dot colors + Lazy Stats Drawer)
    private lateinit var compatBanner: TextView
    private lateinit var statusFullBox: LinearLayout
    private lateinit var statusSlimBox: LinearLayout
    private lateinit var statusDotFull: View
    private lateinit var statusDotSlim: View
    private lateinit var statusTitleFull: TextView
    private lateinit var statusTitleSlim: TextView
    private lateinit var statusLinkPillFull: TextView
    private lateinit var statusLinkPillSlim: TextView
    private lateinit var statusInputPillFull: TextView
    private lateinit var statusInputPillSlim: TextView
    private lateinit var btnHeroPrimary: Button
    private lateinit var btnSlimPrimary: Button
    private lateinit var btnHeroDisconnect: Button
    private lateinit var btnHeroReceiver: Button
    private lateinit var btnSlimReceiver: Button
    private lateinit var btnHeroStats: Button
    private lateinit var btnSlimStats: Button
    private lateinit var btnHeroSlimToggle: Button
    private lateinit var btnSlimDetailsToggle: Button
    private lateinit var pcCardName: TextView
    private lateinit var pcCardIp: TextView
    private lateinit var pcCardSub: TextView
    private lateinit var tabletCardName: TextView
    private lateinit var tabletCardIp: TextView
    private lateinit var tabletCardSub: TextView
    private lateinit var slimTabletIpView: TextView
    private lateinit var statsDrawerBox: LinearLayout
    private lateinit var statValFps: TextView
    private lateinit var statValBitrate: TextView
    private lateinit var statValLoss: TextView
    private lateinit var statValProfile: TextView
    private lateinit var statValPreset: TextView
    private lateinit var statValCodec: TextView
    private lateinit var statValSize: TextView
    private lateinit var statValInput: TextView
    private lateinit var statValBattery: TextView

    // Settings Concept A (Search + Home List + Lazy Sub-Screens)
    private lateinit var inpSettingsSearch: EditText
    private lateinit var btnClearSettingsSearch: Button
    private lateinit var settingsSearchResultsBox: LinearLayout
    private lateinit var settingsHomeBox: LinearLayout
    private lateinit var settingsSubScreenShell: LinearLayout
    private lateinit var settingsSubTitleView: TextView
    private lateinit var settingsSubHost: LinearLayout
    private lateinit var summaryGeneral: TextView
    private lateinit var summaryStylus: TextView
    private lateinit var summaryPeripherals: TextView
    private lateinit var summaryInterface: TextView
    private lateinit var summaryNetwork: TextView
    private lateinit var summaryDiagnostics: TextView

    // Custom Tab views
    private lateinit var pendingM3Banner: TextView
    private lateinit var presetActiveDetailText: TextView
    private lateinit var chkStartWithInputEnabled: SwitchRow
    private lateinit var selFramePacingMode: ChoiceRow
    private lateinit var selIdrKeepAliveMs: ChoiceRow
    private lateinit var selPacketLossMode: ChoiceRow
    private lateinit var selPreferredDecoder: ChoiceRow
    private lateinit var chkStrictSingleOption: SwitchRow
    private lateinit var selResolutionPreset: ChoiceRow
    private lateinit var selRefreshHz: ChoiceRow
    private lateinit var chkVrrEnabled: SwitchRow
    private lateinit var selCustomCodecMask: ChoiceRow
    private lateinit var selCustomLevel: ChoiceRow
    private lateinit var selCustomMsLatency: ChoiceRow
    private lateinit var selCustomMaxBitrate: ChoiceRow
    private lateinit var selCustomWfdLatency: ChoiceRow
    private lateinit var selRtcpFeedbackMode: ChoiceRow
    private lateinit var selCustomSliceEncoding: ChoiceRow
    private lateinit var selCustomVfrFpsCtl: ChoiceRow
    private lateinit var chkCustomFormatChange: SwitchRow
    private lateinit var selCustomTransport: ChoiceRow
    private lateinit var selAudioCodec: ChoiceRow
    private lateinit var selAudioLatency: ChoiceRow

    // Settings: General & Display
    private lateinit var selAppLanguage: ChoiceRow
    private lateinit var selAppTheme: ChoiceRow
    private lateinit var inpDeviceName: EditText
    private lateinit var chkSettingsPersistSound: SwitchRow
    private lateinit var selScreenFitMode: ChoiceRow
    private lateinit var chkPortraitEdidEnabled: SwitchRow
    private lateinit var edidAutoSummaryValue: TextView

    // Settings: Stylus & Touch / Peripherals
    private lateinit var selInputMode: ChoiceRow
    private lateinit var selSpenButtonAction: ChoiceRow
    private lateinit var penPressureCurveCard: PenPressureCurveCard
    private lateinit var selKbdMouseMode: ChoiceRow
    private lateinit var selControllerMode: ChoiceRow
    private lateinit var chkShowPenCursor: SwitchRow
    private lateinit var chkShowAndroidMouseCursor: SwitchRow
    private lateinit var chkMouseCapture: SwitchRow
    private lateinit var chkOverrideVolumeButtons: SwitchRow
    private lateinit var chkShowVolumeOsd: SwitchRow

    // Settings: Interface, Toolbar & Stats Bar
    private lateinit var selToolbarStyle: ChoiceRow
    private lateinit var selToolbarIdle: ChoiceRow
    private lateinit var chkEnableBrightnessTools: SwitchRow
    private lateinit var shortcutDockSummaryCard: ShortcutDockSummaryCard
    private lateinit var chkStatsBar: SwitchRow
    private lateinit var chkStatsShowFps: SwitchRow
    private lateinit var chkStatsShowBitrate: SwitchRow
    private lateinit var chkStatsShowLoss: SwitchRow
    private lateinit var chkStatsShowProfile: SwitchRow
    private lateinit var chkStatsShowPreset: SwitchRow
    private lateinit var chkStatsShowCodec: SwitchRow
    private lateinit var chkStatsShowInput: SwitchRow
    private lateinit var chkStatsShowBattery: SwitchRow
    private lateinit var chkOledBurnInGuard: SwitchRow

    // Pairing Screen views
    private lateinit var pairingStatusBanner: TextView
    private lateinit var pillNotifPerm: TextView
    private lateinit var pillWifiPerm: TextView
    private lateinit var notifWarnCard: LinearLayout
    private lateinit var wifiWarnCard: LinearLayout
    private lateinit var btnPairStartNotif: Button
    private lateinit var btnPairStartHelper: Button
    private lateinit var wirelessPairSection: LinearLayout
    private lateinit var backupPairBody: LinearLayout
    private lateinit var backupPairChevron: TextView
    private lateinit var inpPairCode: EditText
    private lateinit var inpPairPort: EditText
    private lateinit var btnStartRoot: Button

    // Settings: Network & Security
    private lateinit var selP2pBand: ChoiceRow
    private lateinit var chkCreateGroup: SwitchRow
    private lateinit var chkMice: SwitchRow
    private lateinit var chkBuiltInMdns: SwitchRow
    private lateinit var chkRememberLastPc: SwitchRow
    private lateinit var btnReconnectLastPc: Button
    private lateinit var chkConnectionAccessControl: SwitchRow
    private lateinit var btnManageAccessLists: Button
    private lateinit var inpDirectIp: EditText

    // Settings: Diagnostics, Checklist & Logs
    private lateinit var badgeBackend: TextView
    private lateinit var badgeSdk: TextView
    private lateinit var badgeDecoder: TextView
    private lateinit var kvState: TextView
    private lateinit var kvStrategy: TextView
    private lateinit var kvReportedName: TextView
    private lateinit var kvLanIp: TextView
    private lateinit var kvSourceIp: TextView
    private lateinit var kvUibc: TextView
    private lateinit var kvDecoder: TextView
    private lateinit var kvVideoDim: TextView
    private lateinit var kvAudio: TextView
    private lateinit var checklistToggleHint: TextView
    private lateinit var checklistBody: LinearLayout
    private lateinit var checklistExtendBullet: TextView
    private lateinit var btnCopyLogs: Button
    private lateinit var logsScrollView: ScrollView
    private lateinit var logsTextView: TextView

    private val outerScrollView: ScrollView

    init {
        setBackgroundColor(UiTheme.screenBg)
        isClickable = true
        isFocusable = true

        outerScrollView = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            clipToPadding = false
            setPadding(dp(14), dp(64), dp(14), dp(24))
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val maxContainerWidth = dp(760)
        val screenPx = resources.displayMetrics.widthPixels
        val wrapLp = FrameLayout.LayoutParams(
            minOf(maxContainerWidth, screenPx),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER_HORIZONTAL
        )

        suppressUiSync = true
        try {
            container.addView(buildHeader(), marginBottomLp(14))
            statusCardContainer = buildStatusCard()
            container.addView(statusCardContainer, marginBottomLp(12))

            simpleModeContainer = buildSimpleModeContainer()
            container.addView(simpleModeContainer, marginBottomLp(10))

            customModeContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            container.addView(customModeContainer, marginBottomLp(10))

            settingsModeContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            container.addView(settingsModeContainer, marginBottomLp(10))

            pairingScreenContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            container.addView(pairingScreenContainer, marginBottomLp(10))

            setDashboardPage(DashboardPage.SIMPLE)
        } finally {
            suppressUiSync = false
        }

        val centerHolder = object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val availW = MeasureSpec.getSize(widthMeasureSpec)
                val targetW = if (availW > 0) minOf(maxContainerWidth, availW) else maxContainerWidth
                if (wrapLp.width != targetW) {
                    wrapLp.width = targetW
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            }
        }
        centerHolder.addView(container, wrapLp)
        outerScrollView.addView(
            centerHolder,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        addView(outerScrollView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun applySafeInsets(topPx: Int, bottomPx: Int, leftPx: Int, rightPx: Int) {
        val topPad = maxOf(dp(64), topPx + dp(56))
        val botPad = maxOf(dp(24), bottomPx + dp(16))
        outerScrollView.setPadding(
            dp(14) + leftPx,
            topPad,
            dp(14) + rightPx,
            botPad
        )
    }

    fun updatePhysicalScreenSize(width: Int, height: Int) {
        val (rw, rh) = SinkPreferences.computeNearestMiracastResolution(width, height)
        if (hasPhysicalSize && rw == physWidth && rh == physHeight) return
        hasPhysicalSize = true
        physWidth = rw
        physHeight = rh
        val resIdx = RES_PRESET_VALUES.indexOf(currentPrefs.resPreset).let { if (it >= 0) it else 0 }
        val updatedLabels = resPresetLabels(physWidth, physHeight)
        if (::selSimpleResolutionPreset.isInitialized) {
            selSimpleResolutionPreset.setOptions(updatedLabels, resIdx)
        }
        if (::selResolutionPreset.isInitialized) {
            selResolutionPreset.setOptions(updatedLabels, resIdx)
        }
        if (::edidAutoSummaryValue.isInitialized) {
            val (tw, th) = currentPrefs.resolveTargetResolution(physWidth, physHeight)
            val thz = currentPrefs.resolveTargetRefreshHz()
            val vrrLabel = if (currentPrefs.vrrEnabled) "VRR 24–120 Hz" else "$thz Hz"
            edidAutoSummaryValue.text = "$tw\u00d7$th @ $thz Hz • $vrrLabel"
        }
        if (::checklistExtendBullet.isInitialized) {
            checklistExtendBullet.text = AppStrings.tr(
                "\u2022 Full Native Aspect (Win+P): Choose Extend in Windows Win + P (instead of Duplicate) so Windows sends your device's native EDID resolution (${physWidth}\u00d7${physHeight}) cleanly.",
                "\u2022 Proporção Nativa Total (Win+P): Escolha Estender no Win + P do Windows (em vez de Duplicar) para que o Windows envie a resolução EDID nativa do dispositivo (${physWidth}\u00d7${physHeight})."
            )
        }
    }

    fun setDefaultDeviceName(name: String) {
        val clean = name.trim().ifBlank { SinkPreferences.DEFAULT_DEVICE_NAME }
        defaultDeviceName = clean
        if (::inpDeviceName.isInitialized) {
            inpDeviceName.hint = clean
        }
    }

    fun getNavigationState(): Pair<String, String?> =
        currentPage.name to activeSettingsCategory?.name

    fun restoreNavigationState(pageName: String?, categoryName: String?) {
        val page = pageName?.let { runCatching { DashboardPage.valueOf(it) }.getOrNull() } ?: return
        val cat = categoryName?.let { runCatching { SettingsCategory.valueOf(it) }.getOrNull() }
        setDashboardPage(page)
        if (page == DashboardPage.SETTINGS && cat != null) {
            openSettingsCategory(cat)
        }
    }

    private fun isDiagnosticsVisible(): Boolean {
        return isAttachedToWindow &&
            visibility == View.VISIBLE &&
            currentPage == DashboardPage.SETTINGS &&
            activeSettingsCategory == SettingsCategory.DIAGNOSTICS &&
            builtSettingsCategories.contains(SettingsCategory.DIAGNOSTICS)
    }

    private fun isStatsDrawerVisible(): Boolean {
        return isAttachedToWindow &&
            visibility == View.VISIBLE &&
            currentPage != DashboardPage.PAIRING &&
            statsDrawerExpanded &&
            ::statsDrawerBox.isInitialized
    }

    private fun scheduleDiagnosticsRefresh(immediate: Boolean = false) {
        removeCallbacks(diagRefreshRunnable)
        if (!isDiagnosticsVisible() && !isStatsDrawerVisible()) {
            diagRefreshScheduled = false
            return
        }
        if (immediate) {
            callbacks?.onRequestFreshDiagnostics()
        }
        diagRefreshScheduled = true
        postDelayed(diagRefreshRunnable, 1000L)
    }

    private fun cancelDiagnosticsRefresh() {
        removeCallbacks(diagRefreshRunnable)
        diagRefreshScheduled = false
    }

    fun onDashboardVisibilityChanged(visible: Boolean) {
        if (visible) {
            if (pendingStateRender) {
                latestState?.let { renderState(it) }
            }
            if (currentPage == DashboardPage.SETTINGS && logsDirty && isLogViewVisible()) {
                scheduleLogUiRefresh(immediate = true, scrollToBottom = true)
            }
            if (isDiagnosticsVisible() || isStatsDrawerVisible()) {
                latestState?.let {
                    if (isDiagnosticsVisible()) renderLiveDiagnostics(it)
                    if (isStatsDrawerVisible()) renderStatsDrawer(it)
                }
                scheduleDiagnosticsRefresh(immediate = true)
            }
        } else {
            cancelDiagnosticsRefresh()
            receiverPopupWindow?.dismiss()
            receiverPopupWindow = null
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this) {
            onDashboardVisibilityChanged(visibility == View.VISIBLE)
        }
    }

    override fun onDetachedFromWindow() {
        cancelDiagnosticsRefresh()
        receiverPopupWindow?.dismiss()
        receiverPopupWindow = null
        super.onDetachedFromWindow()
    }

    fun setPermissionStates(notificationsGranted: Boolean, wifiGranted: Boolean) {
        if (notifPermGranted == notificationsGranted && wifiPermGranted == wifiGranted) return
        notifPermGranted = notificationsGranted
        wifiPermGranted = wifiGranted
        if (pairingPageBuilt) {
            updatePairingPermissionsUi()
        }
    }

    fun setBatteryState(percent: Int, charging: Boolean) {
        batteryPercent = percent.coerceIn(0, 100)
        batteryCharging = charging
        if (::statValBattery.isInitialized && isStatsDrawerVisible()) {
            val chgTag = if (batteryCharging) " (${AppStrings.tr("Chg", "Carreg.")})" else ""
            statValBattery.text = "${batteryPercent}%$chgTag"
        }
    }

    private fun isWfdP2pActive(state: MiracastForegroundService.UiStateSnapshot): Boolean {
        return state.strategy == "SHELL_SET_WFD_INFO" ||
            state.strategy == "ROOT_SET_WFD_INFO" ||
            state.strategy == "DIRECT_SET_WFD_INFO" ||
            state.strategy == "SHELL_VENDOR_ELEMENTS_WFD_IE" ||
            (state.strategy == "UNSUPPORTED_STOCK_WFD_BEACON" && state.sinkActive && state.shellDaemonConnected)
    }

    private fun hasRealWfdError(state: MiracastForegroundService.UiStateSnapshot): Boolean {
        return state.error.isNotBlank() && state.strategy != "UNSUPPORTED_STOCK_WFD_BEACON"
    }

    private fun updateAccessControlButtonLabel(prefs: SinkPreferences.Snapshot) {
        if (!::btnManageAccessLists.isInitialized) return
        val allowCount = ConnectionAccessStore.parse(prefs.allowedPeersData).size
        val denyCount = ConnectionAccessStore.parse(prefs.deniedPeersData).size
        btnManageAccessLists.text = AppStrings.tr(
            "Manage Allowed / Denied PCs (Allowed: $allowCount, Denied: $denyCount)",
            "Gerenciar PCs Permitidos / Bloqueados (Permitidos: $allowCount, Bloqueados: $denyCount)"
        )
    }

    private fun isLikelyP2pIp(ip: String): Boolean {
        return ip.startsWith("192.168.137.") || ip.startsWith("192.168.49.")
    }

    private fun statusBallColor(sessionState: String): Int = if (UiTheme.isLight) {
        when (sessionState) {
            "STREAMING" -> Color.parseColor("#16A34A")
            "CONNECTING" -> Color.parseColor("#2563EB")
            "ADVERTISING" -> Color.parseColor("#D97706")
            else -> Color.parseColor("#64748B")
        }
    } else {
        when (sessionState) {
            "STREAMING" -> Color.parseColor("#81C995")
            "CONNECTING" -> Color.parseColor("#8AB4F8")
            "ADVERTISING" -> Color.parseColor("#FDD663")
            else -> Color.parseColor("#7C808A")
        }
    }

    private fun shortenStatsDecoder(raw: String): String {
        val c = raw.trim().substringBefore(' ')
        if (c.isEmpty()) return "-"
        return c
            .replace("OMX.qcom.video.decoder.", "HW:qcom.", ignoreCase = true)
            .replace("OMX.Exynos.avc.dec", "HW:exynos.avc", ignoreCase = true)
            .replace("OMX.MTK.VIDEO.DECODER.", "HW:mtk.", ignoreCase = true)
            .replace("c2.qti.avc.decoder.low_latency", "HW:qti.avc.ll", ignoreCase = true)
            .replace("c2.qti.avc.decoder", "HW:qti.avc", ignoreCase = true)
            .replace("c2.qti.hevc.decoder.low_latency", "HW:qti.hevc.ll", ignoreCase = true)
            .replace("c2.qti.hevc.decoder", "HW:qti.hevc", ignoreCase = true)
            .replace("c2.android.", "SW:c2.", ignoreCase = true)
            .replace("OMX.google.", "SW:google.", ignoreCase = true)
            .replace(".decoder", "", ignoreCase = true)
            .take(18)
    }

    private fun shortPresetDisplay(raw: String): String = when (raw.trim().lowercase(Locale.US)) {
        "max_quality" -> AppStrings.tr("Quality", "Qualidade")
        "mid_balanced" -> AppStrings.tr("Balanced", "Balanceado")
        "game_mode" -> AppStrings.tr("Fast", "Rápido")
        "custom" -> AppStrings.tr("Custom", "Personalizado")
        else -> raw
    }

    private fun renderStatsDrawer(state: MiracastForegroundService.UiStateSnapshot) {
        if (!::statsDrawerBox.isInitialized) return
        val streaming = state.sessionState == "STREAMING"
        statValFps.text = if (streaming) "${state.nativeFps} fps" else "-"
        statValBitrate.text = if (streaming) String.format(Locale.US, "%.1f Mbps", state.liveBitrateMbps) else "-"
        statValLoss.text = if (streaming) {
            if (state.livePacketLossPercent < 0.05) "0% (L:0%)" else String.format(Locale.US, "%.1f%%", state.livePacketLossPercent)
        } else {
            "-"
        }
        statValProfile.text = if (streaming) state.negotiatedStreamProfile.ifBlank { "H.264 High" } else "-"
        statValPreset.text = shortPresetDisplay(state.streamPreset)
        statValCodec.text = if (streaming) shortenStatsDecoder(state.activeDecoderCodec) else AppStrings.tr("Standby", "Em espera")
        val rateTag = "${state.edidRefreshHz}Hz ${if (state.vrrEnabled) "VRR" else AppStrings.tr("Fixed", "Fixo")}"
        statValSize.text = if (streaming && state.videoWidth > 16 && state.videoHeight > 16) {
            "${state.videoWidth}\u00d7${state.videoHeight} · $rateTag"
        } else {
            "EDID ${state.edidWidth}\u00d7${state.edidHeight} · $rateTag"
        }
        statValInput.text = when {
            !streaming -> "-"
            state.uibcInputAllowed -> AppStrings.tr("✓ Allowed (ON)", "✓ Permitido (ON)")
            else -> AppStrings.tr("! OFF (Win+K)", "! Desl. (Win+K)")
        }
        statValInput.setTextColor(
            when {
                !streaming -> UiTheme.onSurfaceMuted
                state.uibcInputAllowed -> UiTheme.good
                else -> UiTheme.warn
            }
        )
        statValBattery.text = if (batteryPercent >= 0) {
            "${batteryPercent}%${if (batteryCharging) " (${AppStrings.tr("Chg", "Carreg.")})" else ""}"
        } else {
            "--%"
        }
    }

    private fun renderLiveDiagnostics(state: MiracastForegroundService.UiStateSnapshot) {
        if (!::kvState.isInitialized) return
        val targetName = currentPrefs.deviceName.ifBlank { state.configuredDeviceName.ifBlank { defaultDeviceName } }
        kvState.text = state.sessionState
        kvStrategy.text = if (state.activeSourceIp.isNotBlank()) {
            if (isLikelyP2pIp(state.activeSourceIp)) {
                "Wi-Fi Direct P2P (${state.strategy})"
            } else {
                "Wi-Fi LAN / MS-MICE (${state.strategy})"
            }
        } else {
            state.strategy
        }
        val reported = state.reportedDeviceName.trim()
        kvReportedName.text = when {
            reported.isBlank() -> targetName
            reported == targetName -> reported
            else -> AppStrings.tr("$reported (want: $targetName)", "$reported (desejado: $targetName)")
        }
        val lanBase = state.localLanIp.ifBlank { "-" }
        kvLanIp.text = if (!state.enableMice) {
            "$lanBase (${AppStrings.tr("LAN blocked; P2P only", "LAN bloqueada; somente P2P")})"
        } else {
            "$lanBase (RTSP :${state.rtspPort}, MICE :${state.micePort})"
        }
        kvSourceIp.text = if (state.activeSourceIp.isBlank()) {
            "-"
        } else if (state.activePeerName.isNotBlank()) {
            "${state.activeSourceIp} (${state.activePeerName})"
        } else {
            state.activeSourceIp
        }
        kvUibc.text = when {
            state.uibcConnected && state.uibcSummary.isNotBlank() -> {
                val cleanSummary = state.uibcSummary.removePrefix("Connected ").trim()
                val noWinAck = state.uibcSummary.contains("Rx=0") &&
                    !state.uibcSummary.contains("K=0") &&
                    !state.uibcSummary.contains("InOnly")
                if (noWinAck) {
                    AppStrings.tr(
                        "Connected ($cleanSummary); awaiting Windows confirmation (check Win+K 'Allow input')",
                        "Conectado ($cleanSummary), aguardando retorno do Windows (verifique 'Permitir entrada' no Win+K)"
                    )
                } else {
                    AppStrings.tr("Connected ($cleanSummary)", "Conectado ($cleanSummary)")
                }
            }
            state.uibcConnected && state.uibcHidc -> AppStrings.tr("Connected (HIDC Pen + Touch)", "Conectado (HIDC Caneta + Toque)")
            state.uibcConnected -> AppStrings.tr("Connected (Generic Touch)", "Conectado (Toque Genérico)")
            else -> AppStrings.tr("Waiting for Miracast session", "Aguardando sessão Miracast")
        }
        val decLabel = state.activeDecoderCodec.ifBlank { "Hardware Codec2" }
        kvDecoder.text = "$decLabel | ${state.negotiatedStreamProfile} | ${state.streamPreset} | pacing=${state.framePacingMode}"
        val rateTag = "${state.edidRefreshHz}Hz ${if (state.vrrEnabled) "VRR" else AppStrings.tr("Fixed", "Fixo")}"
        kvVideoDim.text = if (state.videoWidth > 16 && state.videoHeight > 16) {
            val mbpsTag = String.format(Locale.US, "%.1f Mbps", state.liveBitrateMbps)
            val lossTag = if (state.livePacketLossPercent < 0.05) {
                "L:0%"
            } else {
                String.format(Locale.US, "L:%.1f%%", state.livePacketLossPercent)
            }
            "${state.videoWidth} \u00d7 ${state.videoHeight} @ ${state.nativeFps} fps • $mbpsTag • $lossTag ($rateTag)"
        } else {
            "EDID ${state.edidWidth}\u00d7${state.edidHeight} ($rateTag)"
        }
        kvAudio.text = if (state.audioEnabled) {
            "Native AudioTrack (${state.audioCodecPref.uppercase(Locale.US)} / ${state.audioLatencyMode})"
        } else {
            AppStrings.tr("Muted (tap Brightness/Audio bar)", "Mudo (use a barra flutuante)")
        }
    }

    fun applyPrefs(prefs: SinkPreferences.Snapshot) {
        currentPrefs = prefs
        suppressUiSync = true
        try {
            if (::chkSimpleAllowWinResHz.isInitialized) {
                chkSimpleAllowWinResHz.isChecked = !prefs.strictSingleOptionMode
            }
            if (::chkSimpleMaxAudioQuality.isInitialized) {
                chkSimpleMaxAudioQuality.isChecked = prefs.maxAudioQuality
            }
            val resIdx = RES_PRESET_VALUES.indexOf(prefs.resPreset).let { if (it >= 0) it else 0 }
            if (::selSimpleResolutionPreset.isInitialized && selSimpleResolutionPreset.selectedItemPosition != resIdx) {
                selSimpleResolutionPreset.setSelection(resIdx, false)
            }

            if (customPageBuilt) {
                if (::chkStartWithInputEnabled.isInitialized) {
                    chkStartWithInputEnabled.isChecked = prefs.startWithInputEnabled
                }
                if (::selFramePacingMode.isInitialized) {
                    val paceIdx = FRAME_PACING_VALUES.indexOf(prefs.framePacingMode).let { if (it >= 0) it else 0 }
                    if (selFramePacingMode.selectedItemPosition != paceIdx) {
                        selFramePacingMode.setSelection(paceIdx, false)
                    }
                }
                if (::selIdrKeepAliveMs.isInitialized) {
                    val idrIdx = IDR_KEEPALIVE_VALUES.indexOf(prefs.idrKeepAliveMs).let { if (it >= 0) it else 2 }
                    if (selIdrKeepAliveMs.selectedItemPosition != idrIdx) {
                        selIdrKeepAliveMs.setSelection(idrIdx, false)
                    }
                }
                if (::selPacketLossMode.isInitialized) {
                    val lossIdx = PACKET_LOSS_MODE_VALUES.indexOf(prefs.packetLossRecoveryMode).let { if (it >= 0) it else 0 }
                    if (selPacketLossMode.selectedItemPosition != lossIdx) {
                        selPacketLossMode.setSelection(lossIdx, false)
                    }
                }
                if (::selPreferredDecoder.isInitialized) {
                    val decIdx = PREFERRED_DECODER_VALUES.indexOf(prefs.preferredDecoder).let { if (it >= 0) it else 0 }
                    if (selPreferredDecoder.selectedItemPosition != decIdx) {
                        selPreferredDecoder.setSelection(decIdx, false)
                    }
                }
                if (::chkStrictSingleOption.isInitialized) {
                    chkStrictSingleOption.isChecked = prefs.strictSingleOptionMode
                }
                if (::selResolutionPreset.isInitialized && selResolutionPreset.selectedItemPosition != resIdx) {
                    selResolutionPreset.setSelection(resIdx, false)
                }
                if (::selRefreshHz.isInitialized) {
                    val hzIdx = REFRESH_HZ_VALUES.indexOf(prefs.refreshHzPreset).let { if (it >= 0) it else 3 }
                    if (selRefreshHz.selectedItemPosition != hzIdx) {
                        selRefreshHz.setSelection(hzIdx, false)
                    }
                }
                if (::chkVrrEnabled.isInitialized) {
                    chkVrrEnabled.isChecked = prefs.vrrEnabled
                }
                val codecMaskIdx = CUSTOM_CODEC_MASK_VALUES.indexOf(prefs.customCodecMask).let { if (it >= 0) it else 0 }
                if (::selCustomCodecMask.isInitialized && selCustomCodecMask.selectedItemPosition != codecMaskIdx) {
                    selCustomCodecMask.setSelection(codecMaskIdx, false)
                }
                val levelIdx = CUSTOM_LEVEL_VALUES.indexOf(prefs.customLevelHex.uppercase(Locale.US)).let { if (it >= 0) it else 0 }
                if (::selCustomLevel.isInitialized && selCustomLevel.selectedItemPosition != levelIdx) {
                    selCustomLevel.setSelection(levelIdx, false)
                }
                val msLatIdx = CUSTOM_MS_LATENCY_VALUES.indexOf(prefs.customMsLatencyMode).let { if (it >= 0) it else 2 }
                if (::selCustomMsLatency.isInitialized && selCustomMsLatency.selectedItemPosition != msLatIdx) {
                    selCustomMsLatency.setSelection(msLatIdx, false)
                }
                val bitrateIdx = CUSTOM_MAX_BITRATE_VALUES.indexOf(prefs.customMaxBitrateMbps).let { if (it >= 0) it else 3 }
                if (::selCustomMaxBitrate.isInitialized && selCustomMaxBitrate.selectedItemPosition != bitrateIdx) {
                    selCustomMaxBitrate.setSelection(bitrateIdx, false)
                }
                val wfdLatIdx = CUSTOM_WFD_LATENCY_VALUES.indexOf(prefs.customWfdLatencyHex.uppercase(Locale.US)).let { if (it >= 0) it else 0 }
                if (::selCustomWfdLatency.isInitialized && selCustomWfdLatency.selectedItemPosition != wfdLatIdx) {
                    selCustomWfdLatency.setSelection(wfdLatIdx, false)
                }
                if (::selRtcpFeedbackMode.isInitialized) {
                    val rtcpIdx = RTCP_FEEDBACK_VALUES.indexOf(prefs.rtcpFeedbackMode).let { if (it >= 0) it else 0 }
                    if (selRtcpFeedbackMode.selectedItemPosition != rtcpIdx) {
                        selRtcpFeedbackMode.setSelection(rtcpIdx, false)
                    }
                }
                val sliceIdx = CUSTOM_SLICE_VALUES.indexOf(prefs.customSliceEncoding.uppercase(Locale.US)).let { if (it >= 0) it else 0 }
                if (::selCustomSliceEncoding.isInitialized && selCustomSliceEncoding.selectedItemPosition != sliceIdx) {
                    selCustomSliceEncoding.setSelection(sliceIdx, false)
                }
                val vfrIdx = CUSTOM_VFR_VALUES.indexOf(prefs.customVfrFpsCtl.uppercase(Locale.US)).let { if (it >= 0) it else 0 }
                if (::selCustomVfrFpsCtl.isInitialized && selCustomVfrFpsCtl.selectedItemPosition != vfrIdx) {
                    selCustomVfrFpsCtl.setSelection(vfrIdx, false)
                }
                if (::chkCustomFormatChange.isInitialized) {
                    chkCustomFormatChange.isChecked = prefs.customFormatChange
                }
                val transIdx = CUSTOM_TRANSPORT_VALUES.indexOf(prefs.customTransportMode).let { if (it >= 0) it else 0 }
                if (::selCustomTransport.isInitialized && selCustomTransport.selectedItemPosition != transIdx) {
                    selCustomTransport.setSelection(transIdx, false)
                }
                val audioIdx = AUDIO_VALUES.indexOf(prefs.audioCodecPref).let { if (it >= 0) it else 0 }
                if (::selAudioCodec.isInitialized && selAudioCodec.selectedItemPosition != audioIdx) {
                    selAudioCodec.setSelection(audioIdx, false)
                }
                val audioLatIdx = AUDIO_LATENCY_VALUES.indexOf(prefs.audioLatencyMode).let { if (it >= 0) it else 1 }
                if (::selAudioLatency.isInitialized && selAudioLatency.selectedItemPosition != audioLatIdx) {
                    selAudioLatency.setSelection(audioLatIdx, false)
                }
            }

            if (settingsPageBuilt) {
                if (::selAppLanguage.isInitialized) {
                    val langIdx = APP_LANGUAGE_VALUES.indexOf(prefs.appLanguage).let { if (it >= 0) it else 0 }
                    if (selAppLanguage.selectedItemPosition != langIdx) {
                        selAppLanguage.setSelection(langIdx, false)
                    }
                }
                if (::selAppTheme.isInitialized) {
                    val themeIdx = APP_THEME_VALUES.indexOf(prefs.appTheme).let { if (it >= 0) it else 0 }
                    if (selAppTheme.selectedItemPosition != themeIdx) {
                        selAppTheme.setSelection(themeIdx, false)
                    }
                }
                if (::inpDeviceName.isInitialized && !inpDeviceName.hasFocus() && inpDeviceName.text.toString() != prefs.deviceName) {
                    inpDeviceName.setText(prefs.deviceName)
                }
                if (::chkSettingsPersistSound.isInitialized) {
                    chkSettingsPersistSound.isChecked = prefs.persistSoundEnabled
                }
                if (::selScreenFitMode.isInitialized) {
                    val fitIdx = SCREEN_FIT_VALUES.indexOf(prefs.screenFitMode).let { if (it >= 0) it else 0 }
                    if (selScreenFitMode.selectedItemPosition != fitIdx) {
                        selScreenFitMode.setSelection(fitIdx, false)
                    }
                }
                if (::chkPortraitEdidEnabled.isInitialized) {
                    chkPortraitEdidEnabled.isChecked = prefs.portraitEdidEnabled
                }
                if (::edidAutoSummaryValue.isInitialized) {
                    val (tw, th) = prefs.resolveTargetResolution(physWidth, physHeight)
                    val thz = prefs.resolveTargetRefreshHz()
                    val vrrLabel = if (prefs.vrrEnabled) {
                        "VRR 24–120 Hz"
                    } else {
                        AppStrings.tr("Fixed $thz Hz", "Fixo $thz Hz")
                    }
                    edidAutoSummaryValue.text = "$tw\u00d7$th @ $thz Hz • $vrrLabel"
                }

                if (::selInputMode.isInitialized) {
                    val inputIdx = INPUT_MODE_VALUES.indexOf(prefs.inputMode).let { if (it >= 0) it else 0 }
                    if (selInputMode.selectedItemPosition != inputIdx) {
                        selInputMode.setSelection(inputIdx, false)
                    }
                }
                refreshSpenButtonOptions(prefs)
                if (::penPressureCurveCard.isInitialized) {
                    penPressureCurveCard.setCurve(PenPressureCurve.parse(prefs.spenPressureCurve))
                }
                if (::chkShowPenCursor.isInitialized) {
                    chkShowPenCursor.isChecked = prefs.showPenCursor
                }
                if (::selKbdMouseMode.isInitialized) {
                    val kmIdx = KBD_MOUSE_MODE_VALUES.indexOf(prefs.kbdMouseMode).let { if (it >= 0) it else 0 }
                    if (selKbdMouseMode.selectedItemPosition != kmIdx) {
                        selKbdMouseMode.setSelection(kmIdx, false)
                    }
                }
                if (::selControllerMode.isInitialized) {
                    val ctrlIdx = CONTROLLER_MODE_VALUES.indexOf(prefs.controllerMode).let { if (it >= 0) it else 0 }
                    if (selControllerMode.selectedItemPosition != ctrlIdx) {
                        selControllerMode.setSelection(ctrlIdx, false)
                    }
                }
                if (::chkShowAndroidMouseCursor.isInitialized) {
                    chkShowAndroidMouseCursor.isChecked = prefs.showAndroidMouseCursor
                }
                if (::chkMouseCapture.isInitialized) {
                    chkMouseCapture.isChecked = prefs.autoCaptureMouse
                }
                if (::chkOverrideVolumeButtons.isInitialized) {
                    chkOverrideVolumeButtons.isChecked = prefs.overrideVolumeButtons
                }
                if (::chkShowVolumeOsd.isInitialized) {
                    chkShowVolumeOsd.isChecked = prefs.showVolumeOsd
                    chkShowVolumeOsd.isEnabled = prefs.overrideVolumeButtons
                }

                if (::selToolbarStyle.isInitialized) {
                    val tbStyleIdx = TOOLBAR_STYLE_VALUES.indexOf(prefs.toolbarStyle).let { if (it >= 0) it else 0 }
                    selToolbarStyle.setSelection(tbStyleIdx, false)
                }
                if (::selToolbarIdle.isInitialized) {
                    val tbIdleIdx = TOOLBAR_IDLE_VALUES.indexOf(prefs.toolbarIdle).let { if (it >= 0) it else 0 }
                    selToolbarIdle.setSelection(tbIdleIdx, false)
                }
                if (::chkEnableBrightnessTools.isInitialized) {
                    chkEnableBrightnessTools.isChecked = prefs.enableBrightnessTools
                }
                if (::shortcutDockSummaryCard.isInitialized) {
                    val customCmds = getCustomCommandsList(prefs)
                    shortcutDockSummaryCard.render(
                        ShortcutDockConfig.parse(prefs.shortcutDockLayout, customCmds),
                        prefs.audioLatencyMode == "safe",
                        customCmds
                    )
                }
                if (::chkStatsBar.isInitialized) chkStatsBar.isChecked = prefs.statsBarEnabled
                if (::chkStatsShowFps.isInitialized) {
                    chkStatsShowFps.isChecked = prefs.statsShowFps
                    chkStatsShowFps.isEnabled = prefs.statsBarEnabled
                }
                if (::chkStatsShowBitrate.isInitialized) {
                    chkStatsShowBitrate.isChecked = prefs.statsShowBitrate
                    chkStatsShowBitrate.isEnabled = prefs.statsBarEnabled
                }
                if (::chkStatsShowLoss.isInitialized) {
                    chkStatsShowLoss.isChecked = prefs.statsShowLoss
                    chkStatsShowLoss.isEnabled = prefs.statsBarEnabled
                }
                if (::chkStatsShowProfile.isInitialized) {
                    chkStatsShowProfile.isChecked = prefs.statsShowProfile
                    chkStatsShowProfile.isEnabled = prefs.statsBarEnabled
                }
                if (::chkStatsShowPreset.isInitialized) {
                    chkStatsShowPreset.isChecked = prefs.statsShowPreset
                    chkStatsShowPreset.isEnabled = prefs.statsBarEnabled
                }
                if (::chkStatsShowCodec.isInitialized) {
                    chkStatsShowCodec.isChecked = prefs.statsShowCodec
                    chkStatsShowCodec.isEnabled = prefs.statsBarEnabled
                }
                if (::chkStatsShowInput.isInitialized) {
                    chkStatsShowInput.isChecked = prefs.statsShowInput
                    chkStatsShowInput.isEnabled = prefs.statsBarEnabled
                }
                if (::chkStatsShowBattery.isInitialized) {
                    chkStatsShowBattery.isChecked = prefs.statsShowBattery
                    chkStatsShowBattery.isEnabled = prefs.statsBarEnabled
                }
                if (::chkOledBurnInGuard.isInitialized) chkOledBurnInGuard.isChecked = prefs.oledBurnInGuard

                if (::selP2pBand.isInitialized) {
                    val bandIdx = BAND_VALUES.indexOf(prefs.p2pBand).let { if (it >= 0) it else 0 }
                    if (selP2pBand.selectedItemPosition != bandIdx) {
                        selP2pBand.setSelection(bandIdx, false)
                    }
                }
                if (::chkCreateGroup.isInitialized) chkCreateGroup.isChecked = prefs.createGroup
                if (::chkMice.isInitialized) chkMice.isChecked = prefs.enableMice
                if (::chkBuiltInMdns.isInitialized) {
                    chkBuiltInMdns.isChecked = prefs.preferBuiltInMdns
                    chkBuiltInMdns.isEnabled = prefs.enableMice
                }
                if (::chkRememberLastPc.isInitialized) {
                    chkRememberLastPc.isChecked = prefs.rememberLastPc
                }
                if (::btnReconnectLastPc.isInitialized) {
                    if (prefs.rememberLastPc && prefs.lastPcIp.isNotBlank()) {
                        val label = prefs.lastPcName.ifBlank { prefs.lastPcIp }
                        btnReconnectLastPc.text = AppStrings.tr(
                            "Reconnect Last PC ($label :${prefs.lastPcPort})",
                            "Reconectar Último PC ($label :${prefs.lastPcPort})"
                        )
                        btnReconnectLastPc.visibility = View.VISIBLE
                    } else {
                        btnReconnectLastPc.visibility = View.GONE
                    }
                }
                if (::chkConnectionAccessControl.isInitialized) {
                    chkConnectionAccessControl.isChecked = prefs.connectionAccessControlEnabled
                }
                updateAccessControlButtonLabel(prefs)
                if (::inpDirectIp.isInitialized && !inpDirectIp.hasFocus() && inpDirectIp.text.toString() != prefs.directIp) {
                    inpDirectIp.setText(prefs.directIp)
                }
            }

            updatePresetSummariesUi(prefs)
        } finally {
            suppressUiSync = false
        }
    }

    private fun getCustomCommandsList(prefs: SinkPreferences.Snapshot = currentPrefs): List<CustomCommand> =
        CustomCommandStore.parse(prefs.customCommandsData)

    private fun refreshSpenButtonOptions(prefs: SinkPreferences.Snapshot) {
        if (!::selSpenButtonAction.isInitialized) return
        val customCmds = getCustomCommandsList(prefs)
        val baseLabels = spenBtnLabels()
        val values = ArrayList<String>(SPEN_BTN_VALUES.size + customCmds.size).apply {
            addAll(SPEN_BTN_VALUES)
            for (cmd in customCmds) add(cmd.id)
        }
        val labels = ArrayList<String>(baseLabels.size + customCmds.size).apply {
            addAll(baseLabels)
            for (cmd in customCmds) {
                add(
                    AppStrings.tr(
                        "Custom: ${cmd.effectiveLabel()} (${cmd.comboDisplay()})",
                        "Pers.: ${cmd.effectiveLabel()} (${cmd.comboDisplay()})"
                    )
                )
            }
        }
        val penBtnIdx = values.indexOf(prefs.spenButtonAction).let { if (it >= 0) it else 0 }
        selSpenButtonAction.setOptions(labels, penBtnIdx)
    }

    private fun openCustomCommandManager(overrideLayout: DockLayout? = null) {
        val customCmds = getCustomCommandsList(currentPrefs)
        val initialLayout = overrideLayout ?: ShortcutDockConfig.parse(currentPrefs.shortcutDockLayout, customCmds)
        CustomCommandManagerDialog.show(
            context = context,
            initialCommands = customCmds,
            initialLayout = initialLayout,
            initialSpenAction = currentPrefs.spenButtonAction
        ) { nextCommands, nextLayout, nextSpenAction ->
            val serializedCmds = CustomCommandStore.serialize(nextCommands)
            val parsedCmds = CustomCommandStore.parse(serializedCmds)
            val cleanedLayout = ShortcutDockConfig.parse(nextLayout.serialize(), parsedCmds).serialize()
            val cleanedSpen = if (
                CustomCommandStore.isCustomId(nextSpenAction) &&
                CustomCommandStore.findById(parsedCmds, nextSpenAction) == null
            ) {
                "right_click"
            } else {
                nextSpenAction
            }
            if (currentPrefs.customCommandsData != serializedCmds ||
                currentPrefs.shortcutDockLayout != cleanedLayout ||
                currentPrefs.spenButtonAction != cleanedSpen
            ) {
                currentPrefs = currentPrefs.copy(
                    customCommandsData = serializedCmds,
                    shortcutDockLayout = cleanedLayout,
                    spenButtonAction = cleanedSpen
                )
                applyPrefs(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
    }

    private fun updatePresetSummariesUi(prefs: SinkPreferences.Snapshot) {
        val (targetW, targetH) = prefs.resolveTargetResolution(physWidth, physHeight)
        val targetHz = prefs.resolveTargetRefreshHz()
        val cfg = RtspSessionEngine.VideoProfileConfig(
            deviceName = prefs.deviceName,
            edidWidth = targetW,
            edidHeight = targetH,
            edidRefreshHz = targetHz,
            vrrEnabled = prefs.vrrEnabled,
            packetLossRecoveryMode = prefs.packetLossRecoveryMode,
            lowLatencyBaselineOnly = prefs.lowLatencyBaseline,
            audioCodecPref = prefs.audioCodecPref,
            videoCodecProfile = prefs.videoCodecProfile,
            streamPreset = prefs.streamPreset,
            strictSingleOptionMode = prefs.strictSingleOptionMode,
            rtcpFeedbackMode = prefs.rtcpFeedbackMode,
            customCodecMask = prefs.customCodecMask,
            customLevelHex = prefs.customLevelHex,
            customMsLatencyMode = prefs.customMsLatencyMode,
            customMaxBitrateMbps = prefs.customMaxBitrateMbps,
            customWfdLatencyHex = prefs.customWfdLatencyHex,
            customSliceEncoding = prefs.customSliceEncoding,
            customVfrFpsCtl = prefs.customVfrFpsCtl,
            customFormatChange = prefs.customFormatChange,
            customTransportMode = prefs.customTransportMode
        )
        val resolved = RtspSessionEngine.resolveStreamParams(cfg)
        val bitrateMbps = resolved.maxBitrateBps / 1_000_000
        val presetName = when (prefs.streamPreset) {
            "max_quality" -> AppStrings.tr("Quality Mode", "Modo Qualidade")
            "mid_balanced" -> AppStrings.tr("Balanced Mode", "Modo Balanceado")
            "game_mode" -> AppStrings.tr("Fast Mode", "Modo Rápido")
            "custom" -> AppStrings.tr("Custom Mode", "Modo Personalizado")
            else -> AppStrings.tr("Balanced Mode", "Modo Balanceado")
        }
        updateSimpleModeSelectionUi(prefs.streamPreset)
        val inputStartTag = if (prefs.startWithInputEnabled) {
            AppStrings.tr("StartInput=ON", "EntradaInicial=ON")
        } else {
            AppStrings.tr("StartInput=OFF", "EntradaInicial=OFF")
        }
        val modeTag = if (prefs.strictSingleOptionMode) {
            AppStrings.tr("Locked (${targetW}\u00d7${targetH}@${targetHz}Hz)", "Travado (${targetW}\u00d7${targetH}@${targetHz}Hz)")
        } else {
            AppStrings.tr("Send-All 4K / 30–120Hz", "Enviar Tudo 4K / 30–120Hz")
        }
        val lossShort = when (prefs.packetLossRecoveryMode) {
            "drop_corrupted_frame" -> "DropCorrupt"
            "slice_concealment" -> "Conceal+IDR"
            else -> "HoldClean+IDR"
        }
        val decShort = when (prefs.preferredDecoder) {
            "hw_qcom" -> "HW:Qcom"
            "sw_c2" -> "SW:GoogleC2"
            "sw_omx" -> "SW:GoogleOMX"
            else -> "Auto(HW)"
        }
        val idrLabel = if (prefs.streamPreset == "custom") {
            if (prefs.idrKeepAliveMs > 0) "${prefs.idrKeepAliveMs}ms" else AppStrings.tr("Off", "Desl.")
        } else {
            when (prefs.streamPreset) {
                "max_quality" -> "1200ms"
                "mid_balanced" -> "2500ms"
                else -> AppStrings.tr("Off", "Desl.")
            }
        }
        val rtcpShort = if (prefs.rtcpFeedbackMode == "adaptive_rtcp") "Adaptive(RR)" else "Bypass(none)"
        if (::presetActiveDetailText.isInitialized) {
            presetActiveDetailText.text =
                "${AppStrings.tr("Active", "Ativo")}: $presetName • $inputStartTag • $modeTag • Target=${targetW}\u00d7${targetH}@${targetHz}Hz (VRR=${if (prefs.vrrEnabled) "ON" else "OFF"}) • " +
                    "Pacing=${prefs.framePacingMode} • IDR-KeepAlive=$idrLabel • RTCP=$rtcpShort • Decoder=$decShort • Loss=$lossShort • " +
                    "MS-Lat=${resolved.msLatencyMode} • $bitrateMbps Mbps • Codec=${resolved.codecMask} L=${resolved.levelHex} • " +
                    "WFD-Lat=0x${resolved.wfdLatencyHex} • Slice=${resolved.sliceEncodingHex} • VFR=0x${resolved.vfrFpsCtlHex} • " +
                    "Transport=${prefs.customTransportMode.uppercase(Locale.US)} • Audio=${prefs.audioCodecPref.uppercase(Locale.US)}/${prefs.audioLatencyMode}"
        }
        if (::catCustomCore.isInitialized) {
            catCustomCore.subtitleView.text = "$inputStartTag • Pacing=${prefs.framePacingMode} • IDR=$idrLabel • $decShort"
        }
        if (::catCustomRtsp.isInitialized) {
            catCustomRtsp.subtitleView.text =
                "Codec=${resolved.codecMask}, Level=0x${resolved.levelHex}, ${bitrateMbps}M, MS-Lat=${resolved.msLatencyMode}, WFD=0x${resolved.wfdLatencyHex}"
        }
        if (::catCustomAudio.isInitialized) {
            val audioBadge = if (prefs.maxAudioQuality) {
                AppStrings.tr("Max Audio (LPCM + ~120 ms Smooth)", "Áudio Máx. (LPCM + ~120 ms Suave)")
            } else {
                "${prefs.audioCodecPref.uppercase(Locale.US)} / ${prefs.audioLatencyMode}"
            }
            catCustomAudio.subtitleView.text = audioBadge
        }
        if (::summaryGeneral.isInitialized) {
            val langTag = when (prefs.appLanguage) {
                AppStrings.LANG_PT_BR -> "PT-BR"
                AppStrings.LANG_EN -> "EN"
                else -> AppStrings.tr("System", "Sistema")
            }
            val themeTag = when (prefs.appTheme) {
                UiTheme.THEME_LIGHT -> AppStrings.tr("Light", "Claro")
                UiTheme.THEME_DARK -> AppStrings.tr("Dark", "Escuro")
                else -> AppStrings.tr("Auto Theme", "Tema Auto")
            }
            summaryGeneral.text =
                "$langTag • $themeTag • \"${prefs.deviceName}\" • ${AppStrings.tr("Fit", "Ajuste")}=${prefs.screenFitMode}"
        }
        if (::summaryStylus.isInitialized) {
            val customLabel = CustomCommandStore.findById(getCustomCommandsList(prefs), prefs.spenButtonAction)?.effectiveLabel()
            val btnTag = customLabel ?: prefs.spenButtonAction
            val curveTag = when {
                prefs.spenPressureCurve.startsWith("custom", ignoreCase = true) -> AppStrings.tr("Custom", "Personalizada")
                prefs.spenPressureCurve == "soft" -> AppStrings.tr("Soft", "Suave")
                prefs.spenPressureCurve == "firm" -> AppStrings.tr("Firm", "Firme")
                else -> "Normal"
            }
            summaryStylus.text = AppStrings.tr(
                "Mode=${prefs.inputMode} • Btn=$btnTag • Curve=$curveTag",
                "Modo=${prefs.inputMode} • Botão=$btnTag • Curva=$curveTag"
            )
        }
        if (::summaryPeripherals.isInitialized) {
            summaryPeripherals.text = AppStrings.tr(
                "Proto=${prefs.kbdMouseMode} • Gamepad=${prefs.controllerMode} • VolKeys=${if (prefs.overrideVolumeButtons) "ON" else "OFF"}",
                "Proto=${prefs.kbdMouseMode} • Controle=${prefs.controllerMode} • Vol=${if (prefs.overrideVolumeButtons) "ON" else "OFF"}"
            )
        }
        if (::summaryInterface.isInitialized) {
            summaryInterface.text = AppStrings.tr(
                "HUD=${if (prefs.statsBarEnabled) "ON" else "OFF"} (FPS=${prefs.statsShowFps}, Input=${prefs.statsShowInput}, Loss=${prefs.statsShowLoss}) • OLED=${if (prefs.oledBurnInGuard) "ON" else "OFF"}",
                "HUD=${if (prefs.statsBarEnabled) "ON" else "OFF"} (FPS=${prefs.statsShowFps}, Entr=${prefs.statsShowInput}, Perda=${prefs.statsShowLoss}) • OLED=${if (prefs.oledBurnInGuard) "ON" else "OFF"}"
            )
        }
        if (::summaryNetwork.isInitialized) {
            val lanTag = if (prefs.enableMice) AppStrings.tr("LAN=ON", "LAN=LIG") else AppStrings.tr("P2P Only", "Só P2P")
            val aclTag = if (prefs.connectionAccessControlEnabled) AppStrings.tr("AccessCtrl=ON", "CtrlAcesso=LIG") else AppStrings.tr("AccessCtrl=OFF", "CtrlAcesso=DESL")
            summaryNetwork.text = "${prefs.p2pBand} • $lanTag • $aclTag"
        }
        if (::summaryDiagnostics.isInitialized) {
            val stLabel = latestState?.sessionState ?: "IDLE"
            summaryDiagnostics.text = AppStrings.tr(
                "Live Telemetry ($stLabel) • Win11 Checklist • Logs (${logEntries.size})",
                "Telemetria ($stLabel) • Guia Win11 • Logs (${logEntries.size})"
            )
        }
    }

    private fun renderTopStatusCard(
        state: MiracastForegroundService.UiStateSnapshot,
        setupReady: Boolean,
        wfdBeaconActive: Boolean
    ) {
        if (!::statusFullBox.isInitialized) return
        val st = state.sessionState
        val isStreaming = (st == "STREAMING")
        val isConnecting = (st == "CONNECTING")
        val isConnectedOrLinking = isStreaming || isConnecting
        val isIdle = !state.sinkActive && st == "IDLE"

        val useSlim = (currentPage == DashboardPage.CUSTOM || currentPage == DashboardPage.SETTINGS) &&
            !detailsExpandedOnOtherTab
        statusFullBox.visibility = if (useSlim) View.GONE else View.VISIBLE
        statusSlimBox.visibility = if (useSlim) View.VISIBLE else View.GONE

        val dotColor = statusBallColor(st)
        (statusDotFull.background as? GradientDrawable)?.setColor(dotColor)
        (statusDotSlim.background as? GradientDrawable)?.setColor(dotColor)

        val fullStatusLabel = when (st) {
            "STREAMING" -> AppStrings.tr("Connected & Mirroring", "Conectado e Espelhando")
            "CONNECTING" -> AppStrings.tr("Connecting to PC...", "Conectando ao PC...")
            "ADVERTISING" -> AppStrings.tr("Waiting for PC (Win+K)", "Aguardando PC (Win+K)")
            else -> AppStrings.tr("Receiver Off (Stopped)", "Receptor Desligado")
        }
        statusTitleFull.text = fullStatusLabel
        statusTitleSlim.text = if (isConnectedOrLinking) {
            state.activePeerName.ifBlank { state.activeSourceIp.ifBlank { AppStrings.tr("Mirroring", "Espelhando") } }
        } else {
            fullStatusLabel
        }

        val linkLabel: String
        val linkMuted: Boolean
        when {
            isIdle -> {
                linkLabel = AppStrings.tr("Offline", "Offline")
                linkMuted = true
            }
            isConnectedOrLinking -> {
                linkLabel = if (isLikelyP2pIp(state.activeSourceIp)) {
                    "Wi-Fi Direct P2P"
                } else {
                    "Wi-Fi LAN"
                }
                linkMuted = false
            }
            wfdBeaconActive -> {
                linkLabel = "Wi-Fi Direct P2P"
                linkMuted = false
            }
            currentPrefs.enableMice -> {
                linkLabel = "Wi-Fi LAN (MS-MICE)"
                linkMuted = false
            }
            else -> {
                linkLabel = AppStrings.tr("Direct IP / P2P", "IP Direto / P2P")
                linkMuted = false
            }
        }
        for (pill in arrayOf(statusLinkPillFull, statusLinkPillSlim)) {
            pill.text = linkLabel
            pill.setTextColor(if (linkMuted) UiTheme.onSurfaceMuted else UiTheme.onSurface)
            pill.background = roundRect(UiTheme.surfaceHigh, dp(999).toFloat(), UiTheme.outlineSoft, dp(1))
        }

        val inputVisibility = if (isStreaming) View.VISIBLE else View.GONE
        val inputLabel = if (state.uibcInputAllowed) {
            AppStrings.tr("✓ Windows Input: ON", "✓ Entrada Windows: ON")
        } else {
            AppStrings.tr("! Input OFF (Win+K)", "! Entrada Desl. (Win+K)")
        }
        val inputBg = if (state.uibcInputAllowed) UiTheme.goodContainer else UiTheme.warnContainer
        val inputFg = if (state.uibcInputAllowed) UiTheme.good else UiTheme.warn
        for (pill in arrayOf(statusInputPillFull, statusInputPillSlim)) {
            pill.visibility = inputVisibility
            if (isStreaming) {
                pill.text = inputLabel
                pill.setTextColor(inputFg)
                pill.background = roundRect(inputBg, dp(999).toFloat(), inputFg, dp(1))
            }
        }

        val tabletName = state.reportedDeviceName.trim().ifBlank {
            currentPrefs.deviceName.ifBlank { state.configuredDeviceName.ifBlank { defaultDeviceName } }
        }
        val lanIp = state.localLanIp.ifBlank { "-" }
        if (isConnectedOrLinking) {
            pcCardName.text = state.activePeerName.ifBlank { state.activeSourceIp.ifBlank { "Windows PC" } }
            pcCardIp.text = state.activeSourceIp.ifBlank { "-" }
            pcCardSub.text = if (isLikelyP2pIp(state.activeSourceIp)) {
                AppStrings.tr("Direct Wi-Fi P2P Peer", "Par Direto Wi-Fi P2P")
            } else {
                AppStrings.tr("Wi-Fi LAN Stream Peer", "Par Wi-Fi LAN")
            }
        } else {
            pcCardName.text = if (isIdle) AppStrings.tr("Receiver Stopped", "Receptor Parado") else AppStrings.tr("No PC Connected", "Nenhum PC Conectado")
            pcCardIp.text = "-"
            pcCardSub.text = if (isIdle) {
                AppStrings.tr("Start Receiver to accept Win+K", "Inicie o Receptor para usar Win+K")
            } else {
                AppStrings.tr("Ready for Win+K or Direct IP", "Pronto para Win+K ou IP Direto")
            }
        }
        tabletCardName.text = tabletName
        tabletCardIp.text = if (isIdle) "$lanIp (${AppStrings.tr("Idle", "Inativo")})" else "$lanIp · :${state.rtspPort}"
        tabletCardSub.text = when {
            isIdle -> AppStrings.tr("Advertising OFF", "Anúncio DESL.")
            currentPrefs.enableMice -> AppStrings.tr("P2P + MS-MICE Active", "P2P + MS-MICE Ativos")
            else -> AppStrings.tr("Wi-Fi Direct P2P Only", "Somente Wi-Fi Direct P2P")
        }
        slimTabletIpView.text = "· ${AppStrings.tr("Tab", "Tab")}: $lanIp"

        if (isStreaming) {
            btnHeroPrimary.text = AppStrings.tr("Return to Stream", "Voltar para Tela")
            restyleButton(btnHeroPrimary, UiTheme.primary, UiTheme.onPrimary)
            btnSlimPrimary.text = AppStrings.tr("Return to Stream", "Voltar para Tela")
            restyleButton(btnSlimPrimary, UiTheme.primary, UiTheme.onPrimary)
            btnSlimPrimary.visibility = View.VISIBLE
        } else if (isIdle) {
            btnHeroPrimary.text = AppStrings.tr("Start Receiver", "Iniciar Receptor")
            restyleButton(btnHeroPrimary, UiTheme.primary, UiTheme.onPrimary)
            btnSlimPrimary.text = AppStrings.tr("Start Receiver", "Iniciar Receptor")
            restyleButton(btnSlimPrimary, UiTheme.primary, UiTheme.onPrimary)
            btnSlimPrimary.visibility = View.VISIBLE
        } else {
            btnHeroPrimary.text = AppStrings.tr("Hide Menu", "Ocultar Menu")
            restyleButton(btnHeroPrimary, UiTheme.surfaceHigh, UiTheme.onSurface)
            btnSlimPrimary.visibility = View.GONE
        }

        btnHeroDisconnect.visibility = if (isConnectedOrLinking) View.VISIBLE else View.GONE
        btnHeroSlimToggle.visibility = if (currentPage == DashboardPage.CUSTOM || currentPage == DashboardPage.SETTINGS) View.VISIBLE else View.GONE

        val needsRestart = state.pendingM3Restart ||
            !setupReady ||
            state.sleepRecoveryWarning.isNotBlank() ||
            state.daemonOutdated ||
            hasRealWfdError(state)
        val recLabel = if (needsRestart) {
            AppStrings.tr("● Receiver ▾", "● Receptor ▾")
        } else {
            AppStrings.tr("Receiver ▾", "Receptor ▾")
        }
        for (recBtn in arrayOf(btnHeroReceiver, btnSlimReceiver)) {
            recBtn.text = recLabel
            if (needsRestart) {
                restyleButton(recBtn, UiTheme.warnContainer, UiTheme.warn)
            } else {
                restyleButton(recBtn, UiTheme.surfaceHigh, UiTheme.onSurface)
            }
        }

        val statsLabel = "Stats" + if (statsDrawerExpanded) " ▴" else " ▾"
        for (stBtn in arrayOf(btnHeroStats, btnSlimStats)) {
            stBtn.text = statsLabel
            if (statsDrawerExpanded) {
                restyleButton(stBtn, UiTheme.primaryContainer, UiTheme.onPrimaryContainer)
            } else {
                restyleButton(stBtn, UiTheme.surfaceHigh, UiTheme.onSurface)
            }
        }

        statsDrawerBox.visibility = if (statsDrawerExpanded) View.VISIBLE else View.GONE
        if (isStatsDrawerVisible()) {
            renderStatsDrawer(state)
        }
    }

    fun renderState(state: MiracastForegroundService.UiStateSnapshot) {
        latestState = state
        if (visibility != View.VISIBLE) {
            pendingStateRender = true
            return
        }
        pendingStateRender = false
        val st = state.sessionState
        val isStreaming = (st == "STREAMING")
        val isConnecting = (st == "CONNECTING")
        val targetName = currentPrefs.deviceName.ifBlank { state.configuredDeviceName.ifBlank { defaultDeviceName } }

        val wfdBeaconActive = isWfdP2pActive(state)
        val setupReady = state.shellDaemonConnected && (!state.daemonOutdated || state.staleApkOnDisk)
        latestSetupReady = setupReady

        renderTopStatusCard(state, setupReady, wfdBeaconActive)

        if (settingsPageBuilt && currentPage == DashboardPage.SETTINGS) {
            if (::summaryDiagnostics.isInitialized) {
                summaryDiagnostics.text = AppStrings.tr(
                    "Live Telemetry ($st) • Win11 Checklist • Logs (${logEntries.size})",
                    "Telemetria ($st) • Guia Win11 • Logs (${logEntries.size})"
                )
            }
            if (activeSettingsCategory == SettingsCategory.DIAGNOSTICS && builtSettingsCategories.contains(SettingsCategory.DIAGNOSTICS)) {
                if (::badgeDecoder.isInitialized) {
                    badgeDecoder.text = if (state.activeDecoderCodec.isNotBlank()) state.activeDecoderCodec.take(18) else "Native Codec2"
                }
                if (::badgeBackend.isInitialized) {
                    badgeBackend.text = state.backendMode
                }
                if (::badgeSdk.isInitialized && state.appSdk > 0) {
                    badgeSdk.text = "API ${state.appSdk} (${state.deviceModel})"
                }
                if (isDiagnosticsVisible()) {
                    renderLiveDiagnostics(state)
                }
            }
        }

        if (pairingPageBuilt && currentPage == DashboardPage.PAIRING) {
            if (::btnStartRoot.isInitialized) {
                btnStartRoot.visibility = if (state.isRooted) View.VISIBLE else View.GONE
            }
            if (::wirelessPairSection.isInitialized) {
                wirelessPairSection.visibility = if (state.supportsWirelessDebugging) View.VISIBLE else View.GONE
            }
            if (::inpPairPort.isInitialized) {
                if (state.pairingAdbPort > 0 && inpPairPort.text.isNullOrEmpty()) {
                    inpPairPort.hint = AppStrings.tr("Detected :${state.pairingAdbPort}", "Detectado :${state.pairingAdbPort}")
                } else if (inpPairPort.text.isNullOrEmpty()) {
                    inpPairPort.hint = AppStrings.tr("Port (auto)", "Porta (auto)")
                }
            }
            updatePairingPermissionsUi()
        }

        updateSetupUiStates(setupReady, state)

        if (::pendingM3Banner.isInitialized) {
            if (state.pendingM3Restart && (isStreaming || isConnecting)) {
                val changedText = state.pendingM3ChangesSummary.ifBlank { "EDID / Codec / RTCP" }
                pendingM3Banner.text = AppStrings.tr(
                    "Saved ($changedText). Windows only reads Resolution, Hz, VRR, HEVC & RTCP mode on connect, so open Receiver -> Restart Receiver (or reconnect via Win + K) to apply.",
                    "Salvo ($changedText). O Windows só lê Resolução, Hz, VRR, HEVC e modo RTCP ao conectar, então abra Receptor -> Reiniciar Receptor (ou reconecte via Win + K) para aplicar."
                )
                pendingM3Banner.visibility = View.VISIBLE
            } else {
                pendingM3Banner.visibility = View.GONE
            }
        }

        // Only show alert banner when an actual warning / restart action is needed.
        when {
            st == "STREAMING" && state.pendingM3Restart -> setBanner(
                visible = true,
                text = AppStrings.tr(
                    "Setting changed (${state.pendingM3ChangesSummary.ifBlank { "Res/Hz/HEVC/UIBC" }}). Open Receiver -> Restart Receiver to apply cleanly.",
                    "Configuração alterada (${state.pendingM3ChangesSummary.ifBlank { "Res/Hz/HEVC/UIBC" }}); abra Receptor -> Reiniciar Receptor para aplicar."
                )
            )
            st == "STREAMING" && !state.shellDaemonConnected && !state.lowLatencyBoostActive -> setBanner(
                visible = true,
                text = AppStrings.tr(
                    "Connected without Privileged Helper; Android background Wi-Fi scanning may cause periodic drops. Open Pairing -> Start Helper when possible.",
                    "Conectado sem o Auxiliar Privilegiado, então a busca Wi-Fi em segundo plano do Android pode causar quedas. Abra Parear -> Iniciar Auxiliar quando possível."
                )
            )
            state.sleepRecoveryWarning.isNotBlank() && !isStreaming -> setBanner(
                visible = true,
                text = state.sleepRecoveryWarning
            )
            state.daemonOutdated && state.staleApkOnDisk -> setBanner(
                visible = true,
                text = (if (wfdBeaconActive) AppStrings.tr("Win + K beacon is active for \"$targetName\". ", "Sinal Win + K ativo para \"$targetName\". ") else "") +
                    AppStrings.tr(
                        "Android Studio Apply Changes skipped reinstalling base.apk, so the shell helper is still on an earlier build. Use Stop and Run in Android Studio for a full install.",
                        "O Apply Changes do Android Studio não reinstalou o base.apk, então o auxiliar ainda está na versão anterior. Use Stop e Run no Android Studio para instalar completo."
                    )
            )
            state.daemonOutdated -> setBanner(
                visible = true,
                text = if (state.wirelessAdbPort > 0 && !state.wirelessPairingRequired) {
                    AppStrings.tr(
                        "Updating background helper from a previous install; please wait or tap Start Helper in Pairing.",
                        "Atualizando auxiliar em segundo plano; aguarde ou toque em Iniciar Auxiliar na aba Parear."
                    )
                } else {
                    AppStrings.tr(
                        "Background helper from an earlier app version is running. Complete Pairing (or tap Start Helper) to replace it.",
                        "Auxiliar de versão anterior ativo. Conclua o Pareamento (ou toque em Iniciar Auxiliar) para substituí-lo."
                    )
                }
            )
            setupReady && hasRealWfdError(state) -> setBanner(
                visible = true,
                text = AppStrings.tr(
                    "Helper connected, but Wi-Fi Direct beacon did not stay active. Open Receiver -> Restart Receiver (or enable Host Wi-Fi Direct Group in Network Settings).",
                    "Auxiliar conectado, mas o sinal Wi-Fi Direct não permaneceu ativo. Abra Receptor -> Reiniciar Receptor (ou ative Hospedar Grupo em Rede)."
                )
            )
            else -> setBanner(visible = false, text = "")
        }
    }

    fun setLogs(entries: List<MiracastForegroundService.LogEntry>) {
        logEntries.clear()
        lastLogSeq = 0L
        for (e in entries) {
            if (e.seq > lastLogSeq) lastLogSeq = e.seq
            logEntries.add(e)
        }
        while (logEntries.size > 300) logEntries.removeAt(0)
        logsDirty = true
        if (isLogViewVisible()) {
            scheduleLogUiRefresh(immediate = true, scrollToBottom = true)
        }
    }

    fun appendLog(entry: MiracastForegroundService.LogEntry) {
        if (entry.seq in 1..lastLogSeq) return
        if (entry.seq > 0L) lastLogSeq = entry.seq
        logEntries.add(entry)
        while (logEntries.size > 300) {
            logEntries.removeAt(0)
        }
        logsDirty = true
        if (isLogViewVisible()) {
            scheduleLogUiRefresh(immediate = false, scrollToBottom = isLogScrollNearBottom())
        }
    }

    private fun isLogViewVisible(): Boolean {
        return isAttachedToWindow &&
            visibility == View.VISIBLE &&
            currentPage == DashboardPage.SETTINGS &&
            activeSettingsCategory == SettingsCategory.DIAGNOSTICS &&
            ::logsTextView.isInitialized &&
            builtSettingsCategories.contains(SettingsCategory.DIAGNOSTICS)
    }

    private fun scheduleLogUiRefresh(immediate: Boolean, scrollToBottom: Boolean = true) {
        if (immediate) {
            logRefreshScheduled = false
            logsDirty = false
            rebuildLogText(scrollToBottom)
            return
        }
        if (logRefreshScheduled) return
        logRefreshScheduled = true
        postDelayed({
            logRefreshScheduled = false
            if (logsDirty && isLogViewVisible()) {
                logsDirty = false
                rebuildLogText(scrollToBottom = isLogScrollNearBottom())
            }
        }, 120L)
    }

    fun buildCopyableDiagnosticsText(): String {
        val s = latestState
        val sb = StringBuilder()
        sb.appendLine("=== Android Miracast Diagnostics ===")
        sb.appendLine(
            "State: ${s?.sessionState ?: "IDLE"} | Backend: ${s?.backendMode ?: "NONE"} | Strategy: ${s?.strategy ?: "NONE"}"
        )
        sb.appendLine(
            "Device: ${s?.deviceModel ?: "${Build.MANUFACTURER} ${Build.MODEL}"} " +
                "(SDK ${s?.appSdk ?: Build.VERSION.SDK_INT}, shellUid=${s?.shellUid ?: -1}, " +
                "shellVer=${s?.daemonVersion ?: -1}/${s?.expectedDaemonVersion ?: "?"}, " +
                "outdated=${s?.daemonOutdated == true}" +
                (if (s?.staleApkOnDisk == true) ", staleApk=true" else "") + ")"
        )
        sb.appendLine(
            "P2P Name: cfg=\"${currentPrefs.deviceName}\", reported=\"${s?.reportedDeviceName.orEmpty().ifBlank { "-" }}\""
        )
        sb.appendLine(
            "LAN IP: ${s?.localLanIp?.ifBlank { "-" } ?: "-"} | Source IP: ${s?.activeSourceIp?.ifBlank { "-" } ?: "-"} | " +
                "EDID: ${s?.edidWidth ?: physWidth}\u00d7${s?.edidHeight ?: physHeight}@VFR24-120Hz (60/90/120Hz, ${s?.audioCodecPref ?: currentPrefs.audioCodecPref}) | " +
                "Band: ${s?.p2pBand ?: currentPrefs.p2pBand}" +
                (if (s?.lowLatencyBoostActive == true) " (Boost ON)" else "")
        )
        sb.appendLine(
            "Preset: ${currentPrefs.streamPreset} (startInput=${currentPrefs.startWithInputEnabled}) | Res: ${currentPrefs.resPreset}@${currentPrefs.refreshHzPreset}Hz (VRR=${currentPrefs.vrrEnabled}, NonLowerable=${currentPrefs.strictSingleOptionMode}) | " +
                "RTCP: ${currentPrefs.rtcpFeedbackMode} | PendingM3Restart: ${s?.pendingM3Restart == true} (${s?.pendingM3ChangesSummary.orEmpty().ifBlank { "none" }}) | " +
                "LossRecovery: ${currentPrefs.packetLossRecoveryMode} | CodecMask: ${currentPrefs.customCodecMask} | " +
                "MsLat: ${currentPrefs.customMsLatencyMode} | MaxBitrate: ${currentPrefs.customMaxBitrateMbps}M | " +
                "WfdLat: ${currentPrefs.customWfdLatencyHex} | Slice: ${currentPrefs.customSliceEncoding} | VFR: ${currentPrefs.customVfrFpsCtl}"
        )
        sb.appendLine(
            "Decoder: ${if (::kvDecoder.isInitialized) kvDecoder.text else (s?.activeDecoderCodec?.ifBlank { "Hardware Codec2" } ?: "Hardware Codec2")} | Audio: ${currentPrefs.audioLatencyMode} | " +
                "InputMode: ${currentPrefs.inputMode} | KbdMouse: ${currentPrefs.kbdMouseMode} | Controller: ${currentPrefs.controllerMode} | " +
                "OLEDGuard: ${currentPrefs.oledBurnInGuard} | " +
                "UIBC: ${s?.uibcSummary?.ifBlank { if (s.uibcConnected) (if (s.uibcHidc) "HIDC" else "Generic") else "disconnected" } ?: "disconnected"}"
        )
        sb.appendLine("--- Logs (${logEntries.size} lines) ---")
        for (e in logEntries) {
            sb.append('[').append(e.ts).append("][").append(e.level).append("] ").append(e.message).append('\n')
        }
        return sb.toString()
    }

    // ---------------- UI Builders ----------------

    private fun buildHeader(): View {
        val headerRow = SpaceBetweenWrapLayout(context, dp(12), dp(8)).apply {
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        val titleView = TextView(context).apply {
            text = AppStrings.tr("Miracast Receiver", "Receptor Miracast")
            setTextColor(UiTheme.onSurface)
            textSize = 19.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
        }
        headerRow.addView(titleView)

        val navRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(UiTheme.surface, dp(14).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        fun makeTabBtn(label: String, onClick: () -> Unit): Button {
            return makeButton(label, Color.TRANSPARENT, UiTheme.onSurfaceMuted, onClick).apply {
                textSize = 12f
                minimumHeight = dp(34)
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
        }
        btnNavSimple = makeTabBtn(AppStrings.tr("Stream", "Tela")) {
            setDashboardPage(DashboardPage.SIMPLE)
        }
        btnNavCustom = makeTabBtn(AppStrings.tr("Custom", "Avançado")) {
            setDashboardPage(DashboardPage.CUSTOM)
        }
        btnNavSettings = makeTabBtn(AppStrings.tr("Settings", "Ajustes")) {
            setDashboardPage(DashboardPage.SETTINGS)
        }
        btnNavPairing = makeTabBtn(AppStrings.tr("Pairing", "Parear")) {
            setDashboardPage(DashboardPage.PAIRING)
        }
        navRow.addView(btnNavSimple, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(3) })
        navRow.addView(btnNavCustom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(3) })
        navRow.addView(btnNavSettings, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(3) })
        navRow.addView(btnNavPairing, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        headerRow.addView(navRow)
        return headerRow
    }

    private fun ensurePairingPageBuilt() {
        if (pairingPageBuilt) return
        pairingPageBuilt = true
        suppressUiSync = true
        try {
            val built = buildPairingScreenContainer()
            for (i in 0 until built.childCount) {
                val child = built.getChildAt(0)
                built.removeViewAt(0)
                pairingScreenContainer.addView(child)
            }
            updatePairingPermissionsUi()
        } finally {
            suppressUiSync = false
        }
    }

    private fun ensureCustomPageBuilt() {
        if (customPageBuilt) return
        customPageBuilt = true
        suppressUiSync = true
        try {
            customModeContainer.addView(buildCustomHeaderCard(), marginBottomLp(10))
            customModeContainer.addView(buildCustomCoreCategory().root, marginBottomLp(10))
            customModeContainer.addView(buildCustomRtspCategory().root, marginBottomLp(10))
            customModeContainer.addView(buildCustomAudioCategory().root, marginBottomLp(10))
            if (::chkStartWithInputEnabled.isInitialized) {
                searchTargetViews["custom_start_input"] = chkStartWithInputEnabled
            }
            if (::selCustomMaxBitrate.isInitialized) {
                searchTargetViews["custom_max_bitrate"] = selCustomMaxBitrate
            }
            if (::selCustomCodecMask.isInitialized) {
                searchTargetViews["custom_codec"] = selCustomCodecMask
            }
            if (::selFramePacingMode.isInitialized) {
                searchTargetViews["custom_pacing"] = selFramePacingMode
            }
        } finally {
            suppressUiSync = false
        }
        applyPrefs(currentPrefs)
    }

    private fun ensureSettingsPageBuilt() {
        if (settingsPageBuilt) return
        settingsPageBuilt = true
        suppressUiSync = true
        try {
            val searchCard = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundRect(UiTheme.surface, dp(18).toFloat(), UiTheme.outlineSoft, dp(1))
                setPadding(dp(12), dp(6), dp(8), dp(6))
            }
            searchCard.addView(IconView(context).apply {
                icon = IconType.SEARCH
                tint = UiTheme.onSurfaceMuted
            }, LinearLayout.LayoutParams(dp(18), dp(18)).apply {
                marginStart = dp(4)
                marginEnd = dp(10)
            })
            inpSettingsSearch = EditText(context).apply {
                hint = AppStrings.tr(
                    "Search settings (e.g. pressure, LAN, input, OLED, bitrate)...",
                    "Buscar ajustes (ex.: pressão, LAN, entrada, OLED, bitrate)..."
                )
                setTextColor(UiTheme.onSurface)
                setHintTextColor(UiTheme.onSurfaceDim)
                textSize = 14f
                background = null
                maxLines = 1
                isSingleLine = true
                setPadding(0, dp(6), 0, dp(6))
                addTextChangedListener(simpleTextWatcher { raw ->
                    performSettingsSearch(raw)
                })
            }
            searchCard.addView(inpSettingsSearch, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            btnClearSettingsSearch = makeButton(AppStrings.tr("Clear", "Limpar"), UiTheme.surfaceHigh, UiTheme.onSurfaceMuted) {
                inpSettingsSearch.setText("")
            }.apply {
                textSize = 11.5f
                minimumHeight = dp(32)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                visibility = View.GONE
            }
            searchCard.addView(btnClearSettingsSearch)
            settingsModeContainer.addView(searchCard, marginBottomLp(10))

            settingsSearchResultsBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            settingsModeContainer.addView(settingsSearchResultsBox, marginBottomLp(10))

            settingsHomeBox = buildSettingsHomeList()
            settingsModeContainer.addView(settingsHomeBox)

            settingsSubScreenShell = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
            }
            val subHdr = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundRect(UiTheme.surface, dp(18).toFloat(), UiTheme.outlineSoft, dp(1))
                setPadding(dp(10), dp(8), dp(14), dp(8))
            }
            val btnBackHome = makeButton(AppStrings.tr("← Settings", "← Ajustes"), UiTheme.surfaceHigh, UiTheme.onSurface) {
                openSettingsCategory(null)
            }.apply {
                textSize = 12.5f
                minimumHeight = dp(36)
                setPadding(dp(12), dp(6), dp(12), dp(6))
            }
            settingsSubTitleView = TextView(context).apply {
                textSize = 15.5f
                setTextColor(UiTheme.onSurface)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(12), 0, 0, 0)
            }
            subHdr.addView(btnBackHome)
            subHdr.addView(settingsSubTitleView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            settingsSubScreenShell.addView(subHdr, marginBottomLp(10))

            settingsSubHost = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            settingsSubScreenShell.addView(settingsSubHost)
            settingsModeContainer.addView(settingsSubScreenShell)
        } finally {
            suppressUiSync = false
        }
        updatePresetSummariesUi(currentPrefs)
        openSettingsCategory(activeSettingsCategory)
    }

    private fun categoryTitle(cat: SettingsCategory): String = when (cat) {
        SettingsCategory.GENERAL -> AppStrings.tr("General & Display", "Geral e Tela")
        SettingsCategory.STYLUS -> AppStrings.tr("Stylus, Touch & Custom Actions", "Caneta, Toque e Ações")
        SettingsCategory.PERIPHERALS -> AppStrings.tr("Keyboard, Mouse & Controller", "Teclado, Mouse e Controle")
        SettingsCategory.INTERFACE -> AppStrings.tr("Interface, Toolbar & Stats Bar", "Interface, Barra e Status")
        SettingsCategory.NETWORK -> AppStrings.tr("Network, Security & Discovery", "Rede, Segurança e Descoberta")
        SettingsCategory.DIAGNOSTICS -> AppStrings.tr("Diagnostics, Checklist & Logs", "Diagnóstico, Guia e Logs")
    }

    private fun buildSettingsHomeList(): LinearLayout {
        val group = makeGroup()

        fun addCategoryRow(
            cat: SettingsCategory,
            iconType: IconType,
            title: String,
            summaryOut: (TextView) -> Unit,
            addDivider: Boolean
        ) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rowRipple()
                isClickable = true
                setOnClickListener { openSettingsCategory(cat) }
            }
            val iconBadge = FrameLayout(context).apply {
                background = roundRect(UiTheme.surfaceHigh, dp(12).toFloat(), UiTheme.outlineSoft, dp(1))
                addView(IconView(context).apply {
                    icon = iconType
                    tint = UiTheme.primary
                }, LayoutParams(dp(20), dp(20), Gravity.CENTER))
            }
            row.addView(iconBadge, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(12) })

            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = title
                setTextColor(UiTheme.onSurface)
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            val sumTv = TextView(context).apply {
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            }
            summaryOut(sumTv)
            col.addView(sumTv)
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })

            row.addView(IconView(context).apply {
                icon = IconType.CHEVRON_RIGHT
                tint = UiTheme.onSurfaceDim
            }, LinearLayout.LayoutParams(dp(18), dp(18)))
            group.addView(row)
            if (addDivider) {
                group.addView(View(context).apply {
                    setBackgroundColor(UiTheme.outlineSoft)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    marginStart = dp(66)
                })
            }
        }

        addCategoryRow(SettingsCategory.GENERAL, IconType.SETTINGS_GEAR, categoryTitle(SettingsCategory.GENERAL), { summaryGeneral = it }, true)
        addCategoryRow(SettingsCategory.STYLUS, IconType.PEN, categoryTitle(SettingsCategory.STYLUS), { summaryStylus = it }, true)
        addCategoryRow(SettingsCategory.PERIPHERALS, IconType.GAMEPAD, categoryTitle(SettingsCategory.PERIPHERALS), { summaryPeripherals = it }, true)
        addCategoryRow(SettingsCategory.INTERFACE, IconType.DASHBOARD_STATS, categoryTitle(SettingsCategory.INTERFACE), { summaryInterface = it }, true)
        addCategoryRow(SettingsCategory.NETWORK, IconType.WIFI_SIGNAL, categoryTitle(SettingsCategory.NETWORK), { summaryNetwork = it }, true)
        addCategoryRow(SettingsCategory.DIAGNOSTICS, IconType.DIAGNOSTICS_PULSE, categoryTitle(SettingsCategory.DIAGNOSTICS), { summaryDiagnostics = it }, false)
        return group
    }

    private fun openSettingsCategory(category: SettingsCategory?, scrollToTargetId: String? = null) {
        activeSettingsCategory = category
        if (!settingsPageBuilt) return

        if (category == null) {
            settingsHomeBox.visibility = if (currentSearchQuery.isBlank()) View.VISIBLE else View.GONE
            settingsSubScreenShell.visibility = View.GONE
            if (!isStatsDrawerVisible()) {
                cancelDiagnosticsRefresh()
            }
            updatePresetSummariesUi(currentPrefs)
            return
        }

        settingsHomeBox.visibility = View.GONE
        settingsSearchResultsBox.visibility = View.GONE
        settingsSubScreenShell.visibility = View.VISIBLE
        settingsSubTitleView.text = categoryTitle(category)

        val panel = settingsCategoryContainers.getOrPut(category) {
            val built = suppressUiSync.let { prev ->
                suppressUiSync = true
                try {
                    buildSettingsSubScreen(category)
                } finally {
                    suppressUiSync = prev
                }
            }
            builtSettingsCategories.add(category)
            built
        }
        settingsSubHost.removeAllViews()
        settingsSubHost.addView(panel)
        applyPrefs(currentPrefs)

        if (category == SettingsCategory.DIAGNOSTICS) {
            latestState?.let {
                if (::badgeDecoder.isInitialized) {
                    badgeDecoder.text = if (it.activeDecoderCodec.isNotBlank()) it.activeDecoderCodec.take(18) else "Native Codec2"
                }
                if (::badgeBackend.isInitialized) {
                    badgeBackend.text = it.backendMode
                }
                if (::badgeSdk.isInitialized && it.appSdk > 0) {
                    badgeSdk.text = "API ${it.appSdk} (${it.deviceModel})"
                }
                renderLiveDiagnostics(it)
            }
            scheduleDiagnosticsRefresh(immediate = true)
            if (logsDirty && isLogViewVisible()) {
                scheduleLogUiRefresh(immediate = true, scrollToBottom = true)
            }
        } else if (!isStatsDrawerVisible()) {
            cancelDiagnosticsRefresh()
        }

        if (scrollToTargetId != null) {
            scrollToSearchTarget(scrollToTargetId)
        } else {
            outerScrollView.post { outerScrollView.scrollTo(0, 0) }
        }
    }

    private fun scrollToSearchTarget(targetId: String) {
        val targetView = searchTargetViews[targetId] ?: return
        outerScrollView.post {
            var y = 0
            var cur: View? = targetView
            while (cur != null && cur !== outerScrollView) {
                y += cur.top
                cur = cur.parent as? View
            }
            outerScrollView.smoothScrollTo(0, (y - dp(80)).coerceAtLeast(0))
            targetView.alpha = 0.45f
            targetView.animate().alpha(1f).setDuration(450L).start()
        }
    }

    private fun performSettingsSearch(rawQuery: String) {
        val q = rawQuery.trim().lowercase(Locale.US)
        currentSearchQuery = q
        if (::btnClearSettingsSearch.isInitialized) {
            btnClearSettingsSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
        }
        if (!::settingsSearchResultsBox.isInitialized) return
        if (q.isEmpty()) {
            settingsSearchResultsBox.visibility = View.GONE
            settingsSearchResultsBox.removeAllViews()
            openSettingsCategory(activeSettingsCategory)
            return
        }

        settingsHomeBox.visibility = View.GONE
        settingsSubScreenShell.visibility = View.GONE
        settingsSearchResultsBox.visibility = View.VISIBLE
        settingsSearchResultsBox.removeAllViews()

        val matches = SETTINGS_SEARCH_ITEMS.filter { item ->
            val catTag = if (item.customMode) {
                "Custom Mode Modo Personalizado"
            } else {
                item.category?.let { categoryTitle(it) }.orEmpty()
            }
            val hay = "${item.titleEn} ${item.titlePt} ${item.descEn} ${item.descPt} ${item.keywords} $catTag"
                .lowercase(Locale.US)
            hay.contains(q)
        }

        if (matches.isEmpty()) {
            settingsSearchResultsBox.addView(TextView(context).apply {
                text = AppStrings.tr(
                    "No settings match \"$rawQuery\".",
                    "Nenhum ajuste encontrado para \"$rawQuery\"."
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 13.5f
                gravity = Gravity.CENTER
                background = roundRect(UiTheme.surface, dp(18).toFloat(), UiTheme.outlineSoft, dp(1))
                setPadding(dp(16), dp(22), dp(16), dp(22))
            })
            return
        }

        val group = makeGroup()
        matches.forEachIndexed { idx, item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = rowRipple()
                isClickable = true
                setOnClickListener {
                    val targetCat = item.category
                    val isCustom = item.customMode
                    val targetId = item.id
                    inpSettingsSearch.setText("")
                    if (isCustom) {
                        setDashboardPage(DashboardPage.CUSTOM)
                        scrollToSearchTarget(targetId)
                    } else if (targetCat != null) {
                        openSettingsCategory(targetCat, scrollToTargetId = targetId)
                    }
                }
            }
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = AppStrings.tr(item.titleEn, item.titlePt)
                setTextColor(UiTheme.onSurface)
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            col.addView(TextView(context).apply {
                text = AppStrings.tr(item.descEn, item.descPt)
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })

            val badgeText = if (item.customMode) {
                AppStrings.tr("Custom", "Avançado")
            } else {
                item.category?.let { categoryTitle(it).substringBefore(',').substringBefore('&').trim() }.orEmpty()
            }
            row.addView(TextView(context).apply {
                text = badgeText
                textSize = 11f
                setTextColor(UiTheme.primary)
                background = roundRect(UiTheme.primaryContainer, dp(999).toFloat())
                setPadding(dp(8), dp(3), dp(8), dp(3))
            })
            group.addView(row)
            if (idx < matches.lastIndex) {
                group.addView(View(context).apply { setBackgroundColor(UiTheme.outlineSoft) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))
            }
        }
        settingsSearchResultsBox.addView(group)
    }

    private fun setDashboardPage(page: DashboardPage) {
        if (page == DashboardPage.PAIRING && currentPage != DashboardPage.PAIRING) {
            pageBeforePairing = currentPage
        }
        if (page == DashboardPage.SIMPLE) {
            detailsExpandedOnOtherTab = false
        }
        currentPage = page
        when (page) {
            DashboardPage.CUSTOM -> ensureCustomPageBuilt()
            DashboardPage.SETTINGS -> ensureSettingsPageBuilt()
            DashboardPage.PAIRING -> ensurePairingPageBuilt()
            DashboardPage.SIMPLE -> Unit
        }
        if (::statusCardContainer.isInitialized) {
            statusCardContainer.visibility = if (page == DashboardPage.PAIRING) View.GONE else View.VISIBLE
        }
        if (::simpleModeContainer.isInitialized) {
            simpleModeContainer.visibility = if (page == DashboardPage.SIMPLE) View.VISIBLE else View.GONE
        }
        if (::customModeContainer.isInitialized) {
            customModeContainer.visibility = if (page == DashboardPage.CUSTOM) View.VISIBLE else View.GONE
        }
        if (::settingsModeContainer.isInitialized) {
            settingsModeContainer.visibility = if (page == DashboardPage.SETTINGS) View.VISIBLE else View.GONE
        }
        if (::pairingScreenContainer.isInitialized) {
            pairingScreenContainer.visibility = if (page == DashboardPage.PAIRING) View.VISIBLE else View.GONE
        }
        if (::btnNavSimple.isInitialized) {
            styleNavTabButton(btnNavSimple, active = (page == DashboardPage.SIMPLE))
        }
        if (::btnNavCustom.isInitialized) {
            styleNavTabButton(btnNavCustom, active = (page == DashboardPage.CUSTOM))
        }
        if (::btnNavSettings.isInitialized) {
            styleNavTabButton(btnNavSettings, active = (page == DashboardPage.SETTINGS))
        }
        if (::btnNavPairing.isInitialized) {
            styleNavTabButton(
                btnNavPairing,
                active = (page == DashboardPage.PAIRING),
                warn = (page != DashboardPage.PAIRING && !latestSetupReady)
            )
        }
        if (visibility == View.VISIBLE) {
            latestState?.let { renderState(it) }
        }
        if (page == DashboardPage.SETTINGS && logsDirty && isLogViewVisible()) {
            scheduleLogUiRefresh(immediate = true, scrollToBottom = true)
        }
        if (isDiagnosticsVisible() || isStatsDrawerVisible()) {
            latestState?.let {
                if (isDiagnosticsVisible()) renderLiveDiagnostics(it)
                if (isStatsDrawerVisible()) renderStatsDrawer(it)
            }
            scheduleDiagnosticsRefresh(immediate = true)
        } else {
            cancelDiagnosticsRefresh()
        }
    }

    private fun buildSimpleModeContainer(): LinearLayout {
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        simpleSetupNeededBanner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.warnContainer, dp(20).toFloat(), UiTheme.warn, dp(1))
            setPadding(dp(16), dp(14), dp(16), dp(14))
            simpleBannerTitle = TextView(context).apply {
                text = AppStrings.tr("One-Time Pairing Needed", "Pareamento Único Necessário")
                setTextColor(UiTheme.warn)
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            addView(simpleBannerTitle)
            simpleBannerBody = TextView(context).apply {
                text = AppStrings.tr(
                    "Complete Wireless Debugging pairing on the Setup screen so Windows (Win + K) can discover this device directly.",
                    "Conclua o pareamento de Depuração sem Fio na tela de Pareamento para que o Windows (Win + K) encontre este tablet."
                )
                setTextColor(UiTheme.onSurface)
                textSize = 12.5f
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(4), 0, dp(10))
            }
            addView(simpleBannerBody)
            simpleBannerSleepBtnsRow = equalRow(
                makeButton(AppStrings.tr("Developer Options", "Opções do Desenv."), UiTheme.warn, UiTheme.onPrimary) {
                    callbacks?.onOpenDevOptions()
                },
                makeButton(AppStrings.tr("Reconnect Helper", "Reconectar Auxiliar"), UiTheme.surfaceHigh, UiTheme.onSurface) {
                    callbacks?.onStartHelper()
                }
            ).apply { visibility = View.GONE }
            addView(simpleBannerSleepBtnsRow, marginBottomLp(8))
            simpleBannerPairingBtn = makeButton(AppStrings.tr("Open Pairing & Setup Screen \u25b8", "Abrir Tela de Pareamento \u25b8"), UiTheme.warn, UiTheme.onPrimary) {
                setDashboardPage(DashboardPage.PAIRING)
            }
            addView(simpleBannerPairingBtn)
        }
        wrapper.addView(simpleSetupNeededBanner, marginBottomLp(10))

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(24).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        card.addView(TextView(context).apply {
            text = AppStrings.tr("Stream Mode", "Modo de Transmissão")
            setTextColor(UiTheme.primary)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        card.addView(TextView(context).apply {
            text = AppStrings.tr(
                "Pick Balanced (Default) for crisp 100 Mbps low-latency streaming, Quality for movies, Fast Input for lowest touch/pen delay, or Custom to tune everything while keeping your current preset.",
                "Escolha Balanceado (Padrão) para 100 Mbps com baixa latência, Qualidade para filmes, Rápido para menor atraso de toque/caneta ou Avançado para ajustar tudo mantendo seu perfil atual."
            )
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 13f
            setPadding(0, dp(4), 0, dp(12))
        })

        val defs = listOf(
            Pair(
                "max_quality",
                AppStrings.tr(
                    "Quality Mode: Just to See",
                    "Modo Qualidade (Só para Assistir)"
                ) to AppStrings.tr(
                    "Maximum 200 Mbps Quality & Smooth Video • 50 ms decoder cushion, 1.2s keyframe refresh, Max Audio Quality ON (LPCM + ~120 ms Smooth); Input Off at Start.",
                    "Qualidade Máxima 200 Mbps e Vídeo Fluido • Margem de 50 ms no decodificador, IDR a cada 1,2s, Áudio Máximo LIGADO (LPCM + ~120 ms); Entrada Desligada ao iniciar."
                )
            ),
            Pair(
                "mid_balanced",
                AppStrings.tr(
                    "Balanced Mode: Quality + Low Latency (Default)",
                    "Modo Balanceado: Qualidade + Baixa Latência (Padrão)"
                ) to AppStrings.tr(
                    "Crisp 100 Mbps HEVC/H.264 + Minimum Latency Budget (<50 ms encoder / 0 ms buffer / Turbo Pacing / 2.5s keyframe refresh / AAC Ultra-Low) • Input Off at Start.",
                    "100 Mbps nítido HEVC/H.264 + Baixa Latência (<50 ms encoder / buffer 0 ms / Pacing Turbo / IDR 2,5s / AAC Ultra-Low) • Entrada Desligada ao iniciar."
                )
            ),
            Pair(
                "game_mode",
                AppStrings.tr(
                    "Fast Mode: Just to Input",
                    "Modo Rápido (Foco em Controle)"
                ) to AppStrings.tr(
                    "Lowest Latency Touch, Pen, Mouse & Keyboard (<50 ms H.264 CBP, 0 ms buffer, LPCM Ultra-Low, 200 Mbps ceiling) • Input On at Start.",
                    "Menor latência para Toque, Caneta, Mouse e Teclado (<50 ms H.264 CBP, buffer 0 ms, LPCM Ultra-Low, até 200 Mbps) • Entrada Ligada ao iniciar."
                )
            ),
            Pair(
                "custom",
                AppStrings.tr(
                    "Custom Mode: Full Tuning",
                    "Modo Personalizado (Ajuste Completo)"
                ) to AppStrings.tr(
                    "Keeps all settings from your active mode and opens the Custom tab to freely customize input-at-start, pacing, codecs, bitrate, latency, keyframes & audio.",
                    "Mantém as configurações do modo ativo e abre a aba Avançado para personalizar entrada inicial, pacing, codecs, bitrate, latência, keyframes e áudio."
                )
            )
        )

        val cards = LinkedHashMap<String, SimpleModeCardViews>(4)
        for ((key, labelPair) in defs) {
            val (titleText, descText) = labelPair
            val rowCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                foreground = rowRipple()
                isClickable = true
                setOnClickListener {
                    if (!suppressUiSync) {
                        currentPrefs = currentPrefs.withAppliedPreset(key)
                        applyPrefs(currentPrefs)
                        callbacks?.onPrefsChanged(currentPrefs, true)
                        if (key == "custom") {
                            setDashboardPage(DashboardPage.CUSTOM)
                        }
                    } else {
                        updateSimpleModeSelectionUi(key)
                    }
                }
            }
            val topRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleTv = TextView(context).apply {
                text = titleText
                textSize = 15.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            val badgeTv = TextView(context).apply {
                text = AppStrings.tr("Active", "Ativo")
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(3), dp(10), dp(3))
            }
            topRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            topRow.addView(badgeTv)

            val summaryTv = TextView(context).apply {
                text = descText
                textSize = 12.5f
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(0, dp(4), 0, 0)
            }
            rowCard.addView(topRow)
            rowCard.addView(summaryTv)
            card.addView(rowCard, marginBottomLp(10))
            cards[key] = SimpleModeCardViews(rowCard, badgeTv, titleTv, summaryTv)
        }
        simpleModeCards = cards
        updateSimpleModeSelectionUi(currentPrefs.streamPreset)

        chkSimpleAllowWinResHz = SwitchRow(
            context,
            AppStrings.tr("Allow Windows to change resolution & refresh rate", "Permitir que o Windows altere resolução e Hz"),
            AppStrings.tr(
                "OFF (Default): Locks to your target resolution & Hz. ON: Sends all resolutions (up to 4K) & 30–120 Hz to Windows Display Settings.",
                "DESL (Padrão): Trava na resolução e Hz escolhidos. LIG: Envia todas as resoluções (até 4K) e 30–120 Hz às Configurações de Tela do Windows."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.strictSingleOptionMode == checked) {
                currentPrefs = currentPrefs.withWindowsResHzSwitchable(checked)
                applyPrefs(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = !currentPrefs.strictSingleOptionMode }
        card.addView(chkSimpleAllowWinResHz, marginBottomLp(10))

        chkSimpleMaxAudioQuality = SwitchRow(
            context,
            AppStrings.tr("Max Audio Quality (LPCM + ~120 ms Smooth Buffer)", "Qualidade Máx. de Áudio (LPCM + Buffer ~120 ms)"),
            AppStrings.tr(
                "ON by default in Quality Mode; OFF by default in Balanced & Fast Modes (toggle anytime). Forces 48 kHz LPCM + ~120 ms smooth buffer for dramatically cleaner sound (adds ~120 ms audio latency vs video; reconnect Win + K for LPCM).",
                "LIGADO por padrão no Modo Qualidade; DESLIGADO nos modos Balanceado e Rápido (alterne quando quiser). Força LPCM 48 kHz + buffer suave de ~120 ms para som muito mais limpo."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.maxAudioQuality != checked) {
                currentPrefs = currentPrefs.withMaxAudioQuality(checked)
                applyPrefs(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = currentPrefs.maxAudioQuality }
        card.addView(chkSimpleMaxAudioQuality, marginBottomLp(10))

        selSimpleResolutionPreset = ChoiceRow(
            context,
            AppStrings.tr("Target resolution (default: best fit for device)", "Resolução alvo (padrão: melhor ajuste do dispositivo)"),
            resPresetLabels(physWidth, physHeight)
        ) { pos ->
            val v = RES_PRESET_VALUES.getOrElse(pos) { "auto" }
            if (!suppressUiSync && currentPrefs.resPreset != v) {
                currentPrefs = currentPrefs.copy(resPreset = v)
                applyPrefs(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        card.addView(selSimpleResolutionPreset, marginBottomLp(10))

        val footerLinksRow = equalRow(
            makeButton(AppStrings.tr("Settings & Logs \u25b8", "Ajustes e Logs \u25b8"), UiTheme.surfaceHigh, UiTheme.onSurface) {
                setDashboardPage(DashboardPage.SETTINGS)
            },
            makeButton(AppStrings.tr("Pairing & Setup \u25b8", "Pareamento \u25b8"), UiTheme.surfaceHigh, UiTheme.onSurface) {
                setDashboardPage(DashboardPage.PAIRING)
            }
        )
        card.addView(footerLinksRow)
        wrapper.addView(card)
        return wrapper
    }

    private fun updateSimpleModeSelectionUi(activePreset: String) {
        if (!::simpleModeCards.isInitialized) return
        for ((key, views) in simpleModeCards) {
            val selected = (key == activePreset)
            if (selected) {
                views.root.background = roundRect(UiTheme.primaryContainer, dp(16).toFloat(), UiTheme.primary, dp(2))
                views.title.setTextColor(UiTheme.onPrimaryContainer)
                views.summary.setTextColor(UiTheme.onPrimaryContainer)
                views.badge.visibility = View.VISIBLE
                views.badge.text = AppStrings.tr("Active", "Ativo")
                views.badge.setTextColor(UiTheme.onPrimary)
                views.badge.background = roundRect(UiTheme.primary, dp(999).toFloat())
            } else {
                views.root.background = roundRect(UiTheme.surfaceHigh, dp(16).toFloat(), UiTheme.outlineSoft, dp(1))
                views.title.setTextColor(UiTheme.onSurface)
                views.summary.setTextColor(UiTheme.onSurfaceMuted)
                views.badge.visibility = View.GONE
            }
        }
    }

    private fun buildStatusCard(): LinearLayout {
        val box = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        compatBanner = TextView(context).apply {
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
        }
        box.addView(compatBanner, marginBottomLp(10))

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(22).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // ---- FULL HERO MODE (Stream tab, or expanded on Custom/Settings) ----
        statusFullBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        val fullLeftCluster = FlowWrapLayout(context, dp(8), dp(6), centerRows = false)
        val dotTitleFull = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDotFull = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(statusBallColor("IDLE"))
            }
        }
        dotTitleFull.addView(statusDotFull, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })
        statusTitleFull = TextView(context).apply {
            text = AppStrings.tr("Receiver Off (Stopped)", "Receptor Desligado")
            setTextColor(UiTheme.onSurface)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        dotTitleFull.addView(statusTitleFull)
        fullLeftCluster.addView(dotTitleFull)

        statusLinkPillFull = TextView(context).apply {
            text = "Offline"
            textSize = 11.5f
            setPadding(dp(9), dp(3), dp(9), dp(3))
            maxLines = 1
        }
        statusInputPillFull = TextView(context).apply {
            textSize = 11.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(9), dp(3), dp(9), dp(3))
            maxLines = 1
            visibility = View.GONE
        }
        fullLeftCluster.addView(statusLinkPillFull)
        fullLeftCluster.addView(statusInputPillFull)

        val onPrimaryActionClick: () -> Unit = {
            val st = latestState?.sessionState ?: "IDLE"
            val active = latestState?.sinkActive == true
            if (st == "STREAMING") {
                callbacks?.onCloseDashboard()
            } else if (!active && st == "IDLE") {
                flushTextFieldsIntoPrefs()
                callbacks?.onPrefsChanged(currentPrefs, false)
                callbacks?.onStartSink(currentPrefs)
            } else {
                callbacks?.onCloseDashboard()
            }
        }

        btnHeroPrimary = makeButton(AppStrings.tr("Start Receiver", "Iniciar Receptor"), UiTheme.primary, UiTheme.onPrimary, onPrimaryActionClick).apply {
            textSize = 12f
            minimumHeight = dp(36)
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        btnHeroDisconnect = makeButton(AppStrings.tr("Disconnect PC", "Desconectar PC"), UiTheme.warnContainer, UiTheme.warn) {
            callbacks?.onDisconnectSession()
        }.apply {
            textSize = 12f
            minimumHeight = dp(36)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            visibility = View.GONE
        }
        btnHeroReceiver = makeButton(AppStrings.tr("Receiver ▾", "Receptor ▾"), UiTheme.surfaceHigh, UiTheme.onSurface) {
            showReceiverMenu(btnHeroReceiver)
        }.apply {
            textSize = 12f
            minimumHeight = dp(36)
            setPadding(dp(11), dp(6), dp(11), dp(6))
        }
        btnHeroStats = makeButton("Stats ▾", UiTheme.surfaceHigh, UiTheme.onSurface) {
            toggleStatsDrawer()
        }.apply {
            textSize = 12f
            minimumHeight = dp(36)
            setPadding(dp(11), dp(6), dp(11), dp(6))
        }
        btnHeroSlimToggle = makeButton("▴ " + AppStrings.tr("Slim", "Compactar"), UiTheme.surfaceHigh, UiTheme.onSurfaceMuted) {
            detailsExpandedOnOtherTab = false
            latestState?.let { renderState(it) }
        }.apply {
            textSize = 11.5f
            minimumHeight = dp(36)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            visibility = View.GONE
        }

        val fullRightCluster = FlowWrapLayout(context, dp(6), dp(6), centerRows = false).apply {
            addView(btnHeroPrimary)
            addView(btnHeroDisconnect)
            addView(btnHeroReceiver)
            addView(btnHeroStats)
            addView(btnHeroSlimToggle)
        }
        val fullHeroTopRow = SpaceBetweenWrapLayout(context, dp(10), dp(8)).apply {
            addView(fullLeftCluster)
            addView(fullRightCluster)
        }
        statusFullBox.addView(fullHeroTopRow, marginBottomLp(10))

        // Dual PC & Tablet Info Cards (2-column layout matching approved concept)
        fun buildMiniInfoCard(
            label: String,
            nameOut: (TextView) -> Unit,
            ipOut: (TextView) -> Unit,
            subOut: (TextView) -> Unit
        ): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundRect(UiTheme.field, dp(14).toFloat(), UiTheme.outlineSoft, dp(1))
                setPadding(dp(12), dp(9), dp(12), dp(9))

                val leftCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                leftCol.addView(TextView(context).apply {
                    text = label
                    setTextColor(UiTheme.onSurfaceMuted)
                    textSize = 11f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val nameTv = TextView(context).apply {
                    text = "-"
                    setTextColor(UiTheme.onSurface)
                    textSize = 13.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, dp(1))
                }
                nameOut(nameTv)
                leftCol.addView(nameTv)

                val subTv = TextView(context).apply {
                    text = "-"
                    setTextColor(UiTheme.onSurfaceMuted)
                    textSize = 11.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                subOut(subTv)
                leftCol.addView(subTv)
                addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })

                val ipTv = TextView(context).apply {
                    text = "-"
                    setTextColor(UiTheme.onSurface)
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.END
                    maxLines = 2
                }
                ipOut(ipTv)
                addView(ipTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
        }

        val infoPairRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val pcMini = buildMiniInfoCard(
            AppStrings.tr("Connected PC", "PC Conectado"),
            { pcCardName = it },
            { pcCardIp = it },
            { pcCardSub = it }
        )
        val tabMini = buildMiniInfoCard(
            AppStrings.tr("This Tablet (Win+K)", "Este Tablet (Win+K)"),
            { tabletCardName = it },
            { tabletCardIp = it },
            { tabletCardSub = it }
        )
        infoPairRow.addView(pcMini, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        infoPairRow.addView(tabMini, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusFullBox.addView(infoPairRow)
        card.addView(statusFullBox)

        // ---- SLIM ADAPTIVE BAR (Custom / Settings tabs) ----
        statusSlimBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val slimLeftCluster = FlowWrapLayout(context, dp(6), dp(4), centerRows = false)
        val dotTitleSlim = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDotSlim = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(statusBallColor("IDLE"))
            }
        }
        dotTitleSlim.addView(statusDotSlim, LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(7) })
        statusTitleSlim = TextView(context).apply {
            text = AppStrings.tr("Receiver Off", "Receptor Desligado")
            setTextColor(UiTheme.onSurface)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        dotTitleSlim.addView(statusTitleSlim)
        slimLeftCluster.addView(dotTitleSlim)

        statusLinkPillSlim = TextView(context).apply {
            text = "Offline"
            textSize = 11f
            setPadding(dp(8), dp(3), dp(8), dp(3))
            maxLines = 1
        }
        statusInputPillSlim = TextView(context).apply {
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(8), dp(3), dp(8), dp(3))
            maxLines = 1
            visibility = View.GONE
        }
        slimTabletIpView = TextView(context).apply {
            text = "-"
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            maxLines = 1
        }
        slimLeftCluster.addView(statusLinkPillSlim)
        slimLeftCluster.addView(statusInputPillSlim)
        slimLeftCluster.addView(slimTabletIpView)

        btnSlimPrimary = makeButton(AppStrings.tr("Return to Stream", "Voltar para Tela"), UiTheme.primary, UiTheme.onPrimary, onPrimaryActionClick).apply {
            textSize = 11.5f
            minimumHeight = dp(32)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        btnSlimReceiver = makeButton(AppStrings.tr("Receiver ▾", "Receptor ▾"), UiTheme.surfaceHigh, UiTheme.onSurface) {
            showReceiverMenu(btnSlimReceiver)
        }.apply {
            textSize = 11.5f
            minimumHeight = dp(32)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        btnSlimStats = makeButton("Stats ▾", UiTheme.surfaceHigh, UiTheme.onSurface) {
            toggleStatsDrawer()
        }.apply {
            textSize = 11.5f
            minimumHeight = dp(32)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        btnSlimDetailsToggle = makeButton("▾ " + AppStrings.tr("Details", "Detalhes"), UiTheme.surfaceHigh, UiTheme.onSurfaceMuted) {
            detailsExpandedOnOtherTab = true
            latestState?.let { renderState(it) }
        }.apply {
            textSize = 11.5f
            minimumHeight = dp(32)
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        val slimRightCluster = FlowWrapLayout(context, dp(6), dp(6), centerRows = false).apply {
            addView(btnSlimPrimary)
            addView(btnSlimReceiver)
            addView(btnSlimStats)
            addView(btnSlimDetailsToggle)
        }
        val slimTopRow = SpaceBetweenWrapLayout(context, dp(10), dp(6)).apply {
            addView(slimLeftCluster)
            addView(slimRightCluster)
        }
        statusSlimBox.addView(slimTopRow)
        card.addView(statusSlimBox)

        // ---- COLLAPSIBLE STATS DRAWER (Shared between Full & Slim) ----
        statsDrawerBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        statsDrawerBox.addView(View(context).apply { setBackgroundColor(UiTheme.outlineSoft) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            bottomMargin = dp(10)
        })
        val statsHdrRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statsHdrRow.addView(TextView(context).apply {
            text = AppStrings.tr("Live Stream Stats", "Estatísticas ao Vivo")
            setTextColor(UiTheme.onSurface)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statsHdrRow.addView(TextView(context).apply {
            text = AppStrings.tr("Lazy · updates only while open", "Lazy · atualiza só aberto")
            setTextColor(UiTheme.onSurfaceDim)
            textSize = 11f
        })
        statsDrawerBox.addView(statsHdrRow, marginBottomLp(8))

        fun buildStatTile(label: String, out: (TextView) -> Unit, mono: Boolean = true): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = roundRect(UiTheme.field, dp(12).toFloat(), UiTheme.outlineSoft, dp(1))
                setPadding(dp(10), dp(7), dp(10), dp(7))
                addView(TextView(context).apply {
                    text = label
                    setTextColor(UiTheme.onSurfaceMuted)
                    textSize = 10.5f
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                val valTv = TextView(context).apply {
                    text = "-"
                    setTextColor(UiTheme.onSurface)
                    textSize = 12.5f
                    typeface = if (mono) Typeface.MONOSPACE else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, 0)
                }
                out(valTv)
                addView(valTv)
            }
        }

        fun statRow(vararg tiles: View): LinearLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            tiles.forEachIndexed { i, v ->
                addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = dp(6)
                })
            }
        }

        statsDrawerBox.addView(
            statRow(
                buildStatTile(AppStrings.tr("Framerate", "FPS"), { statValFps = it }),
                buildStatTile(AppStrings.tr("Bitrate", "Taxa de Bits"), { statValBitrate = it }),
                buildStatTile(AppStrings.tr("Packet Loss", "Perda"), { statValLoss = it })
            ),
            marginBottomLp(6)
        )
        statsDrawerBox.addView(
            statRow(
                buildStatTile(AppStrings.tr("Stream Profile", "Perfil"), { statValProfile = it }, mono = false),
                buildStatTile(AppStrings.tr("Preset", "Modo"), { statValPreset = it }, mono = false),
                buildStatTile(AppStrings.tr("Decoder", "Decodificador"), { statValCodec = it })
            ),
            marginBottomLp(6)
        )
        statsDrawerBox.addView(
            statRow(
                buildStatTile(AppStrings.tr("Stream Size & Hz", "Resolução & Hz"), { statValSize = it }),
                buildStatTile(AppStrings.tr("Windows Input", "Entrada Win+K"), { statValInput = it }, mono = false),
                buildStatTile(AppStrings.tr("Battery", "Bateria"), { statValBattery = it })
            )
        )
        card.addView(statsDrawerBox)
        box.addView(card)
        return box
    }

    private fun toggleStatsDrawer() {
        statsDrawerExpanded = !statsDrawerExpanded
        latestState?.let {
            val wfdBeaconActive = isWfdP2pActive(it)
            val setupReady = it.shellDaemonConnected && (!it.daemonOutdated || it.staleApkOnDisk)
            renderTopStatusCard(it, setupReady, wfdBeaconActive)
            if (isStatsDrawerVisible()) {
                renderStatsDrawer(it)
            }
        } ?: run {
            statsDrawerBox.visibility = if (statsDrawerExpanded) View.VISIBLE else View.GONE
        }
        if (isDiagnosticsVisible() || isStatsDrawerVisible()) {
            scheduleDiagnosticsRefresh(immediate = true)
        } else {
            cancelDiagnosticsRefresh()
        }
    }

    private fun showReceiverMenu(anchor: View) {
        receiverPopupWindow?.dismiss()
        receiverPopupWindow = null

        val state = latestState
        val st = state?.sessionState ?: "IDLE"
        val isIdle = (state?.sinkActive != true && st == "IDLE")
        val needsRestart = state != null && (
            state.pendingM3Restart ||
                !latestSetupReady ||
                state.sleepRecoveryWarning.isNotBlank() ||
                state.daemonOutdated ||
                hasRealWfdError(state)
            )

        val popupW = dp(264)
        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(16).toFloat(), UiTheme.outline, dp(1))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            elevation = dp(12).toFloat()
        }

        val popup = PopupWindow(sheet, popupW, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(12).toFloat()
            setOnDismissListener {
                if (receiverPopupWindow === this) {
                    receiverPopupWindow = null
                }
            }
        }

        fun addActionRow(
            iconType: IconType,
            iconTint: Int,
            title: String,
            titleColor: Int,
            subtitle: String,
            onClick: () -> Unit
        ) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(9), dp(10), dp(9))
                background = rippleOver(roundRect(Color.TRANSPARENT, dp(12).toFloat()), dp(12).toFloat())
                isClickable = true
                setOnClickListener {
                    popup.dismiss()
                    onClick()
                }
            }
            val iconBox = FrameLayout(context).apply {
                background = roundRect(UiTheme.surfaceHigh, dp(10).toFloat(), UiTheme.outlineSoft, dp(1))
                addView(IconView(context).apply {
                    icon = iconType
                    tint = iconTint
                }, LayoutParams(dp(17), dp(17), Gravity.CENTER))
            }
            row.addView(iconBox, LinearLayout.LayoutParams(dp(32), dp(32)).apply { marginEnd = dp(10) })

            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = title
                setTextColor(titleColor)
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            col.addView(TextView(context).apply {
                text = subtitle
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 11.5f
                setPadding(0, dp(1), 0, 0)
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            sheet.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        if (isIdle) {
            addActionRow(
                iconType = IconType.POWER,
                iconTint = UiTheme.primary,
                title = AppStrings.tr("Start Receiver", "Iniciar Receptor"),
                titleColor = UiTheme.primary,
                subtitle = AppStrings.tr("Start Win+K beacon & RTSP server", "Iniciar sinal Win+K e servidor RTSP")
            ) {
                flushTextFieldsIntoPrefs()
                callbacks?.onPrefsChanged(currentPrefs, false)
                callbacks?.onStartSink(currentPrefs)
            }
        } else {
            addActionRow(
                iconType = IconType.ROTATE,
                iconTint = if (needsRestart) UiTheme.warn else UiTheme.primary,
                title = AppStrings.tr("Restart Receiver", "Reiniciar Receptor"),
                titleColor = if (needsRestart) UiTheme.warn else UiTheme.onSurface,
                subtitle = AppStrings.tr("Disconnect PC -> Stop -> Start cleanly", "Desconectar PC -> Parar -> Iniciar limpo")
            ) {
                flushTextFieldsIntoPrefs()
                callbacks?.onPrefsChanged(currentPrefs, false)
                callbacks?.onRestartSink(currentPrefs)
            }
            sheet.addView(View(context).apply {
                setBackgroundColor(UiTheme.outlineSoft)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
                topMargin = dp(2)
                bottomMargin = dp(2)
            })
            addActionRow(
                iconType = IconType.POWER,
                iconTint = UiTheme.danger,
                title = AppStrings.tr("Stop Receiver", "Parar Receptor"),
                titleColor = UiTheme.danger,
                subtitle = AppStrings.tr("Disconnect PC & shut down server", "Desconectar PC e desligar servidor")
            ) {
                callbacks?.onStopSink()
            }
        }

        val anchorLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        val idealXOff = anchor.width - popupW
        val minAllowedXOff = -anchorLoc[0] + dp(8)
        val xOff = maxOf(idealXOff, minAllowedXOff)
        receiverPopupWindow = popup
        popup.showAsDropDown(anchor, xOff, dp(6))
    }

    private fun makeCollapsibleCategory(
        title: String,
        subtitle: String,
        initiallyExpanded: Boolean,
        extraHeaderContent: View? = null
    ): CollapsibleCategory {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(24).toFloat(), UiTheme.outlineSoft, dp(1))
            clipToOutline = true
        }

        val headerBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            isClickable = true
            foreground = rowRipple()
        }

        val titleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        titleCol.addView(TextView(context).apply {
            text = title
            setTextColor(UiTheme.primary)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        val subTv = TextView(context).apply {
            text = subtitle
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 12.5f
            setPadding(0, dp(3), 0, 0)
        }
        titleCol.addView(subTv)
        titleRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })

        val chev = TextView(context).apply {
            text = if (initiallyExpanded) "▴" else "▾"
            setTextColor(UiTheme.primary)
            textSize = 18f
            setPadding(dp(8), 0, dp(2), 0)
        }
        titleRow.addView(chev)
        headerBox.addView(titleRow)

        if (extraHeaderContent != null) {
            headerBox.addView(extraHeaderContent)
        }

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (initiallyExpanded) View.VISIBLE else View.GONE
            setPadding(0, 0, 0, dp(10))
        }

        val cat = CollapsibleCategory(root, subTv, chev, body, initiallyExpanded)
        headerBox.setOnClickListener {
            cat.setExpandedState(!cat.expanded)
        }

        root.addView(headerBox)
        root.addView(body)
        return cat
    }

    private fun markCustomAndSync(
        mutator: (SinkPreferences.Snapshot) -> SinkPreferences.Snapshot,
        applyInput: Boolean = true
    ) {
        if (suppressUiSync) return
        currentPrefs = mutator(currentPrefs.copy(streamPreset = "custom", videoCodecProfile = "custom"))
        applyPrefs(currentPrefs)
        callbacks?.onPrefsChanged(currentPrefs, applyInput)
    }

    private fun buildCustomHeaderCard(): LinearLayout {
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(24).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        card.addView(TextView(context).apply {
            text = AppStrings.tr("Custom Mode Tuning", "Ajuste Fino do Modo Personalizado")
            setTextColor(UiTheme.primary)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        card.addView(TextView(context).apply {
            text = AppStrings.tr(
                "All changes update Custom Mode cleanly without altering the 3 main presets. Copy any preset below as a baseline:",
                "Todas as alterações atualizam o Modo Personalizado sem alterar os 3 perfis principais. Copie um perfil abaixo como base:"
            )
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 12.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(3), 0, dp(10))
        })

        fun copyBaseline(baseKey: String) {
            if (suppressUiSync) return
            currentPrefs = currentPrefs.withAppliedPreset(baseKey).withAppliedPreset("custom")
            applyPrefs(currentPrefs)
            callbacks?.onPrefsChanged(currentPrefs, true)
        }
        val copyRow = equalRow(
            makeButton(AppStrings.tr("Copy Quality", "Copiar Qualidade"), UiTheme.surfaceHigh, UiTheme.onSurface) { copyBaseline("max_quality") },
            makeButton(AppStrings.tr("Copy Balanced", "Copiar Balanceado"), UiTheme.surfaceHigh, UiTheme.onSurface) { copyBaseline("mid_balanced") },
            makeButton(AppStrings.tr("Copy Fast", "Copiar Rápido"), UiTheme.surfaceHigh, UiTheme.onSurface) { copyBaseline("game_mode") }
        )
        card.addView(copyRow, marginBottomLp(10))

        pendingM3Banner = TextView(context).apply {
            text = ""
            setTextColor(UiTheme.warn)
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
            background = roundRect(UiTheme.warnContainer, dp(14).toFloat(), UiTheme.warn, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
        }
        card.addView(pendingM3Banner, marginBottomLp(8))

        presetActiveDetailText = TextView(context).apply {
            text = AppStrings.tr("Active: Custom Mode", "Ativo: Modo Personalizado")
            setTextColor(UiTheme.onSurface)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            background = roundRect(UiTheme.field, dp(14).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        card.addView(presetActiveDetailText)
        return card
    }

    private fun buildCustomCoreCategory(): CollapsibleCategory {
        catCustomCore = makeCollapsibleCategory(
            title = AppStrings.tr("1. Input, Pacing & Decoder (Live)", "1. Entrada, Pacing e Decodificador (Ao Vivo)"),
            subtitle = AppStrings.tr(
                "Startup input policy, frame pacing, keyframe keepalive & hardware decoder",
                "Política inicial de entrada, frame pacing, keepalive de keyframe e decodificador HW"
            ),
            initiallyExpanded = true
        )
        val body = catCustomCore.bodyContainer

        chkStartWithInputEnabled = SwitchRow(
            context,
            AppStrings.tr("Start with input enabled (UIBC at connect)", "Iniciar com entrada ativa (UIBC ao conectar)"),
            AppStrings.tr(
                "OFF: High-bitrate quality startup (input auto-enables when typing or via Win + K). ON: Keeps Windows persistent group & enables UIBC input immediately on connect.",
                "DESL: Início focado em alta qualidade (entrada ativa ao digitar ou pelo Win + K). LIG: Ativa UIBC imediatamente ao conectar."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.startWithInputEnabled != checked) {
                markCustomAndSync({ it.copy(startWithInputEnabled = checked) })
            }
        }.apply { isChecked = currentPrefs.startWithInputEnabled }
        body.addView(chkStartWithInputEnabled)

        selFramePacingMode = ChoiceRow(
            context,
            AppStrings.tr("Frame pacing & decoder drain (live)", "Pacing de quadros e drenagem (ao vivo)"),
            framePacingLabels()
        ) { pos ->
            val v = FRAME_PACING_VALUES.getOrElse(pos) { "turbo_game" }
            if (!suppressUiSync && currentPrefs.framePacingMode != v) {
                markCustomAndSync({ it.copy(framePacingMode = v) })
            }
        }
        body.addView(selFramePacingMode)

        selIdrKeepAliveMs = ChoiceRow(
            context,
            AppStrings.tr("Periodic keyframe refresh / IDR keepalive (live)", "Atualização periódica de keyframe / IDR (ao vivo)"),
            idrKeepAliveLabels()
        ) { pos ->
            val v = IDR_KEEPALIVE_VALUES.getOrElse(pos) { 2500 }
            if (!suppressUiSync && currentPrefs.idrKeepAliveMs != v) {
                markCustomAndSync({ it.copy(idrKeepAliveMs = v) })
            }
        }
        body.addView(selIdrKeepAliveMs)

        selPacketLossMode = ChoiceRow(
            context,
            AppStrings.tr("60fps packet-loss & corrupted frame recovery (live)", "Recuperação de perda de pacotes e erro de quadro (ao vivo)"),
            packetLossModeLabels()
        ) { pos ->
            val v = PACKET_LOSS_MODE_VALUES.getOrElse(pos) { "hold_until_idr" }
            if (!suppressUiSync && currentPrefs.packetLossRecoveryMode != v) {
                markCustomAndSync({ it.copy(packetLossRecoveryMode = v) })
            }
        }
        body.addView(selPacketLossMode)

        selPreferredDecoder = ChoiceRow(
            context,
            AppStrings.tr("Video decoder engine (live hot-swap)", "Motor decodificador de vídeo (troca ao vivo)"),
            preferredDecoderLabels()
        ) { pos ->
            val v = PREFERRED_DECODER_VALUES.getOrElse(pos) { "auto" }
            if (!suppressUiSync && currentPrefs.preferredDecoder != v) {
                markCustomAndSync({ it.copy(preferredDecoder = v) })
            }
        }
        body.addView(selPreferredDecoder)
        return catCustomCore
    }

    private fun buildCustomRtspCategory(): CollapsibleCategory {
        catCustomRtsp = makeCollapsibleCategory(
            title = AppStrings.tr("2. Display, Codec & Bitrate (RTSP M3/M4)", "2. Tela, Codec e Bitrate (RTSP M3/M4)"),
            subtitle = AppStrings.tr(
                "Reconnect Win + K to apply resolution, codec, bitrate & latency changes",
                "Reconecte pelo Win + K para aplicar alterações de resolução, codec, bitrate e latência"
            ),
            initiallyExpanded = true
        )
        val body = catCustomRtsp.bodyContainer

        chkStrictSingleOption = SwitchRow(
            context,
            AppStrings.tr("Lock resolution & refresh rate (block Windows downgrade)", "Travar resolução e taxa Hz (impedir redução do Windows)"),
            AppStrings.tr(
                "ON: Advertises ONLY your selected resolution & Hz (blocks mid-stream downgrade). OFF: Sends all resolutions up to 4K & 30–120 Hz.",
                "LIG: Anuncia APENAS sua resolução e Hz selecionados (evita queda no meio da transmissão). DESL: Envia todas as resoluções até 4K e 30–120 Hz."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.strictSingleOptionMode != checked) {
                markCustomAndSync({ it.withWindowsResHzSwitchable(!checked) })
            }
        }.apply { isChecked = currentPrefs.strictSingleOptionMode }
        body.addView(chkStrictSingleOption)

        selResolutionPreset = ChoiceRow(
            context,
            AppStrings.tr("Target resolution & aspect ratio", "Resolução alvo e proporção"),
            resPresetLabels(physWidth, physHeight)
        ) { pos ->
            val v = RES_PRESET_VALUES.getOrElse(pos) { "auto" }
            if (!suppressUiSync && currentPrefs.resPreset != v) {
                markCustomAndSync({ it.copy(resPreset = v) })
            }
        }
        body.addView(selResolutionPreset)

        selRefreshHz = ChoiceRow(
            context,
            AppStrings.tr("Preferred refresh rate (30 / 60 / 90 / 120 Hz)", "Taxa de atualização preferida (30 / 60 / 90 / 120 Hz)"),
            refreshHzLabels()
        ) { pos ->
            val v = REFRESH_HZ_VALUES.getOrElse(pos) { "120" }
            if (!suppressUiSync && currentPrefs.refreshHzPreset != v) {
                markCustomAndSync({ it.copy(refreshHzPreset = v) })
            }
        }
        body.addView(selRefreshHz)

        chkVrrEnabled = SwitchRow(
            context,
            AppStrings.tr("Variable Refresh Rate (VRR 24–120 Hz)", "Taxa de Atualização Variável (VRR 24–120 Hz)"),
            AppStrings.tr(
                "Advertises EDID Continuous Frequency (24–120 Hz) and Miracast dynamic frame-rate control.",
                "Anuncia Frequência Contínua EDID (24–120 Hz) e controle dinâmico de quadros Miracast."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.vrrEnabled != checked) {
                markCustomAndSync({ it.copy(vrrEnabled = checked) })
            }
        }.apply { isChecked = currentPrefs.vrrEnabled }
        body.addView(chkVrrEnabled)

        selCustomCodecMask = ChoiceRow(
            context,
            AppStrings.tr("Video codec profile mask (wfd_video_formats / wfd2_video_formats)", "Perfil do codec de vídeo (wfd_video_formats / wfd2)"),
            customCodecMaskLabels()
        ) { pos ->
            val v = CUSTOM_CODEC_MASK_VALUES.getOrElse(pos) { "hevc_chp_cbp" }
            if (currentPrefs.customCodecMask != v) {
                markCustomAndSync({ it.copy(customCodecMask = v, lowLatencyBaseline = (v == "cbp_only")) })
            }
        }
        body.addView(selCustomCodecMask)

        selCustomLevel = ChoiceRow(
            context,
            AppStrings.tr("H.264 / HEVC Level bitmap (Level 5.2 supports 2000×1200 @ 120 Hz)", "Bitmap Nível H.264 / HEVC (Level 5.2 suporta 2000×1200 @ 120 Hz)"),
            customLevelLabels()
        ) { pos ->
            val v = CUSTOM_LEVEL_VALUES.getOrElse(pos) { "FF" }
            if (currentPrefs.customLevelHex != v) {
                markCustomAndSync({ it.copy(customLevelHex = v) })
            }
        }
        body.addView(selCustomLevel)

        selCustomMsLatency = ChoiceRow(
            context,
            AppStrings.tr("Microsoft latency management ([MS-WFDPE] encoder pipeline)", "Gerenciamento de latência Microsoft ([MS-WFDPE])"),
            customMsLatencyLabels()
        ) { pos ->
            val v = CUSTOM_MS_LATENCY_VALUES.getOrElse(pos) { "low" }
            if (currentPrefs.customMsLatencyMode != v) {
                markCustomAndSync({ it.copy(customMsLatencyMode = v) })
            }
        }
        body.addView(selCustomMsLatency)

        selCustomMaxBitrate = ChoiceRow(
            context,
            AppStrings.tr("Maximum stream bitrate (microsoft_max_bitrate)", "Bitrate máximo do stream (microsoft_max_bitrate)"),
            customMaxBitrateLabels()
        ) { pos ->
            val v = CUSTOM_MAX_BITRATE_VALUES.getOrElse(pos) { 100 }
            if (currentPrefs.customMaxBitrateMbps != v) {
                markCustomAndSync({ it.copy(customMaxBitrateMbps = v) })
            }
        }
        body.addView(selCustomMaxBitrate)

        selCustomWfdLatency = ChoiceRow(
            context,
            AppStrings.tr("WFD sink decoder latency target (5 ms units)", "Latência alvo do decodificador WFD (unidades de 5 ms)"),
            customWfdLatencyLabels()
        ) { pos ->
            val v = CUSTOM_WFD_LATENCY_VALUES.getOrElse(pos) { "00" }
            if (currentPrefs.customWfdLatencyHex != v) {
                markCustomAndSync({ it.copy(customWfdLatencyHex = v) })
            }
        }
        body.addView(selCustomWfdLatency)

        selRtcpFeedbackMode = ChoiceRow(
            context,
            AppStrings.tr("RTCP congestion feedback (microsoft_rtcp_capability)", "Retorno de congestionamento RTCP (microsoft_rtcp_capability)"),
            rtcpFeedbackLabels()
        ) { pos ->
            val v = RTCP_FEEDBACK_VALUES.getOrElse(pos) { "adaptive_rtcp" }
            if (!suppressUiSync && currentPrefs.rtcpFeedbackMode != v) {
                markCustomAndSync({ it.copy(rtcpFeedbackMode = v) })
            }
        }
        body.addView(selRtcpFeedbackMode)

        selCustomSliceEncoding = ChoiceRow(
            context,
            AppStrings.tr("Sub-frame slice encoding (min-slice-size / slice-enc-params)", "Codificação em fatias/slices (min-slice-size / slice-enc)"),
            customSliceLabels()
        ) { pos ->
            val v = CUSTOM_SLICE_VALUES.getOrElse(pos) { "0000" }
            if (currentPrefs.customSliceEncoding != v) {
                markCustomAndSync({ it.copy(customSliceEncoding = v) })
            }
        }
        body.addView(selCustomSliceEncoding)

        selCustomVfrFpsCtl = ChoiceRow(
            context,
            AppStrings.tr("Variable Frame Rate & frame skipping (frame-rate-control-support)", "Taxa de quadros variável e pulo de quadros (VFR)"),
            customVfrLabels()
        ) { pos ->
            val v = CUSTOM_VFR_VALUES.getOrElse(pos) { "00" }
            if (currentPrefs.customVfrFpsCtl != v) {
                markCustomAndSync({ it.copy(customVfrFpsCtl = v) })
            }
        }
        body.addView(selCustomVfrFpsCtl)

        chkCustomFormatChange = SwitchRow(
            context,
            AppStrings.tr("In-band SPS/PPS dynamic format change", "Troca dinâmica de formato SPS/PPS em banda"),
            AppStrings.tr(
                "Advertises microsoft_format_change_capability: supported so Windows can adapt resolution/fps seamlessly.",
                "Anuncia microsoft_format_change_capability: supported para o Windows adaptar resolução/fps sem corte."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.customFormatChange != checked) {
                markCustomAndSync({ it.copy(customFormatChange = checked) })
            }
        }.apply { isChecked = currentPrefs.customFormatChange }
        body.addView(chkCustomFormatChange)

        selCustomTransport = ChoiceRow(
            context,
            AppStrings.tr("Media transport protocol (wfd_client_rtp_ports)", "Protocolo de transporte de mídia (wfd_client_rtp_ports)"),
            customTransportLabels()
        ) { pos ->
            val v = CUSTOM_TRANSPORT_VALUES.getOrElse(pos) { "udp" }
            if (currentPrefs.customTransportMode != v) {
                markCustomAndSync({ it.copy(customTransportMode = v) })
            }
        }
        body.addView(selCustomTransport)
        return catCustomRtsp
    }

    private fun buildCustomAudioCategory(): CollapsibleCategory {
        catCustomAudio = makeCollapsibleCategory(
            title = AppStrings.tr("3. Audio Quality & Buffer", "3. Qualidade e Buffer de Áudio"),
            subtitle = AppStrings.tr(
                "Codec selection (AAC / Uncompressed LPCM) and live AudioTrack buffer",
                "Escolha do codec (AAC / LPCM sem compressão) e buffer AudioTrack ao vivo"
            ),
            initiallyExpanded = true
        )
        val body = catCustomAudio.bodyContainer

        selAudioCodec = ChoiceRow(
            context,
            AppStrings.tr("Audio codec (wfd_audio_codecs, reconnect Win + K)", "Codec de áudio (wfd_audio_codecs, reconecte via Win + K)"),
            audioLabels()
        ) { pos ->
            val v = AUDIO_VALUES.getOrElse(pos) { "aac" }
            if (!suppressUiSync && currentPrefs.audioCodecPref != v) {
                markCustomAndSync({
                    it.copy(
                        audioCodecPref = v,
                        maxAudioQuality = (v == "lpcm" && it.audioLatencyMode == "safe")
                    )
                }, applyInput = false)
            }
        }
        body.addView(selAudioCodec)

        selAudioLatency = ChoiceRow(
            context,
            AppStrings.tr("AudioTrack buffer & performance mode (live)", "Buffer do AudioTrack e latência (ao vivo)"),
            audioLatencyLabels()
        ) { pos ->
            val v = AUDIO_LATENCY_VALUES.getOrElse(pos) { "ultra_low" }
            if (!suppressUiSync && currentPrefs.audioLatencyMode != v) {
                markCustomAndSync({
                    it.copy(
                        audioLatencyMode = v,
                        maxAudioQuality = (it.audioCodecPref == "lpcm" && v == "safe")
                    )
                })
            }
        }
        body.addView(selAudioLatency)
        return catCustomAudio
    }

    private fun buildSettingsSubScreen(cat: SettingsCategory): LinearLayout {
        return when (cat) {
            SettingsCategory.GENERAL -> buildGeneralSubScreen()
            SettingsCategory.STYLUS -> buildStylusSubScreen()
            SettingsCategory.PERIPHERALS -> buildPeripheralsSubScreen()
            SettingsCategory.INTERFACE -> buildInterfaceSubScreen()
            SettingsCategory.NETWORK -> buildNetworkSubScreen()
            SettingsCategory.DIAGNOSTICS -> buildDiagnosticsSubScreen()
        }
    }

    private fun makeSubCard(): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(22).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(0, dp(6), 0, dp(12))
            clipToOutline = true
        }
    }

    private fun buildGeneralSubScreen(): LinearLayout {
        val body = makeSubCard()

        selAppLanguage = ChoiceRow(
            context,
            AppStrings.tr("App language", "Idioma do aplicativo"),
            appLanguageLabels()
        ) { pos ->
            val v = APP_LANGUAGE_VALUES.getOrElse(pos) { AppStrings.LANG_SYSTEM }
            if (!suppressUiSync && currentPrefs.appLanguage != v) {
                currentPrefs = currentPrefs.copy(appLanguage = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
                callbacks?.onLanguageChanged()
            }
        }
        searchTargetViews["gen_language"] = selAppLanguage
        body.addView(selAppLanguage)

        selAppTheme = ChoiceRow(
            context,
            AppStrings.tr("App theme", "Tema do aplicativo"),
            appThemeLabels()
        ) { pos ->
            val v = APP_THEME_VALUES.getOrElse(pos) { UiTheme.THEME_SYSTEM }
            if (!suppressUiSync && currentPrefs.appTheme != v) {
                currentPrefs = currentPrefs.copy(appTheme = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
                callbacks?.onThemeChanged()
            }
        }
        searchTargetViews["gen_theme"] = selAppTheme
        body.addView(selAppTheme)

        inpDeviceName = makeEditText(defaultDeviceName).apply {
            maxLines = 1
            isSingleLine = true
            addTextChangedListener(simpleTextWatcher {
                if (!suppressUiSync) {
                    val v = it.trim().ifBlank { defaultDeviceName }
                    if (currentPrefs.deviceName != v) {
                        currentPrefs = currentPrefs.copy(deviceName = v)
                        updatePresetSummariesUi(currentPrefs)
                        callbacks?.onPrefsChanged(currentPrefs, false)
                    }
                }
            })
        }
        val devNameRow = makeFieldRow(
            AppStrings.tr("Miracast receiver name (defaults to Android device name)", "Nome do receptor Miracast (padrão: nome do dispositivo)"),
            inpDeviceName
        )
        searchTargetViews["gen_device_name"] = devNameRow
        body.addView(devNameRow)

        val resetNameRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
            addView(TextView(context).apply {
                text = AppStrings.tr("Device default: \"$defaultDeviceName\"", "Padrão do dispositivo: \"$defaultDeviceName\"")
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12.5f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(makeButton(AppStrings.tr("Use Device Name", "Usar Nome Padrão"), UiTheme.surfaceHigh, UiTheme.onSurface) {
                suppressUiSync = true
                try {
                    inpDeviceName.setText(defaultDeviceName)
                } finally {
                    suppressUiSync = false
                }
                if (currentPrefs.deviceName != defaultDeviceName) {
                    currentPrefs = currentPrefs.copy(deviceName = defaultDeviceName)
                    updatePresetSummariesUi(currentPrefs)
                    callbacks?.onPrefsChanged(currentPrefs, false)
                }
            }.apply {
                textSize = 12f
                setPadding(dp(12), dp(6), dp(12), dp(6))
            })
        }
        body.addView(resetNameRow)

        chkSettingsPersistSound = SwitchRow(
            context,
            AppStrings.tr("Remember sound (On/Off) across restarts", "Lembrar estado do som (Lig/Desl) ao reiniciar"),
            AppStrings.tr(
                "OFF (Default): Sound starts muted every launch. ON: Saves your Sound On/Off toggle across restarts.",
                "DESL (Padrão): O som inicia mudo ao abrir o app. LIG: Salva o botão Som Ligado/Desligado entre sessões."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.persistSoundEnabled != checked) {
                currentPrefs = currentPrefs.copy(persistSoundEnabled = checked)
                applyPrefs(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }.apply { isChecked = currentPrefs.persistSoundEnabled }
        searchTargetViews["gen_persist_sound"] = chkSettingsPersistSound
        body.addView(chkSettingsPersistSound)

        selScreenFitMode = ChoiceRow(
            context,
            AppStrings.tr("Screen fit mode (live)", "Modo de ajuste da tela (ao vivo)"),
            screenFitLabels()
        ) { pos ->
            val v = SCREEN_FIT_VALUES.getOrElse(pos) { "fit" }
            if (!suppressUiSync && currentPrefs.screenFitMode != v) {
                currentPrefs = currentPrefs.copy(screenFitMode = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["gen_screen_fit"] = selScreenFitMode
        body.addView(selScreenFitMode)

        chkPortraitEdidEnabled = SwitchRow(
            context,
            AppStrings.tr("Portrait EDID when rotated vertically", "EDID Retrato quando girado na vertical"),
            AppStrings.tr(
                "OFF (Default): Always advertises landscape EDID. ON: Rotates EDID (e.g. 1200×2000) when you toggle Portrait orientation.",
                "DESL (Padrão): Anuncia sempre EDID paisagem. LIG: Gira o EDID (ex.: 1200×2000) ao alternar para orientação Retrato."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.portraitEdidEnabled != checked) {
                currentPrefs = currentPrefs.copy(portraitEdidEnabled = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }.apply { isChecked = false }
        searchTargetViews["gen_portrait_edid"] = chkPortraitEdidEnabled
        body.addView(chkPortraitEdidEnabled)

        edidAutoSummaryValue = makeInfoValue(
            "${physWidth}\u00d7${physHeight} • 30 / 60 / 90 / 120 Hz",
            monospace = false
        )
        body.addView(makeInfoRow(AppStrings.tr("Advertised display & Hz (EDID)", "Tela e Hz anunciados (EDID)"), edidAutoSummaryValue))

        val resetBtn = makeButton(AppStrings.tr("Reset All Settings to Defaults", "Restaurar Todos os Ajustes de Fábrica"), UiTheme.dangerContainer, UiTheme.danger) {
            AlertDialog.Builder(context)
                .setTitle(AppStrings.tr("Reset all settings?", "Restaurar todas as configurações?"))
                .setMessage(AppStrings.tr(
                    "Restores Balanced Mode, default device name, HUD, and all optional toggles back to factory defaults.",
                    "Restaura o Modo Balanceado, nome padrão do dispositivo, HUD e todas as opções para o padrão de fábrica."
                ))
                .setPositiveButton(AppStrings.tr("Reset", "Restaurar")) { _, _ -> callbacks?.onResetAllSettings() }
                .setNegativeButton(AppStrings.tr("Cancel", "Cancelar"), null)
                .show()
        }
        searchTargetViews["gen_reset_all"] = resetBtn
        body.addView(resetBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            topMargin = dp(8)
            bottomMargin = dp(6)
        })
        return body
    }

    private fun buildStylusSubScreen(): LinearLayout {
        val body = makeSubCard()

        body.addView(makeSectionHeader(AppStrings.tr("Stylus & Touch", "Caneta e Toque")))
        selInputMode = ChoiceRow(context, AppStrings.tr("Stylus & touch mode (live)", "Modo de caneta e toque (ao vivo)"), inputModeLabels()) { pos ->
            val v = INPUT_MODE_VALUES.getOrElse(pos) { "pen_palm_reject" }
            if (!suppressUiSync && currentPrefs.inputMode != v) {
                currentPrefs = currentPrefs.copy(inputMode = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["sty_input_mode"] = selInputMode
        body.addView(selInputMode)

        selSpenButtonAction = ChoiceRow(context, AppStrings.tr("S-Pen side button action (live)", "Ação do botão lateral da S-Pen (ao vivo)"), spenBtnLabels()) { pos ->
            val customCmds = getCustomCommandsList(currentPrefs)
            val allValues = ArrayList<String>(SPEN_BTN_VALUES.size + customCmds.size).apply {
                addAll(SPEN_BTN_VALUES)
                for (c in customCmds) add(c.id)
            }
            val v = allValues.getOrElse(pos) { "right_click" }
            if (!suppressUiSync && currentPrefs.spenButtonAction != v) {
                currentPrefs = currentPrefs.copy(spenButtonAction = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["sty_spen_btn"] = selSpenButtonAction
        body.addView(selSpenButtonAction)

        val manageCustomInputRow = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            minimumHeight = dp(56)
            gravity = Gravity.CENTER_VERTICAL
            background = rowRipple()
            isClickable = true
            setOnClickListener { openCustomCommandManager() }
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Custom Action Manager (Create keyboard shortcuts for S-Pen & Bar)",
                    "Gerenciador de Ações Personalizadas (Atalhos p/ S-Pen e Barra)"
                )
                setTextColor(UiTheme.primary)
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Build custom key combos or single keys, add them to the Shortcut Bar, or assign them to the S-Pen barrel button.",
                    "Crie combinações de teclas ou teclas únicas, adicione à Barra de Atalhos ou atribua ao botão lateral da S-Pen."
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12f
                setPadding(0, dp(2), 0, 0)
            })
        }
        searchTargetViews["sty_custom_actions"] = manageCustomInputRow
        body.addView(manageCustomInputRow)

        penPressureCurveCard = PenPressureCurveCard(context) { curve ->
            val serialized = curve.serialize()
            if (!suppressUiSync && currentPrefs.spenPressureCurve != serialized) {
                currentPrefs = currentPrefs.copy(spenPressureCurve = serialized)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["sty_pressure_curve"] = penPressureCurveCard
        body.addView(penPressureCurveCard)

        chkShowPenCursor = SwitchRow(context, AppStrings.tr("Stylus hover & pressure ring", "Anel de pressão e cursor da caneta"), null) { checked ->
            if (!suppressUiSync && currentPrefs.showPenCursor != checked) {
                currentPrefs = currentPrefs.copy(showPenCursor = checked)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        searchTargetViews["sty_pressure_ring"] = chkShowPenCursor
        body.addView(chkShowPenCursor)

        return body
    }

    private fun buildPeripheralsSubScreen(): LinearLayout {
        val body = makeSubCard()

        body.addView(makeSectionHeader(AppStrings.tr("Mouse, Keyboard & Volume Keys", "Mouse, Teclado e Botões de Volume")))
        selKbdMouseMode = ChoiceRow(context, AppStrings.tr("Keyboard & mouse protocol (live)", "Protocolo de teclado e mouse (ao vivo)"), kbdMouseModeLabels()) { pos ->
            val v = KBD_MOUSE_MODE_VALUES.getOrElse(pos) { "composite_mouse_all_hid" }
            if (!suppressUiSync && currentPrefs.kbdMouseMode != v) {
                currentPrefs = currentPrefs.copy(kbdMouseMode = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["per_kbd_mode"] = selKbdMouseMode
        body.addView(selKbdMouseMode)

        chkShowAndroidMouseCursor = SwitchRow(
            context,
            AppStrings.tr("Show Android mouse cursor", "Mostrar cursor de mouse do Android"),
            AppStrings.tr(
                "OFF (Default, Hidden): Hides Android's local cursor over the stream so only Windows' real cursor is visible (ideal for Extend Mode).",
                "DESL (Padrão, Oculto): Oculta o cursor local do Android para mostrar apenas o cursor real do Windows (ideal para Estender Tela)."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.showAndroidMouseCursor != checked) {
                currentPrefs = currentPrefs.copy(showAndroidMouseCursor = checked)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        searchTargetViews["per_android_cursor"] = chkShowAndroidMouseCursor
        body.addView(chkShowAndroidMouseCursor)

        chkMouseCapture = SwitchRow(
            context,
            AppStrings.tr("Capture mouse automatically", "Capturar mouse automaticamente"),
            AppStrings.tr(
                "USB / Bluetooth mouse & folio trackpad pointer while streaming",
                "Ponteiro de mouse USB / Bluetooth e teclado-capa durante a transmissão"
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.autoCaptureMouse != checked) {
                currentPrefs = currentPrefs.copy(autoCaptureMouse = checked)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = true }
        searchTargetViews["per_mouse_capture"] = chkMouseCapture
        body.addView(chkMouseCapture)

        chkOverrideVolumeButtons = SwitchRow(
            context,
            AppStrings.tr("Volume buttons control Windows PC", "Botões de volume controlam o PC Windows"),
            AppStrings.tr(
                "OFF (Default): Tablet volume keys change tablet volume. ON: While mirroring, tablet Volume Up/Down keys send Windows Volume Up/Down instead.",
                "DESL (Padrão): Os botões alteram o volume do tablet. LIG: Ao espelhar, Volume +/− controlam o volume do Windows."
            )
        ) { checked ->
            if (::chkShowVolumeOsd.isInitialized) chkShowVolumeOsd.isEnabled = checked
            if (!suppressUiSync && currentPrefs.overrideVolumeButtons != checked) {
                currentPrefs = currentPrefs.copy(overrideVolumeButtons = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        searchTargetViews["per_vol_buttons"] = chkOverrideVolumeButtons
        body.addView(chkOverrideVolumeButtons)

        chkShowVolumeOsd = SwitchRow(
            context,
            AppStrings.tr("Show PC volume indicator (OSD)", "Mostrar indicador de volume do PC (OSD)"),
            AppStrings.tr(
                "Displays a subtle temporary pill ('PC Vol +' / 'PC Vol −') when hardware volume keys control Windows.",
                "Exibe um aviso discreto ('PC Vol +' / 'PC Vol −') ao ajustar o volume do Windows pelos botões físicos."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.showVolumeOsd != checked) {
                currentPrefs = currentPrefs.copy(showVolumeOsd = checked)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply {
            isChecked = true
            isEnabled = currentPrefs.overrideVolumeButtons
        }
        searchTargetViews["per_vol_osd"] = chkShowVolumeOsd
        body.addView(chkShowVolumeOsd)

        body.addView(makeSectionHeader(AppStrings.tr("Controller / Gamepad", "Controle / Gamepad")))
        selControllerMode = ChoiceRow(context, AppStrings.tr("Bluetooth / USB controller mode (live)", "Modo do controle Bluetooth / USB (ao vivo)"), controllerModeLabels()) { pos ->
            val v = CONTROLLER_MODE_VALUES.getOrElse(pos) { "auto" }
            if (!suppressUiSync && currentPrefs.controllerMode != v) {
                currentPrefs = currentPrefs.copy(controllerMode = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["per_controller"] = selControllerMode
        body.addView(selControllerMode)

        body.addView(makeSectionHeader(AppStrings.tr("Quick Actions", "Ações Rápidas")))

        val openImeRow = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(60)
            gravity = Gravity.CENTER_VERTICAL
            background = rowRipple()
            isClickable = true
            setOnClickListener { callbacks?.onOpenVirtualKeyboard() }
            addView(TextView(context).apply {
                text = AppStrings.tr("Open virtual keyboard now (types into Windows)", "Abrir teclado virtual agora (digita no Windows)")
                setTextColor(UiTheme.onSurface)
                textSize = 15f
            })
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Closes settings and opens the soft keyboard. Touch anywhere on the stream outside the keyboard to close it.",
                    "Fecha os ajustes e abre o teclado na tela. Toque em qualquer ponto fora do teclado para fechá-lo."
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12.5f
                setPadding(0, dp(2), 0, 0)
            })
        }
        body.addView(openImeRow)

        val resendHidRow = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(60)
            gravity = Gravity.CENTER_VERTICAL
            background = rowRipple()
            isClickable = true
            setOnClickListener { callbacks?.onResendHidDescriptors() }
            addView(TextView(context).apply {
                text = AppStrings.tr("Re-send USB HID descriptors to Windows", "Reenviar descritores USB HID para o Windows")
                setTextColor(UiTheme.onSurface)
                textSize = 15f
            })
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Tap if you checked \"Allow input\" in Windows Win + K after connecting.",
                    "Toque se você marcou \"Permitir entrada\" no Win + K do Windows depois de já estar conectado."
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12.5f
                setPadding(0, dp(2), 0, 0)
            })
        }
        searchTargetViews["per_resend_hid"] = resendHidRow
        body.addView(resendHidRow)

        val copyWinPolicyRow = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(60)
            gravity = Gravity.CENTER_VERTICAL
            background = rowRipple()
            isClickable = true
            setOnClickListener {
                val cmd = "reg add \"HKLM\\SOFTWARE\\Policies\\Microsoft\\Windows\\Connect\" /v AllowUserInputFromWirelessDisplayReceiver /t REG_DWORD /d 1 /f"
                callbacks?.onCopyDiagnostics(cmd)
            }
            addView(TextView(context).apply {
                text = AppStrings.tr("Copy Windows 11 Allow-Input Registry Command", "Copiar Comando de Registro 'Permitir Entrada' do Win 11")
                setTextColor(UiTheme.onSurface)
                textSize = 15f
            })
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "If \"Allow mouse, keyboard, touch, and pen input\" is grayed out in Win + K, run this command as Admin on Windows.",
                    "Se a opção \"Permitir entrada de mouse, teclado, toque e caneta\" estiver cinza no Win + K, execute isto como Administrador no Windows."
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12.5f
                setPadding(0, dp(2), 0, 0)
            })
        }
        body.addView(copyWinPolicyRow)

        body.addView(TextView(context).apply {
            text = AppStrings.tr(
                "How Keyboard, Mouse, Gamepad, Pen & Touch work on Windows 11:\n" +
                    "1. All-in-One 0x01 Composite USB HIDC routes Mouse (0x28), Input-Only Keyboard (0x29), and W3C Gamepad (0x2B) alongside S-Pen (0x14), 10-Finger Touch (0x13), and Consumer Control (0x2A).\n" +
                    "2. Both the on-screen virtual keyboard and Bluetooth/USB keyboards send standard USB HID key reports over the same verified channel.\n" +
                    "3. If typing is blocked on Windows while Mouse/Touch/Pen work, check Windows Device Installation Restrictions (DenyDeviceClasses for {4d36e96b-e325-11ce-bfc1-08002be10318}) or allow Hardware ID HID\\VID_045E&PID_9002&Col02.",
                "Como Teclado, Mouse, Controle, Caneta e Toque funcionam no Windows 11:\n" +
                    "1. O USB HIDC Composto 0x01 envia Mouse (0x28), Teclado Somente-Entrada (0x29) e Gamepad W3C (0x2B) junto com S-Pen (0x14), Toque 10 dedos (0x13) e Mídia/Volume (0x2A).\n" +
                    "2. Tanto o teclado virtual na tela quanto teclados Bluetooth/USB enviam relatórios HID padrão pelo mesmo canal.\n" +
                    "3. Se a digitação estiver bloqueada no Windows enquanto Mouse/Caneta funcionam, verifique restrições de driver (DenyDeviceClasses {4d36e96b-e325-11ce-bfc1-08002be10318}) ou libere o ID HID\\VID_045E&PID_9002&Col02."
            )
            setTextColor(UiTheme.onSurfaceDim)
            textSize = 12.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(16), dp(8), dp(16), dp(4))
        })
        return body
    }

    private fun buildInterfaceSubScreen(): LinearLayout {
        val body = makeSubCard()

        body.addView(makeSectionHeader(AppStrings.tr("Floating Toolbar", "Barra Flutuante")))
        selToolbarStyle = ChoiceRow(context, AppStrings.tr("Toolbar style", "Estilo da barra"), toolbarStyleLabels()) { pos ->
            val v = TOOLBAR_STYLE_VALUES.getOrElse(pos) { "floating" }
            if (!suppressUiSync && currentPrefs.toolbarStyle != v) {
                currentPrefs = currentPrefs.copy(toolbarStyle = v)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["ui_toolbar_style"] = selToolbarStyle
        body.addView(selToolbarStyle)

        selToolbarIdle = ChoiceRow(context, AppStrings.tr("Toolbar button when idle", "Botão da barra em repouso"), toolbarIdleLabels()) { pos ->
            val v = TOOLBAR_IDLE_VALUES.getOrElse(pos) { "transparent" }
            if (!suppressUiSync && currentPrefs.toolbarIdle != v) {
                currentPrefs = currentPrefs.copy(toolbarIdle = v)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        body.addView(selToolbarIdle)

        chkEnableBrightnessTools = SwitchRow(
            context,
            AppStrings.tr("In-app brightness & Black-Screen Drawing Pad", "Brilho no app e Tela Preta p/ Desenho"),
            AppStrings.tr(
                "OFF (Default): Clean toolbar. ON: Adds a Brightness icon to adjust tablet brightness & turn the screen pitch-black while keeping S-Pen/Touch active.",
                "DESL (Padrão): Barra limpa. LIG: Adiciona ícone de Brilho para ajustar o brilho e escurecer totalmente a tela mantendo S-Pen e Toque ativos."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.enableBrightnessTools != checked) {
                currentPrefs = currentPrefs.copy(enableBrightnessTools = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        searchTargetViews["ui_brightness_pad"] = chkEnableBrightnessTools
        body.addView(chkEnableBrightnessTools)

        body.addView(makeSectionHeader(AppStrings.tr("Shortcut Bar Customization", "Personalização da Barra de Atalhos")))
        shortcutDockSummaryCard = ShortcutDockSummaryCard(
            context = context,
            onOpenCustomizer = {
                val customCmds = getCustomCommandsList(currentPrefs)
                ShortcutDockCustomizerDialog.show(
                    context = context,
                    initialLayout = ShortcutDockConfig.parse(currentPrefs.shortcutDockLayout, customCmds),
                    customCommands = customCmds,
                    audioLatencySafe = currentPrefs.audioLatencyMode == "safe",
                    onOpenCustomCommands = { editedLayout -> openCustomCommandManager(editedLayout) }
                ) { nextLayout ->
                    val serialized = nextLayout.serialize()
                    if (currentPrefs.shortcutDockLayout != serialized) {
                        currentPrefs = currentPrefs.copy(shortcutDockLayout = serialized)
                        shortcutDockSummaryCard.render(nextLayout, currentPrefs.audioLatencyMode == "safe", getCustomCommandsList(currentPrefs))
                        callbacks?.onPrefsChanged(currentPrefs, true)
                    }
                }
            },
            onOpenCustomCommands = { openCustomCommandManager() },
            onResetDefault = {
                val customCmds = getCustomCommandsList(currentPrefs)
                val defLayout = ShortcutDockConfig.parse(ShortcutDockConfig.DEFAULT_SERIALIZED, customCmds)
                val serialized = defLayout.serialize()
                if (currentPrefs.shortcutDockLayout != serialized) {
                    currentPrefs = currentPrefs.copy(shortcutDockLayout = serialized)
                    shortcutDockSummaryCard.render(defLayout, currentPrefs.audioLatencyMode == "safe", customCmds)
                    callbacks?.onPrefsChanged(currentPrefs, true)
                }
            }
        )
        searchTargetViews["ui_shortcut_dock"] = shortcutDockSummaryCard
        body.addView(shortcutDockSummaryCard)

        body.addView(makeSectionHeader(AppStrings.tr("Floating Status Bar & OLED Guard", "Barra de Status Flutuante e Proteção OLED")))
        chkStatsBar = SwitchRow(
            context,
            AppStrings.tr("Show floating status bar", "Mostrar barra de status flutuante"),
            AppStrings.tr(
                "Draggable compact pill (defaults to FPS & Battery; toggle extra badges below).",
                "Cápsula compacta arrastável (padrão: FPS e Bateria; ative itens extras abaixo)."
            )
        ) { checked ->
            if (::chkStatsShowFps.isInitialized) chkStatsShowFps.isEnabled = checked
            if (::chkStatsShowBitrate.isInitialized) chkStatsShowBitrate.isEnabled = checked
            if (::chkStatsShowLoss.isInitialized) chkStatsShowLoss.isEnabled = checked
            if (::chkStatsShowProfile.isInitialized) chkStatsShowProfile.isEnabled = checked
            if (::chkStatsShowPreset.isInitialized) chkStatsShowPreset.isEnabled = checked
            if (::chkStatsShowCodec.isInitialized) chkStatsShowCodec.isEnabled = checked
            if (::chkStatsShowInput.isInitialized) chkStatsShowInput.isEnabled = checked
            if (::chkStatsShowBattery.isInitialized) chkStatsShowBattery.isEnabled = checked
            if (!suppressUiSync && currentPrefs.statsBarEnabled != checked) {
                currentPrefs = currentPrefs.copy(statsBarEnabled = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }
        searchTargetViews["ui_stats_bar"] = chkStatsBar
        body.addView(chkStatsBar)

        chkStatsShowFps = SwitchRow(
            context,
            AppStrings.tr("Show FPS in status bar", "Mostrar FPS na barra de status"),
            AppStrings.tr("Display live decoded frames per second (e.g. 60 fps).", "Exibe quadros decodificados por segundo em tempo real (ex.: 60 fps).")
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowFps != checked) {
                currentPrefs = currentPrefs.copy(statsShowFps = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = true }
        body.addView(chkStatsShowFps)

        chkStatsShowBitrate = SwitchRow(
            context,
            AppStrings.tr("Show live bitrate (Mbps) in status bar", "Mostrar bitrate ao vivo (Mbps) na barra"),
            AppStrings.tr(
                "OFF (Default): Optional live Wi-Fi video throughput counter (e.g. 18.4M).",
                "DESL (Padrão): Contador opcional da taxa de vídeo Wi-Fi ao vivo (ex.: 18.4M)."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowBitrate != checked) {
                currentPrefs = currentPrefs.copy(statsShowBitrate = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        body.addView(chkStatsShowBitrate)

        chkStatsShowLoss = SwitchRow(
            context,
            AppStrings.tr("Show packet loss % in status bar", "Mostrar % de perda na barra"),
            AppStrings.tr(
                "OFF (Default): Displays live rolling RTP packet loss percentage (L:0% / L:1.2%) during the session.",
                "DESL (Padrão): Exibe a porcentagem recente de perda de pacotes RTP (L:0% / L:1.2%) durante a sessão."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowLoss != checked) {
                currentPrefs = currentPrefs.copy(statsShowLoss = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        searchTargetViews["ui_stats_loss"] = chkStatsShowLoss
        body.addView(chkStatsShowLoss)

        chkStatsShowProfile = SwitchRow(
            context,
            AppStrings.tr("Show stream profile in status bar", "Mostrar perfil do stream na barra"),
            AppStrings.tr(
                "Display negotiated Windows encoder profile (H.264 High, H.264 CBP, or HEVC).",
                "Exibe o perfil negociado com o Windows (H.264 High, H.264 CBP ou HEVC)."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowProfile != checked) {
                currentPrefs = currentPrefs.copy(statsShowProfile = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        body.addView(chkStatsShowProfile)

        chkStatsShowPreset = SwitchRow(
            context,
            AppStrings.tr("Show active preset in status bar", "Mostrar modo ativo na barra"),
            AppStrings.tr("Display short preset badge (Max, Mid, Game, or Custom).", "Exibe o selo resumido do modo (Max, Mid, Game ou Custom).")
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowPreset != checked) {
                currentPrefs = currentPrefs.copy(statsShowPreset = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        body.addView(chkStatsShowPreset)

        chkStatsShowCodec = SwitchRow(
            context,
            AppStrings.tr("Show hardware decoder in status bar", "Mostrar decodificador HW na barra"),
            AppStrings.tr(
                "Display compact tablet hardware decoder name (e.g. qcom.avc, c2.qti.avc.ll).",
                "Exibe o nome compacto do decodificador do tablet (ex.: qcom.avc)."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowCodec != checked) {
                currentPrefs = currentPrefs.copy(statsShowCodec = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        body.addView(chkStatsShowCodec)

        chkStatsShowInput = SwitchRow(
            context,
            AppStrings.tr("Show Windows input permission in status bar", "Mostrar permissão de entrada Win+K na barra"),
            AppStrings.tr(
                "OFF (Default): Shows compact IN:ON / IN:OFF badge indicating whether Windows Win + K 'Allow input' is enabled.",
                "DESL (Padrão): Exibe selo ENT:ON / ENT:OFF indicando se 'Permitir entrada' no Win + K do Windows está ativo."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowInput != checked) {
                currentPrefs = currentPrefs.copy(statsShowInput = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = false }
        searchTargetViews["ui_stats_input"] = chkStatsShowInput
        body.addView(chkStatsShowInput)

        chkStatsShowBattery = SwitchRow(
            context,
            AppStrings.tr("Show battery in status bar", "Mostrar bateria na barra de status"),
            AppStrings.tr("Display tablet battery percentage and charging indicator.", "Exibe a porcentagem de bateria do tablet e ícone de carregamento.")
        ) { checked ->
            if (!suppressUiSync && currentPrefs.statsShowBattery != checked) {
                currentPrefs = currentPrefs.copy(statsShowBattery = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = true }
        body.addView(chkStatsShowBattery)

        chkOledBurnInGuard = SwitchRow(
            context,
            AppStrings.tr("OLED burn-in guard & idle dimming", "Proteção contra burn-in OLED e escurecimento"),
            AppStrings.tr(
                "Gently pixel-shifts floating HUD controls and dims static waiting screens after inactivity.",
                "Desloca levemente os controles flutuantes e reduz brilho em telas de espera paradas."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.oledBurnInGuard != checked) {
                currentPrefs = currentPrefs.copy(oledBurnInGuard = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, true)
            }
        }.apply { isChecked = true }
        searchTargetViews["ui_oled_guard"] = chkOledBurnInGuard
        body.addView(chkOledBurnInGuard)

        val reset = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            minimumHeight = dp(60)
            gravity = Gravity.CENTER_VERTICAL
            background = rowRipple()
            isClickable = true
            setOnClickListener { callbacks?.onResetOverlayPositions() }
            addView(TextView(context).apply {
                text = AppStrings.tr("Reset floating overlay positions", "Restaurar posição das barras flutuantes")
                setTextColor(UiTheme.onSurface)
                textSize = 15f
            })
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Bring the toolbar button and stats bar back to their default spots.",
                    "Retorna o botão da barra e o status para a posição original."
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12.5f
                setPadding(0, dp(2), 0, 0)
            })
        }
        body.addView(reset)
        return body
    }

    private fun buildPairingScreenContainer(): LinearLayout {
        val wrapper = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        val setupCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(24).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topBar.addView(TextView(context).apply {
            text = AppStrings.tr("Win + K Pairing & Helper Setup", "Pareamento e Auxiliar Win + K")
            setTextColor(UiTheme.primary)
            textSize = 17f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        topBar.addView(makeButton(AppStrings.tr("\u25c2 Back", "\u25c2 Voltar"), UiTheme.surfaceHigh, UiTheme.onSurface) {
            setDashboardPage(pageBeforePairing)
        }.apply {
            textSize = 12.5f
            setPadding(dp(12), dp(6), dp(12), dp(6))
        })
        setupCard.addView(topBar, marginBottomLp(10))

        pairingStatusBanner = TextView(context).apply {
            text = AppStrings.tr("Checking pairing helper status...", "Verificando status do auxiliar de pareamento...")
            setTextColor(UiTheme.onSurface)
            textSize = 13.5f
            setLineSpacing(dp(2).toFloat(), 1f)
            background = roundRect(UiTheme.surfaceHigh, dp(14).toFloat())
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        setupCard.addView(pairingStatusBanner, marginBottomLp(10))

        // Compact Permission Pills Row (Notifications + Wi-Fi/Nearby)
        pillNotifPerm = Button(context).apply {
            isAllCaps = false
            textSize = 12.5f
            stateListAnimator = null
            minHeight = dp(38)
            minimumHeight = dp(38)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { callbacks?.onRequestNotificationPermission() }
        }
        pillWifiPerm = Button(context).apply {
            isAllCaps = false
            textSize = 12.5f
            stateListAnimator = null
            minHeight = dp(38)
            minimumHeight = dp(38)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener { callbacks?.onRequestWifiPermission() }
        }
        setupCard.addView(equalRow(pillNotifPerm, pillWifiPerm), marginBottomLp(10))

        // Notification permission warning card
        notifWarnCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(UiTheme.warnContainer, dp(14).toFloat(), UiTheme.warn, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Notifications are off, so Android will hide the pairing code prompt unless allowed first.",
                    "As notificações estão desativadas e o Android ocultará o aviso do código até que você permita."
                )
                setTextColor(UiTheme.warn)
                textSize = 12.5f
                setLineSpacing(dp(2).toFloat(), 1f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(makeButton(AppStrings.tr("Allow", "Permitir"), UiTheme.warn, UiTheme.onPrimary) {
                callbacks?.onRequestNotificationPermission()
            }.apply {
                textSize = 12f
                minimumHeight = dp(34)
                setPadding(dp(12), dp(5), dp(12), dp(5))
            })
        }
        setupCard.addView(notifWarnCard, marginBottomLp(8))

        // Wi-Fi / Nearby Devices permission warning card
        wifiWarnCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundRect(UiTheme.warnContainer, dp(14).toFloat(), UiTheme.warn, dp(1))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Wi-Fi / Nearby permission is required so the tablet can advertise and connect over Miracast Wi-Fi Direct.",
                    "A permissão de Wi-Fi / Dispositivos Próximos é necessária para anunciar e conectar no Miracast Wi-Fi Direct."
                )
                setTextColor(UiTheme.warn)
                textSize = 12.5f
                setLineSpacing(dp(2).toFloat(), 1f)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
            addView(makeButton(AppStrings.tr("Grant", "Permitir"), UiTheme.warn, UiTheme.onPrimary) {
                callbacks?.onRequestWifiPermission()
            }.apply {
                textSize = 12f
                minimumHeight = dp(34)
                setPadding(dp(12), dp(5), dp(12), dp(5))
            })
        }
        setupCard.addView(wifiWarnCard, marginBottomLp(10))

        // Recommended Notification Pairing Card
        wirelessPairSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.field, dp(18).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }
        val recHdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        recHdr.addView(TextView(context).apply {
            text = AppStrings.tr("Recommended: Pair via Notification", "Recomendado: Parear por Notificação")
            setTextColor(UiTheme.onSurface)
            textSize = 14.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        recHdr.addView(TextView(context).apply {
            text = AppStrings.tr("No Split-Screen", "Sem Tela Dividida")
            textSize = 11f
            setTextColor(UiTheme.primary)
            background = roundRect(UiTheme.primaryContainer, dp(999).toFloat())
            setPadding(dp(8), dp(3), dp(8), dp(3))
        })
        wirelessPairSection.addView(recHdr, marginBottomLp(10))

        fun addStepItem(num: String, title: String, subtitle: String) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.TOP
                background = roundRect(UiTheme.surface, dp(12).toFloat(), UiTheme.outlineSoft, dp(1))
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            val badge = TextView(context).apply {
                text = num
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(UiTheme.onPrimary)
                background = roundRect(UiTheme.primary, dp(999).toFloat())
            }
            row.addView(badge, LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                marginEnd = dp(10)
                topMargin = dp(2)
            })
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = title
                setTextColor(UiTheme.onSurface)
                textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            col.addView(TextView(context).apply {
                text = subtitle
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12f
                setLineSpacing(dp(1).toFloat(), 1f)
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            wirelessPairSection.addView(row, marginBottomLp(7))
        }

        addStepItem(
            "1",
            AppStrings.tr("Launch the pairing notification & open Settings", "Inicie a notificação e abra as Configurações"),
            AppStrings.tr(
                "Tap the main button below to keep a live prompt in your notification bar while you stay in Android Settings.",
                "Toque no botão principal abaixo para manter um aviso ativo na barra de notificações enquanto você vai para as Configurações."
            )
        )
        addStepItem(
            "2",
            AppStrings.tr("Developer Options -> Wireless debugging -> Pair with code", "Opções do Desenv. -> Depuração sem fio -> Parear com código"),
            AppStrings.tr(
                "Turn Wireless debugging ON, tap \"Pair device with pairing code\", and leave the 6-digit popup open on screen (do NOT switch apps).",
                "Ative Depuração sem fio, toque em \"Parear dispositivo com código\" e deixe o popup de 6 dígitos aberto (NÃO saia dessa tela)."
            )
        )
        addStepItem(
            "3",
            AppStrings.tr("Pull down notifications -> \"Enter 6-digit code\"", "Puxe a barra de notificações -> \"Digitar código 6 dígitos\""),
            AppStrings.tr(
                "Type the 6 digits right inside the notification (port is detected automatically) and tap Send. Helper starts right away!",
                "Digite os 6 dígitos direto na notificação (a porta é detectada sozinha) e toque em Enviar. O auxiliar inicia automaticamente!"
            )
        )

        btnPairStartNotif = makeButton(
            AppStrings.tr("Start Pairing Notification & Open Settings", "Iniciar Notificação e Abrir Configurações"),
            UiTheme.primary,
            UiTheme.onPrimary
        ) {
            callbacks?.onStartPairingNotification()
        }.apply {
            textSize = 13f
        }
        wirelessPairSection.addView(btnPairStartNotif, marginBottomLp(8).apply { topMargin = dp(4) })

        btnPairStartHelper = makeButton(
            AppStrings.tr("Start / Reconnect Helper", "Iniciar / Reconectar Auxiliar"),
            UiTheme.surfaceHigh,
            UiTheme.onSurface
        ) {
            callbacks?.onStartHelper()
        }.apply {
            textSize = 13f
        }
        wirelessPairSection.addView(btnPairStartHelper)

        btnStartRoot = makeButton(AppStrings.tr("Start via Root", "Iniciar via Root"), UiTheme.warnContainer, UiTheme.warn) {
            callbacks?.onStartViaRoot()
        }.apply { visibility = View.GONE }
        wirelessPairSection.addView(
            btnStartRoot,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(8)
            }
        )
        setupCard.addView(wirelessPairSection, marginBottomLp(10))

        // Collapsed Backup Manual Code & Port Card
        val backupCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.field, dp(16).toFloat(), UiTheme.outlineSoft, dp(1))
            clipToOutline = true
        }
        val backupHdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            foreground = rowRipple()
            isClickable = true
        }
        val backupTitleCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        backupTitleCol.addView(TextView(context).apply {
            text = AppStrings.tr("Backup: Manual Code & Port", "Alternativa: Código e Porta Manuais")
            setTextColor(UiTheme.onSurface)
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        backupTitleCol.addView(TextView(context).apply {
            text = AppStrings.tr(
                "Only needed if you open Developer Options in Split-Screen / Pop-up View",
                "Usar apenas com Opções do Desenv. em Tela Dividida / Janela Flutuante"
            )
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 11.5f
        })
        backupHdr.addView(backupTitleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        backupPairChevron = TextView(context).apply {
            text = if (backupPairExpanded) "▴" else "▾"
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 16f
        }
        backupHdr.addView(backupPairChevron)

        backupPairBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, dp(14), dp(14))
            visibility = if (backupPairExpanded) View.VISIBLE else View.GONE
        }
        backupPairBody.addView(TextView(context).apply {
            text = AppStrings.tr(
                "Note: Leaving Settings normally closes Android's pairing popup and invalidates the code/port. Use Samsung Split-Screen or Pop-up view when typing manually.",
                "Nota: Mudar de app fecha o popup do Android e invalida o código/porta. Use Tela Dividida ou Janela Flutuante se digitar manualmente."
            )
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, 0, 0, dp(10))
        })
        inpPairCode = makeNumberEditText(AppStrings.tr("6-digit code", "Código 6 dígitos"), maxLen = 6).apply { setText("") }
        inpPairPort = makeNumberEditText(AppStrings.tr("Port (auto)", "Porta (auto)"), maxLen = 5).apply { setText("") }
        val codeRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        codeRow.addView(inpPairCode, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        codeRow.addView(inpPairPort, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        backupPairBody.addView(codeRow, marginBottomLp(8))

        val btnOpenDevOpts = makeButton(AppStrings.tr("Developer Options", "Opções do Desenv."), UiTheme.surfaceHigh, UiTheme.onSurface) {
            callbacks?.onOpenDevOptions()
        }
        val btnPairCode = makeButton(AppStrings.tr("Pair", "Parear"), UiTheme.primaryContainer, UiTheme.onPrimaryContainer) {
            val code = inpPairCode.text?.toString()?.trim().orEmpty()
            val port = inpPairPort.text?.toString()?.trim()?.toIntOrNull() ?: -1
            callbacks?.onPairWithCode(code, port)
        }
        backupPairBody.addView(equalRow(btnOpenDevOpts, btnPairCode))

        backupHdr.setOnClickListener {
            backupPairExpanded = !backupPairExpanded
            backupPairBody.visibility = if (backupPairExpanded) View.VISIBLE else View.GONE
            backupPairChevron.text = if (backupPairExpanded) "▴" else "▾"
        }
        backupCard.addView(backupHdr)
        backupCard.addView(backupPairBody)
        setupCard.addView(backupCard)

        wrapper.addView(setupCard)
        return wrapper
    }

    private fun updatePairingPermissionsUi() {
        if (!pairingPageBuilt) return
        if (::pillNotifPerm.isInitialized) {
            pillNotifPerm.text = if (notifPermGranted) {
                AppStrings.tr("Notifications: ✓ Ready", "Notificações: ✓ OK")
            } else {
                AppStrings.tr("Notifications: ! Allow", "Notificações: ! Permitir")
            }
            pillNotifPerm.setTextColor(if (notifPermGranted) UiTheme.good else UiTheme.warn)
            pillNotifPerm.background = roundRect(
                if (notifPermGranted) UiTheme.goodContainer else UiTheme.warnContainer,
                dp(12).toFloat(),
                if (notifPermGranted) UiTheme.outlineSoft else UiTheme.warn,
                dp(1)
            )
        }
        if (::pillWifiPerm.isInitialized) {
            pillWifiPerm.text = if (wifiPermGranted) {
                AppStrings.tr("Wi-Fi / Nearby: ✓ Ready", "Wi-Fi / Prox.: ✓ OK")
            } else {
                AppStrings.tr("Wi-Fi / Nearby: ! Grant", "Wi-Fi / Prox.: ! Permitir")
            }
            pillWifiPerm.setTextColor(if (wifiPermGranted) UiTheme.good else UiTheme.warn)
            pillWifiPerm.background = roundRect(
                if (wifiPermGranted) UiTheme.goodContainer else UiTheme.warnContainer,
                dp(12).toFloat(),
                if (wifiPermGranted) UiTheme.outlineSoft else UiTheme.warn,
                dp(1)
            )
        }
        if (::notifWarnCard.isInitialized) {
            notifWarnCard.visibility = if (notifPermGranted) View.GONE else View.VISIBLE
        }
        if (::wifiWarnCard.isInitialized) {
            wifiWarnCard.visibility = if (wifiPermGranted) View.GONE else View.VISIBLE
        }
    }

    private fun buildNetworkSubScreen(): LinearLayout {
        val body = makeSubCard()

        body.addView(makeSectionHeader(AppStrings.tr("Connection & Discovery", "Conexão e Descoberta")))
        selP2pBand = ChoiceRow(context, AppStrings.tr("Wi-Fi Direct band", "Banda Wi-Fi Direct"), bandLabels()) { pos ->
            val v = BAND_VALUES.getOrElse(pos) { "auto_5ghz" }
            if (!suppressUiSync && currentPrefs.p2pBand != v) {
                currentPrefs = currentPrefs.copy(p2pBand = v)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }
        searchTargetViews["net_p2p_band"] = selP2pBand
        body.addView(selP2pBand)

        chkCreateGroup = SwitchRow(
            context,
            AppStrings.tr("Host Wi-Fi Direct group", "Hospedar grupo Wi-Fi Direct"),
            AppStrings.tr("Try if Windows stalls mid-connect.", "Tente se o Windows travar durante a conexão.")
        ) { checked ->
            if (!suppressUiSync && currentPrefs.createGroup != checked) {
                currentPrefs = currentPrefs.copy(createGroup = checked)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }
        body.addView(chkCreateGroup)

        chkMice = SwitchRow(
            context,
            AppStrings.tr("Wi-Fi LAN discovery", "Descoberta via Wi-Fi LAN"),
            AppStrings.tr(
                "OFF (Default): Secure Win+K Wi-Fi Direct P2P only, ignoring wlan0 traffic on :7236/:19000. ON: Also advertises MS-MICE on Wi-Fi LAN (:7250).",
                "DESL (Padrão): Apenas Wi-Fi Direct P2P seguro via Win+K, ignorando tráfego wlan0 em :7236/:19000. LIG: Também anuncia MS-MICE na Wi-Fi LAN (:7250)."
            )
        ) { checked ->
            if (::chkBuiltInMdns.isInitialized) {
                chkBuiltInMdns.isEnabled = checked
            }
            if (!suppressUiSync && currentPrefs.enableMice != checked) {
                currentPrefs = currentPrefs.copy(enableMice = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }
        searchTargetViews["net_lan_discovery"] = chkMice
        body.addView(chkMice)

        chkBuiltInMdns = SwitchRow(
            context,
            AppStrings.tr("Built-in mDNS responder", "Servidor mDNS integrado"),
            AppStrings.tr(
                "Use the :5353 responder instead of Android NsdManager.",
                "Usa o servidor :5353 integrado em vez do NsdManager do Android."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.preferBuiltInMdns != checked) {
                currentPrefs = currentPrefs.copy(preferBuiltInMdns = checked)
                callbacks?.onPrefsChanged(currentPrefs, false)
                if (latestState?.sinkActive == true) {
                    callbacks?.onSetMiceMdns(checked)
                }
            }
        }
        body.addView(chkBuiltInMdns)

        body.addView(makeSectionHeader(AppStrings.tr("Security & Access Control", "Segurança e Controle de Acesso")))
        chkConnectionAccessControl = SwitchRow(
            context,
            AppStrings.tr("Connection access control (Allow / Deny list)", "Controle de acesso de conexões (Permitidos / Bloqueados)"),
            AppStrings.tr(
                "OFF (Default): Accepts any PC. ON: Prompts on first connection from unknown PCs and remembers Allowed/Denied PCs.",
                "DESL (Padrão): Aceita qualquer PC. LIG: Pergunta na 1ª conexão de PCs desconhecidos e salva PCs Permitidos/Bloqueados."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.connectionAccessControlEnabled != checked) {
                currentPrefs = currentPrefs.copy(connectionAccessControlEnabled = checked)
                updatePresetSummariesUi(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }.apply { isChecked = false }
        searchTargetViews["net_access_control"] = chkConnectionAccessControl
        body.addView(chkConnectionAccessControl)

        btnManageAccessLists = makeButton(
            AppStrings.tr("Manage Allowed / Denied PCs", "Gerenciar PCs Permitidos / Bloqueados"),
            UiTheme.surfaceHigh,
            UiTheme.onSurface
        ) {
            ConnectionAccessDialog.show(
                context = context,
                initialAllowed = ConnectionAccessStore.parse(currentPrefs.allowedPeersData),
                initialDenied = ConnectionAccessStore.parse(currentPrefs.deniedPeersData)
            ) { nextAllowed, nextDenied ->
                currentPrefs = currentPrefs.copy(
                    allowedPeersData = ConnectionAccessStore.serialize(nextAllowed),
                    deniedPeersData = ConnectionAccessStore.serialize(nextDenied)
                )
                updateAccessControlButtonLabel(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }
        searchTargetViews["net_manage_access"] = btnManageAccessLists
        body.addView(btnManageAccessLists, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(12)
        })

        body.addView(makeSectionHeader(AppStrings.tr("Direct Connect & Last PC", "Conexão Direta e Último PC")))
        chkRememberLastPc = SwitchRow(
            context,
            AppStrings.tr("Remember last PC for 1-tap LAN reconnect", "Lembrar último PC p/ reconexão LAN em 1 toque"),
            AppStrings.tr(
                "ON (Default): Saves the last Windows PC LAN IP so you can reconnect without Win + K.",
                "LIG (Padrão): Salva o último IP LAN do Windows para reconectar sem abrir o Win + K."
            )
        ) { checked ->
            if (!suppressUiSync && currentPrefs.rememberLastPc != checked) {
                currentPrefs = currentPrefs.copy(
                    rememberLastPc = checked,
                    lastPcIp = if (checked) currentPrefs.lastPcIp else "",
                    lastPcName = if (checked) currentPrefs.lastPcName else ""
                )
                applyPrefs(currentPrefs)
                callbacks?.onPrefsChanged(currentPrefs, false)
            }
        }.apply { isChecked = true }
        body.addView(chkRememberLastPc)

        btnReconnectLastPc = makeButton(AppStrings.tr("Reconnect Last PC", "Reconectar Último PC"), UiTheme.primaryContainer, UiTheme.onPrimaryContainer) {
            if (currentPrefs.lastPcIp.isNotBlank()) {
                callbacks?.onConnectDirect("${currentPrefs.lastPcIp}:${currentPrefs.lastPcPort}")
            }
        }.apply { visibility = View.GONE }
        body.addView(btnReconnectLastPc, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(10)
        })

        inpDirectIp = makeEditText(AppStrings.tr("PC IPv4 (e.g. 192.168.0.50)", "IPv4 do PC (ex.: 192.168.0.50)")).apply {
            maxLines = 1
            isSingleLine = true
            addTextChangedListener(simpleTextWatcher {
                if (!suppressUiSync) {
                    val trimmed = it.trim()
                    if (currentPrefs.directIp != trimmed) {
                        currentPrefs = currentPrefs.copy(directIp = trimmed)
                        callbacks?.onPrefsChanged(currentPrefs, false)
                    }
                }
            })
        }
        val directRow = makeFieldRow(
            AppStrings.tr("Direct connect: source PC IP (not the tablet IP or ADB port)", "Conexão direta: IP do PC Windows (não o do tablet nem a porta ADB)"),
            inpDirectIp
        )
        searchTargetViews["net_direct_ip"] = directRow
        body.addView(directRow)
        val btnDirectConnect = makeButton(AppStrings.tr("Connect :7236", "Conectar :7236"), UiTheme.surfaceHigh, UiTheme.onSurface) {
            val ip = inpDirectIp.text?.toString()?.trim().orEmpty()
            callbacks?.onConnectDirect(ip)
        }
        body.addView(btnDirectConnect, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(6)
        })

        return body
    }

    private fun buildDiagnosticsSubScreen(): LinearLayout {
        val body = makeSubCard()

        badgeBackend = makeTagPill("DIRECT")
        badgeSdk = makeTagPill("Android")
        badgeDecoder = makeTagPill("Native Codec2")
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), dp(8), dp(16), dp(2))
        }
        chips.addView(badgeBackend, wrapMarginEndLp(6))
        chips.addView(badgeSdk, wrapMarginEndLp(6))
        chips.addView(badgeDecoder)
        val chipScroller = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips)
        }
        body.addView(chipScroller)

        val diagHdrRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        diagHdrRow.addView(
            makeSectionHeader(AppStrings.tr("Live diagnostics", "Diagnóstico ao vivo")),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        val btnRefreshDiag = makeButton(AppStrings.tr("Refresh", "Atualizar"), UiTheme.surfaceHigh, UiTheme.onSurface) {
            callbacks?.onRequestFreshDiagnostics()
            latestState?.let { renderLiveDiagnostics(it) }
        }.apply {
            textSize = 11.5f
            setPadding(dp(12), dp(6), dp(12), dp(6))
        }
        diagHdrRow.addView(btnRefreshDiag, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = dp(16)
        })
        searchTargetViews["diag_live"] = diagHdrRow
        body.addView(diagHdrRow)

        kvState = makeKvValue("IDLE")
        kvStrategy = makeKvValue("NONE")
        kvReportedName = makeKvValue("-")
        kvLanIp = makeKvValue("-")
        kvSourceIp = makeKvValue("-")
        kvUibc = makeKvValue(AppStrings.tr("Waiting", "Aguardando"))
        kvDecoder = makeKvValue("Native (Hardware Codec2)")
        kvVideoDim = makeKvValue("-")
        kvAudio = makeKvValue(AppStrings.tr("Muted", "Mudo"))

        val diag = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(10))
        }
        val kvPairs = listOf(
            AppStrings.tr("State", "Estado") to kvState,
            AppStrings.tr("Strategy", "Estratégia") to kvStrategy,
            AppStrings.tr("Reported P2P name", "Nome P2P informado") to kvReportedName,
            AppStrings.tr("Wi-Fi LAN IP", "IP Wi-Fi LAN") to kvLanIp,
            AppStrings.tr("Windows PC IP", "IP do PC Windows") to kvSourceIp,
            AppStrings.tr("UIBC input", "Entrada UIBC") to kvUibc,
            AppStrings.tr("Decoder", "Decodificador") to kvDecoder,
            AppStrings.tr("Stream size", "Tamanho do vídeo") to kvVideoDim,
            AppStrings.tr("Audio", "Áudio") to kvAudio
        )
        for ((k, vView) in kvPairs) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(TextView(context).apply {
                text = k
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 13f
                setPadding(0, 0, dp(10), 0)
            }, LinearLayout.LayoutParams(dp(130), ViewGroup.LayoutParams.WRAP_CONTENT))
            row.addView(vView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            diag.addView(row)
        }
        body.addView(diag)

        body.addView(makeSectionHeader(AppStrings.tr("Windows 11 PC checklist", "Checklist no PC Windows 11")))
        val checklistCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        val checklistHdr = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        checklistHdr.addView(TextView(context).apply {
            text = AppStrings.tr(
                "Performance checklist (crisp 60–120 fps & low latency)",
                "Guia de desempenho (60–120 fps nítido e baixa latência)"
            )
            setTextColor(UiTheme.onSurface)
            textSize = 15f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) })
        checklistToggleHint = TextView(context).apply {
            text = if (checklistExpanded) "▴" else "▾"
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 18f
        }
        checklistHdr.addView(checklistToggleHint)

        checklistBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (checklistExpanded) View.VISIBLE else View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        fun bullet(text: String): TextView = TextView(context).apply {
            this.text = "•  $text"
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(5), 0, dp(5))
        }
        checklistExtendBullet = bullet(
            AppStrings.tr(
                "Full Native Aspect (Win+P): Choose Extend in Windows Win + P (instead of Duplicate) so Windows sends your device's native EDID resolution (${physWidth}\u00d7${physHeight}) cleanly.",
                "Proporção Nativa Total (Win+P): Escolha Estender no Win + P do Windows (em vez de Duplicar) para que o Windows envie a resolução EDID nativa do dispositivo (${physWidth}\u00d7${physHeight})."
            )
        )
        checklistBody.addView(bullet(
            AppStrings.tr(
                "Allow Input in Win+K: In the Windows Cast popup (Win + K), check \"Allow mouse, keyboard, touch, and pen input from this device\" so Windows accepts keyboard, mouse, and controller reports.",
                "Permitir Entrada no Win+K: Na janela Transmitir do Windows (Win + K), marque \"Permitir entrada de mouse, teclado, toque e caneta\"."
            )
        ))
        checklistBody.addView(checklistExtendBullet)
        checklistBody.addView(bullet(
            AppStrings.tr(
                "5 GHz Wi-Fi Direct: In PC Device Manager -> Network adapters -> Wi-Fi -> Advanced, set Preferred Band: 5 GHz, Channel Width (5 GHz): 80 MHz, and lower Roaming Aggressiveness.",
                "Wi-Fi Direct 5 GHz: No Gerenciador de Dispositivos do PC -> Adaptadores de rede -> Wi-Fi -> Avançado, defina Banda Preferencial: 5 GHz, Largura de Canal: 80 MHz e Roaming baixo."
            )
        ))
        checklistBody.addView(bullet(
            AppStrings.tr(
                "Intel QuickSync GPU Affinity: On laptops/PCs with both Intel iGPU and Nvidia/AMD GPU, set WUDFHost.exe / Wireless Display in Settings -> System -> Display -> Graphics to Power Saving (Intel iGPU) if video looks soft or stalls.",
                "GPU Intel QuickSync: Em notebooks com placa Intel integrada e GPU dedicada, defina WUDFHost.exe em Configurações -> Tela -> Elementos Gráficos para Economia de Energia (Intel) se o vídeo travar."
            )
        ))
        checklistBody.addView(bullet(
            AppStrings.tr(
                "PC Ethernet + Wi-Fi ON: Keep Windows Wi-Fi switched ON even when using an Ethernet cable so Windows sends a direct Wi-Fi P2P stream to this tablet.",
                "Cabo + Wi-Fi Ligado no PC: Mantenha o Wi-Fi do Windows LIGADO mesmo usando cabo de rede para permitir o enlace direto Wi-Fi P2P com o tablet."
            )
        ))
        checklistCard.setOnClickListener {
            checklistExpanded = !checklistExpanded
            checklistBody.visibility = if (checklistExpanded) View.VISIBLE else View.GONE
            checklistToggleHint.text = if (checklistExpanded) "▴" else "▾"
        }
        checklistCard.foreground = rowRipple()
        checklistCard.addView(checklistHdr)
        checklistCard.addView(checklistBody)
        searchTargetViews["diag_checklist"] = checklistCard
        body.addView(checklistCard)

        val logHdr = makeSectionHeader(AppStrings.tr("Activity Log", "Registro de Atividades"))
        searchTargetViews["diag_logs"] = logHdr
        body.addView(logHdr)

        val logPad = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(8))
        }
        val actionRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        btnCopyLogs = makeButton(AppStrings.tr("Copy Diagnostics & Logs", "Copiar Diagnóstico e Logs"), UiTheme.surfaceHigh, UiTheme.onSurface) {
            val payload = buildCopyableDiagnosticsText()
            callbacks?.onCopyDiagnostics(payload)
            flashCopyFeedback()
        }
        val btnClear = makeButton(AppStrings.tr("Clear", "Limpar"), UiTheme.surfaceHigh, UiTheme.onSurface) {
            logEntries.clear()
            logsTextView.text = ""
            callbacks?.onClearLogs()
        }
        actionRow.addView(btnCopyLogs, wrapMarginEndLp(8))
        actionRow.addView(btnClear)
        logPad.addView(actionRow)

        logsScrollView = object : ScrollView(context) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                return super.onInterceptTouchEvent(ev)
            }

            override fun onTouchEvent(ev: MotionEvent): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                return super.onTouchEvent(ev)
            }
        }.apply {
            background = roundRect(UiTheme.field, dp(18).toFloat(), UiTheme.outlineSoft, dp(1))
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        logsTextView = TextView(context).apply {
            typeface = Typeface.MONOSPACE
            textSize = 11.5f
            setTextColor(UiTheme.onSurface)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        logsScrollView.addView(logsTextView, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        logPad.addView(logsScrollView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(240)))
        body.addView(logPad)

        return body
    }

    private fun updateSetupUiStates(isReady: Boolean, state: MiracastForegroundService.UiStateSnapshot) {
        val hasSleepWarn = state.sleepRecoveryWarning.isNotBlank() && state.sessionState != "STREAMING"
        if (::simpleSetupNeededBanner.isInitialized) {
            simpleSetupNeededBanner.visibility = if (isReady && !hasSleepWarn) View.GONE else View.VISIBLE
            if (::simpleBannerTitle.isInitialized && ::simpleBannerBody.isInitialized && ::simpleBannerSleepBtnsRow.isInitialized) {
                if (hasSleepWarn) {
                    simpleBannerTitle.text = AppStrings.tr(
                        "Wireless Debugging Needs Toggle (OFF \u2192 ON)",
                        "Depuração sem Fio Precisa Reiniciar (DESL \u2192 LIG)"
                    )
                    simpleBannerBody.text = state.sleepRecoveryWarning
                    simpleBannerSleepBtnsRow.visibility = View.VISIBLE
                    simpleBannerPairingBtn.visibility = View.VISIBLE
                } else {
                    simpleBannerTitle.text = AppStrings.tr("One-Time Pairing Needed", "Pareamento Único Necessário")
                    simpleBannerBody.text = AppStrings.tr(
                        "Complete Wireless Debugging pairing on the Setup screen so Windows (Win + K) can discover this device directly.",
                        "Conclua o pareamento de Depuração sem Fio na tela de Pareamento para que o Windows (Win + K) encontre este tablet."
                    )
                    simpleBannerSleepBtnsRow.visibility = View.GONE
                    simpleBannerPairingBtn.visibility = View.VISIBLE
                }
            }
        }
        if (::btnNavPairing.isInitialized) {
            btnNavPairing.text = if (isReady) AppStrings.tr("Pairing", "Parear") else AppStrings.tr("Pairing (!)", "Parear (!)")
            when {
                currentPage == DashboardPage.PAIRING ->
                    restyleButton(btnNavPairing, UiTheme.primaryContainer, UiTheme.onPrimaryContainer)
                !isReady ->
                    restyleButton(btnNavPairing, UiTheme.warnContainer, UiTheme.warn)
                else ->
                    restyleButton(btnNavPairing, UiTheme.surfaceHigh, UiTheme.onSurfaceMuted)
            }
        }
        val helperOnly = (!isReady && (hasSleepWarn || (state.wirelessAdbPort > 0 && !state.wirelessPairingRequired)))
        if (::btnPairStartNotif.isInitialized && ::btnPairStartHelper.isInitialized) {
            if (helperOnly) {
                restyleButton(btnPairStartNotif, UiTheme.surfaceHigh, UiTheme.onSurface)
                restyleButton(btnPairStartHelper, UiTheme.primary, UiTheme.onPrimary)
            } else {
                restyleButton(btnPairStartNotif, UiTheme.primary, UiTheme.onPrimary)
                restyleButton(btnPairStartHelper, UiTheme.surfaceHigh, UiTheme.onSurface)
            }
        }
        if (::pairingStatusBanner.isInitialized) {
            when {
                isReady -> {
                    pairingStatusBanner.text = AppStrings.tr(
                        "Connected: Privileged helper is active for Windows Win + K discovery (UID ${state.shellUid}).",
                        "Conectado: Auxiliar privilegiado ativo para descoberta Win + K (UID ${state.shellUid})."
                    )
                    pairingStatusBanner.background = roundRect(UiTheme.goodContainer, dp(14).toFloat())
                }
                hasSleepWarn -> {
                    pairingStatusBanner.text = state.sleepRecoveryWarning
                    pairingStatusBanner.background = roundRect(UiTheme.warnContainer, dp(14).toFloat(), UiTheme.warn, dp(1))
                }
                state.wirelessAdbPort > 0 && !state.wirelessPairingRequired -> {
                    pairingStatusBanner.text = AppStrings.tr(
                        "Wireless Debugging detected on port :${state.wirelessAdbPort}. Tap \"Start / Reconnect Helper\" below.",
                        "Depuração sem fio detectada na porta :${state.wirelessAdbPort}. Toque em \"Iniciar / Reconectar Auxiliar\" abaixo."
                    )
                    pairingStatusBanner.background = roundRect(UiTheme.primaryContainer, dp(14).toFloat())
                }
                else -> {
                    pairingStatusBanner.text = AppStrings.tr(
                        "One-time Wireless Debugging pairing needed before Miracast P2P can advertise in Windows Win + K.",
                        "Pareamento único de Depuração sem Fio necessário para anunciar o Miracast no Win + K."
                    )
                    pairingStatusBanner.background = roundRect(UiTheme.warnContainer, dp(14).toFloat(), UiTheme.warn, dp(1))
                }
            }
        }
    }

    private fun flushTextFieldsIntoPrefs() {
        val devName = if (::inpDeviceName.isInitialized) {
            inpDeviceName.text?.toString()?.trim()?.ifBlank { defaultDeviceName } ?: defaultDeviceName
        } else {
            currentPrefs.deviceName
        }
        val dip = if (::inpDirectIp.isInitialized) {
            inpDirectIp.text?.toString()?.trim().orEmpty()
        } else {
            currentPrefs.directIp
        }
        currentPrefs = currentPrefs.copy(
            deviceName = devName,
            directIp = dip
        )
    }

    private fun flashCopyFeedback() {
        if (!::btnCopyLogs.isInitialized) return
        val prev = btnCopyLogs.text
        btnCopyLogs.text = AppStrings.tr("Copied!", "Copiado!")
        postDelayed({
            if (isAttachedToWindow && ::btnCopyLogs.isInitialized) {
                btnCopyLogs.text = prev
            }
        }, 1500L)
    }

    private fun isLogScrollNearBottom(): Boolean {
        val child = logsScrollView.getChildAt(0) ?: return true
        val maxScroll = (child.height - logsScrollView.height).coerceAtLeast(0)
        return maxScroll <= 0 || (maxScroll - logsScrollView.scrollY) <= dp(48)
    }

    private fun rebuildLogText(scrollToBottom: Boolean) {
        if (!::logsTextView.isInitialized) return
        val start = (logEntries.size - 120).coerceAtLeast(0)
        val ssb = SpannableStringBuilder()
        for (i in start until logEntries.size) {
            val e = logEntries[i]
            val lineStart = ssb.length
            ssb.append('[').append(e.ts).append("][").append(e.level).append("] ").append(e.message)
            val lineEnd = ssb.length
            val color = when (e.level.uppercase(Locale.US)) {
                "ERROR" -> if (UiTheme.isLight) UiTheme.danger else Color.parseColor("#FCA5A5")
                "WARN" -> if (UiTheme.isLight) UiTheme.warn else Color.parseColor("#FCD34D")
                "DEBUG" -> if (UiTheme.isLight) UiTheme.onSurfaceDim else Color.parseColor("#64748B")
                else -> if (UiTheme.isLight) UiTheme.onSurface else Color.parseColor("#CBD5E1")
            }
            ssb.setSpan(ForegroundColorSpan(color), lineStart, lineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (i < logEntries.size - 1) ssb.append('\n')
        }
        logsTextView.text = ssb
        if (scrollToBottom) {
            logsScrollView.post { logsScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun setBanner(visible: Boolean, text: String) {
        if (!::compatBanner.isInitialized) return
        if (!visible || text.isBlank()) {
            compatBanner.visibility = View.GONE
            return
        }
        compatBanner.text = text
        compatBanner.setTextColor(UiTheme.warn)
        compatBanner.background = roundRect(UiTheme.warnContainer, dp(16).toFloat(), UiTheme.warn, dp(1))
        compatBanner.visibility = View.VISIBLE
    }

    // ---------------- Widget Factories ----------------

    private fun makeSectionHeader(title: String): TextView {
        return TextView(context).apply {
            text = title
            setTextColor(UiTheme.primary)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(16), dp(14), dp(16), dp(4))
        }
    }

    private fun makeGroup(): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, dp(24).toFloat())
            clipToOutline = true
        }
    }

    private fun makeInfoRow(label: String, value: TextView): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(TextView(context).apply {
                text = label
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 14.5f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) })
            addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun makeInfoValue(initial: String, monospace: Boolean): TextView {
        return TextView(context).apply {
            text = initial
            setTextColor(UiTheme.onSurface)
            textSize = 14.5f
            gravity = Gravity.END
            typeface = if (monospace) Typeface.MONOSPACE else Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
    }

    private fun makeFieldRow(label: String, input: View): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            addView(TextView(context).apply {
                text = label
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12.5f
                setPadding(dp(2), 0, 0, dp(6))
            })
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun makeEditText(hintText: String): EditText {
        return EditText(context).apply {
            hint = hintText
            setTextColor(UiTheme.onSurface)
            setHintTextColor(UiTheme.onSurfaceDim)
            textSize = 15f
            background = fieldBg(focused = false)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setOnFocusChangeListener { v, hasFocus -> v.background = fieldBg(hasFocus) }
        }
    }

    private fun fieldBg(focused: Boolean): GradientDrawable {
        return roundRect(
            UiTheme.field,
            dp(14).toFloat(),
            if (focused) UiTheme.primary else UiTheme.outline,
            if (focused) dp(2) else dp(1)
        )
    }

    private fun makeNumberEditText(hintText: String, maxLen: Int): EditText {
        return makeEditText(hintText).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(maxLen))
            maxLines = 1
            isSingleLine = true
        }
    }

    private fun makeButton(label: String, bgColor: Int, txtColor: Int, onClick: () -> Unit): Button {
        return Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            minHeight = 0
            minWidth = 0
            minimumHeight = dp(44)
            minimumWidth = 0
            stateListAnimator = null
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(10), dp(14), dp(10))
            restyleButton(this, bgColor, txtColor)
            var lastClickAt = 0L
            setOnClickListener {
                val now = SystemClock.elapsedRealtime()
                if (now - lastClickAt < 450L) return@setOnClickListener
                lastClickAt = now
                onClick()
            }
        }
    }

    private fun restyleButton(b: Button, bgColor: Int, txtColor: Int) {
        val r = dp(999).toFloat()
        b.background = rippleOver(roundRect(bgColor, r), r)
        b.setTextColor(txtColor)
    }

    private fun styleNavTabButton(b: Button, active: Boolean, warn: Boolean = false) {
        val r = dp(10).toFloat()
        when {
            active -> {
                b.background = rippleOver(roundRect(UiTheme.primary, r), r)
                b.setTextColor(UiTheme.onPrimary)
                b.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            }
            warn -> {
                b.background = rippleOver(roundRect(UiTheme.warnContainer, r), r)
                b.setTextColor(UiTheme.warn)
                b.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            else -> {
                b.background = rippleOver(roundRect(Color.TRANSPARENT, r), r)
                b.setTextColor(UiTheme.onSurfaceMuted)
                b.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        }
    }

    private class SpaceBetweenWrapLayout(
        context: Context,
        private val hGapPx: Int,
        private val vGapPx: Int
    ) : ViewGroup(context) {

        private var wrapsTwoLines = false

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val widthMode = MeasureSpec.getMode(widthMeasureSpec)
            val widthSize = MeasureSpec.getSize(widthMeasureSpec)
            val availWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
                Int.MAX_VALUE
            } else {
                (widthSize - paddingLeft - paddingRight).coerceAtLeast(1)
            }
            if (childCount < 2) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            val leftChild = getChildAt(0)
            val rightChild = getChildAt(1)
            val childWSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            } else {
                MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST)
            }
            val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
            leftChild.measure(childWSpec, childHSpec)
            rightChild.measure(childWSpec, childHSpec)

            val lw = leftChild.measuredWidth
            val lh = leftChild.measuredHeight
            val rw = rightChild.measuredWidth
            val rh = rightChild.measuredHeight

            wrapsTwoLines = (widthMode != MeasureSpec.UNSPECIFIED) && (lw + hGapPx + rw > availWidth)
            val desiredW = if (wrapsTwoLines) {
                maxOf(lw, rw) + paddingLeft + paddingRight
            } else {
                lw + hGapPx + rw + paddingLeft + paddingRight
            }
            val desiredH = if (wrapsTwoLines) {
                lh + vGapPx + rh + paddingTop + paddingBottom
            } else {
                maxOf(lh, rh) + paddingTop + paddingBottom
            }
            val finalW = when (widthMode) {
                MeasureSpec.EXACTLY -> widthSize
                MeasureSpec.AT_MOST -> maxOf(desiredW, widthSize).coerceAtMost(widthSize)
                else -> desiredW
            }
            setMeasuredDimension(finalW, resolveSize(desiredH, heightMeasureSpec))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            if (childCount < 2) return
            val leftChild = getChildAt(0)
            val rightChild = getChildAt(1)
            val lw = leftChild.measuredWidth
            val lh = leftChild.measuredHeight
            val rw = rightChild.measuredWidth
            val rh = rightChild.measuredHeight

            if (wrapsTwoLines) {
                val y1 = paddingTop
                leftChild.layout(paddingLeft, y1, paddingLeft + lw, y1 + lh)
                val y2 = y1 + lh + vGapPx
                rightChild.layout(paddingLeft, y2, paddingLeft + rw, y2 + rh)
            } else {
                val rowH = maxOf(lh, rh)
                val ly = paddingTop + (rowH - lh) / 2
                leftChild.layout(paddingLeft, ly, paddingLeft + lw, ly + lh)
                val rx = ((r - l) - paddingRight - rw).coerceAtLeast(paddingLeft + lw + hGapPx)
                val ry = paddingTop + (rowH - rh) / 2
                rightChild.layout(rx, ry, rx + rw, ry + rh)
            }
        }
    }

    private fun equalRow(vararg views: View): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            for ((i, v) in views.withIndex()) {
                addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = dp(8)
                })
            }
        }
    }

    private fun makeKvValue(initial: String): TextView {
        return TextView(context).apply {
            text = initial
            setTextColor(UiTheme.onSurface)
            textSize = 13f
            typeface = Typeface.MONOSPACE
        }
    }

    private fun makeTagPill(textVal: String): TextView {
        return TextView(context).apply {
            text = textVal
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 11.5f
            maxLines = 1
            background = roundRect(UiTheme.surfaceHigh, dp(999).toFloat())
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
    }

    private fun marginBottomLp(botDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(botDp)
        }
    }

    private fun wrapMarginEndLp(endDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginEnd = dp(endDp)
        }
    }

    private fun simpleTextWatcher(onAfter: (String) -> Unit): TextWatcher {
        return object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                onAfter(s?.toString().orEmpty())
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private val APP_LANGUAGE_VALUES = listOf(
            AppStrings.LANG_SYSTEM,
            AppStrings.LANG_EN,
            AppStrings.LANG_PT_BR
        )
        private fun appLanguageLabels(): List<String> = listOf(
            AppStrings.tr("System Default (Android language)", "Padrão do Sistema (idioma do Android)"),
            "English",
            "Português (Brasil)"
        )

        private val APP_THEME_VALUES = listOf(
            UiTheme.THEME_SYSTEM,
            UiTheme.THEME_LIGHT,
            UiTheme.THEME_DARK
        )
        private fun appThemeLabels(): List<String> = listOf(
            AppStrings.tr("System Default (Android theme)", "Padrão do Sistema (tema do Android)"),
            AppStrings.tr("Light", "Claro"),
            AppStrings.tr("Dark", "Escuro")
        )

        private val RES_PRESET_VALUES = listOf(
            "auto",
            "3840x2400",
            "3840x2160",
            "2560x1600",
            "2560x1440",
            "2000x1200",
            "1920x1200",
            "1920x1080",
            "1680x1050",
            "1600x900",
            "1440x900",
            "1280x800",
            "1280x720"
        )
        private fun resPresetLabels(autoW: Int, autoH: Int): List<String> {
            val aspectLabel = SinkPreferences.formatMiracastAspectLabel(autoW, autoH)
            return listOf(
                AppStrings.tr(
                    "Auto Best Device Match (${autoW}\u00d7${autoH} • $aspectLabel, Recommended)",
                    "Auto Melhor Ajuste do Dispositivo (${autoW}\u00d7${autoH} • $aspectLabel, Recomendado)"
                ),
                AppStrings.tr("3840×2400 (4K WQUXGA • 16:10 Tablet Aspect)", "3840×2400 (4K WQUXGA • Proporção Tablet 16:10)"),
                "3840×2160 (4K UHD • 16:9)",
                AppStrings.tr("2560×1600 (2.5K WQXGA • 16:10 Tablet Aspect)", "2560×1600 (2.5K WQXGA • Proporção Tablet 16:10)"),
                "2560×1440 (2K QHD • 16:9)",
                "2000×1200 (Native Tab S6 Lite • 5:3)",
                AppStrings.tr("1920×1200 (FHD+ WUXGA • 16:10 Tablet Aspect)", "1920×1200 (FHD+ WUXGA • Proporção Tablet 16:10)"),
                "1920×1080 (Full HD 1080p • 16:9)",
                AppStrings.tr("1680×1050 (WSXGA+ • 16:10 Tablet Aspect)", "1680×1050 (WSXGA+ • Proporção Tablet 16:10)"),
                "1600×900 (HD+ • 16:9)",
                AppStrings.tr("1440×900 (WXGA+ • 16:10 Tablet Aspect)", "1440×900 (WXGA+ • Proporção Tablet 16:10)"),
                AppStrings.tr("1280×800 (WXGA • 16:10 Tablet Aspect)", "1280×800 (WXGA • Proporção Tablet 16:10)"),
                "1280×720 (HD 720p • 16:9)"
            )
        }

        private val REFRESH_HZ_VALUES = listOf("30", "60", "90", "120")
        private fun refreshHzLabels(): List<String> = listOf(
            AppStrings.tr("30 Hz: Cinema & low-bandwidth saver", "30 Hz: Cinema e economia de banda"),
            AppStrings.tr("60 Hz: Standard smooth 60fps video & desktop", "60 Hz: Vídeo e área de trabalho 60fps padrão"),
            AppStrings.tr("90 Hz: High-refresh tablet smoothness", "90 Hz: Fluidez alta"),
            AppStrings.tr("120 Hz (Default): Maximum refresh rate & 30/60/90/120 Hz EDID advertisement", "120 Hz (Padrão): Taxa máxima e anúncio EDID de 30/60/90/120 Hz")
        )

        private val PACKET_LOSS_MODE_VALUES = listOf("hold_until_idr", "drop_corrupted_frame", "slice_concealment")
        private fun packetLossModeLabels(): List<String> = listOf(
            AppStrings.tr("Hold Clean Frame Until Keyframe / IDR (Default, Moonlight style with zero smearing)", "Manter Quadro Limpo até Keyframe / IDR (Padrão, sem borrões)"),
            AppStrings.tr("Drop Only Corrupted Frame + Fast IDR Request (skips damaged frame immediately)", "Descartar Apenas Quadro Corrompido + IDR Rápido"),
            AppStrings.tr("Hardware Slice Error Concealment + Fast IDR Request (feeds partial frame to decoder)", "Ocultação de Erro por Slice HW + IDR Rápido")
        )

        private val RTCP_FEEDBACK_VALUES = listOf("adaptive_rtcp", "bypass_none")
        private fun rtcpFeedbackLabels(): List<String> = listOf(
            AppStrings.tr("Adaptive RTCP Feedback (Default, recommended for 20–28+ Mbps High Bitrate): echoes [MS-WFDPE] LSR/DLSR reports", "Retorno RTCP Adaptativo (Padrão, recomendado p/ Alto Bitrate)"),
            AppStrings.tr("Bypass RTCP Throttling (none): sends microsoft_rtcp_capability: none in M3", "Ignorar Limitação RTCP (none): envia microsoft_rtcp_capability: none no M3")
        )

        private val PREFERRED_DECODER_VALUES = listOf("auto", "hw_qcom", "sw_c2", "sw_omx")
        private fun preferredDecoderLabels(): List<String> = listOf(
            AppStrings.tr("Automatic (Recommended): picks fastest dedicated Hardware VPU decoder (OMX.qcom)", "Automático (Recomendado): escolhe o decodificador VPU de Hardware mais rápido"),
            AppStrings.tr("Qualcomm Hardware VPU (OMX.qcom.video.decoder.avc / hevc): dedicated silicon for 60–120fps up to 4K & lowest battery", "Qualcomm Hardware VPU (OMX.qcom): silício dedicado p/ 60–120fps e menor consumo"),
            AppStrings.tr("Google Codec2 Software CPU (c2.android.avc / hevc.decoder): official AOSP CPU decoder to bypass GPU quirks", "Google Codec2 Software CPU: decodificador oficial CPU p/ contornar falhas de driver"),
            AppStrings.tr("Android AOSP OpenMAX Software CPU (OMX.google.h264.decoder): legacy software fallback for basic 720p/1080p30", "Android OpenMAX Software CPU: opção clássica de compatibilidade")
        )

        private val CUSTOM_CODEC_MASK_VALUES = listOf("chp_only", "chp_cbp", "cbp_only", "hevc_chp_cbp", "hevc_only")
        private fun customCodecMaskLabels(): List<String> = listOf(
            AppStrings.tr("H.264 High Profile Only (02): maximum color & text sharpness, blocking Baseline downgrade", "H.264 High Profile (02): nitidez máxima de texto e cores"),
            AppStrings.tr("H.264 High + CBP (02+01): sharp High Profile with fast Baseline fallback", "H.264 High + CBP (02+01): High Profile nítido com fallback rápido"),
            AppStrings.tr("H.264 CBP Only (01): lightweight & zero frame delay, ideal for fast gaming", "H.264 CBP Apenas (01): menor atraso possível, ideal para jogos rápidos"),
            AppStrings.tr("WFD2 H.265/HEVC + H.264 (Dual): high efficiency when PC GPU supports WFD2 plus H.264 fallback", "WFD2 H.265/HEVC + H.264 (Duplo): alta eficiência com fallback H.264"),
            AppStrings.tr("WFD2 H.265/HEVC Priority: prefers H.265/HEVC for ultra-clean gradients & video", "WFD2 H.265/HEVC Prioritário: prefere H.265/HEVC para gradientes e vídeos")
        )

        private val CUSTOM_LEVEL_VALUES = listOf("FF", "7F", "3F", "1F")
        private fun customLevelLabels(): List<String> = listOf(
            AppStrings.tr("Level 5.2 (0xFF, Recommended): highest speed ceiling supporting 2000×1200 @ 60/90/120 Hz", "Nível 5.2 (0xFF, Recomendado): teto máximo suportando 2000×1200 @ 60/90/120 Hz"),
            AppStrings.tr("Level 5.1 (0x7F): high resolution up to 2000×1200 @ 60 Hz", "Nível 5.1 (0x7F): alta resolução até 2000×1200 @ 60 Hz"),
            AppStrings.tr("Level 5.0 (0x3F): standard high-definition 60 Hz ceiling", "Nível 5.0 (0x3F): teto padrão HD 60 Hz"),
            AppStrings.tr("Level 4.2 (0x1F): classic 1080p60 compatibility mode for older PCs", "Nível 4.2 (0x1F): compatibilidade clássica 1080p60")
        )

        private val CUSTOM_MS_LATENCY_VALUES = listOf("high", "normal", "low", "off")
        private fun customMsLatencyLabels(): List<String> = listOf(
            AppStrings.tr("High (< 500 ms): gives Windows encoder extra time for sharpest 60fps YouTube & movies", "Alto (< 500 ms): qualidade máxima para filmes e vídeos 60fps"),
            AppStrings.tr("Normal (< 100 ms): balanced smoothness & responsive mouse feel for desktop work", "Normal (< 100 ms): fluidez equilibrada e mouse ágil"),
            AppStrings.tr("Low (< 50 ms): forces Windows low-latency gaming encoder for instant input response", "Baixo (< 50 ms): resposta instantânea de entrada e toque"),
            AppStrings.tr("Off: skips sending Microsoft latency hint so Windows decides automatically", "Desligado: não envia sugestão de latência Microsoft")
        )

        private val CUSTOM_MAX_BITRATE_VALUES = listOf(25, 50, 80, 100, 150, 200)
        private fun customMaxBitrateLabels(): List<String> = listOf(
            AppStrings.tr("25 Mbps: data saver for weak or crowded 2.4 GHz Wi-Fi", "25 Mbps: economia para Wi-Fi 2.4 GHz fraco"),
            AppStrings.tr("50 Mbps: lightweight stream for fast Game Mode (<50 ms)", "50 Mbps: fluxo leve para Modo Rápido (<50 ms)"),
            AppStrings.tr("80 Mbps: smooth 60fps desktop & video on standard Wi-Fi", "80 Mbps: área de trabalho e vídeos 60fps fluidos"),
            AppStrings.tr("100 Mbps: Balanced default for crisp 1080p60 streaming", "100 Mbps: padrão Balanceado para imagem nítida"),
            AppStrings.tr("150 Mbps: high detail for fast-moving 60fps video", "150 Mbps: alto detalhe para movimentos rápidos"),
            AppStrings.tr("200 Mbps: uncapped Quality ceiling for minimal compression on 5 GHz", "200 Mbps: teto máximo de qualidade em 5 GHz sem blocos de compressão")
        )

        private val CUSTOM_WFD_LATENCY_VALUES = listOf("00", "02", "04", "0A")
        private fun customWfdLatencyLabels(): List<String> = listOf(
            AppStrings.tr("0x00 (0 ms): instant zero-buffer decode on tablet (best for Game Mode)", "0x00 (0 ms): decodificação instantânea sem buffer"),
            AppStrings.tr("0x02 (10 ms): fast interactive decode for desktop & browsing", "0x02 (10 ms): decodificação ágil para uso diário"),
            AppStrings.tr("0x04 (20 ms): standard Miracast decode cushion", "0x04 (20 ms): margem padrão Miracast"),
            AppStrings.tr("0x0A (50 ms): extra smoothing buffer for jitter-free 60fps cinema", "0x0A (50 ms): buffer extra para vídeos 60fps sem engasgos")
        )

        private val CUSTOM_SLICE_VALUES = listOf("0000", "001F", "0001")
        private fun customSliceLabels(): List<String> = listOf(
            AppStrings.tr("0x0000 (Full-Frame): encodes whole picture at once with zero slice seams", "0x0000 (Quadro Inteiro): imagem mais limpa sem emendas"),
            AppStrings.tr("0x001F (Multi-Slice): splits frame into strips to shave a few ms of delay", "0x001F (Multi-Fatia): reduz alguns ms de atraso para jogos"),
            AppStrings.tr("0x0001 (Single Slice Hint): minimal slice overhead with low-latency hint", "0x0001 (Fatia Única): sobrecarga mínima com baixa latência")
        )

        private val CUSTOM_VFR_VALUES = listOf("00", "1F", "01")
        private fun customVfrLabels(): List<String> = listOf(
            AppStrings.tr("0x00 (Locked 60fps): prevents Windows from skipping frames during 60fps video", "0x00 (Taxa Fixa): evita que o Windows pule quadros em vídeos 60fps"),
            AppStrings.tr("0x1F (VFR + Dynamic Skip): allows 24–120 Hz variable refresh when idle", "0x1F (VFR + Pulo Dinâmico): permite 24–120 Hz variável quando parado"),
            AppStrings.tr("0x01 (VFR No-Skip): variable refresh rate without frame dropping", "0x01 (VFR Sem Pulo): taxa variável sem descarte de quadros")
        )

        private val CUSTOM_TRANSPORT_VALUES = listOf("udp", "tcp")
        private fun customTransportLabels(): List<String> = listOf(
            AppStrings.tr("UDP Unicast (RTP/AVP/UDP, standard Miracast R1/R2 & lowest latency)", "UDP Unicast (RTP/AVP/UDP, padrão Miracast com menor latência)"),
            AppStrings.tr("UDP + WFD R2 TCP Transport Switch (RTP/AVP/TCP RFC 4571 via wfd2_transport_switch, 2000 ms buffer)", "UDP + WFD R2 TCP (RTP/AVP/TCP via wfd2_transport_switch)")
        )

        private val FRAME_PACING_VALUES = listOf("turbo_game", "smooth_video", "balanced")
        private fun framePacingLabels(): List<String> = listOf(
            AppStrings.tr("Turbo Low-Latency Drain (Balanced & Fast default; skips queued frames to cut lag)", "Drenagem Turbo Baixa Latência (padrão Balanceado/Rápido, menor atraso)"),
            AppStrings.tr("Smooth Video (Quality default; renders every decoded frame sequentially)", "Vídeo Fluido (padrão Qualidade, exibe cada quadro em ordem)"),
            AppStrings.tr("Balanced Pacing (standard 2 ms poll without aggressive output skipping)", "Pacing Equilibrado (sem descarte agressivo de saída)")
        )

        private val IDR_KEEPALIVE_VALUES = listOf(0, 1200, 2500, 5000)
        private fun idrKeepAliveLabels(): List<String> = listOf(
            AppStrings.tr("Off (0 ms, Fast Mode default without periodic keyframe pulses)", "Desligado (0 ms, padrão do Modo Rápido sem pulsos periódicos)"),
            AppStrings.tr("1.2s Quality Refresh (1200 ms, Quality Mode default for sharpest motion)", "1,2s Qualidade (1200 ms, padrão do Modo Qualidade para nitidez máxima)"),
            AppStrings.tr("2.5s Balanced Refresh (2500 ms, Balanced Mode default)", "2,5s Balanceado (2500 ms, padrão do Modo Balanceado)"),
            AppStrings.tr("5.0s Gentle Refresh (5000 ms, minimal bandwidth spike)", "5,0s Suave (5000 ms, pico mínimo de rede)")
        )

        private val AUDIO_LATENCY_VALUES = listOf("safe", "ultra_low")
        private fun audioLatencyLabels(): List<String> = listOf(
            AppStrings.tr("Smooth Buffer (~120 ms): crystal-clear Max Quality audio (adds ~120 ms audio latency)", "Buffer Suave (~120 ms): áudio cristalino em Qualidade Máx. (adiciona ~120 ms)"),
            AppStrings.tr("Ultra-Low Latency (~25 ms): tight lip-sync & instant game sound effects", "Ultra-Baixa Latência (~25 ms): sincronia rápida para uso geral e jogos")
        )

        private val AUDIO_VALUES = listOf("aac", "lpcm", "auto")
        private fun audioLabels(): List<String> = listOf(
            AppStrings.tr("AAC 48 kHz (Best Quality): rich stereo sound that saves Wi-Fi bandwidth for video", "AAC 48 kHz: som estéreo nítido que economiza banda Wi-Fi para o vídeo"),
            AppStrings.tr("LPCM 48 kHz (Uncompressed): raw zero-delay audio (best for Game Mode)", "LPCM 48 kHz (Sem compressão): áudio puro sem atraso"),
            AppStrings.tr("Auto (Send All): advertises both LPCM and AAC so Windows chooses", "Auto (Enviar Tudo): anuncia LPCM e AAC para o Windows escolher")
        )

        private val BAND_VALUES = listOf("auto_5ghz", "5ghz_ch36", "24ghz_ch6")
        private fun bandLabels(): List<String> = listOf(
            AppStrings.tr("Auto (Prefer 5 GHz, Recommended): fast high-bandwidth wireless link", "Auto (Preferir 5 GHz, Recomendado): link sem fio rápido de alta banda"),
            AppStrings.tr("5 GHz Channel 36: forces a clean 5 GHz channel for smooth 60fps video", "5 GHz Canal 36: força canal limpo de 5 GHz"),
            AppStrings.tr("2.4 GHz Channel 6: longer-range fallback for older PCs", "2,4 GHz Canal 6: maior alcance e compatibilidade com PCs antigos")
        )

        private val TOOLBAR_STYLE_VALUES = listOf("floating", "edge")
        private fun toolbarStyleLabels(): List<String> = listOf(
            AppStrings.tr("Floating button (drag anywhere on screen)", "Botão flutuante (arraste para qualquer lugar da tela)"),
            AppStrings.tr("Edge tab (docks neatly along the side of the screen)", "Aba lateral (fixa discretamente na borda da tela)")
        )

        private val TOOLBAR_IDLE_VALUES = listOf("transparent", "hidden")
        private fun toolbarIdleLabels(): List<String> = listOf(
            AppStrings.tr("Semi-transparent (fades gently when idle)", "Semitransparente (fica discreto quando ocioso)"),
            AppStrings.tr("Auto-hide (invisible until hover or touch)", "Auto-ocultar (invisível até passar a caneta ou tocar)")
        )

        private val INPUT_MODE_VALUES = listOf("pen_palm_reject", "pen_and_touch", "pen_only", "trackpad")
        private fun inputModeLabels(): List<String> = listOf(
            AppStrings.tr("Stylus + Palm Rejection: S-Pen draws with pressure/tilt and fingers work when pen is away", "Caneta + Rejeição de Palma: a S-Pen desenha com pressão e os dedos funcionam longe da caneta"),
            AppStrings.tr("Stylus + 10-Finger Multi-Touch: use S-Pen and multi-touch input together", "Caneta + Multitoque 10 Dedos: use a S-Pen e toques simultaneamente"),
            AppStrings.tr("Stylus Pen Only: ignores finger touch completely (great for drawing and notes)", "Somente Caneta: ignora toques dos dedos (ideal para desenho e anotações)"),
            AppStrings.tr("Trackpad Mouse Mode: slide your finger anywhere like a laptop touchpad", "Modo Trackpad: deslize o dedo na tela como touchpad de notebook")
        )

        private val SCREEN_FIT_VALUES = listOf("fit", "fill", "stretch")
        private fun screenFitLabels(): List<String> = listOf(
            AppStrings.tr("Fit (Default, Original Aspect): keeps exact Windows ratio cleanly", "Ajustar (Padrão, Proporção Original): mantém a proporção exata do Windows"),
            AppStrings.tr("Fill (Crop Black Bars): zooms edge-to-edge without stretching", "Preencher (Cortar Bordas Pretas): amplia de ponta a ponta sem distorcer"),
            AppStrings.tr("Stretch (Full Screen): fills 100% of tablet pixels ignoring aspect ratio", "Esticar (Tela Cheia): preenche 100% da tela ignorando a proporção")
        )

        private val SPEN_BTN_VALUES = listOf("right_click", "eraser", "middle_click", "undo")
        private fun spenBtnLabels(): List<String> = listOf(
            AppStrings.tr("Right-Click (Default, Windows Ink Barrel)", "Botão Direito (Padrão, Windows Ink)"),
            AppStrings.tr("Eraser (Switch Pen to Eraser while held)", "Borracha (Muda para Borracha enquanto pressionado)"),
            AppStrings.tr("Middle-Click (Great for Canvas Panning / 3D)", "Clique do Meio (Ótimo para mover tela / 3D)"),
            AppStrings.tr("Undo (Ctrl+Z on button press)", "Desfazer (Ctrl+Z ao pressionar botão)")
        )

        private val KBD_MOUSE_MODE_VALUES = listOf(
            "composite_mouse_all_hid",
            "composite_mouse_wda_hid",
            "auto_boot_hidc",
            "composite_mouse_hid",
            "composite_remote_hid",
            "hybrid_generic_hidc",
            "hidc_extended",
            "stylus_mouse_hidc",
            "generic_uibc"
        )
        private fun kbdMouseModeLabels(): List<String> = listOf(
            AppStrings.tr("All-in-One 0x01 Input-Only Keyboard (8103) + Mouse + W3C Gamepad (Recommended, zero LEDs)", "Tudo-em-1 0x01 Teclado Entrada (8103) + Mouse + Gamepad (Recomendado)"),
            AppStrings.tr("All-in-One 0x01 WDA LED Keyboard (8103/9103) + Mouse + W3C Gamepad (Live-Switchable)", "Tudo-em-1 0x01 Teclado LED WDA (8103/9103) + Mouse + Gamepad"),
            AppStrings.tr("Default Boot E.6 Keyboard (No Descriptor) + 0x01 Mouse & Gamepad (Reconnect Win+K)", "Teclado Boot Padrão E.6 + Mouse e Gamepad 0x01"),
            AppStrings.tr("WDA Keyboard (0x00, 8103/9103) + 0x01 Mouse & W3C Gamepad (Reconnect Win+K)", "Teclado WDA (0x00) + Mouse e Gamepad 0x01"),
            AppStrings.tr("Composite RemoteControl HID (0x07 Multi-TLC Fallback, Reconnect Win+K)", "Controle Remoto Composto HID (0x07 Multi-TLC)"),
            AppStrings.tr("Separate Input-Only 0x29 Keyboard (8103) + Extended 0x28 Mouse (Reconnect Win+K)", "Teclado 0x29 + Mouse Estendido 0x28 Separados"),
            AppStrings.tr("Microsoft WDA Extended HID (0x28 Mouse / 0x29 Keyboard / 0x04 Gamepad)", "Microsoft WDA HID Estendido (0x28 / 0x29 / 0x04)"),
            AppStrings.tr("Stylus-Mouse Digitizer Bridge: routes mouse cursor & clicks through S-Pen", "Ponte Caneta-Mouse: roteia cursor e cliques pela S-Pen"),
            AppStrings.tr("Generic UIBC Only: basic fallback without S-Pen pressure (Reconnect Win+K)", "UIBC Genérico Apenas: opção básica sem pressão de caneta")
        )

        private val CONTROLLER_MODE_VALUES = listOf("auto", "hidc_gamepad", "emulate_kb_mouse", "off")
        private fun controllerModeLabels(): List<String> = listOf(
            AppStrings.tr("Auto (Recommended): native USB HID Gamepad when supported, with WASD/Mouse fallback", "Auto (Recomendado): Gamepad USB HID nativo ou emulação WASD/Mouse quando indisponível"),
            AppStrings.tr("Native USB HID Gamepad Only (0x2B): direct 16-button + analog stick controller", "Apenas Gamepad USB HID Nativo (0x2B): 16 botões e analógicos"),
            AppStrings.tr("Emulate Keyboard (WASD/Arrows) + Mouse Look: works in any PC game even without gamepad drivers", "Emular Teclado (WASD/Setas) + Câmera no Mouse: funciona em qualquer jogo"),
            AppStrings.tr("Disabled: ignore connected controllers", "Desativado: ignorar controles conectados")
        )

        private val SETTINGS_SEARCH_ITEMS = listOf(
            SettingsSearchItem(
                "gen_language",
                "App language", "Idioma do aplicativo",
                "System default, English, or Português (Brasil)", "Padrão do sistema, Inglês ou Português (Brasil)",
                "language locale pt-br english portugues system", SettingsCategory.GENERAL
            ),
            SettingsSearchItem(
                "gen_theme",
                "App theme", "Tema do aplicativo",
                "System default, Light, or Dark mode", "Padrão do sistema, modo Claro ou Escuro",
                "theme light dark appearance night mode tema claro escuro aparencia", SettingsCategory.GENERAL
            ),
            SettingsSearchItem(
                "gen_device_name",
                "Miracast receiver name", "Nome do receptor Miracast",
                "Display name shown in Windows Win + K", "Nome exibido na janela Win + K do Windows",
                "device name p2p rename tablet", SettingsCategory.GENERAL
            ),
            SettingsSearchItem(
                "gen_persist_sound",
                "Remember sound On/Off", "Lembrar estado do som (Lig/Desl)",
                "Keep mute/unmute toggle across restarts", "Salva o estado mudo/ligado entre sessões",
                "sound audio mute startup", SettingsCategory.GENERAL
            ),
            SettingsSearchItem(
                "gen_screen_fit",
                "Screen fit mode", "Modo de ajuste da tela",
                "Fit, Fill (crop), or Stretch video", "Ajustar, Preencher ou Esticar vídeo",
                "aspect ratio zoom black bars stretch", SettingsCategory.GENERAL
            ),
            SettingsSearchItem(
                "gen_portrait_edid",
                "Portrait EDID when rotated", "EDID Retrato quando girado na vertical",
                "Advertise vertical resolution in Portrait orientation", "Anuncia resolução vertical ao girar em Retrato",
                "portrait vertical rotate edid resolution", SettingsCategory.GENERAL
            ),
            SettingsSearchItem(
                "gen_reset_all",
                "Reset All Settings to Defaults", "Restaurar Todos os Ajustes de Fábrica",
                "Restore factory defaults (keeps ADB pairing)", "Restaura padrões de fábrica",
                "factory reset restore clear defaults", SettingsCategory.GENERAL
            ),
            SettingsSearchItem(
                "sty_input_mode",
                "Stylus & touch mode", "Modo de caneta e toque",
                "Palm rejection, multi-touch, pen only, or trackpad", "Rejeição de palma, multitoque, só caneta ou trackpad",
                "pen touch palm rejection trackpad", SettingsCategory.STYLUS
            ),
            SettingsSearchItem(
                "sty_spen_btn",
                "S-Pen side button action", "Ação do botão lateral da S-Pen",
                "Right-click, Eraser, Middle-click, Undo, or Custom action", "Botão direito, borracha, meio, desfazer ou personalizada",
                "barrel s-pen eraser undo right click", SettingsCategory.STYLUS
            ),
            SettingsSearchItem(
                "sty_custom_actions",
                "Custom Action Manager", "Gerenciador de Ações Personalizadas",
                "Create custom keyboard shortcuts for S-Pen & Shortcut Bar", "Crie atalhos personalizados para S-Pen e Barra",
                "hotkey macro shortcut combo command", SettingsCategory.STYLUS
            ),
            SettingsSearchItem(
                "sty_pressure_curve",
                "S-Pen pressure curve graph", "Gráfico da curva de pressão S-Pen",
                "Customize 5-point pressure response (Soft / Normal / Firm)", "Personalize a curva de pressão de 5 pontos",
                "pressure curve graph spline soft normal firm", SettingsCategory.STYLUS
            ),
            SettingsSearchItem(
                "sty_pressure_ring",
                "Stylus hover & pressure ring", "Anel de pressão e cursor da caneta",
                "Circular progress ring cursor scaled by pressure", "Anel circular proporcional à pressão",
                "cursor hover ring overlay", SettingsCategory.STYLUS
            ),
            SettingsSearchItem(
                "per_kbd_mode",
                "Keyboard & mouse protocol", "Protocolo de teclado e mouse",
                "HIDC composite or generic UIBC routing", "Roteamento HIDC composto ou UIBC genérico",
                "uibc hidc typing mouse keyboard", SettingsCategory.PERIPHERALS
            ),
            SettingsSearchItem(
                "per_android_cursor",
                "Show Android mouse cursor", "Mostrar cursor de mouse do Android",
                "Hide Android local cursor so only Windows cursor shows", "Ocultar cursor local do Android no Estender Tela",
                "mouse pointer cursor extend", SettingsCategory.PERIPHERALS
            ),
            SettingsSearchItem(
                "per_mouse_capture",
                "Capture mouse automatically", "Capturar mouse automaticamente",
                "USB / Bluetooth mouse & folio trackpad pointer", "Mouse USB/Bluetooth e teclado-capa",
                "mouse capture bluetooth usb pointer", SettingsCategory.PERIPHERALS
            ),
            SettingsSearchItem(
                "per_vol_buttons",
                "Volume buttons control Windows PC", "Botões de volume controlam o PC Windows",
                "Forward tablet Volume +/- to Windows", "Encaminhar botões de volume para o Windows",
                "volume keys osd pc audio", SettingsCategory.PERIPHERALS
            ),
            SettingsSearchItem(
                "per_controller",
                "Bluetooth / USB controller mode", "Modo do controle Bluetooth / USB",
                "Native HID Gamepad or Keyboard/Mouse emulation", "Gamepad HID nativo ou emulação teclado/mouse",
                "gamepad xbox joystick controller", SettingsCategory.PERIPHERALS
            ),
            SettingsSearchItem(
                "per_resend_hid",
                "Re-send USB HID descriptors", "Reenviar descritores USB HID",
                "Fix input if Allow input was checked after connecting", "Reenvia descritores se Permitir entrada foi marcado depois",
                "fix input hid descriptors win+k", SettingsCategory.PERIPHERALS
            ),
            SettingsSearchItem(
                "ui_toolbar_style",
                "Floating Toolbar style & auto-hide", "Estilo e ocultação da Barra Flutuante",
                "Floating button or Edge tab, transparent or hidden", "Botão flutuante ou aba lateral",
                "toolbar floating edge hide button", SettingsCategory.INTERFACE
            ),
            SettingsSearchItem(
                "ui_brightness_pad",
                "In-app brightness & Black-Screen Drawing Pad", "Brilho no app e Tela Preta p/ Desenho",
                "Dim brightness and turn screen pitch-black while drawing", "Escurece tela totalmente mantendo S-Pen ativa",
                "brightness black screen drawing pad dim", SettingsCategory.INTERFACE
            ),
            SettingsSearchItem(
                "ui_shortcut_dock",
                "Shortcut Bar Customization", "Personalização da Barra de Atalhos",
                "Reorder shortcuts & add custom commands", "Reordenar atalhos e comandos personalizados",
                "dock shortcuts buttons bar", SettingsCategory.INTERFACE
            ),
            SettingsSearchItem(
                "ui_stats_bar",
                "Floating Status Bar (FPS / Bitrate / Battery)", "Barra de Status Flutuante",
                "Toggle HUD pill and visible telemetry items", "Ativar cápsula HUD e itens visíveis",
                "hud overlay stats fps bitrate codec battery", SettingsCategory.INTERFACE
            ),
            SettingsSearchItem(
                "ui_stats_loss",
                "Stats bar: Packet loss %", "Barra de status: % de perda de pacotes",
                "Rolling RTP packet loss percentage (L:0%)", "Porcentagem recente de perda RTP",
                "packet loss percentage rtp L:", SettingsCategory.INTERFACE
            ),
            SettingsSearchItem(
                "ui_stats_input",
                "Stats bar: Windows Input indicator", "Barra de status: indicador Entrada Windows",
                "Optional IN:ON / IN:OFF badge (OFF by default)", "Selo ENT:ON / ENT:OFF (Desligado por padrão)",
                "windows allow input uibc win+k stats bar", SettingsCategory.INTERFACE
            ),
            SettingsSearchItem(
                "ui_oled_guard",
                "OLED burn-in guard & idle dimming", "Proteção OLED burn-in e escurecimento",
                "Pixel-shift HUD and dim static screens", "Desloca HUD e escurece telas paradas",
                "oled amoled burn-in dim pixel shift", SettingsCategory.INTERFACE
            ),
            SettingsSearchItem(
                "net_p2p_band",
                "Wi-Fi Direct band", "Banda Wi-Fi Direct",
                "Auto 5 GHz, Channel 36, or 2.4 GHz", "Auto 5 GHz, Canal 36 ou 2.4 GHz",
                "wifi p2p 5ghz channel band", SettingsCategory.NETWORK
            ),
            SettingsSearchItem(
                "net_lan_discovery",
                "Wi-Fi LAN discovery (MS-MICE)", "Descoberta via Wi-Fi LAN (MS-MICE)",
                "OFF (Default): Secure P2P only, blocks wlan0 on :7236/:19000", "DESL (Padrão): Apenas P2P, bloqueia wlan0 em :7236/:19000",
                "security firewall wlan0 lan mice mdns", SettingsCategory.NETWORK
            ),
            SettingsSearchItem(
                "net_access_control",
                "Connection access control (Allow / Deny)", "Controle de acesso (Permitidos / Bloqueados)",
                "Prompt for unknown PCs and enforce Allow / Deny lists", "Pergunta p/ PCs desconhecidos e aplica listas",
                "access control allow deny whitelist blocklist security trust", SettingsCategory.NETWORK
            ),
            SettingsSearchItem(
                "net_manage_access",
                "Manage Allowed / Denied PCs", "Gerenciar PCs Permitidos / Bloqueados",
                "Edit, switch, remove, or clear trusted/blocked PCs", "Editar ou limpar listas de PCs permitidos/bloqueados",
                "allowed denied list manage trust remove clear", SettingsCategory.NETWORK
            ),
            SettingsSearchItem(
                "net_direct_ip",
                "Direct connect (PC IPv4 :7236)", "Conexão direta (IPv4 do PC :7236)",
                "Connect directly or 1-tap Reconnect Last PC", "Conectar diretamente ou reconectar último PC",
                "direct ip connect port 7236 reconnect", SettingsCategory.NETWORK
            ),
            SettingsSearchItem(
                "diag_live",
                "Live diagnostics", "Diagnóstico ao vivo",
                "Session state, strategy, UIBC, decoder, FPS & loss", "Estado, estratégia, UIBC, decodificador e FPS",
                "diagnostics telemetry strategy decoder uibc ip", SettingsCategory.DIAGNOSTICS
            ),
            SettingsSearchItem(
                "diag_checklist",
                "Windows 11 PC checklist", "Checklist no PC Windows 11",
                "5 GHz setup, QuickSync GPU & Allow input tips", "Dicas 5 GHz, GPU Intel QuickSync e Win+K",
                "checklist guide help windows 11 quicksync", SettingsCategory.DIAGNOSTICS
            ),
            SettingsSearchItem(
                "diag_logs",
                "Activity Log & Copy Diagnostics", "Registro de Atividades e Logs",
                "Inspect or copy RTSP/UIBC/Decoder logs", "Visualizar ou copiar logs em tempo real",
                "logs copy clear debug rtsp uibc", SettingsCategory.DIAGNOSTICS
            ),
            SettingsSearchItem(
                "custom_start_input",
                "Start with input enabled (Custom Mode)", "Iniciar com entrada ativa (Modo Personalizado)",
                "Control UIBC auto-enable at startup vs high-bitrate quality startup", "Ativar UIBC no início ou priorizar qualidade",
                "startWithInputEnabled uibc startup custom input", null, customMode = true
            ),
            SettingsSearchItem(
                "custom_pacing",
                "Frame pacing & Decoder (Custom Mode)", "Frame pacing e Decodificador (Modo Personalizado)",
                "Turbo drain, Smooth video, IDR keepalive, Codec2", "Drenagem turbo, fluidez, IDR e Codec2",
                "pacing turbo smooth idr decoder custom", null, customMode = true
            ),
            SettingsSearchItem(
                "custom_max_bitrate",
                "Max bitrate Mbps (Custom Mode)", "Bitrate máximo Mbps (Modo Personalizado)",
                "Set RTSP video bitrate ceiling (25–200 Mbps)", "Teto de taxa de bits RTSP (25–200 Mbps)",
                "bitrate mbps quality custom bandwidth", null, customMode = true
            ),
            SettingsSearchItem(
                "custom_codec",
                "Video codec & HEVC profile (Custom Mode)", "Codec de vídeo e perfil HEVC (Modo Personalizado)",
                "H.264 High / CBP / HEVC mask and level", "Máscara H.264 / HEVC e nível",
                "codec hevc h264 profile custom", null, customMode = true
            )
        )
    }
}

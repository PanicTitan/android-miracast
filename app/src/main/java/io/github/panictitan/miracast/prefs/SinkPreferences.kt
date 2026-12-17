package io.github.panictitan.miracast.prefs

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import io.github.panictitan.miracast.ui.AppStrings
import io.github.panictitan.miracast.ui.ConnectionAccessStore
import io.github.panictitan.miracast.ui.CustomCommandStore
import io.github.panictitan.miracast.ui.PenPressureCurve
import io.github.panictitan.miracast.ui.ShortcutDockConfig
import io.github.panictitan.miracast.ui.UiTheme
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln

/**
 * Persistent SharedPreferences store for the pure-native Miracast Sink.
 * Supports:
 *  - 4 Official Stream Presets (`mid_balanced` (Default), `max_quality`, `game_mode`, `custom`)
 *  - Full Custom RTSP M3/M4 & `[MS-WFDPE]` negotiation parameters preserving last mode values
 *  - UIBC Input routing (`composite_mouse_all_hid`, `composite_mouse_wda_hid`, etc.)
 *  - Floating HUD / Status bar toggles & OLED Burn-In Guard
 */
class SinkPreferences internal constructor(
    private val prefs: SharedPreferences,
    private val defaultDeviceName: String = DEFAULT_DEVICE_NAME
) {
    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_FILE, Context.MODE_PRIVATE),
        resolveDefaultDeviceName(context)
    )

    fun getDefaultDeviceName(): String = defaultDeviceName

    data class Snapshot(
        val deviceName: String = DEFAULT_DEVICE_NAME,
        val resPreset: String = DEFAULT_RES_PRESET,
        val customWidth: Int = 2000,
        val customHeight: Int = 1200,
        val customResEdited: Boolean = false,
        val refreshHzPreset: String = "120",
        val customHz: Int = 120,
        /**
         * Variable Refresh Rate (VRR):
         * - false (Default for locked modes): Locks EDID timing to fixed refresh rate and sets WFD frame-rate-control-support = 00.
         * - true: Advertises EDID Continuous Frequency (24–120/144 Hz) and WFD VFR support.
         */
        val vrrEnabled: Boolean = false,
        /**
         * Primary Stream Preset:
         * - "mid_balanced": Balanced Mode (Quality + Low Latency, Default: 100 Mbps, Minimum Latency <50ms / 0ms Buffer, Turbo Pacing, 2.5s IDR, AAC Ultra-Low, Input Off at Start)
         * - "max_quality": Quality Mode (Just to See: Full 200 Mbps Quality, 50ms Buffer, Smooth Video, 1.2s IDR, LPCM Safe Max Audio ON by default, Input Off at Start)
         * - "game_mode": Fast Mode (Just to Input: Lowest Latency <50ms, 200 Mbps ceiling, H.264 CBP zero B-frames, Turbo Pacing, LPCM Ultra-Low, Input On at Start)
         * - "custom": Custom Mode (keeps all current global settings and unlocks full manual tuning)
         */
        val streamPreset: String = "mid_balanced",
        val startWithInputEnabled: Boolean = false,
        /**
         * Non-Lowerable Stream Lock (Miracast v2.3 Single-Capability Mode):
         * - true (Default, "Allow Windows to change resolution & refresh rate" OFF): Advertises ONLY the single capability
         *   bit for the user's selected resolution & refresh rate, sets frame-rate-control-support = 00 (forbidding source
         *   frame skipping/rate changes), and rejects mid-stream resolution downgrades with RTSP 303 See Other (552).
         * - false (Toggle ON): RTSP M3 advertises all supported codecs, all CEA/VESA/HH + WFD2 4K/16:10 resolutions,
         *   and 30/60/90/120 Hz EDID timings so Windows Display Settings can switch freely.
         */
        val strictSingleOptionMode: Boolean = true,
        /**
         * 60fps Packet-Loss & Corrupted Frame Recovery Mode:
         * - "hold_until_idr": Clean-Frame Hold Until IDR (Moonlight Safe Mode: freezes on last clean frame for ~20ms until keyframe arrives, zero blocky smearing)
         * - "drop_corrupted_frame": Drop Corrupted Frame + Instant IDR (Fast: drops only the damaged frame, keeps motion going, requests instant keyframe)
         * - "slice_concealment": Hardware Slice Concealment + IDR (Moonlight / WebRTC Low-Latency: negotiates multi-slice frames, decodes intact slices, and heals in background)
         */
        val packetLossRecoveryMode: String = "hold_until_idr",
        /**
         * Preferred Video Decoder:
         * - "auto" (Default): Automatically selects the fastest hardware low-latency decoder (e.g. OMX.qcom.video.decoder.avc / hevc)
         * - "hw_qcom": Forces Qualcomm/vendor hardware VPU decoder
         * - "sw_c2": Forces Google Codec2 software CPU decoder (c2.android.avc.decoder / c2.android.hevc.decoder)
         * - "sw_omx": Forces AOSP OpenMAX software CPU decoder (OMX.google.h264.decoder / OMX.google.hevc.decoder)
         * - or any exact MediaCodec name reported by the device
         */
        val preferredDecoder: String = "auto",
        val audioCodecPref: String = "aac",
        val p2pBand: String = "auto_5ghz",
        val lowLatencyBaseline: Boolean = false,
        val videoCodecProfile: String = "hevc_wfd2",
        val framePacingMode: String = "turbo_game",
        val audioLatencyMode: String = "ultra_low",
        /** Max Audio Quality toggle: forces LPCM 48 kHz + ~125 ms Smooth AudioTrack buffer (~120 ms audio latency). */
        val maxAudioQuality: Boolean = false,
        /** Periodic keyframe keepalive interval in ms (0 = Off, 1200 = Quality, 2500 = Balanced, 5000 = Gentle). */
        val idrKeepAliveMs: Int = 2500,
        // Custom RTSP & [MS-WFDPE] Negotiation fields
        val customCodecMask: String = "hevc_chp_cbp",
        val customLevelHex: String = "FF",
        val customMsLatencyMode: String = "low",
        val customMaxBitrateMbps: Int = 100,
        val customWfdLatencyHex: String = "00",
        val customSliceEncoding: String = "0000",
        val customVfrFpsCtl: String = "00",
        val customFormatChange: Boolean = false,
        val customTransportMode: String = "udp",
        /**
         * Microsoft Congestion Control / RTCP Mode ([MS-WFDPE] microsoft_rtcp_capability):
         * - "adaptive_rtcp" (Default): Sends `microsoft_rtcp_capability: supported` and echoes valid Source SR
         *   `LSR` / `DLSR` timing in RFC 3550 Receiver Reports so Windows 11 scales up to 20–28+ Mbps cleanly.
         * - "bypass_none": Sends `microsoft_rtcp_capability: none` in M3.
         */
        val rtcpFeedbackMode: String = "adaptive_rtcp",
        val renegotiateMode: String = "auto_pause_reconnect",
        val createGroup: Boolean = false,
        val enableMice: Boolean = false,
        val preferBuiltInMdns: Boolean = false,
        /** Prompt before accepting unknown PCs and enforce Allow / Deny lists (OFF by default). */
        val connectionAccessControlEnabled: Boolean = false,
        val allowedPeersData: String = "",
        val deniedPeersData: String = "",
        val directIp: String = "",
        val inputMode: String = "pen_palm_reject",
        val showPenCursor: Boolean = false,
        val showAndroidMouseCursor: Boolean = false,
        val autoCaptureMouse: Boolean = true,
        /** Intercept tablet hardware Volume Up/Down during streaming to control Windows volume instead. */
        val overrideVolumeButtons: Boolean = false,
        /** Show compact on-screen pill when Volume Up/Down overrides Windows PC volume. */
        val showVolumeOsd: Boolean = true,
        /** Display fitting mode for Video SurfaceView: "fit", "fill", or "stretch". */
        val screenFitMode: String = "fit",
        /** Advertise vertical Portrait EDID (h x w) automatically when tablet orientation is toggled Portrait. */
        val portraitEdidEnabled: Boolean = false,
        /** S-Pen barrel button action: "right_click", "eraser", "middle_click", "undo", or "custom_*". */
        val spenButtonAction: String = "right_click",
        /** S-Pen pressure response curve preset ("soft", "normal", "firm") or custom 5-point spline. */
        val spenPressureCurve: String = "normal",
        val kbdMouseMode: String = "composite_mouse_all_hid",
        val controllerMode: String = "auto",
        /** Floating toolbar handle style: "floating" (free bubble) or "edge" (screen-edge tab). */
        val toolbarStyle: String = "floating",
        /** Idle look of the toolbar handle: "transparent" (dimmed) or "hidden" (invisible until hover/touch). */
        val toolbarIdle: String = "transparent",
        /** Optional in-app brightness slider & Black-Screen Drawing Pad toggle in floating toolbar. */
        val enableBrightnessTools: Boolean = false,
        /** UI language: "system" (follow device locale), "en", or "pt-BR". */
        val appLanguage: String = AppStrings.LANG_SYSTEM,
        /** UI theme: "system" (follow Android Light/Dark theme), "light", or "dark". */
        val appTheme: String = UiTheme.THEME_SYSTEM,
        /** Serialized user-defined custom commands / keyboard combos (`custom_*`). */
        val customCommandsData: String = "",
        /** Serialized Option D Shortcut Bar layout (Main | More | Hidden). */
        val shortcutDockLayout: String = ShortcutDockConfig.DEFAULT_SERIALIZED,
        /** Show the floating status bar (defaults to FPS + Battery only). */
        val statsBarEnabled: Boolean = true,
        val statsShowFps: Boolean = true,
        val statsShowProfile: Boolean = false,
        val statsShowPreset: Boolean = false,
        val statsShowCodec: Boolean = false,
        val statsShowBitrate: Boolean = false,
        val statsShowLoss: Boolean = false,
        /** Show live Windows UIBC "Allow input" status pill in Floating Stats Bar (OFF by default). */
        val statsShowInput: Boolean = false,
        val statsShowBattery: Boolean = true,
        /** OLED burn-in guard & automatic idle dimming. */
        val oledBurnInGuard: Boolean = true,
        /** Persist Sound (On/Off) toggle across app restarts (OFF by default). */
        val persistSoundEnabled: Boolean = false,
        /** Remembered Sound (On/Off) state used when [persistSoundEnabled] is true. */
        val savedAudioEnabled: Boolean = false,
        /** Remember last connected Windows PC for 1-tap LAN (MS-MICE/RTSP) reconnect. */
        val rememberLastPc: Boolean = true,
        val lastPcIp: String = "",
        val lastPcName: String = "",
        val lastPcPort: Int = 7236
    ) {
        fun resolveTargetResolution(physicalW: Int, physicalH: Int, isPortrait: Boolean = false): Pair<Int, Int> {
            val (baseW, baseH) = when (resPreset) {
                "auto" -> computeNearestMiracastResolution(physicalW, physicalH)
                "custom" -> {
                    val cw = (customWidth.coerceIn(640, 4096) and 1.inv())
                    val ch = (customHeight.coerceIn(480, 2400) and 1.inv())
                    cw to ch
                }
                else -> {
                    val parts = resPreset.split('x')
                    val pw = parts.getOrNull(0)?.toIntOrNull()
                    val ph = parts.getOrNull(1)?.toIntOrNull()
                    if (pw != null && ph != null) {
                        pw.coerceIn(640, 4096) to ph.coerceIn(480, 2400)
                    } else {
                        computeNearestMiracastResolution(physicalW, physicalH)
                    }
                }
            }
            if (isPortrait && portraitEdidEnabled && baseW > baseH) {
                val pw = (baseH.coerceIn(640, 4096) and 1.inv())
                val ph = (baseW.coerceIn(480, 2400) and 1.inv())
                return pw to ph
            }
            return baseW to baseH
        }

        fun resolveTargetRefreshHz(): Int {
            return if (refreshHzPreset == "custom") {
                customHz.coerceIn(24, 144)
            } else {
                (refreshHzPreset.toIntOrNull() ?: 120).coerceIn(24, 144)
            }
        }

        /**
         * Enables or disables "Allow Windows to change resolution & refresh rate" across Quality Mode,
         * Fast Mode, and Custom Mode cleanly.
         */
        fun withWindowsResHzSwitchable(allow: Boolean): Snapshot {
            return if (allow) {
                copy(
                    strictSingleOptionMode = false,
                    vrrEnabled = true,
                    customFormatChange = true,
                    customVfrFpsCtl = "1F"
                )
            } else {
                copy(
                    strictSingleOptionMode = true,
                    vrrEnabled = (streamPreset == "game_mode"),
                    customFormatChange = false,
                    customVfrFpsCtl = "00"
                )
            }
        }

        /**
         * Enables or disables Max Audio Quality (uncompressed LPCM 48 kHz + ~120 ms smooth buffer)
         * without breaking the active preset's other stream settings.
         */
        fun withMaxAudioQuality(enabled: Boolean): Snapshot {
            if (enabled) {
                return copy(
                    maxAudioQuality = true,
                    audioCodecPref = "lpcm",
                    audioLatencyMode = "safe"
                )
            }
            return when (normalizeStreamPreset(streamPreset)) {
                "max_quality" -> copy(maxAudioQuality = false, audioCodecPref = "aac", audioLatencyMode = "ultra_low")
                "game_mode" -> copy(maxAudioQuality = false, audioCodecPref = "lpcm", audioLatencyMode = "ultra_low")
                "custom" -> copy(maxAudioQuality = false, audioLatencyMode = "ultra_low")
                else -> copy(maxAudioQuality = false, audioCodecPref = "aac", audioLatencyMode = "ultra_low")
            }
        }

        /**
         * Returns a new [Snapshot] with all stream, pacing, audio, and RTSP parameters overridden from
         * [preset] ("max_quality", "mid_balanced", or "game_mode") while preserving the user's
         * "Allow Windows to change resolution & refresh rate" choice.
         * Selecting Quality Mode enables Max Audio Quality by default, whereas Balanced & Fast Modes
         * disable it by default; users can still toggle Max Audio Quality anytime afterwards.
         * Selecting "custom" preserves 100% of the current global settings unchanged.
         */
        fun withAppliedPreset(preset: String): Snapshot {
            val norm = normalizeStreamPreset(preset)
            val sliceDefault = if (packetLossRecoveryMode == "slice_concealment") "001F" else "0000"
            val allowWinResHz = !strictSingleOptionMode
            return when (norm) {
                "game_mode" -> copy(
                    streamPreset = "game_mode",
                    startWithInputEnabled = true,
                    strictSingleOptionMode = !allowWinResHz,
                    vrrEnabled = true,
                    rtcpFeedbackMode = "bypass_none",
                    videoCodecProfile = "h264_cbp_fast",
                    lowLatencyBaseline = true,
                    framePacingMode = "turbo_game",
                    idrKeepAliveMs = 0,
                    audioCodecPref = "lpcm",
                    audioLatencyMode = "ultra_low",
                    maxAudioQuality = false,
                    customCodecMask = "cbp_only",
                    customLevelHex = "FF",
                    customMsLatencyMode = "low",
                    customMaxBitrateMbps = 200,
                    customWfdLatencyHex = "00",
                    customSliceEncoding = sliceDefault,
                    customVfrFpsCtl = if (allowWinResHz) "1F" else "00",
                    customFormatChange = allowWinResHz,
                    customTransportMode = "udp"
                )
                "mid_balanced" -> copy(
                    streamPreset = "mid_balanced",
                    startWithInputEnabled = false,
                    strictSingleOptionMode = !allowWinResHz,
                    vrrEnabled = allowWinResHz,
                    rtcpFeedbackMode = "adaptive_rtcp",
                    videoCodecProfile = "hevc_wfd2",
                    lowLatencyBaseline = false,
                    framePacingMode = "turbo_game",
                    idrKeepAliveMs = 2500,
                    audioCodecPref = "aac",
                    audioLatencyMode = "ultra_low",
                    maxAudioQuality = false,
                    customCodecMask = "hevc_chp_cbp",
                    customLevelHex = "FF",
                    customMsLatencyMode = "low",
                    customMaxBitrateMbps = 100,
                    customWfdLatencyHex = "00",
                    customSliceEncoding = sliceDefault,
                    customVfrFpsCtl = if (allowWinResHz) "1F" else "00",
                    customFormatChange = allowWinResHz,
                    customTransportMode = "udp"
                )
                "custom" -> copy(
                    streamPreset = "custom",
                    videoCodecProfile = "custom"
                )
                else -> copy(
                    streamPreset = "max_quality",
                    startWithInputEnabled = false,
                    strictSingleOptionMode = !allowWinResHz,
                    vrrEnabled = allowWinResHz,
                    rtcpFeedbackMode = "adaptive_rtcp",
                    videoCodecProfile = "hevc_wfd2",
                    lowLatencyBaseline = false,
                    framePacingMode = "smooth_video",
                    idrKeepAliveMs = 1200,
                    audioCodecPref = "lpcm",
                    audioLatencyMode = "safe",
                    maxAudioQuality = true,
                    customCodecMask = "hevc_chp_cbp",
                    customLevelHex = "FF",
                    customMsLatencyMode = "normal",
                    customMaxBitrateMbps = 200,
                    customWfdLatencyHex = "0A",
                    customSliceEncoding = sliceDefault,
                    customVfrFpsCtl = if (allowWinResHz) "1F" else "00",
                    customFormatChange = allowWinResHz,
                    customTransportMode = "udp"
                )
            }
        }
    }

    fun load(): Snapshot {
        val savedSchema = prefs.getInt(KEY_SCHEMA_VERSION, 0)
        val needsMigrationV5 = savedSchema < 5
        val needsMigrationV6 = savedSchema < 6
        val needsMigrationV8 = savedSchema < 9
        val needsMigrationV11 = savedSchema < 11
        val needsMigrationV12 = savedSchema < 12
        val needsMigrationV13 = savedSchema < 13
        val needsMigrationV14 = savedSchema < 14
        val needsMigrationV15 = savedSchema < 15
        val needsMigrationV16 = savedSchema < CURRENT_SCHEMA_VERSION
        val migratedAdaptiveRtcpV3 = prefs.getBoolean(KEY_MIGRATED_ADAPTIVE_RTCP_V3, false)

        val legacyLowLat = if (needsMigrationV5) false else prefs.getBoolean(KEY_LOW_LATENCY_BASELINE, false)
        val rawCodecProfile = if (needsMigrationV5) "hevc_wfd2" else prefs.getString(KEY_VIDEO_CODEC_PROFILE, null)
        val resolvedCodecProfile = if (rawCodecProfile != null) {
            normalizeVideoCodecProfile(rawCodecProfile)
        } else if (legacyLowLat) {
            "h264_cbp_fast"
        } else {
            "hevc_wfd2"
        }
        val rawStreamPreset = if (needsMigrationV5) "mid_balanced" else prefs.getString(KEY_STREAM_PRESET, null)
        val wasLegacyFlexible = rawStreamPreset.equals("flexible_quality", ignoreCase = true)
        val resolvedPreset = if (rawStreamPreset != null) {
            normalizeStreamPreset(rawStreamPreset)
        } else if (legacyLowLat) {
            "game_mode"
        } else {
            "mid_balanced"
        }
        val strictMode = when {
            needsMigrationV5 -> true
            wasLegacyFlexible -> false
            prefs.contains(KEY_STRICT_SINGLE_OPTION) -> prefs.getBoolean(KEY_STRICT_SINGLE_OPTION, true)
            else -> true
        }
        val rawSlice = if (needsMigrationV5) {
            "0000"
        } else {
            runCatching { prefs.getString(KEY_CUSTOM_SLICE_ENC_HEX, null) }.getOrNull() ?: "0000"
        }
        val rawKbdMouse = prefs.getString(KEY_KBD_MOUSE_MODE, "composite_mouse_all_hid")
        val resolvedKbdMouse = when {
            needsMigrationV11 && (rawKbdMouse.isNullOrBlank() ||
                rawKbdMouse.equals("hybrid_generic_hidc", ignoreCase = true) ||
                rawKbdMouse.equals("auto_boot_hidc", ignoreCase = true) ||
                rawKbdMouse.equals("generic_uibc", ignoreCase = true) ||
                rawKbdMouse.equals("composite_mouse_hid", ignoreCase = true)) -> "composite_mouse_all_hid"
            needsMigrationV12 && (rawKbdMouse.equals("generic_kbd_hidc", ignoreCase = true) ||
                rawKbdMouse.equals("composite_mouse_nkro_hid", ignoreCase = true)) -> "composite_mouse_all_hid"
            else -> normalizeKbdMouseMode(rawKbdMouse)
        }
        val upgradedCodecProfile = if (needsMigrationV6 && resolvedPreset == "max_quality") {
            "hevc_wfd2"
        } else {
            resolvedCodecProfile
        }
        val rawCustomMask = if (needsMigrationV5) {
            "hevc_chp_cbp"
        } else {
            normalizeCustomCodecMask(prefs.getString(KEY_CUSTOM_CODEC_MASK, "hevc_chp_cbp"))
        }
        val upgradedCustomMask = if (needsMigrationV6 && resolvedPreset == "max_quality" && (rawCustomMask == "chp_only" || rawCustomMask == "chp_cbp")) {
            "hevc_chp_cbp"
        } else {
            rawCustomMask
        }

        val storedDeviceName = prefs.getString(KEY_DEVICE_NAME, null)?.trim()
        val resolvedDeviceName = when {
            storedDeviceName.isNullOrBlank() -> defaultDeviceName
            needsMigrationV13 && storedDeviceName == DEFAULT_DEVICE_NAME && defaultDeviceName != DEFAULT_DEVICE_NAME ->
                defaultDeviceName
            else -> storedDeviceName
        }

        val loadedAudioCodec = if (needsMigrationV5) {
            "aac"
        } else {
            val codecFallback = if (resolvedPreset == "game_mode" || resolvedPreset == "max_quality") "lpcm" else "aac"
            normalizeAudio(prefs.getString(KEY_AUDIO_CODEC, codecFallback))
        }
        val loadedAudioLatency = if (needsMigrationV5) {
            "ultra_low"
        } else {
            normalizeAudioLatency(
                prefs.getString(KEY_AUDIO_LATENCY_MODE, if (resolvedPreset == "max_quality") "safe" else "ultra_low")
            )
        }
        val defaultIdrMs = when (resolvedPreset) {
            "max_quality" -> 1200
            "game_mode" -> 0
            else -> 2500
        }
        val loadedIdrMs = if (prefs.contains(KEY_IDR_KEEPALIVE_MS)) {
            normalizeIdrKeepAliveMs(prefs.getInt(KEY_IDR_KEEPALIVE_MS, defaultIdrMs))
        } else {
            defaultIdrMs
        }
        val loadedMaxAudio = if (prefs.contains(KEY_MAX_AUDIO_QUALITY)) {
            prefs.getBoolean(KEY_MAX_AUDIO_QUALITY, loadedAudioCodec == "lpcm" && loadedAudioLatency == "safe")
        } else {
            loadedAudioCodec == "lpcm" && loadedAudioLatency == "safe"
        }

        val rawStatsShowProfile = prefs.getBoolean(KEY_STATS_SHOW_PROFILE, false)
        val rawStatsShowPreset = prefs.getBoolean(KEY_STATS_SHOW_PRESET, false)
        val rawStatsShowCodec = prefs.getBoolean(KEY_STATS_SHOW_CODEC, false)
        val resetLegacyAllStats = needsMigrationV14 && rawStatsShowProfile && rawStatsShowPreset && rawStatsShowCodec

        val loadedCustomRaw = prefs.getString(KEY_CUSTOM_COMMANDS, "").orEmpty()
        val parsedCustomCommands = CustomCommandStore.parse(loadedCustomRaw)

        val loaded = Snapshot(
            deviceName = resolvedDeviceName,
            resPreset = prefs.getString(KEY_RES_PRESET, DEFAULT_RES_PRESET) ?: DEFAULT_RES_PRESET,
            customWidth = prefs.getInt(KEY_CUSTOM_WIDTH, 2000).coerceIn(640, 4096),
            customHeight = prefs.getInt(KEY_CUSTOM_HEIGHT, 1200).coerceIn(480, 2400),
            customResEdited = prefs.getBoolean(KEY_CUSTOM_RES_EDITED, false),
            refreshHzPreset = prefs.getString(KEY_REFRESH_HZ_PRESET, "120") ?: "120",
            customHz = prefs.getInt(KEY_CUSTOM_HZ, 120).coerceIn(24, 144),
            vrrEnabled = if (wasLegacyFlexible) true else prefs.getBoolean(KEY_VRR_ENABLED, !strictMode),
            streamPreset = resolvedPreset,
            startWithInputEnabled = if (prefs.contains(KEY_START_WITH_INPUT_ENABLED)) {
                prefs.getBoolean(KEY_START_WITH_INPUT_ENABLED, resolvedPreset == "game_mode")
            } else {
                resolvedPreset == "game_mode"
            },
            strictSingleOptionMode = strictMode,
            packetLossRecoveryMode = normalizePacketLossRecoveryMode(
                prefs.getString(KEY_PACKET_LOSS_RECOVERY_MODE, "hold_until_idr")
            ),
            preferredDecoder = normalizePreferredDecoder(
                prefs.getString(KEY_PREFERRED_DECODER, "auto")
            ),
            audioCodecPref = loadedAudioCodec,
            p2pBand = normalizeBand(prefs.getString(KEY_P2P_BAND, "auto_5ghz")),
            lowLatencyBaseline = if (resolvedPreset == "custom") {
                upgradedCustomMask == "cbp_only"
            } else {
                legacyLowLat || resolvedPreset == "game_mode" || upgradedCodecProfile == "h264_cbp_fast"
            },
            videoCodecProfile = upgradedCodecProfile,
            framePacingMode = normalizeFramePacing(
                prefs.getString(KEY_FRAME_PACING_MODE, if (resolvedPreset == "max_quality") "smooth_video" else "turbo_game")
            ),
            audioLatencyMode = loadedAudioLatency,
            maxAudioQuality = loadedMaxAudio,
            idrKeepAliveMs = loadedIdrMs,
            customCodecMask = upgradedCustomMask,
            customLevelHex = normalizeCustomLevelHex(prefs.getString(KEY_CUSTOM_LEVEL_HEX, "FF")),
            customMsLatencyMode = if (needsMigrationV5) "low" else normalizeCustomMsLatency(prefs.getString(KEY_CUSTOM_MS_LATENCY, "low")),
            customMaxBitrateMbps = if (needsMigrationV5) 100 else prefs.getInt(KEY_CUSTOM_MAX_BITRATE_MBPS, 100).coerceIn(10, 300),
            customWfdLatencyHex = if (needsMigrationV5) "00" else normalizeCustomWfdLatency(prefs.getString(KEY_CUSTOM_WFD_LATENCY_HEX, "00")),
            customSliceEncoding = if (needsMigrationV5) "0000" else normalizeCustomSliceHex(rawSlice),
            customVfrFpsCtl = if (needsMigrationV5) "00" else normalizeCustomVfrFpsCtl(prefs.getString(KEY_CUSTOM_VFR_FPS_CTL, if (strictMode) "00" else "1F")),
            customFormatChange = if (needsMigrationV5) false else prefs.getBoolean(KEY_CUSTOM_FORMAT_CHANGE, !strictMode),
            customTransportMode = normalizeCustomTransport(prefs.getString(KEY_CUSTOM_TRANSPORT, "udp")),
            rtcpFeedbackMode = if (needsMigrationV6 || !migratedAdaptiveRtcpV3) {
                "adaptive_rtcp"
            } else {
                normalizeRtcpFeedbackMode(prefs.getString(KEY_RTCP_FEEDBACK_MODE, "adaptive_rtcp"))
            },
            renegotiateMode = normalizeRenegotiateMode(prefs.getString(KEY_RENEGOTIATE_MODE, "auto_pause_reconnect")),
            createGroup = prefs.getBoolean(KEY_CREATE_GROUP, false),
            enableMice = if (needsMigrationV16) false else prefs.getBoolean(KEY_ENABLE_MICE, false),
            preferBuiltInMdns = prefs.getBoolean(KEY_PREFER_BUILTIN_MDNS, false),
            connectionAccessControlEnabled = prefs.getBoolean(KEY_CONN_ACCESS_CONTROL, false),
            allowedPeersData = ConnectionAccessStore.serialize(ConnectionAccessStore.parse(prefs.getString(KEY_ALLOWED_PEERS, null))),
            deniedPeersData = ConnectionAccessStore.serialize(ConnectionAccessStore.parse(prefs.getString(KEY_DENIED_PEERS, null))),
            directIp = prefs.getString(KEY_DIRECT_IP, "").orEmpty(),
            inputMode = normalizeInputMode(prefs.getString(KEY_INPUT_MODE, "pen_palm_reject")),
            showPenCursor = if (needsMigrationV8) false else prefs.getBoolean(KEY_SHOW_PEN_CURSOR, false),
            showAndroidMouseCursor = prefs.getBoolean(KEY_SHOW_ANDROID_MOUSE_CURSOR, false),
            autoCaptureMouse = prefs.getBoolean(KEY_AUTO_CAPTURE_MOUSE, true),
            overrideVolumeButtons = prefs.getBoolean(KEY_OVERRIDE_VOLUME_BUTTONS, false),
            showVolumeOsd = prefs.getBoolean(KEY_SHOW_VOLUME_OSD, true),
            screenFitMode = normalizeScreenFitMode(prefs.getString(KEY_SCREEN_FIT_MODE, "fit")),
            portraitEdidEnabled = prefs.getBoolean(KEY_PORTRAIT_EDID_ENABLED, false),
            spenButtonAction = normalizeSpenButtonAction(prefs.getString(KEY_SPEN_BUTTON_ACTION, "right_click")),
            spenPressureCurve = normalizeSpenPressureCurve(prefs.getString(KEY_SPEN_PRESSURE_CURVE, "normal")),
            kbdMouseMode = resolvedKbdMouse,
            controllerMode = normalizeControllerMode(prefs.getString(KEY_CONTROLLER_MODE, "auto")),
            toolbarStyle = normalizeToolbarStyle(prefs.getString(KEY_TOOLBAR_STYLE, "floating")),
            toolbarIdle = normalizeToolbarIdle(prefs.getString(KEY_TOOLBAR_IDLE, "transparent")),
            enableBrightnessTools = prefs.getBoolean(KEY_ENABLE_BRIGHTNESS_TOOLS, false),
            appLanguage = AppStrings.normalizeLanguage(prefs.getString(KEY_APP_LANGUAGE, AppStrings.LANG_SYSTEM)),
            appTheme = UiTheme.normalizeTheme(prefs.getString(KEY_APP_THEME, UiTheme.THEME_SYSTEM)),
            customCommandsData = CustomCommandStore.serialize(parsedCustomCommands),
            shortcutDockLayout = ShortcutDockConfig.parse(
                prefs.getString(KEY_SHORTCUT_DOCK_LAYOUT, null),
                parsedCustomCommands
            ).serialize(),
            statsBarEnabled = prefs.getBoolean(KEY_STATS_BAR_ENABLED, true),
            statsShowFps = prefs.getBoolean(KEY_STATS_SHOW_FPS, true),
            statsShowProfile = if (resetLegacyAllStats) false else rawStatsShowProfile,
            statsShowPreset = if (resetLegacyAllStats) false else rawStatsShowPreset,
            statsShowCodec = if (resetLegacyAllStats) false else rawStatsShowCodec,
            statsShowBitrate = prefs.getBoolean(KEY_STATS_SHOW_BITRATE, false),
            statsShowLoss = prefs.getBoolean(KEY_STATS_SHOW_LOSS, false),
            statsShowInput = prefs.getBoolean(KEY_STATS_SHOW_INPUT, false),
            statsShowBattery = prefs.getBoolean(KEY_STATS_SHOW_BATTERY, true),
            oledBurnInGuard = prefs.getBoolean(KEY_OLED_BURN_IN_GUARD, true),
            persistSoundEnabled = prefs.getBoolean(KEY_PERSIST_SOUND_ENABLED, false),
            savedAudioEnabled = prefs.getBoolean(KEY_SAVED_AUDIO_ENABLED, false),
            rememberLastPc = prefs.getBoolean(KEY_REMEMBER_LAST_PC, true),
            lastPcIp = prefs.getString(KEY_LAST_PC_IP, "").orEmpty(),
            lastPcName = prefs.getString(KEY_LAST_PC_NAME, "").orEmpty(),
            lastPcPort = prefs.getInt(KEY_LAST_PC_PORT, 7236).coerceIn(1, 65535)
        )
        if (needsMigrationV16 || !migratedAdaptiveRtcpV3) {
            save(loaded)
        }
        return loaded
    }

    fun resetToDefaults(): Snapshot {
        prefs.edit().clear().apply()
        val fresh = Snapshot(deviceName = defaultDeviceName)
        save(fresh)
        return fresh
    }

    fun save(snapshot: Snapshot) {
        val normPreset = normalizeStreamPreset(snapshot.streamPreset)
        val normProfile = normalizeVideoCodecProfile(snapshot.videoCodecProfile)
        val cbpFast = if (normPreset == "custom") {
            snapshot.customCodecMask.equals("cbp_only", ignoreCase = true)
        } else {
            snapshot.lowLatencyBaseline || normPreset == "game_mode" || normProfile == "h264_cbp_fast"
        }
        val customCommands = CustomCommandStore.parse(snapshot.customCommandsData)
        val normCustomData = CustomCommandStore.serialize(customCommands)
        prefs.edit()
            .putInt(KEY_SCHEMA_VERSION, CURRENT_SCHEMA_VERSION)
            .putBoolean(KEY_MIGRATED_ADAPTIVE_RTCP_V3, true)
            .putString(KEY_DEVICE_NAME, snapshot.deviceName.ifBlank { defaultDeviceName })
            .putString(KEY_RES_PRESET, snapshot.resPreset)
            .putInt(KEY_CUSTOM_WIDTH, snapshot.customWidth.coerceIn(640, 4096))
            .putInt(KEY_CUSTOM_HEIGHT, snapshot.customHeight.coerceIn(480, 2400))
            .putBoolean(KEY_CUSTOM_RES_EDITED, snapshot.customResEdited)
            .putString(KEY_REFRESH_HZ_PRESET, snapshot.refreshHzPreset)
            .putInt(KEY_CUSTOM_HZ, snapshot.customHz.coerceIn(24, 144))
            .putBoolean(KEY_VRR_ENABLED, snapshot.vrrEnabled)
            .putString(KEY_STREAM_PRESET, normPreset)
            .putBoolean(KEY_START_WITH_INPUT_ENABLED, snapshot.startWithInputEnabled)
            .putBoolean(KEY_STRICT_SINGLE_OPTION, snapshot.strictSingleOptionMode)
            .putString(KEY_PACKET_LOSS_RECOVERY_MODE, normalizePacketLossRecoveryMode(snapshot.packetLossRecoveryMode))
            .putString(KEY_PREFERRED_DECODER, normalizePreferredDecoder(snapshot.preferredDecoder))
            .putString(KEY_AUDIO_CODEC, normalizeAudio(snapshot.audioCodecPref))
            .putString(KEY_P2P_BAND, normalizeBand(snapshot.p2pBand))
            .putBoolean(KEY_LOW_LATENCY_BASELINE, cbpFast)
            .putString(KEY_VIDEO_CODEC_PROFILE, normProfile)
            .putString(KEY_FRAME_PACING_MODE, normalizeFramePacing(snapshot.framePacingMode))
            .putString(KEY_AUDIO_LATENCY_MODE, normalizeAudioLatency(snapshot.audioLatencyMode))
            .putBoolean(KEY_MAX_AUDIO_QUALITY, snapshot.maxAudioQuality)
            .putInt(KEY_IDR_KEEPALIVE_MS, normalizeIdrKeepAliveMs(snapshot.idrKeepAliveMs))
            .putString(KEY_CUSTOM_CODEC_MASK, normalizeCustomCodecMask(snapshot.customCodecMask))
            .putString(KEY_CUSTOM_LEVEL_HEX, normalizeCustomLevelHex(snapshot.customLevelHex))
            .putString(KEY_CUSTOM_MS_LATENCY, normalizeCustomMsLatency(snapshot.customMsLatencyMode))
            .putInt(KEY_CUSTOM_MAX_BITRATE_MBPS, snapshot.customMaxBitrateMbps.coerceIn(10, 300))
            .putString(KEY_CUSTOM_WFD_LATENCY_HEX, normalizeCustomWfdLatency(snapshot.customWfdLatencyHex))
            .putString(KEY_CUSTOM_SLICE_ENC_HEX, normalizeCustomSliceHex(snapshot.customSliceEncoding))
            .putString(KEY_CUSTOM_VFR_FPS_CTL, normalizeCustomVfrFpsCtl(snapshot.customVfrFpsCtl))
            .putBoolean(KEY_CUSTOM_FORMAT_CHANGE, snapshot.customFormatChange)
            .putString(KEY_CUSTOM_TRANSPORT, normalizeCustomTransport(snapshot.customTransportMode))
            .putString(KEY_RTCP_FEEDBACK_MODE, normalizeRtcpFeedbackMode(snapshot.rtcpFeedbackMode))
            .putString(KEY_RENEGOTIATE_MODE, normalizeRenegotiateMode(snapshot.renegotiateMode))
            .putBoolean(KEY_CREATE_GROUP, snapshot.createGroup)
            .putBoolean(KEY_ENABLE_MICE, snapshot.enableMice)
            .putBoolean(KEY_PREFER_BUILTIN_MDNS, snapshot.preferBuiltInMdns)
            .putBoolean(KEY_CONN_ACCESS_CONTROL, snapshot.connectionAccessControlEnabled)
            .putString(KEY_ALLOWED_PEERS, ConnectionAccessStore.serialize(ConnectionAccessStore.parse(snapshot.allowedPeersData)))
            .putString(KEY_DENIED_PEERS, ConnectionAccessStore.serialize(ConnectionAccessStore.parse(snapshot.deniedPeersData)))
            .putString(KEY_DIRECT_IP, snapshot.directIp.trim())
            .putString(KEY_INPUT_MODE, normalizeInputMode(snapshot.inputMode))
            .putBoolean(KEY_SHOW_PEN_CURSOR, snapshot.showPenCursor)
            .putBoolean(KEY_SHOW_ANDROID_MOUSE_CURSOR, snapshot.showAndroidMouseCursor)
            .putBoolean(KEY_AUTO_CAPTURE_MOUSE, snapshot.autoCaptureMouse)
            .putBoolean(KEY_OVERRIDE_VOLUME_BUTTONS, snapshot.overrideVolumeButtons)
            .putBoolean(KEY_SHOW_VOLUME_OSD, snapshot.showVolumeOsd)
            .putString(KEY_SCREEN_FIT_MODE, normalizeScreenFitMode(snapshot.screenFitMode))
            .putBoolean(KEY_PORTRAIT_EDID_ENABLED, snapshot.portraitEdidEnabled)
            .putString(KEY_SPEN_BUTTON_ACTION, normalizeSpenButtonAction(snapshot.spenButtonAction))
            .putString(KEY_SPEN_PRESSURE_CURVE, normalizeSpenPressureCurve(snapshot.spenPressureCurve))
            .putString(KEY_KBD_MOUSE_MODE, normalizeKbdMouseMode(snapshot.kbdMouseMode))
            .putString(KEY_CONTROLLER_MODE, normalizeControllerMode(snapshot.controllerMode))
            .putString(KEY_TOOLBAR_STYLE, normalizeToolbarStyle(snapshot.toolbarStyle))
            .putString(KEY_TOOLBAR_IDLE, normalizeToolbarIdle(snapshot.toolbarIdle))
            .putBoolean(KEY_ENABLE_BRIGHTNESS_TOOLS, snapshot.enableBrightnessTools)
            .putString(KEY_APP_LANGUAGE, AppStrings.normalizeLanguage(snapshot.appLanguage))
            .putString(KEY_APP_THEME, UiTheme.normalizeTheme(snapshot.appTheme))
            .putString(KEY_CUSTOM_COMMANDS, normCustomData)
            .putString(KEY_SHORTCUT_DOCK_LAYOUT, ShortcutDockConfig.parse(snapshot.shortcutDockLayout, customCommands).serialize())
            .putBoolean(KEY_STATS_BAR_ENABLED, snapshot.statsBarEnabled)
            .putBoolean(KEY_STATS_SHOW_FPS, snapshot.statsShowFps)
            .putBoolean(KEY_STATS_SHOW_PROFILE, snapshot.statsShowProfile)
            .putBoolean(KEY_STATS_SHOW_PRESET, snapshot.statsShowPreset)
            .putBoolean(KEY_STATS_SHOW_CODEC, snapshot.statsShowCodec)
            .putBoolean(KEY_STATS_SHOW_BITRATE, snapshot.statsShowBitrate)
            .putBoolean(KEY_STATS_SHOW_LOSS, snapshot.statsShowLoss)
            .putBoolean(KEY_STATS_SHOW_INPUT, snapshot.statsShowInput)
            .putBoolean(KEY_STATS_SHOW_BATTERY, snapshot.statsShowBattery)
            .putBoolean(KEY_OLED_BURN_IN_GUARD, snapshot.oledBurnInGuard)
            .putBoolean(KEY_PERSIST_SOUND_ENABLED, snapshot.persistSoundEnabled)
            .putBoolean(KEY_SAVED_AUDIO_ENABLED, snapshot.savedAudioEnabled)
            .putBoolean(KEY_REMEMBER_LAST_PC, snapshot.rememberLastPc)
            .putString(KEY_LAST_PC_IP, snapshot.lastPcIp.trim())
            .putString(KEY_LAST_PC_NAME, snapshot.lastPcName.trim())
            .putInt(KEY_LAST_PC_PORT, snapshot.lastPcPort.coerceIn(1, 65535))
            .apply()
    }

    var floatingToolbarX: Float
        get() = prefs.getFloat(KEY_FLOAT_X, 1f).coerceIn(0f, 1f)
        set(value) { prefs.edit().putFloat(KEY_FLOAT_X, value.coerceIn(0f, 1f)).apply() }

    var floatingToolbarY: Float
        get() = prefs.getFloat(KEY_FLOAT_Y, 0.12f).coerceIn(0f, 1f)
        set(value) { prefs.edit().putFloat(KEY_FLOAT_Y, value.coerceIn(0f, 1f)).apply() }

    var edgeToolbarOnRight: Boolean
        get() = prefs.getBoolean(KEY_EDGE_RIGHT, true)
        set(value) { prefs.edit().putBoolean(KEY_EDGE_RIGHT, value).apply() }

    var edgeToolbarY: Float
        get() = prefs.getFloat(KEY_EDGE_Y, 0.4f).coerceIn(0f, 1f)
        set(value) { prefs.edit().putFloat(KEY_EDGE_Y, value.coerceIn(0f, 1f)).apply() }

    var statsBarX: Float
        get() = prefs.getFloat(KEY_STATS_X, 0f).coerceIn(0f, 1f)
        set(value) { prefs.edit().putFloat(KEY_STATS_X, value.coerceIn(0f, 1f)).apply() }

    var statsBarY: Float
        get() = prefs.getFloat(KEY_STATS_Y, 0f).coerceIn(0f, 1f)
        set(value) { prefs.edit().putFloat(KEY_STATS_Y, value.coerceIn(0f, 1f)).apply() }

    var initialPermissionPrompted: Boolean
        get() = prefs.getBoolean(KEY_INITIAL_PERM_PROMPTED, false)
        set(value) {
            prefs.edit().putBoolean(KEY_INITIAL_PERM_PROMPTED, value).apply()
        }

    companion object {
        private const val PREFS_FILE = "miracast_native_prefs"
        private const val CURRENT_SCHEMA_VERSION = 16
        const val DEFAULT_DEVICE_NAME = "Miracast-Tablet"
        private const val DEFAULT_RES_PRESET = "auto"

        private const val KEY_SCHEMA_VERSION = "prefs_schema_version"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_RES_PRESET = "res_preset"
        private const val KEY_CUSTOM_WIDTH = "custom_width"
        private const val KEY_CUSTOM_HEIGHT = "custom_height"
        private const val KEY_CUSTOM_RES_EDITED = "custom_res_edited"
        private const val KEY_REFRESH_HZ_PRESET = "refresh_hz_preset"
        private const val KEY_CUSTOM_HZ = "custom_hz"
        private const val KEY_VRR_ENABLED = "vrr_enabled"
        private const val KEY_STREAM_PRESET = "stream_preset"
        private const val KEY_START_WITH_INPUT_ENABLED = "start_with_input_enabled"
        private const val KEY_STRICT_SINGLE_OPTION = "strict_single_option_mode"
        private const val KEY_PACKET_LOSS_RECOVERY_MODE = "packet_loss_recovery_mode"
        private const val KEY_PREFERRED_DECODER = "preferred_decoder"
        private const val KEY_AUDIO_CODEC = "audio_codec_pref"
        private const val KEY_P2P_BAND = "p2p_band"
        private const val KEY_LOW_LATENCY_BASELINE = "low_latency_baseline"
        private const val KEY_VIDEO_CODEC_PROFILE = "video_codec_profile"
        private const val KEY_FRAME_PACING_MODE = "frame_pacing_mode"
        private const val KEY_AUDIO_LATENCY_MODE = "audio_latency_mode"
        private const val KEY_MAX_AUDIO_QUALITY = "max_audio_quality"
        private const val KEY_IDR_KEEPALIVE_MS = "idr_keepalive_ms"
        private const val KEY_CUSTOM_CODEC_MASK = "custom_codec_mask"
        private const val KEY_CUSTOM_LEVEL_HEX = "custom_level_hex"
        private const val KEY_CUSTOM_MS_LATENCY = "custom_ms_latency"
        private const val KEY_CUSTOM_MAX_BITRATE_MBPS = "custom_max_bitrate_mbps"
        private const val KEY_CUSTOM_WFD_LATENCY_HEX = "custom_wfd_latency_hex"
        private const val KEY_CUSTOM_SLICE_ENC_HEX = "custom_slice_enc_hex"
        private const val KEY_CUSTOM_VFR_FPS_CTL = "custom_vfr_fps_ctl"
        private const val KEY_CUSTOM_FORMAT_CHANGE = "custom_format_change"
        private const val KEY_CUSTOM_TRANSPORT = "custom_transport"
        private const val KEY_RTCP_FEEDBACK_MODE = "rtcp_feedback_mode"
        private const val KEY_MIGRATED_ADAPTIVE_RTCP_V3 = "migrated_adaptive_rtcp_v3"
        private const val KEY_RENEGOTIATE_MODE = "renegotiate_mode"
        private const val KEY_CREATE_GROUP = "create_group"
        private const val KEY_ENABLE_MICE = "enable_mice"
        private const val KEY_PREFER_BUILTIN_MDNS = "prefer_builtin_mdns"
        private const val KEY_CONN_ACCESS_CONTROL = "connection_access_control"
        private const val KEY_ALLOWED_PEERS = "allowed_peers_data"
        private const val KEY_DENIED_PEERS = "denied_peers_data"
        private const val KEY_DIRECT_IP = "direct_ip"
        private const val KEY_INPUT_MODE = "input_mode"
        private const val KEY_SHOW_PEN_CURSOR = "show_pen_cursor"
        private const val KEY_SHOW_ANDROID_MOUSE_CURSOR = "show_android_mouse_cursor"
        private const val KEY_AUTO_CAPTURE_MOUSE = "auto_capture_mouse"
        private const val KEY_OVERRIDE_VOLUME_BUTTONS = "override_volume_buttons"
        private const val KEY_SHOW_VOLUME_OSD = "show_volume_osd"
        private const val KEY_SCREEN_FIT_MODE = "screen_fit_mode"
        private const val KEY_PORTRAIT_EDID_ENABLED = "portrait_edid_enabled"
        private const val KEY_SPEN_BUTTON_ACTION = "spen_button_action"
        private const val KEY_SPEN_PRESSURE_CURVE = "spen_pressure_curve"
        private const val KEY_KBD_MOUSE_MODE = "kbd_mouse_mode"
        private const val KEY_CONTROLLER_MODE = "controller_mode"
        private const val KEY_TOOLBAR_STYLE = "toolbar_style"
        private const val KEY_TOOLBAR_IDLE = "toolbar_idle"
        private const val KEY_ENABLE_BRIGHTNESS_TOOLS = "enable_brightness_tools"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_APP_THEME = "app_theme"
        private const val KEY_CUSTOM_COMMANDS = "custom_commands"
        private const val KEY_SHORTCUT_DOCK_LAYOUT = "shortcut_dock_layout"
        private const val KEY_STATS_BAR_ENABLED = "stats_bar_enabled"
        private const val KEY_STATS_SHOW_FPS = "stats_show_fps"
        private const val KEY_STATS_SHOW_PROFILE = "stats_show_profile"
        private const val KEY_STATS_SHOW_PRESET = "stats_show_preset"
        private const val KEY_STATS_SHOW_CODEC = "stats_show_codec"
        private const val KEY_STATS_SHOW_BITRATE = "stats_show_bitrate"
        private const val KEY_STATS_SHOW_LOSS = "stats_show_loss"
        private const val KEY_STATS_SHOW_INPUT = "stats_show_input"
        private const val KEY_STATS_SHOW_BATTERY = "stats_show_battery"
        private const val KEY_OLED_BURN_IN_GUARD = "oled_burn_in_guard"
        private const val KEY_PERSIST_SOUND_ENABLED = "persist_sound_enabled"
        private const val KEY_SAVED_AUDIO_ENABLED = "saved_audio_enabled"
        private const val KEY_REMEMBER_LAST_PC = "remember_last_pc"
        private const val KEY_LAST_PC_IP = "last_pc_ip"
        private const val KEY_LAST_PC_NAME = "last_pc_name"
        private const val KEY_LAST_PC_PORT = "last_pc_port"
        private const val KEY_FLOAT_X = "float_toolbar_x"
        private const val KEY_FLOAT_Y = "float_toolbar_y"
        private const val KEY_EDGE_RIGHT = "edge_toolbar_right"
        private const val KEY_EDGE_Y = "edge_toolbar_y"
        private const val KEY_STATS_X = "stats_bar_x"
        private const val KEY_STATS_Y = "stats_bar_y"
        private const val KEY_INITIAL_PERM_PROMPTED = "initial_perm_prompted"

        fun formatMiracastAspectLabel(width: Int, height: Int): String =
            if (width * 100 >= height * 169) "16:9" else "16:10"

        fun computeNearestMiracastResolution(physicalW: Int, physicalH: Int): Pair<Int, Int> {
            val sw = maxOf(physicalW, physicalH).takeIf { it >= 640 } ?: 1920
            val sh = minOf(physicalW, physicalH).takeIf { it >= 480 } ?: 1080
            val aspect = sw.toDouble() / sh.toDouble()
            val candidates = if (aspect >= 1.6889) {
                listOf(1280 to 720, 1600 to 900, 1920 to 1080, 2560 to 1440, 3840 to 2160)
            } else {
                listOf(1280 to 800, 1440 to 900, 1680 to 1050, 1920 to 1200, 2560 to 1600)
            }
            val physArea = sw.toDouble() * sh.toDouble()
            return candidates.minBy { (cw, ch) ->
                abs(ln(ch.toDouble() / sh.toDouble())) +
                    0.5 * abs(ln((cw.toDouble() * ch.toDouble()) / physArea))
            }
        }

        fun computeNativeRounded(physicalW: Int, physicalH: Int): Pair<Int, Int> {
            val sw = maxOf(physicalW, physicalH).takeIf { it >= 640 } ?: 1920
            val sh = minOf(physicalW, physicalH).takeIf { it >= 480 } ?: 1200
            if (sw in 640..4096 && sh in 480..2400 && (sw % 8 == 0) && (sh % 8 == 0)) {
                return sw to sh
            }
            val w = sw.coerceIn(1280, 2560).let { (it + 7) and 7.inv() }
            val rawH = (w * sh) / maxOf(1, sw)
            val h = ((rawH + 7) and 7.inv()).coerceIn(720, 1600)
            return w to h
        }

        fun resolveDefaultDeviceName(context: Context?): String {
            if (context != null) {
                val cr = context.contentResolver
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                    val globalName = runCatching {
                        Settings.Global.getString(cr, Settings.Global.DEVICE_NAME)
                    }.getOrNull()
                    val clean = sanitizeDeviceName(globalName)
                    if (clean.isNotEmpty()) return clean
                }
                val btName = runCatching {
                    Settings.Secure.getString(cr, "bluetooth_name")
                }.getOrNull()
                val cleanBt = sanitizeDeviceName(btName)
                if (cleanBt.isNotEmpty()) return cleanBt

                val modelClean = sanitizeDeviceName(Build.MODEL)
                if (modelClean.isNotEmpty()) return modelClean
            }
            return DEFAULT_DEVICE_NAME
        }

        fun sanitizeDeviceName(raw: String?): String {
            if (raw.isNullOrBlank()) return ""
            val normalized = raw
                .replace(Regex("[\\p{Cntrl}\\r\\n\\t]+"), " ")
                .trim()
                .replace(Regex("\\s+"), " ")
            if (normalized.isEmpty()) return ""
            val sb = StringBuilder(minOf(normalized.length, 32))
            var utf8Bytes = 0
            for (ch in normalized) {
                val charBytes = when {
                    ch.code <= 0x7F -> 1
                    ch.code <= 0x7FF -> 2
                    else -> 3
                }
                if (utf8Bytes + charBytes > 32) break
                sb.append(ch)
                utf8Bytes += charBytes
            }
            return sb.toString().trim()
        }

        private fun normalizeStreamPreset(v: String?): String = when (v?.lowercase(Locale.US)) {
            "max_quality", "mid_balanced", "game_mode", "custom" -> v.lowercase(Locale.US)
            "flexible_quality" -> "max_quality"
            else -> "mid_balanced"
        }

        private fun normalizeIdrKeepAliveMs(v: Int): Int = when (v) {
            0, 1200, 2500, 5000 -> v
            else -> when {
                v <= 0 -> 0
                v <= 1800 -> 1200
                v <= 3700 -> 2500
                else -> 5000
            }
        }

        private fun normalizePacketLossRecoveryMode(v: String?): String = when (v?.lowercase(Locale.US)) {
            "drop_corrupted_frame", "hold_until_idr", "slice_concealment" -> v.lowercase(Locale.US)
            else -> "hold_until_idr"
        }

        private fun normalizePreferredDecoder(v: String?): String {
            val clean = v?.trim().orEmpty()
            if (clean.isEmpty()) return "auto"
            return when (clean.lowercase(Locale.US)) {
                "auto", "hw_qcom", "sw_c2", "sw_omx" -> clean.lowercase(Locale.US)
                else -> clean
            }
        }

        private fun normalizeAudio(v: String?): String = when (v?.lowercase(Locale.US)) {
            "lpcm", "aac" -> v.lowercase(Locale.US)
            else -> "auto"
        }

        private fun normalizeBand(v: String?): String = when (v?.lowercase(Locale.US)) {
            "5ghz_ch36", "24ghz_ch6" -> v.lowercase(Locale.US)
            else -> "auto_5ghz"
        }

        private fun normalizeVideoCodecProfile(v: String?): String = when (v?.lowercase(Locale.US)) {
            "auto_high", "h264_cbp_fast", "h264_high_50m", "h264_high_100m", "hevc_wfd2", "custom" ->
                v.lowercase(Locale.US)
            else -> "auto_high"
        }

        private fun normalizeFramePacing(v: String?): String = when (v?.lowercase(Locale.US)) {
            "turbo_game", "balanced", "smooth_video" -> v.lowercase(Locale.US)
            else -> "smooth_video"
        }

        private fun normalizeAudioLatency(v: String?): String = when (v?.lowercase(Locale.US)) {
            "ultra_low", "safe" -> v.lowercase(Locale.US)
            else -> "ultra_low"
        }

        private fun normalizeCustomCodecMask(v: String?): String = when (v?.lowercase(Locale.US)) {
            "chp_cbp", "cbp_only", "chp_only", "hevc_chp_cbp", "hevc_only", "chp_cbp_hevc" ->
                v.lowercase(Locale.US)
            else -> "chp_cbp"
        }

        private fun normalizeCustomLevelHex(v: String?): String = when (v?.uppercase(Locale.US)) {
            "FF", "7F", "3F", "1F", "10", "08", "04" -> v.uppercase(Locale.US)
            else -> "FF"
        }

        private fun normalizeCustomMsLatency(v: String?): String = when (v?.lowercase(Locale.US)) {
            "low", "normal", "high", "off" -> v.lowercase(Locale.US)
            else -> "normal"
        }

        private fun normalizeCustomWfdLatency(v: String?): String = when (v?.uppercase(Locale.US)) {
            "00", "02", "04", "0A" -> v.uppercase(Locale.US)
            else -> "02"
        }

        private fun normalizeCustomSliceHex(v: String?): String = when (v?.uppercase(Locale.US)) {
            "001F", "0001", "0000" -> v.uppercase(Locale.US)
            else -> "0000"
        }

        private fun normalizeCustomVfrFpsCtl(v: String?): String = when (v?.uppercase(Locale.US)) {
            "1F", "01", "00" -> v.uppercase(Locale.US)
            else -> "1F"
        }

        private fun normalizeCustomTransport(v: String?): String = when (v?.lowercase(Locale.US)) {
            "udp", "tcp" -> v.lowercase(Locale.US)
            else -> "udp"
        }

        private fun normalizeRtcpFeedbackMode(v: String?): String = when (v?.lowercase(Locale.US)) {
            "adaptive_rtcp", "supported" -> "adaptive_rtcp"
            else -> "bypass_none"
        }

        private fun normalizeRenegotiateMode(v: String?): String = when (v?.lowercase(Locale.US)) {
            "auto_pause_reconnect", "live_set_param_only" -> v.lowercase(Locale.US)
            else -> "auto_pause_reconnect"
        }

        private fun normalizeKbdMouseMode(v: String?): String = when (v?.lowercase(Locale.US)) {
            "hybrid_generic_hidc", "composite_mouse_hid", "composite_mouse_all_hid", "composite_mouse_wda_hid", "auto_boot_hidc", "stylus_mouse_hidc", "hidc_extended", "composite_remote_hid", "generic_uibc" ->
                v.lowercase(Locale.US)
            else -> "composite_mouse_all_hid"
        }

        private fun normalizeControllerMode(v: String?): String = when (v?.lowercase(Locale.US)) {
            "auto", "hidc_gamepad", "emulate_kb_mouse", "off" -> v.lowercase(Locale.US)
            else -> "auto"
        }

        private fun normalizeToolbarStyle(v: String?): String = if (v == "edge") "edge" else "floating"

        private fun normalizeToolbarIdle(v: String?): String = if (v == "hidden") "hidden" else "transparent"

        private fun normalizeInputMode(v: String?): String = when (v) {
            "pen_palm_reject", "pen_and_touch", "pen_only", "trackpad" -> v
            else -> "pen_palm_reject"
        }

        private fun normalizeScreenFitMode(v: String?): String = when (v?.lowercase(Locale.US)) {
            "fit", "fill", "stretch" -> v.lowercase(Locale.US)
            else -> "fit"
        }

        private fun normalizeSpenButtonAction(v: String?): String {
            val trimmed = v?.trim().orEmpty()
            if (CustomCommandStore.isCustomId(trimmed)) return trimmed
            return when (trimmed.lowercase(Locale.US)) {
                "right_click", "eraser", "middle_click", "undo" -> trimmed.lowercase(Locale.US)
                else -> "right_click"
            }
        }

        private fun normalizeSpenPressureCurve(v: String?): String =
            PenPressureCurve.parse(v).serialize()
    }
}

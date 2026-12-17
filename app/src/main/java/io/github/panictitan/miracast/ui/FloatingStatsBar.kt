package io.github.panictitan.miracast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.LinearLayout
import android.widget.TextView
import io.github.panictitan.miracast.prefs.SinkPreferences
import kotlin.math.hypot
import kotlin.math.max

/**
 * Small translucent floating pill with live stream stats: connection state / stream FPS (+ decoder)
 * and the tablet's battery level. Drag it anywhere; it is clamped to the visible screen area and its
 * position is remembered as a fraction of the screen (so it survives rotation).
 *
 * The host adds it to a full-screen FrameLayout with WRAP_CONTENT size and TOP|START gravity.
 */
class FloatingStatsBar(
    context: Context,
    private val store: SinkPreferences
) : LinearLayout(context) {

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val dot = View(context)
    private val statusText = TextView(context)
    private val codecText = TextView(context)
    private val inputBadge = TextView(context)
    private val sep = View(context)
    private val batteryIcon = BatteryIconView(context)
    private val batteryText = TextView(context)

    private var posX = store.statsBarX
    private var posY = store.statsBarY
    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0
    private var burnInShiftX = 0f
    private var burnInShiftY = 0f

    private var showFpsOpt = true
    private var showProfileOpt = false
    private var showPresetOpt = false
    private var showCodecOpt = false
    private var showBitrateOpt = false
    private var showLossOpt = false
    private var showInputOpt = false
    private var showBatteryOpt = true
    private var lastState = "IDLE"
    private var lastFps = 0
    private var lastCodec = ""
    private var lastProfile = "H.264 High"
    private var lastPreset = "mid_balanced"
    private var lastBitrateMbps = 0.0
    private var lastPacketLossPercent = 0.0
    private var lastUibcInputAllowed = false

    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startTx = 0f
    private var startTy = 0f

    private val parentLayoutListener = OnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
        if ((r - l) != (orr - ol) || (b - t) != (ob - ot)) applyPosition()
    }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = roundRect(UiTheme.statsBg, dpPx(999).toFloat(), UiTheme.statsStroke, dpPx(1))
        elevation = dpPx(3).toFloat()
        setPadding(dpPx(10), dpPx(5), dpPx(12), dpPx(5))
        isFocusable = false
        contentDescription = AppStrings.tr("Stream stats", "Status da transmissão")

        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (UiTheme.isLight) Color.parseColor("#64748B") else Color.parseColor("#7C808A"))
        }
        addView(dot, LayoutParams(dpPx(8), dpPx(8)).apply { marginEnd = dpPx(6) })

        styleText(statusText, UiTheme.onSurface, bold = true)
        statusText.text = AppStrings.tr("Idle", "Inativo")
        addView(statusText)

        styleText(codecText, UiTheme.onSurfaceMuted, bold = false)
        codecText.visibility = GONE
        addView(codecText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpPx(5)
        })

        inputBadge.apply {
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            setPadding(dpPx(6), dpPx(2), dpPx(6), dpPx(2))
            visibility = GONE
        }
        addView(inputBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpPx(6)
        })

        sep.setBackgroundColor(if (UiTheme.isLight) Color.argb(48, 15, 23, 42) else Color.argb(70, 255, 255, 255))
        addView(sep, LayoutParams(dpPx(1), dpPx(14)).apply {
            marginStart = dpPx(9)
            marginEnd = dpPx(9)
        })

        addView(batteryIcon, LayoutParams(dpPx(22), dpPx(12)).apply { marginEnd = dpPx(5) })

        styleText(batteryText, UiTheme.onSurface, bold = true)
        batteryText.text = "--%"
        addView(batteryText)
    }

    private fun styleText(t: TextView, color: Int, bold: Boolean) {
        t.setTextColor(color)
        t.textSize = 12f
        t.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        t.maxLines = 1
        t.ellipsize = TextUtils.TruncateAt.END
        t.fontFeatureSettings = "tnum"
    }

    // ---------------------------------------------------------------- data

    fun setDisplayOptions(
        showFps: Boolean,
        showCodec: Boolean,
        showBattery: Boolean,
        showProfile: Boolean = showProfileOpt,
        showPreset: Boolean = showPresetOpt,
        showBitrate: Boolean = showBitrateOpt,
        showLoss: Boolean = showLossOpt,
        showInput: Boolean = showInputOpt
    ) {
        if (showFpsOpt == showFps &&
            showProfileOpt == showProfile &&
            showPresetOpt == showPreset &&
            showCodecOpt == showCodec &&
            showBitrateOpt == showBitrate &&
            showLossOpt == showLoss &&
            showInputOpt == showInput &&
            showBatteryOpt == showBattery
        ) return
        showFpsOpt = showFps
        showProfileOpt = showProfile
        showPresetOpt = showPreset
        showCodecOpt = showCodec
        showBitrateOpt = showBitrate
        showLossOpt = showLoss
        showInputOpt = showInput
        showBatteryOpt = showBattery
        setStream(
            lastState,
            lastFps,
            lastCodec,
            lastProfile,
            lastPreset,
            lastBitrateMbps,
            lastPacketLossPercent,
            lastUibcInputAllowed
        )
    }

    fun applyBurnInShift(dxPx: Float, dyPx: Float) {
        burnInShiftX = dxPx
        burnInShiftY = dyPx
        if (!dragging) {
            applyPosition()
        }
    }

    private fun shortenDecoderName(raw: String): String {
        val c = raw.trim().substringBefore(' ')
        if (c.isEmpty()) return ""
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
            .take(16)
    }

    private fun shortenPresetName(raw: String): String = when (raw.trim().lowercase()) {
        "max_quality", "max qual", "max" -> "Max"
        "mid_balanced", "mid" -> "Mid"
        "game_mode", "game" -> "Game"
        "custom" -> "Custom"
        else -> raw.trim().take(8)
    }

    /** [state] is the raw session state (IDLE / ADVERTISING / CONNECTING / STREAMING). */
    fun setStream(
        state: String,
        fps: Int,
        codec: String,
        profile: String = lastProfile,
        preset: String = lastPreset,
        bitrateMbps: Double = lastBitrateMbps,
        packetLossPercent: Double = lastPacketLossPercent,
        uibcInputAllowed: Boolean = lastUibcInputAllowed
    ) {
        lastState = state
        lastFps = fps
        lastCodec = codec
        lastBitrateMbps = bitrateMbps
        lastPacketLossPercent = packetLossPercent
        lastUibcInputAllowed = uibcInputAllowed
        if (profile.isNotBlank()) lastProfile = profile
        if (preset.isNotBlank()) lastPreset = preset
        val streaming = state == "STREAMING"
        val dotColor = if (UiTheme.isLight) {
            when (state) {
                "STREAMING" -> Color.parseColor("#16A34A")
                "CONNECTING" -> Color.parseColor("#2563EB")
                "ADVERTISING" -> Color.parseColor("#D97706")
                else -> Color.parseColor("#64748B")
            }
        } else {
            when (state) {
                "STREAMING" -> Color.parseColor("#81C995")
                "CONNECTING" -> Color.parseColor("#8AB4F8")
                "ADVERTISING" -> Color.parseColor("#FDD663")
                else -> Color.parseColor("#7C808A")
            }
        }
        (dot.background as? GradientDrawable)?.setColor(dotColor)

        val metaParts = ArrayList<String>(5)
        if (showProfileOpt && lastProfile.isNotBlank()) {
            metaParts.add(lastProfile.trim())
        }
        if (showPresetOpt && lastPreset.isNotBlank()) {
            val shortPreset = shortenPresetName(lastPreset)
            if (shortPreset.isNotEmpty()) metaParts.add(shortPreset)
        }
        if (showCodecOpt) {
            val shortCodec = shortenDecoderName(codec)
            if (shortCodec.isNotEmpty()) metaParts.add(shortCodec)
        }
        if (showBitrateOpt && streaming && lastBitrateMbps > 0.05) {
            metaParts.add(String.format(java.util.Locale.US, "%.1fM", lastBitrateMbps))
        }
        if (showLossOpt && streaming) {
            val lossText = if (lastPacketLossPercent < 0.05) {
                "L:0%"
            } else {
                String.format(java.util.Locale.US, "L:%.1f%%", lastPacketLossPercent)
            }
            metaParts.add(lossText)
        }
        val metaSummary = metaParts.joinToString(" · ")

        if (streaming) {
            if (showFpsOpt) {
                statusText.visibility = VISIBLE
                statusText.text = if (fps > 0) "$fps fps" else AppStrings.tr("Streaming", "Transmitindo")
            } else if (metaSummary.isEmpty() && !showInputOpt) {
                statusText.visibility = VISIBLE
                statusText.text = AppStrings.tr("Live", "Ao vivo")
            } else {
                statusText.visibility = GONE
            }

            if (metaSummary.isNotEmpty()) {
                codecText.text = if (statusText.visibility == VISIBLE) "· $metaSummary" else metaSummary
                codecText.visibility = VISIBLE
            } else {
                codecText.visibility = GONE
            }

            if (showInputOpt) {
                inputBadge.text = if (uibcInputAllowed) {
                    AppStrings.tr("IN:ON", "ENT:ON")
                } else {
                    AppStrings.tr("IN:OFF", "ENT:OFF")
                }
                inputBadge.setTextColor(
                    if (uibcInputAllowed) UiTheme.good else UiTheme.warn
                )
                inputBadge.background = GradientDrawable().apply {
                    cornerRadius = dpPx(999).toFloat()
                    setColor(
                        if (uibcInputAllowed) UiTheme.goodContainer else UiTheme.warnContainer
                    )
                }
                inputBadge.visibility = VISIBLE
            } else {
                inputBadge.visibility = GONE
            }
        } else {
            statusText.visibility = VISIBLE
            statusText.text = when (state) {
                "CONNECTING" -> AppStrings.tr("Connecting", "Conectando")
                "ADVERTISING" -> AppStrings.tr("Waiting", "Aguardando")
                else -> AppStrings.tr("Idle", "Inativo")
            }
            codecText.visibility = GONE
            inputBadge.visibility = GONE
        }

        val hasLeftContent = statusText.visibility == VISIBLE ||
            codecText.visibility == VISIBLE ||
            inputBadge.visibility == VISIBLE
        sep.visibility = if (showBatteryOpt && hasLeftContent) VISIBLE else GONE
        batteryIcon.visibility = if (showBatteryOpt) VISIBLE else GONE
        batteryText.visibility = if (showBatteryOpt) VISIBLE else GONE
    }

    fun setBattery(percent: Int, charging: Boolean) {
        val p = percent.coerceIn(0, 100)
        batteryIcon.setLevel(p, charging)
        batteryText.text = "$p%"
    }

    fun setInsets(left: Int, top: Int, right: Int, bottom: Int) {
        if (insetL == left && insetT == top && insetR == right && insetB == bottom) return
        insetL = left
        insetT = top
        insetR = right
        insetB = bottom
        applyPosition()
    }

    fun resetPosition() {
        posX = 0f
        posY = 0f
        burnInShiftX = 0f
        burnInShiftY = 0f
        store.statsBarX = posX
        store.statsBarY = posY
        applyPosition()
    }

    // ---------------------------------------------------------------- positioning

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        (parent as? View)?.addOnLayoutChangeListener(parentLayoutListener)
    }

    override fun onDetachedFromWindow() {
        (parent as? View)?.removeOnLayoutChangeListener(parentLayoutListener)
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyPosition()
    }

    private fun bounds(): IntArray? {
        val p = parent as? View ?: return null
        if (p.width <= 0 || p.height <= 0 || width <= 0 || height <= 0) return null
        val m = dpPx(6)
        val loX = insetL + m
        val loY = insetT + m
        val hiX = max(loX, p.width - insetR - m - width)
        val hiY = max(loY, p.height - insetB - m - height)
        return intArrayOf(loX, loY, hiX, hiY)
    }

    private fun applyPosition() {
        val b = bounds() ?: return
        val baseX = b[0] + posX * (b[2] - b[0])
        val baseY = b[1] + posY * (b[3] - b[1])
        translationX = (baseX + burnInShiftX).coerceIn(b[0].toFloat(), b[2].toFloat())
        translationY = (baseY + burnInShiftY).coerceIn(b[1].toFloat(), b[3].toFloat())
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = ev.rawX
                downRawY = ev.rawY
                startTx = translationX
                startTy = translationY
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                animate().cancel()
                animate().alpha(1f).setDuration(80L).start()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = ev.rawX - downRawX
                val dy = ev.rawY - downRawY
                if (!dragging && hypot(dx, dy) > touchSlop) dragging = true
                if (dragging) {
                    val b = bounds() ?: return true
                    val nx = (startTx + dx).coerceIn(b[0].toFloat(), b[2].toFloat())
                    val ny = (startTy + dy).coerceIn(b[1].toFloat(), b[3].toFloat())
                    posX = if (b[2] > b[0]) (nx - b[0]) / (b[2] - b[0]) else 0f
                    posY = if (b[3] > b[1]) (ny - b[1]) / (b[3] - b[1]) else 0f
                    translationX = nx
                    translationY = ny
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    store.statsBarX = posX
                    store.statsBarY = posY
                }
                dragging = false
                animate().cancel()
                animate().alpha(1f).setDuration(80L).start()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    // ---------------------------------------------------------------- battery glyph

    private class BatteryIconView(context: Context) : View(context) {
        private var level = 100
        private var charging = false
        private val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.dpPxF(1.4f)
        }
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val bolt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = if (UiTheme.isLight) Color.WHITE else Color.parseColor("#101114")
        }
        private val rect = RectF()
        private val path = Path()

        fun setLevel(percent: Int, isCharging: Boolean) {
            if (level != percent || charging != isCharging) {
                level = percent
                charging = isCharging
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val color = when {
                charging -> UiTheme.good
                level <= 15 -> UiTheme.danger
                else -> UiTheme.onSurface
            }
            outline.color = color
            fill.color = color
            val nub = context.dpPxF(2f)
            val sw = outline.strokeWidth
            val bodyW = width - nub
            // Body outline
            rect.set(sw / 2f, sw / 2f, bodyW - sw / 2f, height - sw / 2f)
            canvas.drawRoundRect(rect, context.dpPxF(2.5f), context.dpPxF(2.5f), outline)
            // Nub
            rect.set(bodyW, height * 0.3f, width.toFloat(), height * 0.7f)
            canvas.drawRoundRect(rect, context.dpPxF(1f), context.dpPxF(1f), fill)
            // Level
            val pad = sw + context.dpPxF(1f)
            val innerW = (bodyW - pad * 2f).coerceAtLeast(0f)
            rect.set(pad, pad, pad + innerW * (level / 100f), height - pad)
            if (rect.width() > 0f) canvas.drawRoundRect(rect, context.dpPxF(1f), context.dpPxF(1f), fill)
            // Charging bolt
            if (charging) {
                val cx = bodyW / 2f
                val cy = height / 2f
                val s = height / 12f
                path.reset()
                path.moveTo(cx + 1f * s, cy - 4f * s)
                path.lineTo(cx - 2.5f * s, cy + 0.5f * s)
                path.lineTo(cx - 0.2f * s, cy + 0.5f * s)
                path.lineTo(cx - 1f * s, cy + 4f * s)
                path.lineTo(cx + 2.5f * s, cy - 0.5f * s)
                path.lineTo(cx + 0.2f * s, cy - 0.5f * s)
                path.close()
                canvas.drawPath(path, bolt)
            }
        }
    }
}

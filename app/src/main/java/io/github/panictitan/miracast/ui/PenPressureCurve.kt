package io.github.panictitan.miracast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

data class CurvePoint(val x: Float, val y: Float)

/**
 * 5-point monotone cubic Hermite pressure response curve (Game-engine / tablet curve style)
 * with built-in Soft, Normal, and Firm presets and fast O(1) LUT generation for 125 Hz S-Pen drawing.
 */
data class PenPressureCurve(
    val presetId: String,
    val points: List<CurvePoint>
) {
    private val normalizedPoints: List<CurvePoint> = normalizePoints(points)
    private val tangents: FloatArray = computeMonotoneTangents(normalizedPoints)

    fun evaluate(input01: Float): Float {
        val x = input01.coerceIn(0f, 1f)
        val pts = normalizedPoints
        if (x <= pts.first().x) return pts.first().y.coerceIn(0f, 1f)
        if (x >= pts.last().x) return pts.last().y.coerceIn(0f, 1f)

        var seg = 0
        for (i in 0 until pts.size - 1) {
            if (x <= pts[i + 1].x) {
                seg = i
                break
            }
        }
        val p0 = pts[seg]
        val p1 = pts[seg + 1]
        val h = (p1.x - p0.x).coerceAtLeast(1e-5f)
        val t = ((x - p0.x) / h).coerceIn(0f, 1f)
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        val y = h00 * p0.y + h10 * h * tangents[seg] + h01 * p1.y + h11 * h * tangents[seg + 1]
        return y.coerceIn(0f, 1f)
    }

    fun buildLut(size: Int = 256): FloatArray {
        val count = size.coerceAtLeast(16)
        val denom = (count - 1).toFloat()
        return FloatArray(count) { i -> evaluate(i / denom) }
    }

    fun serialize(): String {
        return when (presetId) {
            PRESET_ID_SOFT, PRESET_ID_NORMAL, PRESET_ID_FIRM -> presetId
            else -> buildString {
                append("custom:")
                normalizedPoints.forEachIndexed { idx, p ->
                    if (idx > 0) append(';')
                    append(String.format(Locale.US, "%.2f,%.2f", p.x, p.y))
                }
            }
        }
    }

    companion object {
        const val PRESET_ID_SOFT = "soft"
        const val PRESET_ID_NORMAL = "normal"
        const val PRESET_ID_FIRM = "firm"
        const val PRESET_ID_CUSTOM = "custom"
        const val MIN_X_GAP = 0.06f

        val PRESET_SOFT = PenPressureCurve(
            presetId = PRESET_ID_SOFT,
            points = listOf(
                CurvePoint(0.00f, 0.00f),
                CurvePoint(0.25f, 0.41f),
                CurvePoint(0.50f, 0.64f),
                CurvePoint(0.75f, 0.83f),
                CurvePoint(1.00f, 1.00f)
            )
        )

        val PRESET_NORMAL = PenPressureCurve(
            presetId = PRESET_ID_NORMAL,
            points = listOf(
                CurvePoint(0.00f, 0.00f),
                CurvePoint(0.25f, 0.25f),
                CurvePoint(0.50f, 0.50f),
                CurvePoint(0.75f, 0.75f),
                CurvePoint(1.00f, 1.00f)
            )
        )

        val PRESET_FIRM = PenPressureCurve(
            presetId = PRESET_ID_FIRM,
            points = listOf(
                CurvePoint(0.00f, 0.00f),
                CurvePoint(0.25f, 0.13f),
                CurvePoint(0.50f, 0.35f),
                CurvePoint(0.75f, 0.65f),
                CurvePoint(1.00f, 1.00f)
            )
        )

        fun forPreset(id: String): PenPressureCurve = when (id.lowercase(Locale.US)) {
            PRESET_ID_SOFT -> PRESET_SOFT
            PRESET_ID_FIRM -> PRESET_FIRM
            else -> PRESET_NORMAL
        }

        fun evaluateLut(lut: FloatArray, input01: Float): Float {
            if (lut.isEmpty()) return input01.coerceIn(0f, 1f)
            val maxIdx = lut.size - 1
            val scaled = input01.coerceIn(0f, 1f) * maxIdx
            val idx0 = scaled.toInt().coerceIn(0, maxIdx)
            val idx1 = (idx0 + 1).coerceAtMost(maxIdx)
            val frac = scaled - idx0
            return (lut[idx0] + (lut[idx1] - lut[idx0]) * frac).coerceIn(0f, 1f)
        }

        fun parse(raw: String?): PenPressureCurve {
            val trimmed = raw?.trim().orEmpty()
            return when (trimmed.lowercase(Locale.US)) {
                "", PRESET_ID_NORMAL -> PRESET_NORMAL
                PRESET_ID_SOFT -> PRESET_SOFT
                PRESET_ID_FIRM -> PRESET_FIRM
                else -> {
                    val body = if (trimmed.startsWith("custom:", ignoreCase = true)) {
                        trimmed.substringAfter(':')
                    } else {
                        trimmed
                    }
                    val parsedPts = ArrayList<CurvePoint>(5)
                    for (token in body.split(';')) {
                        val pair = token.trim().split(',')
                        if (pair.size != 2) continue
                        val px = pair[0].trim().toFloatOrNull() ?: continue
                        val py = pair[1].trim().toFloatOrNull() ?: continue
                        parsedPts.add(CurvePoint(px.coerceIn(0f, 1f), py.coerceIn(0f, 1f)))
                    }
                    if (parsedPts.size != 5) {
                        PRESET_NORMAL
                    } else {
                        PenPressureCurve(PRESET_ID_CUSTOM, normalizePoints(parsedPts))
                    }
                }
            }
        }

        fun normalizePoints(input: List<CurvePoint>): List<CurvePoint> {
            if (input.size != 5) return PRESET_NORMAL.points
            val out = ArrayList<CurvePoint>(5)
            out.add(CurvePoint(0f, input[0].y.coerceIn(0f, 1f)))
            var prevX = 0f
            for (i in 1..3) {
                val maxAllowedX = 1f - (4 - i) * MIN_X_GAP
                val minAllowedX = prevX + MIN_X_GAP
                val cx = input[i].x.coerceIn(minAllowedX, maxAllowedX)
                val cy = input[i].y.coerceIn(0f, 1f)
                out.add(CurvePoint(cx, cy))
                prevX = cx
            }
            out.add(CurvePoint(1f, input[4].y.coerceIn(0f, 1f)))
            return out
        }

        private fun computeMonotoneTangents(pts: List<CurvePoint>): FloatArray {
            val n = pts.size
            val d = FloatArray(n - 1)
            val m = FloatArray(n)
            for (k in 0 until n - 1) {
                val dx = (pts[k + 1].x - pts[k].x).coerceAtLeast(1e-5f)
                d[k] = (pts[k + 1].y - pts[k].y) / dx
            }
            m[0] = d[0]
            m[n - 1] = d[n - 2]
            for (k in 1 until n - 1) {
                m[k] = if (d[k - 1] * d[k] <= 0f) 0f else (d[k - 1] + d[k]) * 0.5f
            }
            // Fritsch–Carlson overshoot clamping
            for (k in 0 until n - 1) {
                if (abs(d[k]) < 1e-6f) {
                    m[k] = 0f
                    m[k + 1] = 0f
                } else {
                    val alpha = m[k] / d[k]
                    val beta = m[k + 1] / d[k]
                    val hypotSq = alpha * alpha + beta * beta
                    if (hypotSq > 9f) {
                        val tau = 3f / kotlin.math.sqrt(hypotSq)
                        m[k] = tau * alpha * d[k]
                        m[k + 1] = tau * beta * d[k]
                    }
                }
            }
            return m
        }
    }
}

/**
 * Interactive curve editor canvas supporting drag handles (`P0..P4`) and live S-Pen pressure testing.
 */
class PenPressureCurveGraphView(
    context: Context,
    private val onCurveUpdated: (PenPressureCurve, Boolean) -> Unit,
    private val onLiveSample: (Float, Float) -> Unit
) : View(context) {

    private var curve = PenPressureCurve.PRESET_NORMAL
    private var pts = curve.points.toMutableList()
    private var draggingIndex = -1
    private var liveIn01 = -1f
    private var liveOut01 = -1f

    private val padL = context.dpPxF(16f)
    private val padR = context.dpPxF(16f)
    private val padT = context.dpPxF(14f)
    private val padB = context.dpPxF(16f)

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = UiTheme.field
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = UiTheme.outlineSoft
        style = Paint.Style.STROKE
        strokeWidth = context.dpPxF(1f)
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (UiTheme.isLight) Color.argb(60, 100, 116, 139) else Color.argb(44, 148, 163, 184)
        style = Paint.Style.STROKE
        strokeWidth = context.dpPxF(1f)
    }
    private val diagPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (UiTheme.isLight) Color.argb(120, 100, 116, 139) else Color.argb(95, 148, 163, 184)
        style = Paint.Style.STROKE
        strokeWidth = context.dpPxF(1.2f)
        pathEffect = DashPathEffect(floatArrayOf(context.dpPxF(5f), context.dpPxF(4f)), 0f)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (UiTheme.isLight) Color.argb(40, 26, 101, 214) else Color.argb(48, 56, 189, 248)
        style = Paint.Style.FILL
    }
    private val curvePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = UiTheme.primary
        style = Paint.Style.STROKE
        strokeWidth = context.dpPxF(2.6f)
        strokeCap = Paint.Cap.ROUND
    }
    private val handleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (UiTheme.isLight) Color.argb(56, 26, 101, 214) else Color.argb(80, 56, 189, 248)
        style = Paint.Style.FILL
    }
    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (UiTheme.isLight) Color.WHITE else Color.parseColor("#E0F2FE")
        style = Paint.Style.FILL
    }
    private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = UiTheme.primary
        style = Paint.Style.STROKE
        strokeWidth = context.dpPxF(2f)
    }
    private val liveDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = UiTheme.good
        style = Paint.Style.FILL
    }
    private val curvePath = Path()
    private val fillPath = Path()

    fun setCurve(next: PenPressureCurve) {
        curve = next
        pts = next.points.toMutableList()
        draggingIndex = -1
        invalidate()
    }

    private fun chartW(): Float = (width - padL - padR).coerceAtLeast(1f)
    private fun chartH(): Float = (height - padT - padB).coerceAtLeast(1f)
    private fun toScreenX(nx: Float): Float = padL + nx.coerceIn(0f, 1f) * chartW()
    private fun toScreenY(ny: Float): Float = padT + (1f - ny.coerceIn(0f, 1f)) * chartH()
    private fun toNormX(sx: Float): Float = ((sx - padL) / chartW()).coerceIn(0f, 1f)
    private fun toNormY(sy: Float): Float = (1f - (sy - padT) / chartH()).coerceIn(0f, 1f)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val r = context.dpPxF(14f)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, bgPaint)
        canvas.drawRoundRect(0.5f, 0.5f, width - 0.5f, height - 0.5f, r, r, borderPaint)

        val l = padL
        val t = padT
        val right = padL + chartW()
        val bottom = padT + chartH()
        for (frac in floatArrayOf(0.25f, 0.5f, 0.75f)) {
            val gx = l + chartW() * frac
            val gy = t + chartH() * frac
            canvas.drawLine(gx, t, gx, bottom, gridPaint)
            canvas.drawLine(l, gy, right, gy, gridPaint)
        }
        canvas.drawRect(l, t, right, bottom, gridPaint)
        canvas.drawLine(toScreenX(0f), toScreenY(0f), toScreenX(1f), toScreenY(1f), diagPaint)

        curvePath.reset()
        fillPath.reset()
        val steps = 64
        for (i in 0..steps) {
            val nx = i / steps.toFloat()
            val ny = curve.evaluate(nx)
            val sx = toScreenX(nx)
            val sy = toScreenY(ny)
            if (i == 0) {
                curvePath.moveTo(sx, sy)
                fillPath.moveTo(sx, toScreenY(0f))
                fillPath.lineTo(sx, sy)
            } else {
                curvePath.lineTo(sx, sy)
                fillPath.lineTo(sx, sy)
            }
        }
        fillPath.lineTo(toScreenX(1f), toScreenY(0f))
        fillPath.close()
        canvas.drawPath(fillPath, fillPaint)
        canvas.drawPath(curvePath, curvePaint)

        val hr = context.dpPxF(5.5f)
        val gr = context.dpPxF(10.5f)
        pts.forEachIndexed { idx, p ->
            val sx = toScreenX(p.x)
            val sy = toScreenY(p.y)
            if (idx == draggingIndex) {
                canvas.drawCircle(sx, sy, gr * 1.25f, handleGlowPaint)
            } else {
                canvas.drawCircle(sx, sy, gr * 0.85f, handleGlowPaint)
            }
            canvas.drawCircle(sx, sy, hr, handleFillPaint)
            canvas.drawCircle(sx, sy, hr, handleStrokePaint)
        }

        if (liveIn01 >= 0f && liveOut01 >= 0f) {
            val lx = toScreenX(liveIn01)
            val ly = toScreenY(liveOut01)
            canvas.drawCircle(lx, ly, context.dpPxF(5.5f), liveDotPaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        val tool = if (ev.pointerCount > 0) ev.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        val isStylus = tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER

        when (action) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val hitRadius = context.dpPxF(22f)
                var bestIdx = -1
                var bestDist = hitRadius
                for (i in pts.indices) {
                    val d = hypot(ev.x - toScreenX(pts[i].x), ev.y - toScreenY(pts[i].y))
                    if (d < bestDist) {
                        bestDist = d
                        bestIdx = i
                    }
                }
                draggingIndex = bestIdx
                if (draggingIndex >= 0) {
                    updateHandleAt(draggingIndex, ev.x, ev.y, commit = false)
                } else if (isStylus) {
                    liveIn01 = ev.pressure.coerceIn(0f, 1f)
                    liveOut01 = curve.evaluate(liveIn01)
                    onLiveSample(liveIn01, liveOut01)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (draggingIndex >= 0) {
                    updateHandleAt(draggingIndex, ev.x, ev.y, commit = false)
                } else if (isStylus) {
                    liveIn01 = ev.pressure.coerceIn(0f, 1f)
                    liveOut01 = curve.evaluate(liveIn01)
                    onLiveSample(liveIn01, liveOut01)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (draggingIndex >= 0) {
                    if (action == MotionEvent.ACTION_UP) {
                        updateHandleAt(draggingIndex, ev.x, ev.y, commit = true)
                    } else {
                        onCurveUpdated(curve, true)
                    }
                    draggingIndex = -1
                } else if (liveIn01 >= 0f) {
                    liveIn01 = -1f
                    liveOut01 = -1f
                    onLiveSample(-1f, -1f)
                }
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun updateHandleAt(index: Int, sx: Float, sy: Float, commit: Boolean) {
        val ny = toNormY(sy)
        val nx = when (index) {
            0 -> 0f
            4 -> 1f
            else -> {
                val minX = pts[index - 1].x + PenPressureCurve.MIN_X_GAP
                val maxX = pts[index + 1].x - PenPressureCurve.MIN_X_GAP
                toNormX(sx).coerceIn(minX, maxX)
            }
        }
        pts[index] = CurvePoint(nx, ny)
        curve = PenPressureCurve(PenPressureCurve.PRESET_ID_CUSTOM, PenPressureCurve.normalizePoints(pts))
        pts = curve.points.toMutableList()
        liveIn01 = pts[index].x
        liveOut01 = pts[index].y
        onLiveSample(liveIn01, liveOut01)
        onCurveUpdated(curve, commit)
    }
}

/**
 * Full settings card containing header, live readout badge, interactive curve graph, and
 * Soft / Normal / Firm / Reset preset buttons.
 */
class PenPressureCurveCard(
    context: Context,
    private val onCurveCommitted: (PenPressureCurve) -> Unit
) : LinearLayout(context) {

    private val presetBadge = TextView(context)
    private val readoutView = TextView(context)
    private val graphView: PenPressureCurveGraphView
    private val presetButtons = LinkedHashMap<String, Button>(3)
    private var currentCurve = PenPressureCurve.PRESET_NORMAL

    init {
        orientation = VERTICAL
        setPadding(dpPx(16), dpPx(10), dpPx(16), dpPx(12))

        val hdrRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(context).apply {
            orientation = VERTICAL
            addView(TextView(context).apply {
                text = AppStrings.tr("S-Pen pressure curve (live)", "Curva de pressão da S-Pen (ao vivo)")
                setTextColor(UiTheme.onSurface)
                textSize = 15f
            })
            addView(TextView(context).apply {
                text = AppStrings.tr(
                    "Pick a preset or drag points on the graph • test S-Pen directly on the grid",
                    "Escolha um perfil ou arraste os pontos • teste a S-Pen direto no gráfico"
                )
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12f
            })
        }
        presetBadge.apply {
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpPx(9), dpPx(3), dpPx(9), dpPx(3))
        }
        hdrRow.addView(titleCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpPx(8) })
        hdrRow.addView(presetBadge)
        addView(hdrRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dpPx(8)
        })

        graphView = PenPressureCurveGraphView(
            context = context,
            onCurveUpdated = { updated, commit ->
                currentCurve = updated
                updateUiState()
                if (commit) {
                    onCurveCommitted(updated)
                }
            },
            onLiveSample = { in01, out01 ->
                if (in01 >= 0f && out01 >= 0f) {
                    val inPct = (in01 * 100f).roundToInt()
                    val outPct = (out01 * 100f).roundToInt()
                    readoutView.text = AppStrings.tr(
                        "Pressure test: In $inPct% \u2192 Out $outPct%",
                        "Teste de pressão: Entrada $inPct% \u2192 Saída $outPct%"
                    )
                } else {
                    readoutView.text = AppStrings.tr(
                        "Drag nodes to customize curve • P1–P3 move X/Y, endpoints move Y",
                        "Arraste os nós para ajustar • Pontos internos movem X/Y e pontas Y"
                    )
                }
            }
        )
        addView(graphView, LayoutParams(LayoutParams.MATCH_PARENT, dpPx(188)))

        readoutView.apply {
            setTextColor(UiTheme.onSurfaceDim)
            textSize = 11.5f
            setPadding(dpPx(2), dpPx(6), dpPx(2), dpPx(8))
            text = AppStrings.tr(
                "Drag nodes to customize curve • P1–P3 move X/Y, endpoints move Y",
                "Arraste os nós para ajustar • Pontos internos movem X/Y e pontas Y"
            )
        }
        addView(readoutView)

        val btnRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        val presets = listOf(
            PenPressureCurve.PRESET_ID_SOFT to AppStrings.tr("Soft", "Suave"),
            PenPressureCurve.PRESET_ID_NORMAL to AppStrings.tr("Normal", "Normal"),
            PenPressureCurve.PRESET_ID_FIRM to AppStrings.tr("Firm", "Firme")
        )
        presets.forEachIndexed { idx, (id, label) ->
            val btn = makeChipButton(label) {
                val c = PenPressureCurve.forPreset(id)
                setCurve(c)
                onCurveCommitted(c)
            }
            presetButtons[id] = btn
            btnRow.addView(btn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                if (idx > 0) marginStart = dpPx(6)
            })
        }
        val resetBtn = makeChipButton(AppStrings.tr("Reset", "Padrão")) {
            val c = PenPressureCurve.PRESET_NORMAL
            setCurve(c)
            onCurveCommitted(c)
        }
        btnRow.addView(resetBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpPx(6)
        })
        addView(btnRow)

        setCurve(PenPressureCurve.PRESET_NORMAL)
    }

    fun setCurve(curve: PenPressureCurve) {
        currentCurve = curve
        graphView.setCurve(curve)
        updateUiState()
    }

    private fun updateUiState() {
        val label = when (currentCurve.presetId) {
            PenPressureCurve.PRESET_ID_SOFT -> AppStrings.tr("Soft", "Suave")
            PenPressureCurve.PRESET_ID_FIRM -> AppStrings.tr("Firm", "Firme")
            PenPressureCurve.PRESET_ID_CUSTOM -> AppStrings.tr("Custom", "Personalizada")
            else -> "Normal"
        }
        presetBadge.text = label
        val custom = currentCurve.presetId == PenPressureCurve.PRESET_ID_CUSTOM
        presetBadge.setTextColor(if (custom) UiTheme.onPrimary else UiTheme.onPrimaryContainer)
        presetBadge.background = roundRect(
            if (custom) UiTheme.primary else UiTheme.primaryContainer,
            context.dpPxF(999f)
        )
        for ((id, btn) in presetButtons) {
            val active = (id == currentCurve.presetId)
            btn.setTextColor(if (active) UiTheme.onPrimaryContainer else UiTheme.onSurface)
            btn.background = rippleOver(
                roundRect(
                    if (active) UiTheme.primaryContainer else UiTheme.surfaceHigh,
                    context.dpPxF(10f),
                    if (active) UiTheme.primary else UiTheme.outlineSoft,
                    dpPx(1)
                ),
                context.dpPxF(10f)
            )
        }
    }

    private fun makeChipButton(label: String, onClick: () -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        typeface = Typeface.DEFAULT_BOLD
        stateListAnimator = null
        minHeight = 0
        minimumHeight = 0
        setPadding(dpPx(10), dpPx(7), dpPx(10), dpPx(7))
        setTextColor(UiTheme.onSurface)
        background = rippleOver(roundRect(UiTheme.surfaceHigh, context.dpPxF(10f), UiTheme.outlineSoft, dpPx(1)), context.dpPxF(10f))
        setOnClickListener { onClick() }
    }
}

package io.github.panictitan.miracast.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Icons used by the floating toolbar. Drawn in code (no extra assets / vector resources needed). */
enum class IconType {
    PEN,
    SOUND_ON,
    SOUND_OFF,
    KEYBOARD,
    SHORTCUTS,
    ROTATE,
    FULLSCREEN,
    FULLSCREEN_EXIT,
    TUNE,
    BRIGHTNESS,
    CLOSE,
    CHEVRON_RIGHT,
    CHEVRON_UP,
    CHEVRON_DOWN,
    SEARCH,
    SETTINGS_GEAR,
    GAMEPAD,
    DASHBOARD_STATS,
    WIFI_SIGNAL,
    DIAGNOSTICS_PULSE,
    POWER
}

/**
 * Minimal outline icon view on a 24x24 design grid (2 unit round-cap strokes, Material-style).
 * Scales to whatever size the view gets and can be re-tinted without allocating drawables.
 */
internal class IconView(context: Context) : View(context) {

    var icon: IconType = IconType.PEN
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    var tint: Int = UiTheme.overlayIcon
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val side = min(width, height).toFloat()
        if (side <= 0f) return
        stroke.color = tint
        fill.color = tint
        canvas.save()
        canvas.translate((width - side) / 2f, (height - side) / 2f)
        canvas.scale(side / 24f, side / 24f)
        drawIcon(canvas)
        canvas.restore()
    }

    private fun line(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        c.drawLine(x1, y1, x2, y2, stroke)
    }

    private fun poly(c: Canvas, closed: Boolean, filled: Boolean, vararg pts: Float) {
        path.reset()
        path.moveTo(pts[0], pts[1])
        var i = 2
        while (i < pts.size) {
            path.lineTo(pts[i], pts[i + 1])
            i += 2
        }
        if (closed) path.close()
        c.drawPath(path, if (filled) fill else stroke)
    }

    private fun speaker(c: Canvas) {
        poly(c, closed = true, filled = false, 4f, 9f, 8f, 9f, 13f, 5f, 13f, 19f, 8f, 15f, 4f, 15f)
    }

    private fun drawIcon(c: Canvas) {
        when (icon) {
            IconType.PEN -> {
                c.save()
                c.rotate(-45f, 12f, 12f)
                // Samsung S-Pen filled silhouette: nib dot, tapered barrel, dark gap, rounded cap
                c.drawCircle(4.4f, 12f, 0.95f, fill)
                poly(c, true, true, 5.9f, 12f, 8.8f, 10.15f, 16.3f, 10.15f, 16.3f, 13.85f, 8.8f, 13.85f)
                rect.set(17.5f, 10.15f, 20.2f, 13.85f)
                c.drawRoundRect(rect, 1.0f, 1.0f, fill)
                c.restore()
            }
            IconType.SOUND_ON -> {
                speaker(c)
                rect.set(9f, 8f, 17f, 16f)
                c.drawArc(rect, -50f, 100f, false, stroke)
                rect.set(5f, 4f, 21f, 20f)
                c.drawArc(rect, -50f, 100f, false, stroke)
            }
            IconType.SOUND_OFF -> {
                speaker(c)
                line(c, 16.5f, 9.5f, 21.5f, 14.5f)
                line(c, 21.5f, 9.5f, 16.5f, 14.5f)
            }
            IconType.KEYBOARD -> {
                rect.set(2.5f, 5.5f, 21.5f, 18.5f)
                c.drawRoundRect(rect, 2.5f, 2.5f, stroke)
                for (x in floatArrayOf(6.5f, 10.2f, 13.9f, 17.6f)) {
                    c.drawPoint(x, 9.6f, stroke)
                }
                line(c, 8f, 14.4f, 16f, 14.4f)
            }
            IconType.SHORTCUTS -> {
                // Lightning bolt / quick actions icon
                poly(c, true, false, 13f, 3f, 5.5f, 13.5f, 11.5f, 13.5f, 11f, 21f, 18.5f, 10.5f, 12.5f, 10.5f)
            }
            IconType.ROTATE -> {
                rect.set(5f, 5f, 19f, 19f)
                c.drawArc(rect, 40f, 270f, false, stroke)
                // Arrow head at the end of the arc (angle 310 deg, clockwise tangent).
                val a = Math.toRadians(310.0)
                val ex = 12f + 7f * cos(a).toFloat()
                val ey = 12f + 7f * sin(a).toFloat()
                val tx = (-sin(a)).toFloat()
                val ty = cos(a).toFloat()
                val nx = cos(a).toFloat()
                val ny = sin(a).toFloat()
                path.reset()
                path.moveTo(ex + tx * 4f, ey + ty * 4f)
                path.lineTo(ex + nx * 3.4f, ey + ny * 3.4f)
                path.lineTo(ex - nx * 3.4f, ey - ny * 3.4f)
                path.close()
                c.drawPath(path, fill)
            }
            IconType.FULLSCREEN -> {
                poly(c, false, false, 4f, 9f, 4f, 4f, 9f, 4f)
                poly(c, false, false, 15f, 4f, 20f, 4f, 20f, 9f)
                poly(c, false, false, 20f, 15f, 20f, 20f, 15f, 20f)
                poly(c, false, false, 9f, 20f, 4f, 20f, 4f, 15f)
            }
            IconType.FULLSCREEN_EXIT -> {
                poly(c, false, false, 9f, 4f, 9f, 9f, 4f, 9f)
                poly(c, false, false, 15f, 4f, 15f, 9f, 20f, 9f)
                poly(c, false, false, 20f, 15f, 15f, 15f, 15f, 20f)
                poly(c, false, false, 4f, 15f, 9f, 15f, 9f, 20f)
            }
            IconType.TUNE -> {
                line(c, 4f, 6f, 5.5f, 6f); line(c, 10.5f, 6f, 20f, 6f)
                c.drawCircle(8f, 6f, 2.5f, stroke)
                line(c, 4f, 12f, 13.5f, 12f); line(c, 18.5f, 12f, 20f, 12f)
                c.drawCircle(16f, 12f, 2.5f, stroke)
                line(c, 4f, 18f, 7.5f, 18f); line(c, 12.5f, 18f, 20f, 18f)
                c.drawCircle(10f, 18f, 2.5f, stroke)
            }
            IconType.BRIGHTNESS -> {
                c.drawCircle(12f, 12f, 4.2f, stroke)
                for (deg in 0 until 360 step 45) {
                    val a = Math.toRadians(deg.toDouble())
                    val ca = cos(a).toFloat()
                    val sa = sin(a).toFloat()
                    line(c, 12f + ca * 7.2f, 12f + sa * 7.2f, 12f + ca * 9.5f, 12f + sa * 9.5f)
                }
            }
            IconType.CLOSE -> {
                line(c, 6f, 6f, 18f, 18f)
                line(c, 18f, 6f, 6f, 18f)
            }
            IconType.CHEVRON_RIGHT -> poly(c, false, false, 9f, 5f, 16f, 12f, 9f, 19f)
            IconType.CHEVRON_UP -> poly(c, false, false, 5f, 15f, 12f, 8f, 19f, 15f)
            IconType.CHEVRON_DOWN -> poly(c, false, false, 5f, 9f, 12f, 16f, 19f, 9f)
            IconType.SEARCH -> {
                c.drawCircle(10.5f, 10.5f, 6.2f, stroke)
                line(c, 15.2f, 15.2f, 20f, 20f)
            }
            IconType.SETTINGS_GEAR -> {
                c.drawCircle(12f, 12f, 3.2f, stroke)
                c.drawCircle(12f, 12f, 6.6f, stroke)
                for (deg in 0 until 360 step 45) {
                    val a = Math.toRadians(deg.toDouble())
                    val ca = cos(a).toFloat()
                    val sa = sin(a).toFloat()
                    line(c, 12f + ca * 7.2f, 12f + sa * 7.2f, 12f + ca * 9.6f, 12f + sa * 9.6f)
                }
            }
            IconType.GAMEPAD -> {
                rect.set(2.5f, 6.5f, 21.5f, 17.5f)
                c.drawRoundRect(rect, 4.5f, 4.5f, stroke)
                line(c, 6.5f, 12f, 10.5f, 12f)
                line(c, 8.5f, 10f, 8.5f, 14f)
                c.drawCircle(15.2f, 13.2f, 1.0f, fill)
                c.drawCircle(17.8f, 10.8f, 1.0f, fill)
            }
            IconType.DASHBOARD_STATS -> {
                line(c, 6f, 19f, 6f, 12f)
                line(c, 12f, 19f, 12f, 6f)
                line(c, 18f, 19f, 18f, 9f)
                line(c, 3.5f, 19.5f, 20.5f, 19.5f)
            }
            IconType.WIFI_SIGNAL -> {
                c.drawCircle(12f, 18.5f, 1.35f, fill)
                rect.set(8.2f, 14.7f, 15.8f, 22.3f)
                c.drawArc(rect, -135f, 90f, false, stroke)
                rect.set(5.0f, 11.5f, 19.0f, 25.5f)
                c.drawArc(rect, -135f, 90f, false, stroke)
                rect.set(1.8f, 8.3f, 22.2f, 28.7f)
                c.drawArc(rect, -135f, 90f, false, stroke)
            }
            IconType.DIAGNOSTICS_PULSE -> {
                poly(c, false, false, 2.5f, 12f, 6.5f, 12f, 9f, 5.5f, 13f, 18.5f, 15.5f, 12f, 21.5f, 12f)
            }
            IconType.POWER -> {
                rect.set(5f, 5f, 19f, 19f)
                c.drawArc(rect, -55f, 290f, false, stroke)
                line(c, 12f, 3.5f, 12f, 11.5f)
            }
        }
    }
}

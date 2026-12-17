package io.github.panictitan.miracast.ui

import android.animation.ValueAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.min

/**
 * Android-style building blocks for the settings screen: Material-3 switch, list rows with
 * title + summary, and a single-choice dialog (instead of a boxed dropdown).
 */

/** Material 3 style switch (pill track, small thumb when off, larger thumb when on). */
internal class M3Switch(context: Context) : View(context) {

    var checked: Boolean = false
        private set

    var onToggle: ((Boolean) -> Unit)? = null

    private var progress = 0f
    private var animator: ValueAnimator? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    init {
        isClickable = false
        isFocusable = false
    }

    /** Programmatic change (animates, and notifies [onToggle] only when [notify] is true). */
    fun setChecked(value: Boolean, notify: Boolean = false) {
        if (checked == value) return
        checked = value
        animateTo(if (value) 1f else 0f)
        if (notify) onToggle?.invoke(value)
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        if (!isAttachedToWindow) {
            progress = target
            invalidate()
            return
        }
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 160L
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(dpPx(52), dpPx(32))
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val p = progress
        val stroke = dpPx(2).toFloat()

        // Track
        val trackOff = UiTheme.field
        val trackOn = UiTheme.primary
        paint.style = Paint.Style.FILL
        paint.color = blend(trackOff, trackOn, p)
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
        if (p < 1f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = stroke
            paint.color = withAlpha(UiTheme.outline, ((1f - p) * 255).toInt())
            rect.set(stroke / 2f, stroke / 2f, w - stroke / 2f, h - stroke / 2f)
            canvas.drawRoundRect(rect, h / 2f, h / 2f, paint)
        }

        // Thumb
        val offR = dpPx(8).toFloat()
        val onR = dpPx(12).toFloat()
        val r = offR + (onR - offR) * p
        val cxOff = dpPx(16).toFloat()
        val cxOn = w - dpPx(16).toFloat()
        val cx = cxOff + (cxOn - cxOff) * p
        paint.style = Paint.Style.FILL
        paint.color = blend(UiTheme.onSurfaceMuted, UiTheme.onPrimary, p)
        canvas.drawCircle(cx, h / 2f, r, paint)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val k = t.coerceIn(0f, 1f)
        return Color.argb(
            (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * k).toInt(),
            (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt(),
            (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt(),
            (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt()
        )
    }

    private fun withAlpha(c: Int, a: Int): Int = Color.argb(a.coerceIn(0, 255), Color.red(c), Color.green(c), Color.blue(c))
}

/** List row: title + optional summary on the left, [M3Switch] on the right. Whole row is tappable. */
internal class SwitchRow(
    context: Context,
    title: String,
    summary: String?,
    private val onChanged: (Boolean) -> Unit
) : LinearLayout(context) {

    private val sw = M3Switch(context)
    private val titleView = TextView(context)

    var isChecked: Boolean
        get() = sw.checked
        set(value) {
            if (sw.checked != value) {
                sw.setChecked(value)
                onChanged(value)
            }
        }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpPx(16), dpPx(12), dpPx(16), dpPx(12))
        minimumHeight = dpPx(60)
        background = rowRipple()
        isClickable = true

        val col = LinearLayout(context).apply { orientation = VERTICAL }
        titleView.apply {
            text = title
            setTextColor(UiTheme.onSurface)
            textSize = 15f
        }
        col.addView(titleView)
        if (!summary.isNullOrBlank()) {
            col.addView(TextView(context).apply {
                text = summary
                setTextColor(UiTheme.onSurfaceMuted)
                textSize = 12.5f
                setLineSpacing(dpPx(1).toFloat(), 1f)
                setPadding(0, dpPx(2), 0, 0)
            })
        }
        addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpPx(16) })
        addView(sw, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        setOnClickListener { if (isEnabled) isChecked = !isChecked }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.45f
    }
}

/**
 * List row showing a title and the currently selected option as summary; tapping opens a
 * single-choice dialog. Mirrors the small part of the Spinner API the dashboard logic relies on.
 */
internal class ChoiceRow(
    context: Context,
    private val titleText: String,
    private var labels: List<String>,
    private val onPick: (Int) -> Unit
) : LinearLayout(context) {

    var selectedItemPosition: Int = 0
        private set

    private val summaryView = TextView(context)

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dpPx(16), dpPx(12), dpPx(16), dpPx(12))
        minimumHeight = dpPx(64)
        background = rowRipple()
        isClickable = true

        val col = LinearLayout(context).apply { orientation = VERTICAL }
        col.addView(TextView(context).apply {
            text = titleText
            setTextColor(UiTheme.onSurface)
            textSize = 15f
        })
        summaryView.apply {
            setTextColor(UiTheme.primary)
            textSize = 13f
            setPadding(0, dpPx(2), 0, 0)
        }
        col.addView(summaryView)
        addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dpPx(12) })
        addView(IconView(context).apply {
            icon = IconType.CHEVRON_RIGHT
            tint = UiTheme.onSurfaceDim
        }, LayoutParams(dpPx(20), dpPx(20)))

        setOnClickListener {
            showChoiceDialog(context, titleText, labels, selectedItemPosition) { pos ->
                if (pos != selectedItemPosition) {
                    selectedItemPosition = pos
                    refresh()
                    onPick(pos)
                } else {
                    refresh()
                }
            }
        }
        refresh()
    }

    /** Programmatic selection: updates the summary only, does NOT call the pick callback. */
    fun setSelection(position: Int, @Suppress("UNUSED_PARAMETER") unusedAnimate: Boolean = false) {
        selectedItemPosition = position.coerceIn(0, (labels.size - 1).coerceAtLeast(0))
        refresh()
    }

    /** Updates available choice options dynamically (e.g. when Custom Commands change). */
    fun setOptions(newLabels: List<String>, newSelected: Int) {
        labels = newLabels
        selectedItemPosition = newSelected.coerceIn(0, (newLabels.size - 1).coerceAtLeast(0))
        refresh()
    }

    /** Re-reads the label list (used when a label text changes in place). */
    fun refresh() {
        summaryView.text = labels.getOrElse(selectedItemPosition) { "" }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled) 1f else 0.45f
    }
}

/** Material-3 style single choice dialog with radio rows. */
internal fun showChoiceDialog(
    context: Context,
    title: String,
    labels: List<String>,
    selected: Int,
    onPick: (Int) -> Unit
) {
    val dialog = Dialog(context)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

    val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = roundRect(UiTheme.surfaceHigh, context.dpPx(28).toFloat())
        setPadding(0, context.dpPx(22), 0, context.dpPx(10))
    }
    content.addView(TextView(context).apply {
        text = title
        setTextColor(UiTheme.onSurface)
        textSize = 20f
        setPadding(context.dpPx(24), 0, context.dpPx(24), context.dpPx(12))
    })

    val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val rowH = context.dpPx(52)
    for ((i, label) in labels.withIndex()) {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dpPx(24), 0, context.dpPx(24), 0)
            background = rowRipple()
            isClickable = true
            setOnClickListener {
                dialog.dismiss()
                onPick(i)
            }
        }
        row.addView(RadioDot(context, i == selected), LinearLayout.LayoutParams(context.dpPx(20), context.dpPx(20)).apply {
            marginEnd = context.dpPx(16)
        })
        row.addView(TextView(context).apply {
            text = label
            setTextColor(if (i == selected) UiTheme.onSurface else UiTheme.onSurfaceMuted)
            textSize = 15f
            if (i == selected) typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            topMargin = context.dpPx(8)
            bottomMargin = context.dpPx(8)
        })
        list.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            height = ViewGroup.LayoutParams.WRAP_CONTENT
        })
        row.minimumHeight = rowH
    }
    val maxListH = (context.resources.displayMetrics.heightPixels * 0.5f).toInt()
    val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(list)
    }
    content.addView(scroll, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        min(labels.size * rowH, maxListH)
    ))

    val cancel = Button(context).apply {
        text = AppStrings.tr("Cancel", "Cancelar")
        isAllCaps = false
        textSize = 14f
        setTextColor(UiTheme.primary)
        typeface = Typeface.DEFAULT_BOLD
        background = rippleOver(null, context.dpPxF(999f))
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setPadding(context.dpPx(16), context.dpPx(10), context.dpPx(16), context.dpPx(10))
        setOnClickListener { dialog.dismiss() }
    }
    content.addView(cancel, LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply {
        gravity = Gravity.END
        topMargin = context.dpPx(8)
        marginEnd = context.dpPx(16)
    })

    dialog.setContentView(content)
    dialog.window?.let { w ->
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w.setDimAmount(0.55f)
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        val screenW = context.resources.displayMetrics.widthPixels
        w.setLayout(min(context.dpPx(420), (screenW * 0.92f).toInt()), WindowManager.LayoutParams.WRAP_CONTENT)
        w.setGravity(Gravity.CENTER)
    }
    dialog.show()
}

private class RadioDot(context: Context, private val on: Boolean) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - dpPx(1.5f.toInt().coerceAtLeast(1))
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dpPx(2).toFloat()
        paint.color = if (on) UiTheme.primary else UiTheme.onSurfaceDim
        canvas.drawCircle(cx, cy, r, paint)
        if (on) {
            paint.style = Paint.Style.FILL
            paint.color = UiTheme.primary
            canvas.drawCircle(cx, cy, r * 0.52f, paint)
        }
    }
}

package io.github.panictitan.miracast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.panictitan.miracast.prefs.SinkPreferences
import kotlin.math.hypot
import kotlin.math.max

/**
 * Samsung-S-Pen-style floating toolbar overlay.
 *
 * A small handle is always on screen (semi-transparent, or fully invisible until hovered/touched).
 * Tapping it expands the quick-action buttons next to it:
 *  - [Style.FLOATING]: round bubble that can be dragged anywhere on screen; actions open as a
 *    horizontal icon group on the side with more room.
 *  - [Style.EDGE]: slim tab docked on the left/right screen edge; it only slides up/down (dragging it
 *    across the screen centre re-docks it to the other edge) and actions open as a vertical group.
 *
 * Everything is clamped to the visible screen area (minus system bar / cutout insets), positions are stored
 * as fractions so they survive rotation, and this view never steals touches outside the handle/bar, so
 * stylus / touch input keeps flowing to the stream underneath.
 */
class FloatingToolbarView(
    context: Context,
    private val store: SinkPreferences
) : FrameLayout(context) {

    enum class Style { FLOATING, EDGE }

    enum class IdleLook { TRANSPARENT, HIDDEN }

    private class ToolButton(
        val container: FrameLayout,
        val icon: IconView,
        var description: String
    ) {
        var active = false
        var shown = true
    }

    private val ui = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private val handle = FrameLayout(context)
    private val handleIcon = IconView(context).apply {
        icon = IconType.PEN
        tint = UiTheme.overlayIcon
    }
    private val edgeTab = View(context)
    private val bar = LinearLayout(context)
    private val hoverLabel = TextView(context)
    private val buttons = LinkedHashMap<String, ToolButton>()

    private var style = Style.FLOATING
    private var idleLook = IdleLook.TRANSPARENT
    private var expanded = false
    private var forceVisible = true
    var ignoreMouseHover = false
    private var touching = false
    private var hovering = false
    private var revealed = false
    private var dragging = false

    private var insetL = 0
    private var insetT = 0
    private var insetR = 0
    private var insetB = 0

    private var floatX = store.floatingToolbarX
    private var floatY = store.floatingToolbarY
    private var edgeRight = store.edgeToolbarOnRight
    private var edgeY = store.edgeToolbarY
    private var burnInShiftX = 0f
    private var burnInShiftY = 0f

    private val autoCollapse = Runnable { collapse() }
    private val hideHoverLabel = Runnable {
        hoverLabel.animate().cancel()
        hoverLabel.animate().alpha(0f).setDuration(110L).withEndAction {
            hoverLabel.visibility = GONE
        }.start()
    }
    private val endReveal = Runnable {
        revealed = false
        updateHandleAlpha(animated = true)
    }
    private val endHover = Runnable {
        hovering = false
        updateHandleAlpha(animated = true)
    }

    init {
        // Never consume touches ourselves: only the handle and the bar are hit-testable.
        isClickable = false
        isFocusable = false
        clipChildren = false
        clipToPadding = false

        handle.apply {
            isFocusable = false
            contentDescription = "Toolbar"
            addView(
                handleIcon,
                LayoutParams(dpPx(22), dpPx(22), Gravity.CENTER)
            )
            addView(
                edgeTab,
                LayoutParams(dpPx(8), dpPx(52), Gravity.CENTER_VERTICAL or Gravity.END)
            )
            setOnTouchListener(DragListener())
            setOnHoverListener { _, ev ->
                val isMouseSrc = ev.isFromSource(android.view.InputDevice.SOURCE_MOUSE) ||
                    ev.isFromSource(android.view.InputDevice.SOURCE_TOUCHPAD) ||
                    (ev.pointerCount > 0 && ev.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
                if (ignoreMouseHover && !expanded && isMouseSrc) {
                    return@setOnHoverListener false
                }
                when (ev.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                        ui.removeCallbacks(endHover)
                        if (!hovering) {
                            hovering = true
                            updateHandleAlpha(animated = true)
                        }
                        if (!expanded) {
                            showHoverTooltip(AppStrings.tr("Toolbar (Tap to expand)", "Barra flutuante (Toque para abrir)"), handle)
                        }
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        ui.removeCallbacks(endHover)
                        ui.postDelayed(endHover, HOVER_LINGER_MS)
                        scheduleHideHoverTooltip()
                    }
                }
                false
            }
        }
        addView(handle, LayoutParams(dpPx(HANDLE_FLOAT_DP), dpPx(HANDLE_FLOAT_DP), Gravity.TOP or Gravity.START))

        bar.apply {
            gravity = Gravity.CENTER
            visibility = GONE
            isFocusable = false
            setPadding(dpPx(6), dpPx(6), dpPx(6), dpPx(6))
            background = roundRect(UiTheme.overlayBg, dpPx(28).toFloat(), UiTheme.overlayStroke, dpPx(1))
            elevation = dpPx(4).toFloat()
        }
        addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))

        hoverLabel.apply {
            visibility = GONE
            isFocusable = false
            isClickable = false
            setTextColor(UiTheme.onSurface)
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dpPx(10), dpPx(5), dpPx(10), dpPx(5))
            background = roundRect(UiTheme.overlayBg, dpPx(999).toFloat(), UiTheme.overlayStroke, dpPx(1))
            elevation = dpPx(4).toFloat()
        }
        addView(hoverLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))

        applyStyleVisuals()
        updateHandleAlpha(animated = false)
    }

    // ---------------------------------------------------------------- public API

    /** Adds a quick-action button (kept in insertion order) with hover tooltip support. */
    fun addAction(id: String, icon: IconType, description: String, onClick: () -> Unit) {
        val iconView = IconView(context).apply { this.icon = icon }
        val container = FrameLayout(context).apply {
            isFocusable = false
            contentDescription = description
            isClickable = true
            addView(iconView, LayoutParams(dpPx(22), dpPx(22), Gravity.CENTER))
            setOnClickListener {
                onClick()
                buttons[id]?.let { b ->
                    showHoverTooltip(b.description, this)
                    ui.removeCallbacks(hideHoverLabel)
                    ui.postDelayed(hideHoverLabel, 1400L)
                }
                scheduleAutoCollapse()
            }
            setOnHoverListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                        scheduleAutoCollapse()
                        buttons[id]?.let { b -> showHoverTooltip(b.description, v) }
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        scheduleHideHoverTooltip()
                    }
                }
                false
            }
        }
        val btn = ToolButton(container, iconView, description)
        buttons[id] = btn
        styleButton(btn)
        rebuildBar()
    }

    fun setActionDescription(id: String, description: String) {
        val b = buttons[id] ?: return
        b.description = description
        b.container.contentDescription = description
    }

    fun applyBurnInShift(dxPx: Float, dyPx: Float) {
        if (!expanded && currentIdleAlpha() == 0f) return
        burnInShiftX = dxPx
        burnInShiftY = dyPx
        if (!dragging) {
            applyPositions()
        }
    }

    private fun showHoverTooltip(text: String, anchor: View) {
        if (text.isBlank() || width <= 0 || height <= 0) return
        ui.removeCallbacks(hideHoverLabel)
        hoverLabel.text = text
        hoverLabel.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val lw = hoverLabel.measuredWidth
        val lh = hoverLabel.measuredHeight
        val anchorLoc = IntArray(2)
        val selfLoc = IntArray(2)
        anchor.getLocationOnScreen(anchorLoc)
        getLocationOnScreen(selfLoc)
        val ax = (anchorLoc[0] - selfLoc[0]).toFloat()
        val ay = (anchorLoc[1] - selfLoc[1]).toFloat()
        val aw = anchor.width.toFloat()
        val ah = anchor.height.toFloat()
        val gap = dpPx(8).toFloat()

        var tx: Float
        var ty: Float
        if (style == Style.FLOATING && expanded) {
            tx = ax + (aw - lw) / 2f
            val belowY = ay + ah + gap
            val aboveY = ay - lh - gap
            ty = if (belowY + lh <= height - insetB - margin()) belowY else aboveY
        } else {
            val leftX = ax - lw - gap
            val rightX = ax + aw + gap
            tx = if (ax + aw / 2f > width / 2f) leftX else rightX
            ty = ay + (ah - lh) / 2f
        }
        val loX = (insetL + margin()).toFloat()
        val hiX = max(loX, (width - insetR - margin() - lw).toFloat())
        val loY = (insetT + margin()).toFloat()
        val hiY = max(loY, (height - insetB - margin() - lh).toFloat())
        hoverLabel.translationX = tx.coerceIn(loX, hiX)
        hoverLabel.translationY = ty.coerceIn(loY, hiY)
        if (hoverLabel.visibility != VISIBLE) {
            hoverLabel.alpha = 0f
            hoverLabel.visibility = VISIBLE
        }
        hoverLabel.animate().cancel()
        hoverLabel.animate().alpha(1f).setDuration(90L).start()
    }

    private fun scheduleHideHoverTooltip() {
        ui.removeCallbacks(hideHoverLabel)
        ui.postDelayed(hideHoverLabel, 240L)
    }

    fun setActionIcon(id: String, icon: IconType) {
        buttons[id]?.icon?.icon = icon
    }

    fun setActionActive(id: String, active: Boolean) {
        val b = buttons[id] ?: return
        if (b.active != active) {
            b.active = active
            styleButton(b)
        }
    }

    fun setActionVisible(id: String, visible: Boolean) {
        val b = buttons[id] ?: return
        if (b.shown != visible) {
            b.shown = visible
            rebuildBar()
        }
    }

    fun setStyle(newStyle: Style) {
        if (style == newStyle) return
        style = newStyle
        applyStyleVisuals()
        rebuildBar()
        applyPositions()
    }

    fun setIdleLook(look: IdleLook) {
        if (idleLook == look) return
        idleLook = look
        updateHandleAlpha(animated = true)
    }

    /** While true the handle never fully fades (used when there is no stream to look at). */
    fun setForceVisible(force: Boolean) {
        if (forceVisible == force) return
        forceVisible = force
        updateHandleAlpha(animated = true)
    }

    fun setInsets(left: Int, top: Int, right: Int, bottom: Int) {
        if (insetL == left && insetT == top && insetR == right && insetB == bottom) return
        insetL = left
        insetT = top
        insetR = right
        insetB = bottom
        applyPositions()
    }

    fun collapse() {
        ui.removeCallbacks(autoCollapse)
        scheduleHideHoverTooltip()
        if (!expanded) return
        expanded = false
        bar.animate().cancel()
        bar.animate().alpha(0f).setDuration(110L).withEndAction {
            if (!expanded) bar.visibility = GONE
        }.start()
        applyPositions()
        updateHandleAlpha(animated = true)
    }

    fun isExpanded(): Boolean = expanded

    /** Briefly shows the handle at full opacity so the user can see where it is (e.g. when streaming starts). */
    fun flashReveal(durationMs: Long = 3200L) {
        revealed = true
        ui.removeCallbacks(endReveal)
        ui.postDelayed(endReveal, durationMs)
        updateHandleAlpha(animated = true)
    }

    /** Restores the default handle position of the current style. */
    fun resetPosition() {
        floatX = 1f
        floatY = 0.12f
        edgeRight = true
        edgeY = 0.4f
        burnInShiftX = 0f
        burnInShiftY = 0f
        persistPositions()
        applyStyleVisuals()
        applyPositions()
        flashReveal()
    }

    // ---------------------------------------------------------------- layout / positioning

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        applyPositions()
    }

    override fun onDetachedFromWindow() {
        ui.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    private fun handleW(): Int = if (style == Style.FLOATING) dpPx(HANDLE_FLOAT_DP) else dpPx(HANDLE_EDGE_W_DP)

    private fun handleH(): Int = if (style == Style.FLOATING) dpPx(HANDLE_FLOAT_DP) else dpPx(HANDLE_EDGE_H_DP)

    private fun margin(): Int = dpPx(4)

    private fun minX(): Int = insetL + margin()

    private fun maxX(): Int = max(minX(), width - insetR - margin() - handleW())

    private fun minY(): Int = insetT + margin()

    private fun maxY(): Int = max(minY(), height - insetB - margin() - handleH())

    private fun applyPositions() {
        if (width <= 0 || height <= 0) return
        val hw = handleW()
        val hh = handleH()
        val loX = minX().toFloat()
        val hiX = maxX().toFloat()
        val loY = minY().toFloat()
        val hiY = maxY().toFloat()
        val hx: Float
        val hy: Float
        if (style == Style.FLOATING) {
            val baseHx = (loX + floatX * (hiX - loX) + burnInShiftX).coerceIn(loX, hiX)
            hx = when {
                !dragging && !expanded && floatX <= 0.02f -> (insetL - dpPx(5)).toFloat()
                !dragging && !expanded && floatX >= 0.98f -> (width - insetR - hw + dpPx(5)).toFloat()
                else -> baseHx
            }
            hy = (loY + floatY * (hiY - loY) + burnInShiftY).coerceIn(loY, hiY)
        } else {
            hx = if (edgeRight) (width - insetR - hw).toFloat() else insetL.toFloat()
            hy = (loY + edgeY * (hiY - loY) + burnInShiftY).coerceIn(loY, hiY)
        }
        handle.translationX = hx
        handle.translationY = hy
        if (expanded) positionBar(hx, hy, hw, hh)
    }

    private fun positionBar(hx: Float, hy: Float, hw: Int, hh: Int) {
        bar.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val bw = bar.measuredWidth
        val bh = bar.measuredHeight
        val gap = dpPx(8)
        var bx: Float
        if (style == Style.FLOATING) {
            val leftSideX = hx - gap - bw
            val rightSideX = hx + hw + gap
            val preferLeft = (hx + hw / 2f) > width / 2f
            bx = if (preferLeft) {
                if (leftSideX >= minX()) leftSideX else rightSideX
            } else {
                if (rightSideX + bw <= width - insetR - margin()) rightSideX else leftSideX
            }
        } else {
            bx = if (edgeRight) hx - gap - bw else hx + hw + gap
        }
        var by = hy + (hh - bh) / 2f
        val loX = (insetL + margin()).toFloat()
        val hiX = max(loX, (width - insetR - margin() - bw).toFloat())
        val loY = (insetT + margin()).toFloat()
        val hiY = max(loY, (height - insetB - margin() - bh).toFloat())
        bx = bx.coerceIn(loX, hiX)
        by = by.coerceIn(loY, hiY)
        bar.translationX = bx
        bar.translationY = by
    }

    private fun persistPositions() {
        store.floatingToolbarX = floatX
        store.floatingToolbarY = floatY
        store.edgeToolbarOnRight = edgeRight
        store.edgeToolbarY = edgeY
    }

    // ---------------------------------------------------------------- visuals

    private fun applyStyleVisuals() {
        val lp = handle.layoutParams
        lp.width = handleW()
        lp.height = handleH()
        handle.layoutParams = lp

        if (style == Style.FLOATING) {
            val fillBg = if (UiTheme.isLight) Color.argb(242, 255, 255, 255) else Color.argb(235, 44, 45, 50)
            handle.background = rippleOver(
                roundRect(
                    fillBg,
                    999f,
                    strokeColor = if (UiTheme.isLight) UiTheme.overlayStroke else null,
                    strokePx = if (UiTheme.isLight) dpPx(1) else 0
                ),
                999f
            )
            handle.elevation = dpPx(if (UiTheme.isLight) 3 else 2).toFloat()
            handleIcon.tint = UiTheme.overlayIcon
            handleIcon.visibility = VISIBLE
            edgeTab.visibility = GONE
        } else {
            handle.background = null
            handle.elevation = 0f
            handleIcon.visibility = GONE
            edgeTab.visibility = VISIBLE
            edgeTab.background = if (UiTheme.isLight) {
                roundRect(Color.argb(228, 255, 255, 255), dpPx(4).toFloat(), Color.argb(76, 15, 23, 42), dpPx(1))
            } else {
                roundRect(Color.argb(175, 24, 26, 32), dpPx(4).toFloat(), Color.argb(64, 255, 255, 255), 1)
            }
            val tabLp = edgeTab.layoutParams as LayoutParams
            tabLp.gravity = Gravity.CENTER_VERTICAL or (if (edgeRight) Gravity.END else Gravity.START)
            edgeTab.layoutParams = tabLp
        }
        bar.orientation = if (style == Style.FLOATING) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
    }

    private fun styleButton(b: ToolButton) {
        val fill = if (b.active) UiTheme.overlayActiveBg else Color.TRANSPARENT
        b.container.background = rippleOver(roundRect(fill, 999f), 999f)
        b.icon.tint = if (b.active) UiTheme.overlayActive else UiTheme.overlayIcon
    }

    private fun rebuildBar() {
        bar.removeAllViews()
        for (b in buttons.values) {
            if (!b.shown) continue
            val lp = LinearLayout.LayoutParams(dpPx(40), dpPx(40))
            bar.addView(b.container, lp)
        }
        if (expanded) {
            post { applyPositions() }
        }
    }

    private fun currentIdleAlpha(): Float {
        return when {
            expanded || dragging || touching || hovering || revealed -> 0.96f
            forceVisible -> 0.48f
            idleLook == IdleLook.TRANSPARENT -> 0.34f
            else -> 0f
        }
    }

    private fun updateHandleAlpha(animated: Boolean) {
        val target = currentIdleAlpha()
        handle.animate().cancel()
        if (handle.alpha == target) return
        if (animated) {
            handle.animate()
                .alpha(target)
                .setDuration(if (target > handle.alpha) 120L else 360L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            handle.alpha = target
        }
    }

    private fun expand() {
        if (expanded) return
        expanded = true
        rebuildBar()
        bar.animate().cancel()
        bar.alpha = 0f
        bar.visibility = VISIBLE
        applyPositions()
        bar.animate().alpha(1f).setDuration(120L).start()
        updateHandleAlpha(animated = true)
        scheduleAutoCollapse()
    }

    private fun scheduleAutoCollapse() {
        ui.removeCallbacks(autoCollapse)
        if (expanded) ui.postDelayed(autoCollapse, AUTO_COLLAPSE_MS)
    }

    // ---------------------------------------------------------------- dragging

    private inner class DragListener : OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0f
        private var startY = 0f
        private val loc = IntArray(2)

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = handle.translationX
                    startY = handle.translationY
                    dragging = false
                    touching = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    ui.removeCallbacks(autoCollapse)
                    updateHandleAlpha(animated = true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && hypot(dx, dy) > touchSlop) dragging = true
                    if (dragging) {
                        this@FloatingToolbarView.getLocationOnScreen(loc)
                        dragTo(startX + dx, startY + dy, ev.rawX - loc[0])
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    touching = false
                    val wasDragging = dragging
                    dragging = false
                    if (wasDragging) {
                        persistPositions()
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        if (expanded) collapse() else expand()
                    }
                    updateHandleAlpha(animated = true)
                    scheduleAutoCollapse()
                    return true
                }
            }
            return false
        }
    }

    private fun dragTo(x: Float, y: Float, pointerLocalX: Float) {
        val loX = minX()
        val hiX = maxX()
        val loY = minY()
        val hiY = maxY()
        val cy = y.coerceIn(loY.toFloat(), hiY.toFloat())
        val fy = if (hiY > loY) (cy - loY) / (hiY - loY) else 0f
        if (style == Style.FLOATING) {
            val cx = x.coerceIn(loX.toFloat(), hiX.toFloat())
            floatX = if (hiX > loX) (cx - loX) / (hiX - loX) else 0f
            floatY = fy
        } else {
            edgeY = fy
            // Small hysteresis around the centre so the tab does not flicker between edges.
            if (pointerLocalX < width * 0.4f && edgeRight) {
                edgeRight = false
                applyStyleVisuals()
            } else if (pointerLocalX > width * 0.6f && !edgeRight) {
                edgeRight = true
                applyStyleVisuals()
            }
        }
        applyPositions()
    }

    companion object {
        private const val HANDLE_FLOAT_DP = 36
        private const val HANDLE_EDGE_W_DP = 26
        private const val HANDLE_EDGE_H_DP = 76
        private const val AUTO_COLLAPSE_MS = 6000L
        private const val HOVER_LINGER_MS = 900L
    }
}

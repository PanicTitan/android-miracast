package io.github.panictitan.miracast.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.View
import io.github.panictitan.miracast.miracast.UibcClient
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Low-latency in-process input surface for Miracast:
 *  - S-Pen / Stylus (zero-lag hover + draw + pressure + polar->cartesian tilt + barrel/eraser)
 *  - 10-Finger Multi-Touch (atomic zero-throttle batches coalesced lock-free in UibcClient)
 *  - USB / Bluetooth Mouse (API 26+ View.requestPointerCapture relative mode + uncaptured fallback + buttons 1..5 + V/H scroll)
 *  - 1/2-finger Trackpad mode
 */
class MiracastInputView(context: Context) : View(context) {

    interface InputCallbacks {
        fun onStylus(flags: Int, x: Int, y: Int, pressure: Int, tiltX: Int, tiltY: Int, scanTime100Us: Int)
        fun onMultiTouch(points: List<UibcClient.TouchPoint>, scanTime100Us: Int)
        fun onMouse(buttons: Int, dx: Int, dy: Int, vWheel: Int, hWheel: Int)
        fun onMouseCursorNorm(normX: Int, normY: Int) {}
        fun onMouseIdleReleasePenHover() {}
        fun onGamepadAxes(lx: Float, ly: Float, rx: Float, ry: Float, lt: Float, rt: Float, hatX: Float, hatY: Float) {}
        fun onShortcutCombo(mods: Int, hidUsage: Int) {}
        fun onSurfaceTouched() {}
        fun onUserInteraction() {}
        fun onReleaseAllInputs()
        fun onPointerCaptureChanged(captured: Boolean)
        fun onInputLog(level: String, message: String) {}
    }

    var callbacks: InputCallbacks? = null

    var inputMode: String = "pen_palm_reject"
        set(value) {
            if (field != value) {
                field = value
                resetAllLocalInputState(notifyRelease = true)
            }
        }

    var showPenCursor: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            setWillNotDraw(!value)
            if (value) invalidateCursorOnly() else postInvalidate()
        }

    var showAndroidMouseCursor: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyAndroidPointerIcon()
        }

    var autoCaptureMouse: Boolean = true
    var sendAbsoluteMouseNorm: Boolean = false
    var screenFitMode: String = "fit"
    var spenButtonAction: String = "right_click"
    var spenCustomCommandMods: Int = 0
    var spenCustomCommandHidUsage: Int = 0
    var spenPressureCurve: String = PenPressureCurve.PRESET_ID_NORMAL
        set(value) {
            if (field != value) {
                field = value
                penPressureLut = PenPressureCurve.parse(value).buildLut(256)
            }
        }
    var streamInteractive: Boolean = false
        set(value) {
            val prev = field
            field = value
            applyAndroidPointerIcon()
            if (!value) {
                autoCaptureAttemptedThisFocus = false
                setMouseCapture(false)
                resetAllLocalInputState(notifyRelease = false)
            } else if (!prev) {
                autoCaptureAttemptedThisFocus = false
                if (autoCaptureMouse && hasExternalMouseOrTouchpad()) {
                    postDelayed({ maybeAutoCaptureMouse() }, 120L)
                }
            }
        }

    private var videoW = 1920
    private var videoH = 1200

    // Stylus state & watchdog
    private var penInRange = false
    private var penTipDown = false
    private var penEraser = false
    private var lastPenNormX = 0
    private var lastPenNormY = 0
    private var lastPenViewX = -100f
    private var lastPenViewY = -100f
    private var prevCursorViewX = -100f
    private var prevCursorViewY = -100f
    private var lastPenActiveMs = 0L
    private var lastPenDispatchMs = 0L
    private var lastDispatchedPenFlags = -1
    private var lastDispatchedPenPressure = 0
    private var lastPenCurvedPressure01 = 0f
    private var penPressureLut = PenPressureCurve.PRESET_NORMAL.buildLut(256)
    private var prevSpenBarrelHeld = false
    private var spenMiddleHeld = false
    private var lastTouchMoveDispatchMs = 0L

    private val mouseHoverWatchdogRunnable = Runnable {
        if (lastMouseButtons == 0 && !penInRange) {
            callbacks?.onMouseIdleReleasePenHover()
        }
    }

    // Finger multi-touch state (1-based ContactIDs 1..10 so 0 never collides with empty Report 0x13 slots)
    private data class FingerState(val slot: Int, var normX: Int, var normY: Int, var down: Boolean)
    private val activeFingers = LinkedHashMap<Int, FingerState>(10)
    private val freeSlots = ArrayDeque<Int>(10).apply { for (i in 1..10) addLast(i) }

    // Trackpad state
    private data class TrackpadPt(var x: Float, var y: Float, val downMs: Long, var moved: Boolean)
    private val trackpadPts = LinkedHashMap<Int, TrackpadPt>(4)
    private var twoFingerDownMs = 0L

    // Mouse tracking & fractional accumulators (tracked in screen-raw px so window insets never cause jump)
    private var lastMouseRawX = Float.NaN
    private var lastMouseRawY = Float.NaN
    private var lastMouseButtons = 0
    private var autoCaptureAttemptedThisFocus = false
    private var loggedMouseModeForDeviceId = Int.MIN_VALUE
    private val deviceHasRelAxis = HashMap<Int, Boolean>(4)
    private var captureRetryPosted = false
    private val viewScreenLoc = IntArray(2)
    private var mouseFracX = 0f
    private var mouseFracY = 0f
    private var scrollFracV = 0f
    private var scrollFracH = 0f

    // Cursor circular progress-bar paints (zero per-frame allocations in onDraw)
    private val penArcRect = RectF()
    private val penTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2.1f
        color = Color.argb(90, 56, 189, 248)
    }
    private val penProgressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2.6f
        strokeCap = Paint.Cap.ROUND
        color = Color.rgb(56, 189, 248)
    }
    private val penDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.rgb(56, 189, 248)
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusable = View.FOCUSABLE
            defaultFocusHighlightEnabled = false
            setOnCapturedPointerListener { _, ev ->
                handleCapturedPointerEvent(ev)
            }
        }
        setWillNotDraw(!showPenCursor)
        applyAndroidPointerIcon()
    }

    private fun applyAndroidPointerIcon() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            pointerIcon = if (showAndroidMouseCursor || !streamInteractive) {
                null
            } else {
                PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
            }
        }
    }

    override fun onResolvePointerIcon(event: MotionEvent, pointerIndex: Int): PointerIcon? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && !showAndroidMouseCursor && streamInteractive) {
            return PointerIcon.getSystemIcon(context, PointerIcon.TYPE_NULL)
        }
        return super.onResolvePointerIcon(event, pointerIndex)
    }

    fun setVideoSize(width: Int, height: Int) {
        if (width > 16 && height > 16) {
            videoW = width
            videoH = height
        }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        getLocationOnScreen(viewScreenLoc)
    }

    fun hasMouseCapture(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && hasPointerCapture()

    fun setMouseCapture(enable: Boolean): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        if (enable) {
            if (!isAttachedToWindow || !hasWindowFocus()) {
                callbacks?.onInputLog(
                    "DEBUG",
                    "Mouse capture deferred: attached=$isAttachedToWindow, winFocus=${hasWindowFocus()}, vis=$visibility"
                )
                return false
            }
            val alreadyFocused = hasFocus()
            if (!alreadyFocused) {
                requestFocus()
                requestFocusFromTouch()
            }
            if (!hasPointerCapture()) {
                callbacks?.onInputLog(
                    "INFO",
                    "Requesting mouse pointer capture (attached=$isAttachedToWindow, focus=${hasFocus()}, winFocus=${hasWindowFocus()}, vis=$visibility)"
                )
                requestPointerCapture()
                if (!alreadyFocused && !hasPointerCapture() && !captureRetryPosted) {
                    captureRetryPosted = true
                    postDelayed({
                        captureRetryPosted = false
                        if (streamInteractive && autoCaptureMouse && isAttachedToWindow && hasWindowFocus() && !hasPointerCapture()) {
                            if (!hasFocus()) {
                                requestFocus()
                                requestFocusFromTouch()
                            }
                            requestPointerCapture()
                        }
                    }, 40L)
                }
            }
        } else {
            captureRetryPosted = false
            if (hasPointerCapture()) {
                releasePointerCapture()
            }
        }
        return hasPointerCapture()
    }

    private fun hasExternalMouseOrTouchpad(): Boolean {
        return runCatching {
            for (id in InputDevice.getDeviceIds()) {
                val dev = InputDevice.getDevice(id) ?: continue
                val src = dev.sources
                if ((src and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
                    (src and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
                ) {
                    return true
                }
            }
            false
        }.getOrDefault(false)
    }

    private fun isMouseOrTouchpadEvent(event: MotionEvent): Boolean {
        val tool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        val relMouse = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            event.isFromSource(InputDevice.SOURCE_MOUSE_RELATIVE)
        return tool == MotionEvent.TOOL_TYPE_MOUSE ||
            event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            relMouse ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
    }

    fun resetAllLocalInputState(notifyRelease: Boolean = true) {
        removeCallbacks(mouseHoverWatchdogRunnable)
        val wasPenVisible = penInRange
        penInRange = false
        penTipDown = false
        penEraser = false
        lastPenDispatchMs = 0L
        lastDispatchedPenFlags = -1
        lastDispatchedPenPressure = 0
        prevSpenBarrelHeld = false
        if (spenMiddleHeld) {
            spenMiddleHeld = false
            callbacks?.onMouse(0, 0, 0, 0, 0)
        }
        lastTouchMoveDispatchMs = 0L
        lastPenCurvedPressure01 = 0f
        activeFingers.clear()
        freeSlots.clear()
        for (i in 1..10) freeSlots.addLast(i)
        trackpadPts.clear()
        lastMouseRawX = Float.NaN
        lastMouseRawY = Float.NaN
        lastMouseButtons = 0
        autoCaptureAttemptedThisFocus = false
        loggedMouseModeForDeviceId = Int.MIN_VALUE
        deviceHasRelAxis.clear()
        captureRetryPosted = false
        mouseFracX = 0f
        mouseFracY = 0f
        scrollFracV = 0f
        scrollFracH = 0f
        if (showPenCursor && wasPenVisible) invalidateCursorOnly()
        if (notifyRelease) {
            callbacks?.onReleaseAllInputs()
        }
    }

    @SuppressLint("NewApi")
    override fun onPointerCaptureChange(hasCapture: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            super.onPointerCaptureChange(hasCapture)
        }
        lastMouseRawX = Float.NaN
        lastMouseRawY = Float.NaN
        mouseFracX = 0f
        mouseFracY = 0f
        scrollFracV = 0f
        scrollFracH = 0f
        callbacks?.onInputLog(
            "INFO",
            "Mouse pointer capture changed: captured=$hasCapture (focus=${hasFocus()}, winFocus=${hasWindowFocus()})"
        )
        callbacks?.onPointerCaptureChanged(hasCapture)
    }

    fun maybeAutoCaptureMouse(force: Boolean = false) {
        if (!autoCaptureMouse || !streamInteractive || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (hasPointerCapture() || !isAttachedToWindow || !hasWindowFocus()) return
        if (!force && autoCaptureAttemptedThisFocus) return
        autoCaptureAttemptedThisFocus = true
        setMouseCapture(true)
    }

    override fun onFocusChanged(
        gainFocus: Boolean,
        direction: Int,
        previouslyFocusedRect: android.graphics.Rect?
    ) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        if (gainFocus && streamInteractive && autoCaptureMouse && hasWindowFocus() && !hasMouseCapture() && hasExternalMouseOrTouchpad()) {
            post { maybeAutoCaptureMouse(force = false) }
        }
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) {
            resetAllLocalInputState(notifyRelease = true)
        } else {
            autoCaptureAttemptedThisFocus = false
            if (streamInteractive && autoCaptureMouse && hasExternalMouseOrTouchpad()) {
                postDelayed({ maybeAutoCaptureMouse(force = false) }, 80L)
            }
        }
    }

    private fun handleCapturedPointerEvent(event: MotionEvent): Boolean {
        val source = event.source
        if ((source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE ||
            (source and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE ||
            (source and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD ||
            (event.pointerCount > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE)
        ) {
            forceReleasePenBeforeOtherInput()
            handleCapturedMouseEvent(event)
            return true
        }
        return false
    }

    @SuppressLint("NewApi")
    override fun onCapturedPointerEvent(event: MotionEvent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return handleCapturedPointerEvent(event)
    }

    @SuppressLint("NewApi")
    override fun dispatchCapturedPointerEvent(event: MotionEvent): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false
        }
        if (handleCapturedPointerEvent(event)) {
            return true
        }
        return super.dispatchCapturedPointerEvent(event)
    }

    /**
     * Entrypoint for [MainActivity.dispatchGenericMotionEvent] using consistent screen coordinates
     * so window insets or overlays never shift uncaptured mouse deltas.
     */
    fun handleActivityMouseMotionEvent(event: MotionEvent): Boolean {
        if (!isMouseOrTouchpadEvent(event)) return false
        val act = event.actionMasked
        if (act == MotionEvent.ACTION_BUTTON_PRESS) {
            maybeAutoCaptureMouse(force = true)
        }
        forceReleasePenBeforeOtherInput()
        val isHoverAction = (act == MotionEvent.ACTION_HOVER_ENTER ||
            act == MotionEvent.ACTION_HOVER_MOVE ||
            act == MotionEvent.ACTION_HOVER_EXIT)
        handleUncapturedMouseEvent(event, isHover = isHoverAction)
        return true
    }

    /**
     * Entrypoint for [MainActivity.dispatchTouchEvent] when an uncaptured external mouse clicks/drags
     * during active streaming, keeping mouse clicks inside the stream instead of triggering tablet UI.
     */
    fun handleActivityMouseTouchEvent(event: MotionEvent): Boolean {
        if (!isMouseOrTouchpadEvent(event)) return false
        val act = event.actionMasked
        if (act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_BUTTON_PRESS) {
            maybeAutoCaptureMouse(force = true)
        }
        forceReleasePenBeforeOtherInput()
        handleUncapturedMouseEvent(event, isHover = false)
        return true
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        callbacks?.onUserInteraction()
        val ptrTool = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
        if (ptrTool == MotionEvent.TOOL_TYPE_STYLUS || ptrTool == MotionEvent.TOOL_TYPE_ERASER) {
            if (inputMode != "trackpad") {
                handleStylusEvent(event, isHover = true)
                return true
            }
        }
        if (isMouseOrTouchpadEvent(event)) {
            forceReleasePenBeforeOtherInput()
            handleUncapturedMouseEvent(event, isHover = true)
            return true
        }
        return super.onHoverEvent(event)
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        callbacks?.onUserInteraction()
        if ((event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
        ) {
            if (handleJoystickMotionEvent(event)) return true
        }
        if (isMouseOrTouchpadEvent(event)) {
            val act = event.actionMasked
            if (act == MotionEvent.ACTION_BUTTON_PRESS) {
                maybeAutoCaptureMouse(force = true)
            }
            forceReleasePenBeforeOtherInput()
            val isHoverAction = (act == MotionEvent.ACTION_HOVER_ENTER ||
                act == MotionEvent.ACTION_HOVER_MOVE ||
                act == MotionEvent.ACTION_HOVER_EXIT)
            handleUncapturedMouseEvent(event, isHover = isHoverAction)
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    fun handleJoystickMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_MOVE) return false
        val dev = event.device
        val lx = event.getAxisValue(MotionEvent.AXIS_X)
        val ly = event.getAxisValue(MotionEvent.AXIS_Y)
        val rx = if (dev == null || dev.getMotionRange(MotionEvent.AXIS_Z) != null) {
            event.getAxisValue(MotionEvent.AXIS_Z)
        } else {
            event.getAxisValue(MotionEvent.AXIS_RX)
        }
        val ry = if (dev == null || dev.getMotionRange(MotionEvent.AXIS_RZ) != null) {
            event.getAxisValue(MotionEvent.AXIS_RZ)
        } else {
            event.getAxisValue(MotionEvent.AXIS_RY)
        }
        val lt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_LTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_BRAKE)
        )
        val rt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        )
        val hatX = event.getAxisValue(MotionEvent.AXIS_HAT_X)
        val hatY = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
        callbacks?.onGamepadAxes(lx, ly, rx, ry, lt, rt, hatX, hatY)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        callbacks?.onUserInteraction()
        if (action == MotionEvent.ACTION_DOWN) {
            callbacks?.onSurfaceTouched()
        }
        val idx = event.actionIndex.coerceIn(0, (event.pointerCount - 1).coerceAtLeast(0))
        val toolType = if (event.pointerCount > 0) event.getToolType(idx) else MotionEvent.TOOL_TYPE_UNKNOWN

        // Primary check: S-Pen / Eraser even if multiple pointers exist
        if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER || hasStylusPointer(event)) {
            if (inputMode == "trackpad") return true
            handleStylusEvent(event, isHover = false)
            return true
        }

        // External USB/BT Mouse or Keyboard Folio Trackpad click/drag (when not captured by PointerCapture)
        if (isMouseOrTouchpadEvent(event)) {
            val forceCapture = (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_BUTTON_PRESS)
            maybeAutoCaptureMouse(force = forceCapture)
            forceReleasePenBeforeOtherInput()
            handleUncapturedMouseEvent(event, isHover = false)
            return true
        }

        // Finger input modes
        if (inputMode == "trackpad") {
            handleTrackpadTouch(event)
            return true
        }
        if (inputMode == "pen_only") {
            if (action == MotionEvent.ACTION_DOWN) {
                forceReleasePenOutOfRange()
            }
            return true
        }

        val now = SystemClock.uptimeMillis()
        if (penInRange && ((!penTipDown && now - lastPenActiveMs >= 300L) || (now - lastPenActiveMs >= 1500L))) {
            forceReleasePenOutOfRange()
        }
        if (inputMode == "pen_palm_reject" &&
            (penInRange || (now - lastPenActiveMs < PALM_REJECT_WINDOW_MS))
        ) {
            if (activeFingers.isNotEmpty() && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) {
                handleFingerTouch(event)
            }
            return true
        }

        // Finger is deliberately touching outside palm rejection -> guarantee pen InRange=0 first
        forceReleasePenBeforeOtherInput()
        handleFingerTouch(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!showPenCursor || !penInRange || lastPenViewX < 0f || lastPenViewY < 0f) return
        val d = resources.displayMetrics.density
        val baseColor = if (penEraser) Color.rgb(244, 114, 182) else Color.rgb(56, 189, 248)
        val radius = 13f * d
        penArcRect.set(
            lastPenViewX - radius,
            lastPenViewY - radius,
            lastPenViewX + radius,
            lastPenViewY + radius
        )
        if (penTipDown) {
            penTrackPaint.color = Color.argb(72, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            canvas.drawOval(penArcRect, penTrackPaint)
            penProgressPaint.color = baseColor
            val sweep = lastPenCurvedPressure01.coerceIn(0.02f, 1.0f) * 360f
            canvas.drawArc(penArcRect, -90f, sweep, false, penProgressPaint)
            penDotPaint.color = baseColor
            canvas.drawCircle(lastPenViewX, lastPenViewY, 2.2f * d, penDotPaint)
        } else {
            penTrackPaint.color = Color.argb(125, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            canvas.drawCircle(lastPenViewX, lastPenViewY, radius, penTrackPaint)
            penDotPaint.color = Color.argb(180, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
            canvas.drawCircle(lastPenViewX, lastPenViewY, 1.7f * d, penDotPaint)
        }
    }

    private fun hasStylusPointer(ev: MotionEvent): Boolean {
        for (i in 0 until ev.pointerCount) {
            val t = ev.getToolType(i)
            if (t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER) return true
        }
        return false
    }

    private fun findStylusPointerIndex(ev: MotionEvent): Int {
        for (i in 0 until ev.pointerCount) {
            val t = ev.getToolType(i)
            if (t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER) return i
        }
        return -1
    }

    private fun handleStylusEvent(ev: MotionEvent, isHover: Boolean) {
        val pIdx = findStylusPointerIndex(ev)
        if (pIdx < 0) return
        val action = ev.actionMasked
        val leaving = (action == MotionEvent.ACTION_HOVER_EXIT || action == MotionEvent.ACTION_CANCEL)

        // Dispatch latest stylus sample only so batched historical points never flood UIBC or UI draw
        dispatchStylusSample(
            viewX = ev.getX(pIdx),
            viewY = ev.getY(pIdx),
            pressure01 = ev.getPressure(pIdx),
            tiltRad = ev.getAxisValue(MotionEvent.AXIS_TILT, pIdx),
            orientRad = ev.getAxisValue(MotionEvent.AXIS_ORIENTATION, pIdx),
            toolType = ev.getToolType(pIdx),
            buttonState = ev.buttonState,
            isHover = isHover,
            isUp = (action == MotionEvent.ACTION_UP),
            leaving = leaving,
            eventTimeMs = ev.eventTime
        )
    }

    private fun dispatchStylusSample(
        viewX: Float,
        viewY: Float,
        pressure01: Float,
        tiltRad: Float,
        orientRad: Float,
        toolType: Int,
        buttonState: Int,
        isHover: Boolean,
        isUp: Boolean,
        leaving: Boolean,
        eventTimeMs: Long
    ) {
        val (nx, ny) = mapToHidNorm(viewX, viewY)

        val rawBarrel = ((buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) ||
            ((buttonState and MotionEvent.BUTTON_SECONDARY) != 0)
        var eraserMode = (toolType == MotionEvent.TOOL_TYPE_ERASER) ||
            ((buttonState and MotionEvent.BUTTON_STYLUS_SECONDARY) != 0)
        var barrel = false
        val inRange = !leaving
        val barrelActiveNow = inRange && rawBarrel
        when {
            spenButtonAction == "eraser" -> {
                if (barrelActiveNow) eraserMode = true
            }
            spenButtonAction == "middle_click" -> {
                if (barrelActiveNow != spenMiddleHeld) {
                    spenMiddleHeld = barrelActiveNow
                    callbacks?.onMouse(if (barrelActiveNow) 0x04 else 0, 0, 0, 0, 0)
                }
            }
            spenButtonAction == "undo" -> {
                if (barrelActiveNow && !prevSpenBarrelHeld) {
                    callbacks?.onShortcutCombo(0x01, 0x1D)
                }
            }
            spenButtonAction.startsWith("custom_") -> {
                if (barrelActiveNow && !prevSpenBarrelHeld && (spenCustomCommandMods != 0 || spenCustomCommandHidUsage != 0)) {
                    callbacks?.onShortcutCombo(spenCustomCommandMods, spenCustomCommandHidUsage)
                }
            }
            else -> barrel = barrelActiveNow
        }
        if (spenButtonAction != "middle_click" && spenMiddleHeld) {
            spenMiddleHeld = false
            callbacks?.onMouse(0, 0, 0, 0, 0)
        }
        prevSpenBarrelHeld = barrelActiveNow

        val tip = !leaving && !isUp && !isHover
        val curvedPressure = PenPressureCurve.evaluateLut(penPressureLut, pressure01)
        lastPenCurvedPressure01 = if (tip) curvedPressure else 0f
        val hidPressure = if (tip) ((curvedPressure.coerceIn(0.02f, 1.0f)) * 4095f).roundToInt() else 0

        val flags = (if (tip) 1 else 0) or
            (if (barrel) 2 else 0) or
            (if (eraserMode) 4 else 0) or
            (if (eraserMode && tip) 8 else 0) or
            (if (inRange) 16 else 0)

        val now = SystemClock.uptimeMillis()
        if (!isUp && !leaving && flags == lastDispatchedPenFlags) {
            // Pen draw (tip=true) keeps a fine 2-unit deadband & 8 ms cadence (~125 Hz) for instant strokes,
            // while Pen hover (!tip) uses a 10-unit deadband & 16 ms cadence (60 Hz) so 240 Hz EMR hover noise
            // never floods upstream Wi-Fi Direct or Windows vhf.sys.
            val deadband = if (tip) 2 else 10
            val minIntervalMs = if (tip) 8L else 16L
            val smallMove = abs(nx - lastPenNormX) < deadband && abs(ny - lastPenNormY) < deadband
            val smallPressure = !tip || abs(hidPressure - lastDispatchedPenPressure) < 32
            val tooSoon = (now - lastPenDispatchMs) < minIntervalMs && (!tip || smallPressure)
            if (smallMove && smallPressure) {
                return
            }
            if (tooSoon) {
                return
            }
        }

        lastPenNormX = nx
        lastPenNormY = ny
        lastPenViewX = viewX
        lastPenViewY = viewY

        val sinTilt = sin(tiltRad.toDouble())
        val cosTilt = cos(tiltRad.toDouble()).coerceAtLeast(0.0001)
        val tiltXDeg = Math.toDegrees(atan2(sin(orientRad.toDouble()) * sinTilt, cosTilt))
        val tiltYDeg = Math.toDegrees(atan2(-cos(orientRad.toDouble()) * sinTilt, cosTilt))
        val tx = (tiltXDeg * 100.0).roundToInt().coerceIn(-9000, 9000)
        val ty = (tiltYDeg * 100.0).roundToInt().coerceIn(-9000, 9000)

        penInRange = inRange
        penTipDown = tip
        penEraser = eraserMode
        if (inRange) {
            lastPenActiveMs = now
        } else {
            penTipDown = false
        }

        lastPenDispatchMs = now
        lastDispatchedPenFlags = if (inRange) flags else -1
        lastDispatchedPenPressure = hidPressure
        callbacks?.onStylus(flags, nx, ny, hidPressure, tx, ty, toScanTime100Us(eventTimeMs))
        if (showPenCursor) {
            invalidateCursorOnly()
        }
    }

    private fun forceReleasePenOutOfRange() {
        if (!penInRange) return
        penInRange = false
        penTipDown = false
        lastDispatchedPenFlags = -1
        lastDispatchedPenPressure = 0
        lastPenCurvedPressure01 = 0f
        callbacks?.onStylus(0, lastPenNormX, lastPenNormY, 0, 0, 0, toScanTime100Us(SystemClock.uptimeMillis()))
        if (showPenCursor) {
            invalidateCursorOnly()
        }
    }

    private fun forceReleasePenBeforeOtherInput() {
        if (penInRange) {
            forceReleasePenOutOfRange()
        }
    }

    private fun isFingerTool(toolType: Int): Boolean =
        toolType == MotionEvent.TOOL_TYPE_FINGER || toolType == MotionEvent.TOOL_TYPE_UNKNOWN

    private fun handleFingerTouch(ev: MotionEvent) {
        val action = ev.actionMasked
        val actionIdx = ev.actionIndex.coerceIn(0, (ev.pointerCount - 1).coerceAtLeast(0))
        val scanTime = toScanTime100Us(ev.eventTime)

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (action == MotionEvent.ACTION_DOWN && activeFingers.isNotEmpty()) {
                    for (entry in activeFingers.values) entry.down = false
                    dispatchFingerBatch(scanTime)
                    activeFingers.clear()
                    freeSlots.clear()
                    for (i in 1..10) freeSlots.addLast(i)
                }
                if (ev.pointerCount > 0 && !isFingerTool(ev.getToolType(actionIdx))) return
                val pid = ev.getPointerId(actionIdx)
                if (!activeFingers.containsKey(pid) && freeSlots.isNotEmpty()) {
                    val slot = freeSlots.removeFirst()
                    val (nx, ny) = mapToHidNorm(ev.getX(actionIdx), ev.getY(actionIdx))
                    activeFingers[pid] = FingerState(slot, nx, ny, down = true)
                    lastTouchMoveDispatchMs = ev.eventTime
                    dispatchFingerBatch(scanTime)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                var movedOverThreshold = false
                var vanished: ArrayList<Int>? = null
                for ((pid, entry) in activeFingers) {
                    if (ev.findPointerIndex(pid) < 0) {
                        entry.down = false
                        (vanished ?: ArrayList<Int>(4).also { vanished = it }).add(pid)
                    }
                }
                val nowMs = ev.eventTime
                val intervalElapsed = (nowMs - lastTouchMoveDispatchMs) >= 14L
                val updates = ArrayList<Triple<FingerState, Int, Int>>(ev.pointerCount)
                for (i in 0 until ev.pointerCount) {
                    if (!isFingerTool(ev.getToolType(i))) continue
                    val pid = ev.getPointerId(i)
                    val entry = activeFingers[pid] ?: continue
                    val (nx, ny) = mapToHidNorm(ev.getX(i), ev.getY(i))
                    if (abs(nx - entry.normX) >= 10 || abs(ny - entry.normY) >= 10) {
                        movedOverThreshold = true
                    }
                    updates.add(Triple(entry, nx, ny))
                }
                if (vanished != null || (movedOverThreshold && intervalElapsed)) {
                    for ((entry, nx, ny) in updates) {
                        entry.normX = nx
                        entry.normY = ny
                        entry.down = true
                    }
                    lastTouchMoveDispatchMs = nowMs
                    dispatchFingerBatch(scanTime)
                }
                vanished?.forEach { pid ->
                    activeFingers.remove(pid)?.let { freeSlots.addLast(it.slot) }
                }
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val pid = ev.getPointerId(actionIdx)
                val removing = activeFingers[pid]
                if (removing != null) {
                    val (nx, ny) = mapToHidNorm(ev.getX(actionIdx), ev.getY(actionIdx))
                    removing.normX = nx
                    removing.normY = ny
                    removing.down = false
                    dispatchFingerBatch(scanTime)
                    activeFingers.remove(pid)
                    freeSlots.addLast(removing.slot)
                }
                if (action == MotionEvent.ACTION_UP && activeFingers.isNotEmpty()) {
                    for (entry in activeFingers.values) entry.down = false
                    dispatchFingerBatch(scanTime)
                    activeFingers.clear()
                    freeSlots.clear()
                    for (i in 1..10) freeSlots.addLast(i)
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                if (activeFingers.isNotEmpty()) {
                    for (entry in activeFingers.values) {
                        entry.down = false
                    }
                    dispatchFingerBatch(scanTime)
                    activeFingers.clear()
                    freeSlots.clear()
                    for (i in 1..10) freeSlots.addLast(i)
                }
            }
        }
    }

    private fun dispatchFingerBatch(scanTime: Int) {
        if (activeFingers.isEmpty()) return
        val pts = ArrayList<UibcClient.TouchPoint>(activeFingers.size)
        for (f in activeFingers.values) {
            pts.add(
                UibcClient.TouchPoint(
                    slotId = f.slot,
                    tipDown = f.down,
                    confidence = true,
                    normX = f.normX,
                    normY = f.normY,
                    width = 180
                )
            )
        }
        callbacks?.onMultiTouch(pts, scanTime)
    }

    private fun extractMouseButtons(ev: MotionEvent): Int {
        var state = ev.buttonState
        val ab = ev.actionButton
        if (ab != 0) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_BUTTON_PRESS -> state = state or ab
                MotionEvent.ACTION_BUTTON_RELEASE -> state = state and ab.inv()
            }
        }
        return state and 0x1F
    }

    private fun handleCapturedMouseEvent(ev: MotionEvent) {
        val action = ev.actionMasked
        val buttons = if (action == MotionEvent.ACTION_CANCEL) 0 else extractMouseButtons(ev)

        var rawDx = 0f
        var rawDy = 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            for (h in 0 until ev.historySize) {
                rawDx += ev.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, 0, h)
                rawDy += ev.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, 0, h)
            }
            rawDx += ev.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
            rawDy += ev.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        }
        // Fall back to ev.x/ev.y on MOVE/HOVER_MOVE when Pointer Capture is active or source is SOURCE_MOUSE_RELATIVE;
        // never use ev.x/ev.y on clicks or scroll because Android may populate view coordinates.
        val isCapturedRelSource = hasMouseCapture() ||
            ((ev.source and InputDevice.SOURCE_MOUSE_RELATIVE) == InputDevice.SOURCE_MOUSE_RELATIVE)
        val isRelMove = isCapturedRelSource &&
            (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_HOVER_MOVE)
        if (rawDx == 0f && rawDy == 0f && isRelMove) {
            for (h in 0 until ev.historySize) {
                rawDx += ev.getHistoricalX(0, h)
                rawDy += ev.getHistoricalY(0, h)
            }
            rawDx += ev.x
            rawDy += ev.y
        }

        mouseFracX += rawDx
        mouseFracY += rawDy
        val relX = mouseFracX.roundToInt()
        val relY = mouseFracY.roundToInt()
        mouseFracX -= relX
        mouseFracY -= relY

        var vw = 0
        var hw = 0
        if (action == MotionEvent.ACTION_SCROLL) {
            scrollFracV += ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
            scrollFracH += ev.getAxisValue(MotionEvent.AXIS_HSCROLL)
            vw = scrollFracV.roundToInt()
            hw = scrollFracH.roundToInt()
            scrollFracV -= vw
            scrollFracH -= hw
        }

        if (relX != 0 || relY != 0 || buttons != lastMouseButtons || vw != 0 || hw != 0) {
            lastMouseButtons = buttons
            dispatchMouseChunked(buttons, relX, relY, vw, hw)
        }
    }

    private fun handleUncapturedMouseEvent(ev: MotionEvent, isHover: Boolean) {
        val action = ev.actionMasked
        val buttons = extractMouseButtons(ev)
        val rawX = ev.rawX
        val rawY = ev.rawY
        if (action == MotionEvent.ACTION_HOVER_ENTER) {
            lastMouseRawX = rawX
            lastMouseRawY = rawY
            mouseFracX = 0f
            mouseFracY = 0f
            return
        }
        if (action == MotionEvent.ACTION_HOVER_EXIT) {
            lastMouseRawX = Float.NaN
            lastMouseRawY = Float.NaN
            mouseFracX = 0f
            mouseFracY = 0f
            return
        }
        if (action == MotionEvent.ACTION_CANCEL) {
            lastMouseRawX = Float.NaN
            lastMouseRawY = Float.NaN
            mouseFracX = 0f
            mouseFracY = 0f
            if (lastMouseButtons != 0) {
                lastMouseButtons = 0
                callbacks?.onMouse(0, 0, 0, 0, 0)
            }
            return
        }

        val devId = ev.deviceId
        var relSumX = 0f
        var relSumY = 0f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            for (h in 0 until ev.historySize) {
                relSumX += ev.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_X, 0, h)
                relSumY += ev.getHistoricalAxisValue(MotionEvent.AXIS_RELATIVE_Y, 0, h)
            }
            relSumX += ev.getAxisValue(MotionEvent.AXIS_RELATIVE_X)
            relSumY += ev.getAxisValue(MotionEvent.AXIS_RELATIVE_Y)
        }
        val cachedRel = deviceHasRelAxis[devId]
        val useRelAxis = when {
            cachedRel == true -> true
            abs(relSumX) > 0.001f || abs(relSumY) > 0.001f -> {
                deviceHasRelAxis[devId] = true
                true
            }
            cachedRel != null -> cachedRel
            else -> {
                val hasRange = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
                    ev.device?.getMotionRange(MotionEvent.AXIS_RELATIVE_X, ev.source) != null
                deviceHasRelAxis[devId] = hasRange
                hasRange
            }
        }
        if (loggedMouseModeForDeviceId != devId) {
            loggedMouseModeForDeviceId = devId
            callbacks?.onInputLog(
                "INFO",
                "Mouse input active ('${ev.device?.name ?: "unknown"}', relAxis=$useRelAxis, captured=${hasMouseCapture()})"
            )
        }

        // Compute deltas strictly from ONE coordinate space per device (never alternate
        // AXIS_RELATIVE_X and rawX - lastMouseRawX between consecutive frames).
        val dx: Int
        val dy: Int
        if (useRelAxis) {
            mouseFracX += relSumX
            mouseFracY += relSumY
            dx = mouseFracX.roundToInt()
            dy = mouseFracY.roundToInt()
            mouseFracX -= dx
            mouseFracY -= dy
        } else if (!lastMouseRawX.isNaN() && !lastMouseRawY.isNaN()) {
            mouseFracX += (rawX - lastMouseRawX)
            mouseFracY += (rawY - lastMouseRawY)
            dx = mouseFracX.roundToInt()
            dy = mouseFracY.roundToInt()
            mouseFracX -= dx
            mouseFracY -= dy
        } else {
            dx = 0
            dy = 0
        }
        lastMouseRawX = rawX
        lastMouseRawY = rawY
        if (sendAbsoluteMouseNorm) {
            val (normX, normY) = mapToHidNorm(rawX - viewScreenLoc[0], rawY - viewScreenLoc[1])
            callbacks?.onMouseCursorNorm(normX, normY)
        }

        var vw = 0
        var hw = 0
        if (action == MotionEvent.ACTION_SCROLL) {
            scrollFracV += ev.getAxisValue(MotionEvent.AXIS_VSCROLL)
            scrollFracH += ev.getAxisValue(MotionEvent.AXIS_HSCROLL)
            vw = scrollFracV.roundToInt()
            hw = scrollFracH.roundToInt()
            scrollFracV -= vw
            scrollFracH -= hw
        }

        if (dx != 0 || dy != 0 || buttons != lastMouseButtons || vw != 0 || hw != 0) {
            lastMouseButtons = buttons
            dispatchMouseChunked(buttons, dx, dy, vw, hw)
        }
    }

    private fun dispatchMouseChunked(buttons: Int, totalDx: Int, totalDy: Int, vw: Int, hw: Int) {
        var remX = totalDx
        var remY = totalDy
        var remVw = vw
        var remHw = hw
        var guard = 0
        do {
            val stepX = remX.coerceIn(-127, 127)
            val stepY = remY.coerceIn(-127, 127)
            val stepVw = remVw.coerceIn(-127, 127)
            val stepHw = remHw.coerceIn(-127, 127)
            callbacks?.onMouse(buttons, stepX, stepY, stepVw, stepHw)
            remX -= stepX
            remY -= stepY
            remVw -= stepVw
            remHw -= stepHw
            guard++
        } while ((remX != 0 || remY != 0 || remVw != 0 || remHw != 0) && guard < 12)

        if (penInRange) {
            removeCallbacks(mouseHoverWatchdogRunnable)
            if (buttons == 0) {
                postDelayed(mouseHoverWatchdogRunnable, 240L)
            }
        }
    }

    private fun handleTrackpadTouch(ev: MotionEvent) {
        val action = ev.actionMasked
        val actionIdx = ev.actionIndex
        val now = SystemClock.uptimeMillis()

        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val pid = ev.getPointerId(actionIdx)
                trackpadPts[pid] = TrackpadPt(ev.getX(actionIdx), ev.getY(actionIdx), now, moved = false)
                if (trackpadPts.size == 2) {
                    twoFingerDownMs = now
                }
            }

            MotionEvent.ACTION_MOVE -> {
                var sumDx = 0f
                var sumDy = 0f
                var count = 0
                for (i in 0 until ev.pointerCount) {
                    val pid = ev.getPointerId(i)
                    val pt = trackpadPts[pid] ?: continue
                    val nx = ev.getX(i)
                    val ny = ev.getY(i)
                    val ddx = nx - pt.x
                    val ddy = ny - pt.y
                    if (abs(ddx) > 3f || abs(ddy) > 3f) pt.moved = true
                    pt.x = nx
                    pt.y = ny
                    sumDx += ddx
                    sumDy += ddy
                    count++
                }
                if (count >= 2) {
                    val avgX = sumDx / count
                    val avgY = sumDy / count
                    val vw = (-avgY / 10f).roundToInt()
                    val hw = (-avgX / 10f).roundToInt()
                    if (vw != 0 || hw != 0) callbacks?.onMouse(0, 0, 0, vw, hw)
                } else if (count == 1) {
                    val dx = (sumDx * 1.4f).roundToInt()
                    val dy = (sumDy * 1.4f).roundToInt()
                    if (dx != 0 || dy != 0) dispatchMouseChunked(0, dx, dy, 0, 0)
                }
            }

            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                val pid = ev.getPointerId(actionIdx)
                val pt = trackpadPts[pid]
                if (trackpadPts.size == 2 && (now - twoFingerDownMs < 260L)) {
                    callbacks?.onMouse(2, 0, 0, 0, 0)
                    postDelayed({ callbacks?.onMouse(0, 0, 0, 0, 0) }, 22L)
                } else if (trackpadPts.size == 1 && pt != null && !pt.moved && (now - pt.downMs < 220L)) {
                    callbacks?.onMouse(1, 0, 0, 0, 0)
                    postDelayed({ callbacks?.onMouse(0, 0, 0, 0, 0) }, 22L)
                }
                trackpadPts.remove(pid)
            }

            MotionEvent.ACTION_CANCEL -> {
                trackpadPts.clear()
            }
        }
    }

    private fun mapToHidNorm(viewX: Float, viewY: Float): Pair<Int, Int> {
        val vw = width.coerceAtLeast(1).toFloat()
        val vh = height.coerceAtLeast(1).toFloat()
        val sw = videoW.coerceAtLeast(16).toFloat()
        val sh = videoH.coerceAtLeast(16).toFloat()
        val drawW: Float
        val drawH: Float
        when (screenFitMode) {
            "stretch" -> {
                drawW = vw
                drawH = vh
            }
            "fill" -> {
                val scale = maxOf(vw / sw, vh / sh)
                drawW = (sw * scale).coerceAtLeast(1f)
                drawH = (sh * scale).coerceAtLeast(1f)
            }
            else -> {
                val scale = minOf(vw / sw, vh / sh)
                drawW = (sw * scale).coerceAtLeast(1f)
                drawH = (sh * scale).coerceAtLeast(1f)
            }
        }
        val left = (vw - drawW) * 0.5f
        val top = (vh - drawH) * 0.5f
        val nx = (((viewX - left) / drawW) * 32767f).roundToInt().coerceIn(0, 32767)
        val ny = (((viewY - top) / drawH) * 32767f).roundToInt().coerceIn(0, 32767)
        return nx to ny
    }

    private fun toScanTime100Us(eventTimeMs: Long): Int =
        ((eventTimeMs * 10L) and 0xFFFFL).toInt()

    @Suppress("DEPRECATION")
    private fun invalidateCursorOnly() {
        val pad = (20f * resources.displayMetrics.density).roundToInt().coerceAtLeast(24)
        val hasPrev = prevCursorViewX >= 0f && prevCursorViewY >= 0f
        val hasCur = lastPenViewX >= 0f && lastPenViewY >= 0f
        if (!hasPrev && !hasCur) {
            postInvalidate()
        } else {
            val l = (when {
                hasPrev && hasCur -> minOf(prevCursorViewX, lastPenViewX)
                hasCur -> lastPenViewX
                else -> prevCursorViewX
            } - pad).toInt().coerceAtLeast(0)
            val t = (when {
                hasPrev && hasCur -> minOf(prevCursorViewY, lastPenViewY)
                hasCur -> lastPenViewY
                else -> prevCursorViewY
            } - pad).toInt().coerceAtLeast(0)
            val r = (when {
                hasPrev && hasCur -> maxOf(prevCursorViewX, lastPenViewX)
                hasCur -> lastPenViewX
                else -> prevCursorViewX
            } + pad).toInt().coerceAtMost(width.coerceAtLeast(pad))
            val b = (when {
                hasPrev && hasCur -> maxOf(prevCursorViewY, lastPenViewY)
                hasCur -> lastPenViewY
                else -> prevCursorViewY
            } + pad).toInt().coerceAtMost(height.coerceAtLeast(pad))
            postInvalidate(l, t, r, b)
        }
        prevCursorViewX = if (penInRange) lastPenViewX else -100f
        prevCursorViewY = if (penInRange) lastPenViewY else -100f
    }

    companion object {
        private const val PALM_REJECT_WINDOW_MS = 80L
    }
}

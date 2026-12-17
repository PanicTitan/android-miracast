package io.github.panictitan.miracast.miracast

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * UIBC (User Input Back Channel) TCP client supporting BOTH:
 *  - HIDC (HID over UIBC: USB Keyboard, Mouse, Multi-Touch 10-finger hybrid + Feature 0x12,
 *    Windows Ink Precision Pen/Stylus, Consumer Control)
 *  - GENERIC UIBC fallback (Touch / Mouse / Key / Scroll events scaled to negotiated Source display)
 *
 * Automatically routes each device class (Keyboard, Mouse, MultiTouch, Stylus, Consumer)
 * through HIDC or GENERIC according to the Source's M4 `wfd_uibc_capability` negotiation.
 */
class UibcClient(
    private val onLog: (String, String) -> Unit
) {
    data class TouchPoint(
        val slotId: Int,
        val tipDown: Boolean,
        val confidence: Boolean,
        val normX: Int,     // 0..32767
        val normY: Int,     // 0..32767
        val width: Int = 180
    )

    private val running = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<ByteArray>(512)
    private val latestMoveSlots = Array(4) { AtomicReference<ByteArray?>(null) }
    private val moveWakePending = AtomicBoolean(false)
    private val mouseDeltaLock = Any()
    private var pendingMouseDx = 0
    private var pendingMouseDy = 0
    private var pendingMouseButtons = 0
    private var hasPendingMouseMove = false
    private var socket: Socket? = null
    private var outputStream: OutputStream? = null
    private var workerThread: Thread? = null
    private var readerThread: Thread? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var inputEnabledBySource: Boolean = false
        private set

    @Volatile
    var startWithInputEnabled: Boolean = false
        private set

    @Volatile
    var useHidc: Boolean = true
        private set

    @Volatile
    var negotiatedCaps: RtspSessionEngine.UibcCapabilities = ALL_DEFAULT_CAPS
        private set

    @Volatile
    var kbdMouseMode: String = "composite_mouse_all_hid"
        private set

    @Volatile
    var controllerMode: String = "auto"
        private set

    @Volatile
    private var videoW: Int = 1920

    @Volatile
    private var videoH: Int = 1200

    private val startTimeMs = System.currentTimeMillis()
    @Volatile
    private var lastAutoDescBurstAtMs = 0L
    @Volatile
    private var lastDescSentAtMs = 0L
    private val autoDescLock = Any()
    // Windows' vhf.sys tears down and re-creates virtual HID devices on every descriptor registration,
    // so automatic triggers may send at most ONE post-enable burst per UIBC connection.
    @Volatile
    private var enableDescBurstDone = false

    private val activeKeys = LinkedHashSet<Int>()
    private var activeModMask = 0
    private val activeGenericKeys = LinkedHashSet<Int>()

    private val inputStateLock = Any()
    @Volatile
    private var penInRangeActive = false
    private var lastPenX = 0
    private var lastPenY = 0
    private var lastSentStylusFlags = -1
    private var hasActiveTouch = false
    private var lastTouchPointCount = 0
    private var lastTouchNormX = 0
    private var lastTouchNormY = 0
    private var activeMouseButtons = 0
    private var lastDispatchedMouseButtons = 0
    private var genMouseX = 960
    private var genMouseY = 600
    private var genNormX = 16384
    private var genNormY = 16384
    private var genLeftDown = false
    private var genRightDown = false

    private val gamepadLock = Any()
    private var gamepadButtonsMask = 0
    private var gamepadHat = 0 // 0 = neutral (Logical 1..8)
    private var gamepadLx = 32768
    private var gamepadLy = 32768
    private var gamepadRx = 32768
    private var gamepadRy = 32768
    private var gamepadLt = 0
    private var gamepadRt = 0
    private val emulatedControllerKeys = LinkedHashSet<Int>()
    private var emulatedMouseButtons = 0

    @Volatile
    private var loggedFirstKey = false
    @Volatile
    private var loggedFirstConsumer = false
    @Volatile
    private var loggedFirstMouse = false
    @Volatile
    private var loggedFirstTouch = false
    @Volatile
    private var loggedFirstPen = false
    @Volatile
    private var loggedFirstGamepad = false
    @Volatile
    private var loggedNoKbdCapWarn = false
    @Volatile
    private var loggedNoMouseCapWarn = false
    @Volatile
    private var loggedBlockedKeyCount = 0

    val txKeyCount = java.util.concurrent.atomic.AtomicInteger(0)
    val txMouseCount = java.util.concurrent.atomic.AtomicInteger(0)
    val txTouchCount = java.util.concurrent.atomic.AtomicInteger(0)
    val txPenCount = java.util.concurrent.atomic.AtomicInteger(0)
    val txGamepadCount = java.util.concurrent.atomic.AtomicInteger(0)
    val txDescCount = java.util.concurrent.atomic.AtomicInteger(0)
    val rxInboundCount = java.util.concurrent.atomic.AtomicInteger(0)

    private fun activeKeyboardRouteLabel(): String {
        val caps = negotiatedCaps
        val mode = kbdMouseMode.lowercase(Locale.US)
        return when (mode) {
            "generic_uibc" -> if (caps.genericKeyboard) "GENERIC" else "NoCap"
            "composite_mouse_hid" -> if (caps.hidcKeyboard) "HIDC-WDA-0x29(8103)" else if (caps.hidcMouse) "HIDC-CompositeMouse(0x29)" else "NoCap"
            "composite_mouse_all_hid" -> if (caps.hidcMouse) "HIDC-0x01-InOnly(8103)" else "NoCap"
            "composite_mouse_wda_hid" -> if (caps.hidcMouse) "HIDC-0x01-WDA(8103/9103)" else "NoCap"
            "composite_remote_hid" -> if (caps.hidcRemoteControl) "HIDC-Composite(0x29)" else if (caps.genericKeyboard) "GENERIC" else "NoCap"
            "hybrid_generic_hidc" -> when {
                caps.genericKeyboard && caps.hidcKeyboard -> "GENERIC+HIDC-0x29(InOnly)"
                caps.genericKeyboard -> "GENERIC"
                caps.hidcKeyboard -> "HIDC-0x29(InOnly)"
                else -> "NoCap"
            }
            "hidc_extended" -> if (caps.hidcKeyboard) "HIDC-0x29(LEDs)" else if (caps.genericKeyboard) "GENERIC" else "NoCap"
            else -> if (caps.hidcKeyboard) "HIDC-DefaultBootE6(NoDesc)" else if (caps.genericKeyboard) "GENERIC" else "NoCap"
        }
    }

    fun diagnosticsSummary(): String {
        if (!isConnected) return "Disconnected"
        val gate = if (inputEnabledBySource) "ON" else "OFF(Win+K)"
        return "Connected (${negotiatedCaps.summaryLabel()}) | input=$gate | mode=$kbdMouseMode | kbd=${activeKeyboardRouteLabel()} | tx[K=${txKeyCount.get()} M=${txMouseCount.get()} T=${txTouchCount.get()} P=${txPenCount.get()} G=${txGamepadCount.get()} D=${txDescCount.get()} Rx=${rxInboundCount.get()}]"
    }

    internal fun isLiveDispatchAllowed(): Boolean = isConnected && inputEnabledBySource

    @Volatile
    internal var testPacketSink: ((ByteArray) -> Unit)? = null

    internal fun setNegotiatedCapsForTest(caps: RtspSessionEngine.UibcCapabilities) {
        negotiatedCaps = caps
        useHidc = caps.hasHidc
    }

    fun setKbdMouseMode(mode: String) {
        val clean = when (mode.trim().lowercase(Locale.US)) {
            "hybrid_generic_hidc", "auto_boot_hidc", "stylus_mouse_hidc", "hidc_extended", "composite_mouse_hid", "composite_mouse_all_hid", "composite_mouse_wda_hid", "composite_remote_hid", "generic_uibc" ->
                mode.trim().lowercase(Locale.US)
            else -> "composite_mouse_all_hid"
        }
        val changed = (kbdMouseMode != clean)
        kbdMouseMode = clean
        if (changed) {
            loggedFirstMouse = false
            loggedFirstKey = false
            onLog("INFO", "UIBC Keyboard/Mouse protocol set to '$clean'")
            if (isConnected && negotiatedCaps.hasHidc && clean != "generic_uibc") {
                resendHidDescriptors("kbdMouseMode=$clean")
            }
        }
    }

    fun setControllerMode(mode: String) {
        val clean = when (mode.trim().lowercase(Locale.US)) {
            "hidc_gamepad", "emulate_kb_mouse", "off" -> mode.trim().lowercase(Locale.US)
            else -> "auto"
        }
        val changed = (controllerMode != clean)
        controllerMode = clean
        if (changed) {
            loggedFirstGamepad = false
            onLog("INFO", "UIBC Controller mode set to '$clean'")
        }
    }

    fun setStartWithInputEnabled(enabled: Boolean) {
        startWithInputEnabled = enabled
    }

    fun updateGenericCursorPosition(normX: Int, normY: Int) {
        synchronized(inputStateLock) {
            genNormX = normX.coerceIn(0, 32767)
            genNormY = normY.coerceIn(0, 32767)
            genMouseX = normToPxX(genNormX)
            genMouseY = normToPxY(genNormY)
        }
    }

    fun setVideoDimensions(width: Int, height: Int) {
        if (width > 16 && height > 16) {
            videoW = width
            videoH = height
            synchronized(inputStateLock) {
                genMouseX = genMouseX.coerceIn(0, width - 1)
                genMouseY = genMouseY.coerceIn(0, height - 1)
            }
        }
    }

    fun connect(sourceIp: String, port: Int, preferHidc: Boolean = true) {
        val syntheticCaps = RtspSessionEngine.UibcCapabilities(
            port = port,
            hasHidc = preferHidc,
            hasGeneric = !preferHidc
        )
        connect(sourceIp, syntheticCaps)
    }

    fun connect(sourceIp: String, caps: RtspSessionEngine.UibcCapabilities) {
        disconnect()
        if (caps.port <= 0 || sourceIp.isBlank()) return
        negotiatedCaps = caps
        useHidc = caps.hasHidc
        running.set(true)
        sendQueue.clear()
        for (slot in latestMoveSlots) slot.set(null)
        synchronized(mouseDeltaLock) {
            pendingMouseDx = 0
            pendingMouseDy = 0
            pendingMouseButtons = 0
            hasPendingMouseMove = false
        }
        moveWakePending.set(false)
        isConnected = false
        inputEnabledBySource = startWithInputEnabled
        lastSentStylusFlags = -1
        lastTouchPointCount = 0
        lastAutoDescBurstAtMs = 0L
        lastDescSentAtMs = 0L
        enableDescBurstDone = false
        lastDispatchedMouseButtons = 0
        loggedFirstKey = false
        loggedFirstConsumer = false
        loggedFirstMouse = false
        loggedFirstTouch = false
        loggedFirstPen = false
        loggedFirstGamepad = false
        loggedNoKbdCapWarn = false
        loggedNoMouseCapWarn = false
        loggedBlockedKeyCount = 0
        txKeyCount.set(0)
        txMouseCount.set(0)
        txTouchCount.set(0)
        txPenCount.set(0)
        txGamepadCount.set(0)
        txDescCount.set(0)
        rxInboundCount.set(0)

        workerThread = thread(name = "UibcClient", isDaemon = true) {
            try {
                val sock = Socket()
                sock.tcpNoDelay = true
                sock.keepAlive = true
                runCatching { sock.trafficClass = 0xB8 } // DSCP EF (46) for ultra-low-latency HID input
                sock.connect(InetSocketAddress(sourceIp, caps.port), 4000)
                socket = sock
                outputStream = sock.getOutputStream()
                isConnected = true
                onLog("INFO", "UIBC connected to $sourceIp:${caps.port} (${caps.summaryLabel()}, kbdMouse=$kbdMouseMode, controller=$controllerMode)")

                startReaderThread(sock)
                scheduleDeferredInitialDescriptors(sock, caps)

                // Register HIDC descriptors right after TCP :50000 connects (Miracast v2.3 §4.11.2),
                // while keeping user input reports gated until inputEnabledBySource becomes true.
                while (running.get()) {
                    val pkt = sendQueue.take()
                    val out = outputStream ?: continue
                    val hidOff = if (pkt.isNotEmpty() && (pkt[0].toInt() and 0x10) != 0) 6 else 4
                    val isHidDescriptor = pkt.size >= hidOff + 3 &&
                        (pkt[1].toInt() and 0xFF) == 0x01 &&
                        (pkt[hidOff + 2].toInt() and 0xFF) == HID_USAGE_DESCRIPTOR
                    if (pkt.isNotEmpty()) {
                        out.write(pkt)
                        if (isHidDescriptor) {
                            // Flush and space each HID descriptor (25ms pacing)
                            // so Windows vhf.sys enumerates every virtual HID PDO reliably instead of dropping coalesced bursts.
                            out.flush()
                            Thread.sleep(25L)
                            continue
                        }
                    } else {
                        moveWakePending.set(false)
                    }
                    for (slot in latestMoveSlots) {
                        val movePkt = slot.getAndSet(null)
                        if (movePkt != null) {
                            out.write(movePkt)
                        }
                    }
                    var pendBtn = 0
                    var remDx = 0
                    var remDy = 0
                    var hadPendMouse = false
                    synchronized(mouseDeltaLock) {
                        if (hasPendingMouseMove) {
                            hasPendingMouseMove = false
                            pendBtn = pendingMouseButtons
                            remDx = pendingMouseDx
                            remDy = pendingMouseDy
                            pendingMouseDx = 0
                            pendingMouseDy = 0
                            hadPendMouse = true
                        }
                    }
                    if (hadPendMouse) {
                        var guard = 0
                        do {
                            val stepX = remDx.coerceIn(-127, 127)
                            val stepY = remDy.coerceIn(-127, 127)
                            out.write(buildHidMousePacket(pendBtn, stepX, stepY))
                            remDx -= stepX
                            remDy -= stepY
                            guard++
                        } while ((remDx != 0 || remDy != 0) && guard < 12)
                    }
                    if (sendQueue.isEmpty()) {
                        out.flush()
                    }
                }
            } catch (_: InterruptedException) {
                // Normal shutdown
            } catch (t: Throwable) {
                if (running.get()) {
                    onLog("WARN", "UIBC socket disconnected: ${t.message}")
                }
            } finally {
                isConnected = false
                running.set(false)
                readerThread?.interrupt()
                readerThread = null
                runCatching { outputStream?.close() }
                runCatching { socket?.close() }
                outputStream = null
                socket = null
            }
        }
    }

    private fun startReaderThread(sock: Socket) {
        readerThread = thread(name = "UibcReader", isDaemon = true) {
            try {
                val input: InputStream = sock.getInputStream()
                val hdr = ByteArray(4)
                var inboundLogged = 0
                while (running.get() && !sock.isClosed) {
                    if (!readExact(input, hdr, 4)) break
                    rxInboundCount.incrementAndGet()
                    val cat = hdr[1].toInt() and 0xFF
                    val totalLen = ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
                    val bodyLen = (totalLen - 4).coerceIn(0, 4096)
                    val body = if (bodyLen > 0) ByteArray(bodyLen).also {
                        if (!readExact(input, it, bodyLen)) return@thread
                    } else ByteArray(0)

                    if (cat == 0x01 && body.size >= 5) {
                        val hidIface = body[0].toInt() and 0xFF
                        val hidType = body[1].toInt() and 0xFF
                        val usage = body[2].toInt() and 0xFF
                        val payloadLen = ((body[3].toInt() and 0xFF) shl 8) or (body[4].toInt() and 0xFF)
                        val reportData = if (body.size > 5) body.copyOfRange(5, body.size) else ByteArray(0)
                        val reportId = reportData.firstOrNull()?.let { it.toInt() and 0xFF } ?: -1

                        if (inboundLogged < 20) {
                            inboundLogged++
                            val detail = if (hidType == HID_TYPE_KEYBOARD && usage == HID_USAGE_REPORT && reportData.isNotEmpty()) {
                                val ledByte = reportData.last().toInt() and 0xFF
                                " [LEDs: num=${(ledByte and 0x01) != 0} caps=${(ledByte and 0x02) != 0} scroll=${(ledByte and 0x04) != 0}]"
                            } else ""
                            val hexPreview = (hdr + body).take(24).joinToString(" ") { "%02x".format(it) }
                            onLog(
                                "INFO",
                                "UIBC RX Source->Sink: iface=$hidIface type=${hidTypeLabel(hidType)}(0x${hidType.toString(16)}) " +
                                    "usage=${hidUsageLabel(usage)} len=$payloadLen reportId=${if (reportId >= 0) "0x${reportId.toString(16)}" else "-"}$detail [$hexPreview]"
                            )
                        }

                        // Respond to Source descriptor / feature queries (never drop keyboard LED Output Reports usage==0)
                        if (usage == HID_USAGE_DESCRIPTOR) {
                            when (hidType) {
                                HID_TYPE_MULTITOUCH -> enqueue(buildHidcDescriptorPacket(HID_TYPE_MULTITOUCH, DESC_MULTITOUCH_5F), bypassInputGate = true)
                                HID_TYPE_KEYBOARD -> enqueue(buildHidcDescriptorPacket(HID_TYPE_KEYBOARD, activeKeyboardDescriptor()), bypassInputGate = true)
                                HID_TYPE_MOUSE -> {
                                    enqueue(
                                        buildHidcDescriptorPacket(HID_TYPE_MOUSE, compositeMouseDescriptorForMode(negotiatedCaps)),
                                        bypassInputGate = true
                                    )
                                }
                                HID_TYPE_JOYSTICK -> enqueue(buildHidcDescriptorPacket(HID_TYPE_JOYSTICK, DESC_GAMEPAD), bypassInputGate = true)
                                HID_TYPE_GESTURE -> enqueue(buildHidcDescriptorPacket(HID_TYPE_GESTURE, DESC_PEN_STYLUS), bypassInputGate = true)
                                HID_TYPE_CONSUMER -> {
                                    val desc = if (isCompositeRemoteHid()) DESC_CONSUMER_COMPOSITE else DESC_CONSUMER
                                    enqueue(buildHidcDescriptorPacket(HID_TYPE_CONSUMER, desc), bypassInputGate = true)
                                }
                            }
                        } else if (hidType == HID_TYPE_MULTITOUCH && (reportId == 0x12 || usage >= 0x02)) {
                            enqueue(buildHidcPacket(HID_TYPE_MULTITOUCH, HID_USAGE_REPORT, FEATURE_MT_MAX_CONTACTS_10), bypassInputGate = true)
                        }
                    } else if (inboundLogged < 20) {
                        inboundLogged++
                        val hexPreview = (hdr + body).take(24).joinToString(" ") { "%02x".format(it) }
                        onLog("INFO", "UIBC RX Source->Sink: len=$totalLen cat=$cat [$hexPreview]")
                    }
                }
            } catch (_: Throwable) {
                // Socket closed / EOF on shutdown
            }
        }
    }

    private fun hidTypeLabel(hidType: Int): String = when (hidType) {
        HID_TYPE_KEYBOARD -> "Keyboard"
        HID_TYPE_MOUSE -> "Mouse"
        HID_TYPE_MULTITOUCH -> "MultiTouch"
        HID_TYPE_JOYSTICK -> "Gamepad"
        HID_TYPE_GESTURE -> "Stylus"
        HID_TYPE_CONSUMER -> "RemoteControl"
        else -> "Type$hidType"
    }

    private fun hidUsageLabel(usage: Int): String = when (usage) {
        HID_USAGE_REPORT -> "REPORT(0)"
        HID_USAGE_DESCRIPTOR -> "DESCRIPTOR(1)"
        0x02 -> "GET_REPORT(2)"
        0x03 -> "SET_REPORT(3)"
        else -> "USAGE($usage)"
    }

    private fun readExact(input: InputStream, dst: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len && running.get()) {
            val n = input.read(dst, off, len - off)
            if (n <= 0) return false
            off += n
        }
        return off == len
    }

    private fun isDispatchActive(): Boolean = (isConnected && inputEnabledBySource) || testPacketSink != null

    private fun usesExtendedMouseId(): Boolean {
        val mode = kbdMouseMode.lowercase(Locale.US)
        return mode == "hybrid_generic_hidc" ||
            mode == "auto_boot_hidc" ||
            mode == "hidc_extended" ||
            mode == "composite_mouse_hid" ||
            mode == "composite_mouse_all_hid" ||
            mode == "composite_mouse_wda_hid" ||
            mode == "composite_remote_hid"
    }

    private fun usesExtendedKeyboardId(): Boolean {
        val mode = kbdMouseMode.lowercase(Locale.US)
        return mode == "hybrid_generic_hidc" ||
            mode == "hidc_extended" ||
            mode == "composite_mouse_hid" ||
            mode == "composite_mouse_all_hid" ||
            mode == "composite_mouse_wda_hid" ||
            mode == "composite_remote_hid"
    }

    private fun isCompositeMouseHid(): Boolean =
        kbdMouseMode.equals("composite_mouse_hid", ignoreCase = true) && negotiatedCaps.hidcMouse

    private fun isCompositeMouseAllHid(): Boolean =
        kbdMouseMode.equals("composite_mouse_all_hid", ignoreCase = true) && negotiatedCaps.hidcMouse

    private fun isCompositeMouseWdaHid(): Boolean =
        kbdMouseMode.equals("composite_mouse_wda_hid", ignoreCase = true) && negotiatedCaps.hidcMouse

    private fun isAnyCompositeMouse01Keyboard(): Boolean =
        isCompositeMouseAllHid() ||
            isCompositeMouseWdaHid() ||
            (isCompositeMouseHid() && !negotiatedCaps.hidcKeyboard)

    private fun usesCompositeMouseGamepad(): Boolean =
        negotiatedCaps.hidcMouse && !negotiatedCaps.hidcJoystick && (
            isCompositeMouseHid() ||
                isCompositeMouseAllHid() ||
                isCompositeMouseWdaHid() ||
                kbdMouseMode.equals("auto_boot_hidc", ignoreCase = true)
            )

    private fun isCompositeRemoteHid(): Boolean =
        kbdMouseMode.equals("composite_remote_hid", ignoreCase = true) && negotiatedCaps.hidcRemoteControl

    private fun hidMouseTargetType(): Int = when {
        isCompositeRemoteHid() -> HID_TYPE_CONSUMER
        else -> HID_TYPE_MOUSE
    }

    private fun hidKeyboardTargetType(): Int = when {
        isAnyCompositeMouse01Keyboard() -> HID_TYPE_MOUSE
        isCompositeRemoteHid() -> HID_TYPE_CONSUMER
        else -> HID_TYPE_KEYBOARD
    }

    private fun hidGamepadTargetType(): Int = when {
        usesCompositeMouseGamepad() -> HID_TYPE_MOUSE
        isCompositeRemoteHid() -> HID_TYPE_CONSUMER
        else -> HID_TYPE_JOYSTICK
    }

    private fun compositeMouseDescriptorForMode(caps: RtspSessionEngine.UibcCapabilities): ByteArray = when {
        kbdMouseMode.equals("composite_mouse_all_hid", ignoreCase = true) -> DESC_MOUSE_COMPOSITE
        kbdMouseMode.equals("composite_mouse_wda_hid", ignoreCase = true) -> DESC_MOUSE_WDA_COMPOSITE
        kbdMouseMode.equals("composite_mouse_hid", ignoreCase = true) ->
            if (caps.hidcKeyboard) DESC_MOUSE_GAMEPAD else DESC_MOUSE_COMPOSITE
        kbdMouseMode.equals("auto_boot_hidc", ignoreCase = true) -> DESC_MOUSE_GAMEPAD
        else -> activeMouseDescriptor()
    }

    private fun scheduleDeferredInitialDescriptors(sock: Socket, caps: RtspSessionEngine.UibcCapabilities) {
        if (!caps.hasHidc) return
        thread(name = "UibcInitDesc", isDaemon = true) {
            runCatching {
                Thread.sleep(150L)
                val shouldSend = synchronized(autoDescLock) {
                    if (running.get() && isConnected && socket === sock && lastDescSentAtMs == 0L) {
                        lastDescSentAtMs = System.currentTimeMillis()
                        true
                    } else {
                        false
                    }
                }
                if (shouldSend) {
                    enqueueInitialHidDescriptors(caps, bypassInputGate = true)
                }
            }
        }
    }

    private fun activeMouseDescriptor(): ByteArray =
        if (usesExtendedMouseId()) DESC_MOUSE else DESC_MOUSE_BOOT

    private fun activeKeyboardDescriptor(): ByteArray = when (kbdMouseMode.lowercase(Locale.US)) {
        "hybrid_generic_hidc", "composite_mouse_all_hid" -> DESC_KEYBOARD_INPUT_ONLY
        "hidc_extended", "composite_mouse_hid", "composite_mouse_wda_hid" -> DESC_KEYBOARD
        else -> DESC_KEYBOARD_BOOT
    }

    fun disconnect() {
        val wasActiveOrUsed = isConnected ||
            txKeyCount.get() > 0 || txMouseCount.get() > 0 || txTouchCount.get() > 0 ||
            txPenCount.get() > 0 || txGamepadCount.get() > 0 || rxInboundCount.get() > 0
        if (wasActiveOrUsed) {
            onLog("INFO", "UIBC disconnecting: ${diagnosticsSummary()}")
        }
        if (isConnected && inputEnabledBySource) {
            runCatching { releaseAllInputs() }
        }
        inputEnabledBySource = false
        synchronized(inputStateLock) {
            penInRangeActive = false
            lastSentStylusFlags = -1
            hasActiveTouch = false
            lastTouchPointCount = 0
            activeMouseButtons = 0
            lastDispatchedMouseButtons = 0
            lastDescSentAtMs = 0L
            genLeftDown = false
            genRightDown = false
        }
        synchronized(activeKeys) {
            activeKeys.clear()
            activeModMask = 0
            activeGenericKeys.clear()
        }
        synchronized(gamepadLock) {
            gamepadButtonsMask = 0
            gamepadHat = 0
            gamepadLx = 32768
            gamepadLy = 32768
            gamepadRx = 32768
            gamepadRy = 32768
            gamepadLt = 0
            gamepadRt = 0
            emulatedControllerKeys.clear()
            emulatedMouseButtons = 0
        }
        negotiatedCaps = ALL_DEFAULT_CAPS
        running.set(false)
        isConnected = false
        for (slot in latestMoveSlots) slot.set(null)
        synchronized(mouseDeltaLock) {
            pendingMouseDx = 0
            pendingMouseDy = 0
            pendingMouseButtons = 0
            hasPendingMouseMove = false
        }
        moveWakePending.set(false)
        readerThread?.interrupt()
        readerThread = null
        workerThread?.interrupt()
        workerThread = null
        runCatching { socket?.close() }
        sendQueue.clear()
        loggedNoKbdCapWarn = false
        loggedNoMouseCapWarn = false
        loggedBlockedKeyCount = 0
    }

    fun releaseAllInputs(scanTime100Us: Int = currentScanTime100Us()) {
        if (!isDispatchActive()) return
        val caps = negotiatedCaps
        ensurePenReleasedIfNeeded(scanTime100Us)

        val needTouchClear = synchronized(inputStateLock) {
            val v = hasActiveTouch
            hasActiveTouch = false
            v
        }
        if (needTouchClear) {
            if (caps.hidcMultiTouch) {
                enqueue(buildHidcPacket(HID_TYPE_MULTITOUCH, HID_USAGE_REPORT, buildSingleMtChunk(0, scanTime100Us, emptyList())))
            } else if (caps.genericMultiTouch || caps.genericSingleTouch) {
                sendGenericSingleTouch(GENERIC_TOUCH_UP, normToPxX(lastTouchNormX), normToPxY(lastTouchNormY), 0)
            }
        }

        val needMouseClear = synchronized(inputStateLock) {
            val v = activeMouseButtons != 0 || genLeftDown || genRightDown
            activeMouseButtons = 0
            genLeftDown = false
            genRightDown = false
            v
        }
        val useCompositeGamepad = usesCompositeMouseGamepad()
        val useCompositeKbd = isAnyCompositeMouse01Keyboard()
        if (needMouseClear) {
            val useGenericMode = kbdMouseMode.equals("generic_uibc", ignoreCase = true)
            val useExtMouse = usesExtendedMouseId()
            val compositeMouse = isCompositeRemoteHid() || useCompositeGamepad
            if (!useGenericMode && (caps.hidcMouse || compositeMouse) && (!kbdMouseMode.equals("hybrid_generic_hidc", ignoreCase = true) || !caps.genericMouse)) {
                val emptyMouse = if (useExtMouse) {
                    byteArrayOf(0x28, 0, 0, 0, 0, 0)
                } else {
                    byteArrayOf(0, 0, 0, 0)
                }
                enqueue(buildHidcPacket(hidMouseTargetType(), HID_USAGE_REPORT, emptyMouse))
            }
            if (caps.genericMouse) {
                val (gx, gy) = synchronized(inputStateLock) { genMouseX to genMouseY }
                sendGenericSingleTouch(GENERIC_TOUCH_UP, gx, gy, 0)
            }
        }

        val compositeForKbdClear = isCompositeRemoteHid() || useCompositeKbd
        val compositeForGamepadClear = isCompositeRemoteHid() || useCompositeGamepad
        synchronized(activeKeys) {
            if (activeKeys.isNotEmpty() || activeModMask != 0) {
                activeKeys.clear()
                activeModMask = 0
                if (caps.hidcKeyboard || compositeForKbdClear) {
                    val emptyKbd = if (usesExtendedKeyboardId()) {
                        ByteArray(9).apply { this[0] = 0x29 }
                    } else {
                        ByteArray(8)
                    }
                    enqueue(buildHidcPacket(hidKeyboardTargetType(), HID_USAGE_REPORT, emptyKbd))
                }
            }
            if (activeGenericKeys.isNotEmpty()) {
                val keys = activeGenericKeys.toList()
                activeGenericKeys.clear()
                if (caps.genericKeyboard) {
                    for (kc in keys) {
                        enqueue(buildGenericKeyPacket(pressed = false, keyCode1 = kc))
                    }
                }
            }
        }

        synchronized(gamepadLock) {
            if (gamepadButtonsMask != 0 || gamepadHat != 0 || gamepadLx != 32768 || gamepadLy != 32768 || gamepadRx != 32768 || gamepadRy != 32768 || gamepadLt != 0 || gamepadRt != 0) {
                gamepadButtonsMask = 0
                gamepadHat = 0
                gamepadLx = 32768
                gamepadLy = 32768
                gamepadRx = 32768
                gamepadRy = 32768
                gamepadLt = 0
                gamepadRt = 0
                if (caps.hidcJoystick || compositeForGamepadClear) {
                    val emptyPad = buildGamepadReportBytes(0, 0, 32768, 32768, 32768, 32768, 0, 0)
                    enqueue(buildHidcPacket(hidGamepadTargetType(), HID_USAGE_REPORT, emptyPad))
                }
            }
            emulatedControllerKeys.clear()
            emulatedMouseButtons = 0
        }
    }

    private fun enqueue(pkt: ByteArray, moveSlot: Int = -1, bypassInputGate: Boolean = false) {
        testPacketSink?.invoke(pkt)
        if (!running.get() || !isConnected) return
        if (!bypassInputGate && !inputEnabledBySource) return
        if (moveSlot in latestMoveSlots.indices) {
            latestMoveSlots[moveSlot].set(pkt)
            if (moveWakePending.compareAndSet(false, true)) {
                if (!sendQueue.offer(WAKE_COALESCE_SENTINEL)) {
                    moveWakePending.set(false)
                }
            }
            return
        }
        // If saturated during fast bursts, drop oldest non-critical packet to preserve real-time feel
        while (!sendQueue.offer(pkt)) {
            sendQueue.poll()
        }
    }

    /**
     * Triggered when Windows sends `RTSP SET_PARAMETER: wfd_uibc_setting: enable`.
     * Enables live input dispatch and registers HIDC descriptors for the negotiated channels.
     */
    fun onUibcSettingEnabled() {
        inputEnabledBySource = true
        if (!negotiatedCaps.hasHidc || !isConnected) return
        val alreadyDone = synchronized(autoDescLock) {
            val done = enableDescBurstDone
            enableDescBurstDone = true
            done
        }
        if (alreadyDone) {
            onLog("DEBUG", "UIBC ENABLED by source (post-enable descriptor burst already done for this connection)")
            return
        }
        thread(name = "UibcPostEnableDesc", isDaemon = true) {
            runCatching {
                Thread.sleep(60L)
                if (running.get() && isConnected && inputEnabledBySource) {
                    resendHidDescriptorsInternal(reason = "M14/M4 uibc_setting=enable (+60ms)", isAuto = true)
                }
            }
        }
    }

    /**
     * Triggered when Windows sends `wfd_uibc_setting: disable` (or when forcing startup disable).
     * Releases any active pointer/key state and pauses outbound UIBC dispatch without dropping TCP :50000.
     */
    fun onUibcSettingDisabled() {
        if (inputEnabledBySource && isConnected) {
            runCatching { releaseAllInputs() }
        }
        inputEnabledBySource = false
        synchronized(autoDescLock) {
            enableDescBurstDone = false
        }
        synchronized(mouseDeltaLock) {
            pendingMouseDx = 0
            pendingMouseDy = 0
            pendingMouseButtons = 0
            hasPendingMouseMove = false
        }
        for (slot in latestMoveSlots) slot.set(null)
    }

    /**
     * Re-sends HIDC descriptors when explicitly requested by the user ("Fix Input"), after `wfd_uibc_setting: enable`,
     * or when switching HID descriptor modes. Sends only descriptors for the HIDC types actually negotiated in M4 `hidc_cap_list`.
     */
    fun resendHidDescriptors(reason: String = "manual") {
        inputEnabledBySource = true
        resendHidDescriptorsInternal(reason = reason, isAuto = false)
    }

    private fun resendHidDescriptorsInternal(reason: String, isAuto: Boolean) {
        val caps = negotiatedCaps
        if (!caps.hasHidc || !isDispatchActive()) return
        if (isAuto) {
            val allowed = synchronized(autoDescLock) {
                val now = System.currentTimeMillis()
                if (now - lastAutoDescBurstAtMs < 400L) {
                    false
                } else {
                    lastAutoDescBurstAtMs = now
                    true
                }
            }
            if (!allowed) return
        }
        val mode = kbdMouseMode.lowercase(Locale.US)
        val useGenericKbdMouse = (mode == "generic_uibc")
        val compositeRemote = isCompositeRemoteHid()
        val compositeMouseAll = isCompositeMouseAllHid() || isCompositeMouseWdaHid()
        val compositeMouseGamepad = usesCompositeMouseGamepad()
        val allowMouseDesc = !compositeRemote && (!useGenericKbdMouse || !caps.genericMouse) && caps.hidcMouse &&
            (compositeMouseGamepad || !caps.genericMouse || (mode != "hybrid_generic_hidc") || reason.contains("manual", ignoreCase = true))
        val allowKbdDesc = !compositeRemote && !compositeMouseAll &&
            mode != "auto_boot_hidc" &&
            (!useGenericKbdMouse || !caps.genericKeyboard) &&
            caps.hidcKeyboard

        var count = 0
        if (allowMouseDesc) {
            enqueue(buildHidcDescriptorPacket(HID_TYPE_MOUSE, compositeMouseDescriptorForMode(caps)))
            count++
        }
        if (allowKbdDesc) {
            enqueue(buildHidcDescriptorPacket(HID_TYPE_KEYBOARD, activeKeyboardDescriptor()))
            count++
        }
        if (caps.hidcRemoteControl) {
            val remoteDesc = if (compositeRemote) DESC_CONSUMER_COMPOSITE else DESC_CONSUMER
            enqueue(buildHidcDescriptorPacket(HID_TYPE_CONSUMER, remoteDesc))
            count++
        }
        if (caps.hidcMultiTouch) {
            enqueue(buildHidcDescriptorPacket(HID_TYPE_MULTITOUCH, DESC_MULTITOUCH_5F))
            enqueue(buildHidcPacket(HID_TYPE_MULTITOUCH, HID_USAGE_REPORT, FEATURE_MT_MAX_CONTACTS_10))
            count++
        }
        if (caps.hidcGesture) {
            enqueue(buildHidcDescriptorPacket(HID_TYPE_GESTURE, DESC_PEN_STYLUS))
            count++
        }
        if (!compositeRemote && !compositeMouseGamepad && controllerMode != "off" && controllerMode != "emulate_kb_mouse" && caps.hidcJoystick) {
            enqueue(buildHidcDescriptorPacket(HID_TYPE_JOYSTICK, DESC_GAMEPAD))
            count++
        }
        if (count > 0) {
            lastDescSentAtMs = System.currentTimeMillis()
        }
        txDescCount.addAndGet(count)
        onLog("INFO", "Refreshed UIBC HIDC channels ($reason, kbdMouse=$kbdMouseMode, controller=$controllerMode, count=$count)")
    }

    private fun enqueueInitialHidDescriptors(
        caps: RtspSessionEngine.UibcCapabilities,
        bypassInputGate: Boolean = false
    ) {
        val packets = ArrayList<ByteArray>(7)
        val sentLabels = ArrayList<String>(7)
        val mode = kbdMouseMode.lowercase(Locale.US)
        val useGenericKbdMouse = (mode == "generic_uibc")
        val isHybrid = (mode == "hybrid_generic_hidc")
        val compositeRemote = (mode == "composite_remote_hid") && caps.hidcRemoteControl
        val compositeMouse = (mode == "composite_mouse_hid") && caps.hidcMouse
        val compositeMouseAll = (mode == "composite_mouse_all_hid" || mode == "composite_mouse_wda_hid") && caps.hidcMouse
        val compositeMouseGamepad = usesCompositeMouseGamepad()
        val useExtMouse = usesExtendedMouseId()
        val useExtKbd = usesExtendedKeyboardId()

        // HID_TYPE_MOUSE (0x01) Multi-TLC enumerates live HID VHF devices on Windows 11 (0x28 Mouse, 0x29 Keyboard, 0x2B W3C Gamepad).
        if (compositeRemote) {
            packets.add(buildHidcDescriptorPacket(HID_TYPE_CONSUMER, DESC_CONSUMER_COMPOSITE))
            sentLabels.add("CompositeRemoteHID(${DESC_CONSUMER_COMPOSITE.size}B, 0x2A+0x28+0x29+0x2B)")
        } else if (compositeMouseAll) {
            val mouseComp = compositeMouseDescriptorForMode(caps)
            packets.add(buildHidcDescriptorPacket(HID_TYPE_MOUSE, mouseComp))
            val kbdKind = if (mode == "composite_mouse_wda_hid") "WDA-8103/9103" else "InOnly-8103"
            sentLabels.add("Composite0x01(${mouseComp.size}B, 0x28+0x29[$kbdKind]+0x2B)")
            if (caps.hidcRemoteControl) {
                packets.add(buildHidcDescriptorPacket(HID_TYPE_CONSUMER, DESC_CONSUMER))
                sentLabels.add("RemoteControl(0x2A)")
            }
        } else if (compositeMouse) {
            if (caps.hidcKeyboard) {
                packets.add(buildHidcDescriptorPacket(HID_TYPE_MOUSE, DESC_MOUSE_GAMEPAD))
                sentLabels.add("Mouse+W3CGamepad(${DESC_MOUSE_GAMEPAD.size}B, 0x28+0x2B)")
                packets.add(buildHidcDescriptorPacket(HID_TYPE_KEYBOARD, DESC_KEYBOARD))
                sentLabels.add("Keyboard-WDA(${DESC_KEYBOARD.size}B, 0x29)")
            } else {
                packets.add(buildHidcDescriptorPacket(HID_TYPE_MOUSE, DESC_MOUSE_COMPOSITE))
                sentLabels.add("CompositeMouseHID(${DESC_MOUSE_COMPOSITE.size}B, 0x28+0x29+0x2B)")
            }
            if (caps.hidcRemoteControl) {
                packets.add(buildHidcDescriptorPacket(HID_TYPE_CONSUMER, DESC_CONSUMER))
                sentLabels.add("RemoteControl(0x2A)")
            }
        } else {
            if (isHybrid) {
                if (caps.genericMouse) {
                    sentLabels.add("Mouse(GENERIC)")
                } else if (caps.hidcMouse) {
                    packets.add(buildHidcDescriptorPacket(HID_TYPE_MOUSE, activeMouseDescriptor()))
                    sentLabels.add(if (useExtMouse) "Mouse(Ext0x28)" else "Mouse(Boot)")
                }
                if (caps.genericKeyboard && !caps.hidcKeyboard) {
                    sentLabels.add("Keyboard(GENERIC)")
                } else if (caps.hidcKeyboard) {
                    packets.add(buildHidcDescriptorPacket(HID_TYPE_KEYBOARD, activeKeyboardDescriptor()))
                    val kbdTag = if (useExtKbd) "Ext0x29-InOnly" else "BootE6"
                    sentLabels.add(if (caps.genericKeyboard) "Keyboard(GENERIC+$kbdTag)" else "Keyboard($kbdTag)")
                }
            } else {
                if ((!useGenericKbdMouse || !caps.genericMouse) && caps.hidcMouse) {
                    val mDesc = compositeMouseDescriptorForMode(caps)
                    packets.add(buildHidcDescriptorPacket(HID_TYPE_MOUSE, mDesc))
                    sentLabels.add(if (mDesc === DESC_MOUSE_GAMEPAD) "Mouse+W3CGamepad(${mDesc.size}B, 0x28+0x2B)" else if (useExtMouse) "Mouse(Ext0x28)" else "Mouse(Boot)")
                }
                if ((!useGenericKbdMouse || !caps.genericKeyboard) && caps.hidcKeyboard) {
                    if (mode == "auto_boot_hidc") {
                        sentLabels.add("Keyboard(DefaultBootE6-NoDesc)")
                    } else {
                        packets.add(buildHidcDescriptorPacket(HID_TYPE_KEYBOARD, activeKeyboardDescriptor()))
                        val kbdTag = if (useExtKbd) "Ext0x29" else "BootE6"
                        sentLabels.add("Keyboard($kbdTag)")
                    }
                }
            }
            if (caps.hidcRemoteControl) {
                val consumerDesc = if (!caps.hidcKeyboard && !caps.hidcMouse && isHybrid) DESC_CONSUMER_COMPOSITE else DESC_CONSUMER
                packets.add(buildHidcDescriptorPacket(HID_TYPE_CONSUMER, consumerDesc))
                sentLabels.add("RemoteControl(0x2A)")
            }
        }
        if (caps.hidcMultiTouch) {
            packets.add(buildHidcDescriptorPacket(HID_TYPE_MULTITOUCH, DESC_MULTITOUCH_5F))
            packets.add(buildHidcPacket(hidType = HID_TYPE_MULTITOUCH, usage = HID_USAGE_REPORT, payload = FEATURE_MT_MAX_CONTACTS_10))
            sentLabels.add("MultiTouch(10ch+Feat12)")
        }
        if (caps.hidcGesture) {
            packets.add(buildHidcDescriptorPacket(HID_TYPE_GESTURE, DESC_PEN_STYLUS))
            sentLabels.add("StylusPen")
        }
        if (!compositeRemote && !compositeMouseGamepad && controllerMode != "off" && controllerMode != "emulate_kb_mouse" && caps.hidcJoystick) {
            packets.add(buildHidcDescriptorPacket(HID_TYPE_JOYSTICK, DESC_GAMEPAD))
            sentLabels.add("Gamepad(HID)")
        }

        if (packets.isNotEmpty()) {
            lastDescSentAtMs = System.currentTimeMillis()
        }
        for (pkt in packets) {
            enqueue(pkt, bypassInputGate = bypassInputGate)
        }
        txDescCount.addAndGet(packets.size)
        onLog("INFO", "Initialized UIBC HIDC channels (${packets.size} descriptor pkts): [${sentLabels.joinToString(", ")}]")
    }

    /**
     * Windows Ink / digitizer arbitration ignores Touch and Mouse reports whenever Stylus InRange=1
     * is left active. Call before dispatching Touch/Keyboard/Consumer or when mouse hover goes idle.
     */
    private fun ensurePenReleasedIfNeeded(scanTime100Us: Int = currentScanTime100Us()) {
        val releaseCoords = synchronized(inputStateLock) {
            if (!penInRangeActive) return
            penInRangeActive = false
            lastPenX to lastPenY
        }
        if (!negotiatedCaps.hidcGesture) return
        val report = ByteArray(14)
        report[0] = 0x14
        report[1] = 0x00 // Tip=0, Barrel=0, Invert=0, Eraser=0, InRange=0
        putLe16(report, 2, releaseCoords.first)
        putLe16(report, 4, releaseCoords.second)
        putLe16(report, 6, 0)
        putLe16(report, 8, 0)
        putLe16(report, 10, 0)
        putLe16(report, 12, scanTime100Us and 0xFFFF)
        enqueue(buildHidcPacket(HID_TYPE_GESTURE, HID_USAGE_REPORT, report))
    }

    /**
     * Releases any active Pen-Mouse hover (`InRange=0`) once mouse movement stops and no mouse buttons
     * are held down, ensuring Touch (`0x13`) and Keyboard (`0x00`) are never blocked by digitizer arbitration.
     */
    fun releaseStylusMouseHover() {
        val anyMouseHeld = synchronized(inputStateLock) {
            activeMouseButtons != 0 || genLeftDown || genRightDown
        }
        if (!anyMouseHeld) {
            ensurePenReleasedIfNeeded()
        }
    }

    /**
     * Sends Stylus / Pen input report (Report ID 0x14, HIDC type = Gesture/0x06):
     *   flags: bit0=tip, bit1=barrel, bit2=invert, bit3=eraser, bit4=inRange
     *   x, y: [0..32767]
     *   pressure: [0..4095]
     *   tiltX, tiltY: [-9000..9000] (0.01 deg units, e.g. 45 deg = 4500)
     */
    fun sendStylusReport(
        flags: Int,
        x: Int,
        y: Int,
        pressure: Int,
        tiltX: Int,
        tiltY: Int,
        scanTime100Us: Int = currentScanTime100Us()
    ) {
        if (!isDispatchActive()) return
        val caps = negotiatedCaps
        val cx = x.coerceIn(0, 32767)
        val cy = y.coerceIn(0, 32767)
        val inRange = (flags and 0x10) != 0

        if (!caps.hidcGesture) {
            synchronized(inputStateLock) {
                penInRangeActive = false
                lastPenX = cx
                lastPenY = cy
            }
            if (caps.genericMultiTouch || caps.genericSingleTouch) {
                val tip = (flags and 0x01) != 0
                val eventType = if (tip) GENERIC_TOUCH_DOWN else GENERIC_TOUCH_UP
                txPenCount.incrementAndGet()
                sendGenericSingleTouch(eventType, normToPxX(cx), normToPxY(cy), 0)
            }
            return
        }

        val penTotal = txPenCount.incrementAndGet()
        if (!loggedFirstPen) {
            loggedFirstPen = true
            onLog("INFO", "First S-Pen Stylus report dispatched via HIDC (flags=0x${flags.toString(16)}, x=$cx, y=$cy)")
        } else if (penTotal == 100) {
            onLog("DEBUG", "UIBC Stylus active (100 reports sent)")
        }

        val prevStylusFlags: Int
        synchronized(inputStateLock) {
            prevStylusFlags = lastSentStylusFlags
            lastSentStylusFlags = if (inRange) (flags and 0x1F) else -1
            penInRangeActive = inRange
            lastPenX = cx
            lastPenY = cy
        }
        val cp = pressure.coerceIn(0, 4095)
        val tx = tiltX.coerceIn(-9000, 9000)
        val ty = tiltY.coerceIn(-9000, 9000)
        val st = scanTime100Us and 0xFFFF

        val report = ByteArray(14)
        report[0] = 0x14 // Report ID
        report[1] = (flags and 0x1F).toByte()
        putLe16(report, 2, cx)
        putLe16(report, 4, cy)
        putLe16(report, 6, cp)
        putLe16(report, 8, tx)
        putLe16(report, 10, ty)
        putLe16(report, 12, st)

        val cleanFlags = flags and 0x1F
        val isPureMove = inRange && cleanFlags == prevStylusFlags && testPacketSink == null
        if (!isPureMove) {
            latestMoveSlots[MOVE_SLOT_STYLUS].set(null)
        }
        enqueue(
            buildHidcPacket(HID_TYPE_GESTURE, HID_USAGE_REPORT, report),
            moveSlot = if (isPureMove) MOVE_SLOT_STYLUS else -1
        )
    }

    /**
     * Sends Multi-Touch HIDC report (Report ID 0x13, up to 10 simultaneous fingers in hybrid chunks of 5)
     * or Generic Multi-Touch / Single-Touch fallback when HIDC MultiTouch wasn't negotiated.
     */
    fun sendMultiTouchReport(points: List<TouchPoint>, scanTime100Us: Int = currentScanTime100Us()) {
        if (!isDispatchActive()) return
        val caps = negotiatedCaps
        ensurePenReleasedIfNeeded(scanTime100Us)
        val prevTouchActive = synchronized(inputStateLock) {
            val prev = hasActiveTouch
            hasActiveTouch = points.any { it.tipDown }
            points.firstOrNull()?.let {
                lastTouchNormX = it.normX
                lastTouchNormY = it.normY
            }
            prev
        }

        if (!caps.hidcMultiTouch) {
            if (caps.genericMultiTouch || caps.genericSingleTouch) {
                val anyDown = points.any { it.tipDown }
                val inputType = when {
                    !prevTouchActive && anyDown -> GENERIC_TOUCH_DOWN
                    anyDown -> GENERIC_TOUCH_MOVE
                    else -> GENERIC_TOUCH_UP
                }
                txTouchCount.incrementAndGet()
                if (!loggedFirstTouch) {
                    loggedFirstTouch = true
                    onLog("INFO", "First MultiTouch report dispatched via GENERIC (${points.size} ptrs)")
                }
                sendGenericMultiTouch(points, caps.genericMultiTouch, inputType)
            }
            return
        }

        txTouchCount.incrementAndGet()
        if (!loggedFirstTouch) {
            loggedFirstTouch = true
            onLog("INFO", "First MultiTouch report dispatched via HIDC (${points.size} ptrs)")
        }

        val total = points.size.coerceAtMost(10)
        val nowTouchActive = points.any { it.tipDown }
        val prevCount: Int
        synchronized(inputStateLock) {
            prevCount = lastTouchPointCount
            lastTouchPointCount = if (nowTouchActive) total else 0
        }
        val isPureTouchMove = testPacketSink == null &&
            prevTouchActive && nowTouchActive && total in 1..5 && total == prevCount

        if (total == 0) {
            latestMoveSlots[MOVE_SLOT_TOUCH].set(null)
            enqueue(buildHidcPacket(HID_TYPE_MULTITOUCH, HID_USAGE_REPORT, buildSingleMtChunk(0, scanTime100Us, emptyList())))
            return
        }
        val firstBatch = points.subList(0, total.coerceAtMost(5))
        if (!isPureTouchMove) {
            latestMoveSlots[MOVE_SLOT_TOUCH].set(null)
        }
        enqueue(
            buildHidcPacket(HID_TYPE_MULTITOUCH, HID_USAGE_REPORT, buildSingleMtChunk(total, scanTime100Us, firstBatch)),
            moveSlot = if (isPureTouchMove) MOVE_SLOT_TOUCH else -1
        )
        if (total > 5) {
            val secondBatch = points.subList(5, total)
            enqueue(buildHidcPacket(HID_TYPE_MULTITOUCH, HID_USAGE_REPORT, buildSingleMtChunk(0, scanTime100Us, secondBatch)))
        }
    }

    internal fun buildSingleMtChunk(
        contactCountField: Int,
        scanTime100Us: Int,
        chunkPoints: List<TouchPoint>
    ): ByteArray {
        // 1(ReportID 0x13) + 1(ContactCount) + 2(ScanTime) + 5 * 12(Finger) = 64 bytes
        val report = ByteArray(64)
        report[0] = 0x13
        report[1] = (contactCountField and 0xFF).toByte()
        putLe16(report, 2, scanTime100Us and 0xFFFF)
        val activeCount = chunkPoints.size.coerceAtMost(5)
        for (i in 0 until activeCount) {
            val pt = chunkPoints[i]
            val off = 4 + i * 12
            val bits = (if (pt.tipDown) 0x01 else 0x00) or (if (pt.confidence) 0x02 else 0x00)
            report[off] = bits.toByte()
            report[off + 1] = (pt.slotId.coerceIn(0, 99)).toByte()
            putLe16(report, off + 2, pt.width.coerceIn(20, 1000))
            putLe16(report, off + 4, pt.width.coerceIn(20, 1000))
            putLe16(report, off + 6, pt.normX.coerceIn(0, 32767))
            putLe16(report, off + 8, pt.normY.coerceIn(0, 32767))
            putLe16(report, off + 10, 0) // azimuth
        }
        // Assign distinct unused ContactIDs (90..94) to empty padded slots so ContactID=0 never collides
        for (i in activeCount until 5) {
            val off = 4 + i * 12
            report[off] = 0x00
            report[off + 1] = (90 + i).toByte()
        }
        return report
    }

    private fun buildHidMousePacket(
        buttons: Int,
        dx: Int,
        dy: Int,
        vWheel: Int = 0,
        hWheel: Int = 0
    ): ByteArray {
        val report = if (usesExtendedMouseId()) {
            byteArrayOf(
                0x28,
                (buttons and 0xFF).toByte(),
                dx.coerceIn(-127, 127).toByte(),
                dy.coerceIn(-127, 127).toByte(),
                vWheel.coerceIn(-127, 127).toByte(),
                hWheel.coerceIn(-127, 127).toByte()
            )
        } else {
            byteArrayOf(
                (buttons and 0x07).toByte(),
                dx.coerceIn(-127, 127).toByte(),
                dy.coerceIn(-127, 127).toByte(),
                vWheel.coerceIn(-127, 127).toByte()
            )
        }
        return buildHidcPacket(hidMouseTargetType(), HID_USAGE_REPORT, report)
    }

    /**
     * Sends relative mouse event (buttons bitmask + relX + relY + vWheel + hWheel),
     * supporting:
     *  - Standard 50B No-Report-ID USB Boot Mouse (`auto_boot_hidc` -> 4B report `[buttons, dx, dy, vWheel]`)
     *  - 57B Extended Mouse (`hidc_extended` -> 6B report `[0x28, buttons, dx, dy, vWheel, hWheel]`)
     *  - Stylus-Mouse Digitizer Hybrid (`stylus_mouse_hidc` and live `auto_boot_hidc`): routes cursor
     *    position + Left/Right click over the Windows Precision Stylus (`0x14`) channel so Windows 11
     *    always moves and clicks the cursor even if `HID_TYPE_MOUSE` is filtered by `MsgToWin32k`.
     *  - GENERIC UIBC fallback (`generic_uibc`).
     */
    fun sendMouseReport(buttons: Int, dx: Int, dy: Int, vWheel: Int = 0, hWheel: Int = 0) {
        if (!isDispatchActive()) return
        val caps = negotiatedCaps
        val mode = kbdMouseMode.lowercase(Locale.US)
        val forceGeneric = mode == "generic_uibc"
        val composite = isCompositeRemoteHid() || usesCompositeMouseGamepad()
        val canHidMouse = caps.hidcMouse || composite
        // Windows 11 always negotiates Mouse/USB (HIDC) and never GENERIC Mouse, so the default hybrid mode MUST
        // send native HID_TYPE_MOUSE (0x28) reports. The Stylus bridge is used only when explicitly selected
        // ("stylus_mouse_hidc") or when no Mouse channel was negotiated at all.
        val useStylusOnly = ((mode == "stylus_mouse_hidc") || (!canHidMouse && !forceGeneric && !caps.genericMouse)) && caps.hidcGesture

        val leftDown = (buttons and 0x01) != 0
        val rightDown = (buttons and 0x02) != 0
        var prevLeft = false
        var prevRight = false
        var nx = 0
        var ny = 0
        var normX = 16384
        var normY = 16384
        synchronized(inputStateLock) {
            activeMouseButtons = buttons and 0xFF
            val maxW = (videoW - 1).coerceAtLeast(1)
            val maxH = (videoH - 1).coerceAtLeast(1)
            if (dx != 0 || dy != 0) {
                genMouseX = (genMouseX + dx).coerceIn(0, maxW)
                genMouseY = (genMouseY + dy).coerceIn(0, maxH)
                genNormX = ((genMouseX.toLong() * 32767L) / maxW).toInt().coerceIn(0, 32767)
                genNormY = ((genMouseY.toLong() * 32767L) / maxH).toInt().coerceIn(0, 32767)
            }
            prevLeft = genLeftDown
            prevRight = genRightDown
            genLeftDown = leftDown
            genRightDown = rightDown
            nx = genMouseX
            ny = genMouseY
            normX = genNormX
            normY = genNormY
        }

        if (useStylusOnly) {
            val mCount = txMouseCount.incrementAndGet()
            if (!loggedFirstMouse) {
                loggedFirstMouse = true
                onLog("INFO", "First Mouse report dispatched via Stylus-Mouse Digitizer (0x14) at ($normX, $normY), btn=0x${(buttons and 0xFF).toString(16)}")
            } else if (mCount <= 3) {
                onLog("DEBUG", "UIBC TX Mouse#$mCount (Stylus-Bridge): ($normX,$normY) btn=0x${(buttons and 0xFF).toString(16)}")
            }
            val flags = when {
                rightDown -> 0x13 // Tip + Barrel + InRange (Windows 11 Right-Click)
                leftDown -> 0x11  // Tip + InRange (Windows 11 Left-Click / Drag)
                else -> 0x10      // InRange hover (moves Windows 11 cursor)
            }
            val pressure = if (leftDown || rightDown) 2048 else 0
            sendStylusReport(flags, normX, normY, pressure, 0, 0)
            if ((vWheel != 0 || hWheel != 0) && caps.hidcMouse) {
                val wheelReport = if (usesExtendedMouseId()) {
                    byteArrayOf(0x28, 0, 0, 0, vWheel.coerceIn(-127, 127).toByte(), hWheel.coerceIn(-127, 127).toByte())
                } else {
                    byteArrayOf(0, 0, 0, vWheel.coerceIn(-127, 127).toByte())
                }
                enqueue(buildHidcPacket(HID_TYPE_MOUSE, HID_USAGE_REPORT, wheelReport))
            }
            return
        }

        ensurePenReleasedIfNeeded()

        val preferGeneric = (mode == "generic_uibc" || mode == "hybrid_generic_hidc")
        val sendGen = (forceGeneric && (caps.genericMouse || caps.genericSingleTouch || caps.genericMultiTouch || testPacketSink != null)) ||
            (preferGeneric && caps.genericMouse) ||
            (!canHidMouse && (caps.genericMouse || caps.genericSingleTouch || caps.genericMultiTouch))
        val sendHid = !forceGeneric && canHidMouse && (!preferGeneric || !sendGen)

        if (!sendHid && !sendGen && !loggedNoMouseCapWarn) {
            loggedNoMouseCapWarn = true
            onLog("WARN", "Windows M4 did not enable Mouse input in wfd_uibc_capability (${caps.summaryLabel()}). Check 'Allow input' in Win+K.")
        }

        if (sendHid) {
            val mCount = txMouseCount.incrementAndGet()
            val cleanButtons = buttons and 0xFF
            val prevDispatchedButtons = lastDispatchedMouseButtons
            val isPureMove = (testPacketSink == null && cleanButtons == prevDispatchedButtons && vWheel == 0 && hWheel == 0)
            lastDispatchedMouseButtons = cleanButtons
            if (isPureMove) {
                if (!loggedFirstMouse) {
                    val sample = buildHidMousePacket(cleanButtons, dx, dy, vWheel, hWheel)
                    loggedFirstMouse = true
                    onLog("INFO", "First Mouse report dispatched via HIDC ($kbdMouseMode, btn=0x${cleanButtons.toString(16)}, dx=$dx, dy=$dy, vw=$vWheel, hw=$hWheel, pkt=${sample.joinToString("") { "%02x".format(it) }})")
                } else if (mCount <= 3) {
                    val sample = buildHidMousePacket(cleanButtons, dx, dy, vWheel, hWheel)
                    onLog("DEBUG", "UIBC TX Mouse#$mCount HIDC: ${sample.joinToString("") { "%02x".format(it) }}")
                }
                if (running.get() && isConnected && inputEnabledBySource) {
                    synchronized(mouseDeltaLock) {
                        pendingMouseDx += dx
                        pendingMouseDy += dy
                        pendingMouseButtons = cleanButtons
                        hasPendingMouseMove = true
                    }
                    if (moveWakePending.compareAndSet(false, true)) {
                        if (!sendQueue.offer(WAKE_COALESCE_SENTINEL)) {
                            moveWakePending.set(false)
                        }
                    }
                }
                return
            }

            var extraDx = 0
            var extraDy = 0
            synchronized(mouseDeltaLock) {
                if (hasPendingMouseMove) {
                    extraDx = pendingMouseDx
                    extraDy = pendingMouseDy
                    pendingMouseDx = 0
                    pendingMouseDy = 0
                    hasPendingMouseMove = false
                }
            }
            var remDx = dx + extraDx
            var remDy = dy + extraDy
            var guard = 0
            while ((remDx !in -127..127 || remDy !in -127..127) && guard < 12) {
                val stepX = remDx.coerceIn(-127, 127)
                val stepY = remDy.coerceIn(-127, 127)
                enqueue(buildHidMousePacket(prevDispatchedButtons, stepX, stepY), moveSlot = -1)
                remDx -= stepX
                remDy -= stepY
                guard++
            }
            val finalDx = remDx.coerceIn(-127, 127)
            val finalDy = remDy.coerceIn(-127, 127)
            val pkt = buildHidMousePacket(cleanButtons, finalDx, finalDy, vWheel, hWheel)
            if (!loggedFirstMouse) {
                loggedFirstMouse = true
                onLog("INFO", "First Mouse report dispatched via HIDC ($kbdMouseMode, btn=0x${cleanButtons.toString(16)}, dx=$finalDx, dy=$finalDy, vw=$vWheel, hw=$hWheel, pkt=${pkt.joinToString("") { "%02x".format(it) }})")
            } else if (mCount <= 3) {
                onLog("DEBUG", "UIBC TX Mouse#$mCount HIDC: ${pkt.joinToString("") { "%02x".format(it) }}")
            }
            enqueue(pkt, moveSlot = -1)
            return
        }

        if (!sendGen) return
        val mGenCount = txMouseCount.incrementAndGet()
        if (!loggedFirstMouse) {
            loggedFirstMouse = true
            onLog("INFO", "First Mouse report dispatched via GENERIC (btn=0x${(buttons and 0xFF).toString(16)}, dx=$dx, dy=$dy, abs=$nx,$ny)")
        } else if (mGenCount <= 3) {
            onLog("DEBUG", "UIBC TX Mouse#$mGenCount GENERIC: ($nx,$ny) btn=0x${(buttons and 0xFF).toString(16)}")
        }
        when {
            leftDown && !prevLeft -> sendGenericSingleTouch(GENERIC_TOUCH_DOWN, nx, ny, 0)
            !leftDown && prevLeft -> sendGenericSingleTouch(GENERIC_TOUCH_UP, nx, ny, 0)
            dx != 0 || dy != 0 -> sendGenericSingleTouch(GENERIC_TOUCH_MOVE, nx, ny, 0)
        }
        // Native Windows 11 Right-Click support when using GENERIC Mouse + HIDC Stylus:
        // A Stylus Tip+Barrel+InRange (0x13) tap at (normX, normY) triggers a native right-click context menu!
        if (caps.hidcGesture && (rightDown != prevRight)) {
            val st = currentScanTime100Us() and 0xFFFF
            if (rightDown) {
                val rPress = ByteArray(14).apply {
                    this[0] = 0x14
                    this[1] = 0x13 // Tip + Barrel + InRange
                    putLe16(this, 2, normX)
                    putLe16(this, 4, normY)
                    putLe16(this, 6, 2048)
                    putLe16(this, 12, st)
                }
                enqueue(buildHidcPacket(HID_TYPE_GESTURE, HID_USAGE_REPORT, rPress))
            } else {
                val rHover = ByteArray(14).apply {
                    this[0] = 0x14
                    this[1] = 0x10 // InRange only (Tip & Barrel released)
                    putLe16(this, 2, normX)
                    putLe16(this, 4, normY)
                    putLe16(this, 12, st)
                }
                val rOut = ByteArray(14).apply {
                    this[0] = 0x14
                    this[1] = 0x00 // Out of range so Touch/Mouse remains unblocked
                    putLe16(this, 2, normX)
                    putLe16(this, 4, normY)
                    putLe16(this, 12, st)
                }
                enqueue(buildHidcPacket(HID_TYPE_GESTURE, HID_USAGE_REPORT, rHover))
                enqueue(buildHidcPacket(HID_TYPE_GESTURE, HID_USAGE_REPORT, rOut))
            }
        }
        if (vWheel != 0) {
            enqueue(buildGenericScrollPacket(isHorizontal = false, delta = vWheel))
        }
        if (hWheel != 0) {
            enqueue(buildGenericScrollPacket(isHorizontal = true, delta = hWheel))
        }
    }

    /**
     * Sends keyboard input via GENERIC UIBC Key Down/Up (`0x03`/`0x04`) or USB HID Keyboard
     * (Extended 9-byte Report ID `0x29` in `hybrid_generic_hidc`/`hidc_extended` or Boot 8-byte in `auto_boot_hidc`).
     * Guarantees a single active route per keystroke so characters are never double-typed.
     */
    fun sendKeyboardHidReport(
        modifiersMask: Int,
        hidUsageId: Int,
        pressed: Boolean,
        genericKeyCode: Int = 0
    ) {
        if (!isDispatchActive()) {
            if (pressed && loggedBlockedKeyCount < 5) {
                loggedBlockedKeyCount++
                onLog("WARN", "Keyboard event dropped (connected=$isConnected, inputEnabled=$inputEnabledBySource, hid=0x${(hidUsageId and 0xFF).toString(16)})")
            }
            return
        }
        val caps = negotiatedCaps
        val mode = kbdMouseMode.lowercase(Locale.US)
        val forceGeneric = mode == "generic_uibc"
        val isHybrid = mode == "hybrid_generic_hidc"
        val canHidKeyboard = caps.hidcKeyboard || isCompositeRemoteHid() || isAnyCompositeMouse01Keyboard()

        // Release Pen InRange hover if no mouse button is held so Windows 11 never blocks Keyboard input
        releaseStylusMouseHover()

        val resolvedCode = if (genericKeyCode in 1..0xFFFF) {
            genericKeyCode
        } else {
            hidUsageToAscii(hidUsageId, modifiersMask)
        }
        val cleanUsage = hidUsageId and 0xFF
        val cleanMods = modifiersMask and 0xFF
        val isExtendedKbd = usesExtendedKeyboardId()
        // All E.6 keyboard descriptors cover 0x00..0x65 (normalize Brazilian ABNT2 '/' 0x87 to standard '/' 0x38)
        val effectiveUsage = if (cleanUsage == 0x87) 0x38 else cleanUsage
        // Ctrl / Alt / Win shortcuts, pure modifiers, function keys, and arrows must use HIDC when available
        val hasCtrlAltGui = (cleanMods and 0xDD) != 0
        val isModifierOrNavOrFn = (effectiveUsage in 0xE0..0xE7) || (effectiveUsage in 0x3A..0x65) || (effectiveUsage == 0x39)
        val preferHidcForShortcut = hasCtrlAltGui || isModifierOrNavOrFn

        val (heldInHidc, heldInGeneric) = synchronized(activeKeys) {
            val inHidc = (effectiveUsage in 0x01..0x65 && activeKeys.contains(effectiveUsage)) ||
                (effectiveUsage in 0xE0..0xE7) ||
                (effectiveUsage == 0 && activeModMask != 0)
            val inGen = resolvedCode > 0 && activeGenericKeys.contains(resolvedCode)
            inHidc to inGen
        }
        val releaseFromHidc = !pressed && canHidKeyboard && heldInHidc
        val releaseFromGeneric = !pressed && caps.genericKeyboard && heldInGeneric

        val routeToGeneric: Boolean
        val routeToHidc: Boolean
        when {
            forceGeneric -> {
                if (caps.genericKeyboard || testPacketSink != null) {
                    routeToGeneric = true
                    routeToHidc = false
                } else {
                    routeToGeneric = false
                    routeToHidc = canHidKeyboard
                }
            }
            releaseFromHidc && !releaseFromGeneric -> {
                routeToHidc = true
                routeToGeneric = false
            }
            releaseFromGeneric && !releaseFromHidc -> {
                routeToGeneric = true
                routeToHidc = false
            }
            isHybrid -> {
                val wantGeneric = caps.genericKeyboard && !preferHidcForShortcut && resolvedCode > 0
                if (wantGeneric) {
                    routeToGeneric = true
                    routeToHidc = false
                } else if (canHidKeyboard) {
                    routeToGeneric = false
                    routeToHidc = true
                } else {
                    routeToGeneric = caps.genericKeyboard && resolvedCode > 0
                    routeToHidc = false
                }
            }
            else -> {
                if (canHidKeyboard && (effectiveUsage > 0 || cleanMods != 0 || !pressed || !caps.genericKeyboard || resolvedCode <= 0)) {
                    routeToHidc = true
                    routeToGeneric = false
                } else if (caps.genericKeyboard && resolvedCode > 0) {
                    routeToHidc = false
                    routeToGeneric = true
                } else {
                    routeToHidc = canHidKeyboard
                    routeToGeneric = false
                }
            }
        }

        if (!routeToHidc && !routeToGeneric && !loggedNoKbdCapWarn) {
            loggedNoKbdCapWarn = true
            onLog("WARN", "Windows M4 did not enable Keyboard input (${caps.summaryLabel()}). Check 'Allow input' in Win+K.")
        }

        if (routeToHidc) {
            val maxUsage = 0x65
            val maxKeys = 6
            val pkt: ByteArray? = synchronized(activeKeys) {
                val hadState = activeKeys.isNotEmpty() || activeModMask != 0
                // Skip sending an empty all-zero report for unmapped printable Unicode keys (e.g. 'ç' when HIDC-only)
                if (effectiveUsage == 0 && cleanMods == 0 && (!pressed || !hadState)) {
                    if (pressed) return@synchronized null
                }
                activeModMask = if (effectiveUsage in 0xE0..0xE7) {
                    val modBit = 1 shl (effectiveUsage - 0xE0)
                    if (pressed) (cleanMods or modBit) else (cleanMods and modBit.inv())
                } else {
                    cleanMods
                }
                if (effectiveUsage in 0x01..maxUsage) {
                    if (pressed) {
                        if (activeKeys.size >= maxKeys) {
                            val iter = activeKeys.iterator()
                            if (iter.hasNext()) {
                                iter.next()
                                iter.remove()
                            }
                        }
                        activeKeys.add(effectiveUsage)
                    } else {
                        activeKeys.remove(effectiveUsage)
                    }
                }
                val report = if (isExtendedKbd) {
                    ByteArray(9).also { buf ->
                        buf[0] = 0x29
                        buf[1] = (activeModMask and 0xFF).toByte()
                        buf[2] = 0x00
                        var idx = 3
                        for (k in activeKeys) {
                            if (idx >= 9) break
                            buf[idx++] = k.coerceAtMost(maxUsage).toByte()
                        }
                    }
                } else {
                    ByteArray(8).also { buf ->
                        // Standard 8-byte USB Boot Keyboard report (NO Report ID byte)
                        buf[0] = (activeModMask and 0xFF).toByte()
                        buf[1] = 0x00
                        var idx = 2
                        for (k in activeKeys) {
                            if (idx >= 8) break
                            buf[idx++] = k.coerceAtMost(maxUsage).toByte()
                        }
                    }
                }
                buildHidcPacket(hidKeyboardTargetType(), HID_USAGE_REPORT, report)
            }
            if (pkt != null) {
                val kCount = txKeyCount.incrementAndGet()
                if (!loggedFirstKey) {
                    loggedFirstKey = true
                    onLog("INFO", "First Keyboard event dispatched via HIDC ($kbdMouseMode, mods=0x${cleanMods.toString(16)}, hid=0x${effectiveUsage.toString(16)}, pressed=$pressed, pkt=${pkt.joinToString("") { "%02x".format(it) }})")
                } else if (kCount <= 12 || kCount % 25 == 0) {
                    onLog("DEBUG", "UIBC TX Key#$kCount HIDC (pressed=$pressed mods=0x${cleanMods.toString(16)} hid=0x${effectiveUsage.toString(16)}): ${pkt.joinToString("") { "%02x".format(it) }}")
                }
                enqueue(pkt)
            }
            return
        }

        if (!routeToGeneric || resolvedCode <= 0) return

        val kGenCount = txKeyCount.incrementAndGet()
        synchronized(activeKeys) {
            if (pressed) {
                activeGenericKeys.add(resolvedCode)
            } else {
                activeGenericKeys.remove(resolvedCode)
            }
        }
        val genPkt = buildGenericKeyPacket(pressed = pressed, keyCode1 = resolvedCode)
        if (!loggedFirstKey) {
            loggedFirstKey = true
            onLog("INFO", "First Keyboard event dispatched via GENERIC (keyCode=0x${resolvedCode.toString(16)}, pressed=$pressed, pkt=${genPkt.joinToString("") { "%02x".format(it) }})")
        } else if (kGenCount <= 5) {
            onLog("DEBUG", "UIBC TX Key#$kGenCount GENERIC (pressed=$pressed code=0x${resolvedCode.toString(16)}): ${genPkt.joinToString("") { "%02x".format(it) }}")
        }
        enqueue(genPkt)
    }

    /**
     * Dispatches a physical Gamepad/Controller button event via HIDC Gamepad (`HID_TYPE_JOYSTICK = 0x04`
     * when negotiated) and/or Keyboard+Mouse emulation (`controllerMode = "auto" | "hidc_gamepad" |
     * "emulate_kb_mouse" | "off"`).
     */
    fun sendGamepadButton(buttonBit: Int, emulatedHidUsage: Int, pressed: Boolean): Boolean {
        if (!isDispatchActive() || controllerMode == "off") return false
        val caps = negotiatedCaps
        val mode = controllerMode
        val composite = isCompositeRemoteHid() || usesCompositeMouseGamepad()
        val sendHidGamepad = (mode == "hidc_gamepad" || mode == "auto") && (caps.hidcJoystick || composite)
        val sendEmulated = (mode == "emulate_kb_mouse") || (!sendHidGamepad && (mode == "auto" || mode == "hidc_gamepad"))

        var gpPkt: ByteArray? = null
        if (sendHidGamepad && buttonBit in 0..16) {
            val report = synchronized(gamepadLock) {
                val bit = 1 shl buttonBit
                gamepadButtonsMask = if (pressed) (gamepadButtonsMask or bit) else (gamepadButtonsMask and bit.inv())
                buildGamepadReportBytes(
                    gamepadButtonsMask,
                    gamepadHat,
                    gamepadLx,
                    gamepadLy,
                    gamepadRx,
                    gamepadRy,
                    gamepadLt,
                    gamepadRt
                )
            }
            gpPkt = buildHidcPacket(hidGamepadTargetType(), HID_USAGE_REPORT, report)
            enqueue(gpPkt)
        }

        val gCount = txGamepadCount.incrementAndGet()
        if (!loggedFirstGamepad) {
            loggedFirstGamepad = true
            val hexPkt = gpPkt?.joinToString("") { "%02x".format(it) } ?: "-"
            onLog("INFO", "First Gamepad input dispatched (mode=$mode, hidType=0x${hidGamepadTargetType().toString(16)}, hidGamepad=$sendHidGamepad, emulateKbMouse=$sendEmulated, btn=$buttonBit, pressed=$pressed, pkt=$hexPkt)")
        } else if (gCount <= 3) {
            onLog("DEBUG", "UIBC TX Gamepad#$gCount: btn=$buttonBit hid=0x${emulatedHidUsage.toString(16)} pressed=$pressed")
        }

        if (sendEmulated && emulatedHidUsage > 0) {
            val shouldSend = synchronized(gamepadLock) {
                if (pressed) emulatedControllerKeys.add(emulatedHidUsage)
                else emulatedControllerKeys.remove(emulatedHidUsage)
            }
            if (shouldSend) {
                sendKeyboardHidReport(0, emulatedHidUsage, pressed)
            }
        }
        return sendHidGamepad || sendEmulated
    }

    /**
     * Dispatches physical Gamepad/Joystick analog sticks, triggers, and D-pad hat axes.
     */
    fun sendGamepadAxes(
        lx: Float,
        ly: Float,
        rx: Float,
        ry: Float,
        lt: Float,
        rt: Float,
        hatX: Float,
        hatY: Float
    ): Boolean {
        if (!isDispatchActive() || controllerMode == "off") return false
        val caps = negotiatedCaps
        val mode = controllerMode
        val composite = isCompositeRemoteHid() || usesCompositeMouseGamepad()
        val sendHidGamepad = (mode == "hidc_gamepad" || mode == "auto") && (caps.hidcJoystick || composite)
        val sendEmulated = (mode == "emulate_kb_mouse") || (!sendHidGamepad && (mode == "auto" || mode == "hidc_gamepad"))

        fun applyDeadzone(v: Float, dz: Float = 0.08f): Float =
            if (kotlin.math.abs(v) < dz) 0f else v.coerceIn(-1f, 1f)

        fun axisToU16(v: Float): Int {
            val d = applyDeadzone(v)
            return if (d == 0f) 32768 else kotlin.math.round((d + 1f) * 32767.5f).toInt().coerceIn(0, 65535)
        }

        val clx = axisToU16(lx)
        val cly = axisToU16(ly)
        val crx = axisToU16(rx)
        val cry = axisToU16(ry)
        val clt = kotlin.math.round(lt.coerceIn(0f, 1f) * 1023f).toInt().coerceIn(0, 1023)
        val crt = kotlin.math.round(rt.coerceIn(0f, 1f) * 1023f).toInt().coerceIn(0, 1023)
        val hatVal = computeHatSwitch(hatX, hatY)

        var gpPkt: ByteArray? = null
        if (sendHidGamepad) {
            val changedReport = synchronized(gamepadLock) {
                if (clx == gamepadLx && cly == gamepadLy && crx == gamepadRx && cry == gamepadRy &&
                    clt == gamepadLt && crt == gamepadRt && hatVal == gamepadHat
                ) {
                    null
                } else {
                    gamepadLx = clx
                    gamepadLy = cly
                    gamepadRx = crx
                    gamepadRy = cry
                    gamepadLt = clt
                    gamepadRt = crt
                    gamepadHat = hatVal
                    buildGamepadReportBytes(
                        gamepadButtonsMask,
                        gamepadHat,
                        gamepadLx,
                        gamepadLy,
                        gamepadRx,
                        gamepadRy,
                        gamepadLt,
                        gamepadRt
                    )
                }
            }
            if (changedReport != null) {
                gpPkt = buildHidcPacket(hidGamepadTargetType(), HID_USAGE_REPORT, changedReport)
                enqueue(
                    gpPkt,
                    moveSlot = if (testPacketSink == null) MOVE_SLOT_GAMEPAD else -1
                )
            }
        }

        if (clx != 32768 || cly != 32768 || crx != 32768 || cry != 32768 || clt > 20 || crt > 20 || hatVal != 0) {
            txGamepadCount.incrementAndGet()
            if (!loggedFirstGamepad) {
                loggedFirstGamepad = true
                val hexPkt = gpPkt?.joinToString("") { "%02x".format(it) } ?: "-"
                onLog("INFO", "First Gamepad analog input dispatched (mode=$mode, hidType=0x${hidGamepadTargetType().toString(16)}, hidGamepad=$sendHidGamepad, emulateKbMouse=$sendEmulated, pkt=$hexPkt)")
            }
        }

        if (sendEmulated) {
            // Left Stick -> WASD (W=0x1A, S=0x16, A=0x04, D=0x07), Hat D-Pad -> Arrow keys
            val axisKeys = listOf(
                0x1A to (ly < -0.38f),
                0x16 to (ly > 0.38f),
                0x04 to (lx < -0.38f),
                0x07 to (lx > 0.38f),
                0x52 to (hatY < -0.5f),
                0x51 to (hatY > 0.5f),
                0x50 to (hatX < -0.5f),
                0x4F to (hatX > 0.5f)
            )
            for ((hidUsage, active) in axisKeys) {
                val changed = synchronized(gamepadLock) {
                    if (active) emulatedControllerKeys.add(hidUsage)
                    else emulatedControllerKeys.remove(hidUsage)
                }
                if (changed) {
                    sendKeyboardHidReport(0, hidUsage, active)
                }
            }

            // Right Stick -> relative mouse look, RT -> Left click (0x01), LT -> Right click (0x02)
            val newMouseBtns = (if (rt > 0.45f) 0x01 else 0) or (if (lt > 0.45f) 0x02 else 0)
            val mdx = (applyDeadzone(rx, 0.12f) * 18f).toInt().coerceIn(-127, 127)
            val mdy = (applyDeadzone(ry, 0.12f) * 18f).toInt().coerceIn(-127, 127)
            val prevBtns = synchronized(gamepadLock) {
                val p = emulatedMouseButtons
                emulatedMouseButtons = newMouseBtns
                p
            }
            if (mdx != 0 || mdy != 0 || newMouseBtns != prevBtns) {
                sendMouseReport(newMouseBtns, mdx, mdy, 0, 0)
            }
        }
        return sendHidGamepad || sendEmulated
    }

    /**
     * Sends Consumer Control media/volume key tap (Report ID 0x2A, 16-bit usage).
     */
    fun sendConsumerReport(usage16: Int) {
        if (!isDispatchActive() || !negotiatedCaps.hidcRemoteControl) return
        if (usage16 !in 1..0x02FF) return
        if (!loggedFirstConsumer) {
            loggedFirstConsumer = true
            onLog("INFO", "First Consumer Control event dispatched via HIDC (usage=0x${usage16.toString(16)})")
        }
        val lo = (usage16 and 0xFF).toByte()
        val hi = ((usage16 ushr 8) and 0xFF).toByte()
        enqueue(buildHidcPacket(HID_TYPE_CONSUMER, HID_USAGE_REPORT, byteArrayOf(0x2A, lo, hi)))
        enqueue(buildHidcPacket(HID_TYPE_CONSUMER, HID_USAGE_REPORT, byteArrayOf(0x2A, 0x00, 0x00)))
    }

    fun sendGenericSingleTouch(inputType: Int, xPx: Int, yPx: Int, pointerId: Int) {
        // Miracast v2.3 Section 4.11.1 (Page 65): UIBC packet length must be padded to a 16-bit (even) boundary
        val rawLen = 4 + 3 + 1 + 5 // 13 bytes -> pad to 14 bytes
        val paddedLen = (rawLen + 1) and 0xFFFE
        val validPkt = ByteArray(paddedLen)
        validPkt[0] = 0x00 // Version=0, T=0, Reserved
        validPkt[1] = 0x00 // Input Category = GENERIC (0x00)
        putBe16(validPkt, 2, paddedLen)
        validPkt[4] = (inputType and 0xFF).toByte() // 0=Down, 1=Up, 2=Move
        putBe16(validPkt, 5, 6)
        validPkt[7] = 1
        validPkt[8] = (pointerId and 0xFF).toByte()
        putBe16(validPkt, 9, xPx.coerceIn(0, 65535))
        putBe16(validPkt, 11, yPx.coerceIn(0, 65535))
        enqueue(validPkt)
    }

    private fun sendGenericMultiTouch(
        points: List<TouchPoint>,
        multiSupported: Boolean,
        inputType: Int
    ) {
        if (points.isEmpty()) return
        val filtered = if (inputType != GENERIC_TOUCH_UP) {
            points.filter { it.tipDown }.ifEmpty { points }
        } else {
            points
        }
        val outPts = if (multiSupported) filtered else filtered.take(1)
        val bodyLen = 1 + outPts.size * 5
        val rawLen = 4 + 3 + bodyLen
        val paddedLen = (rawLen + 1) and 0xFFFE
        val pkt = ByteArray(paddedLen)
        pkt[0] = 0x00
        pkt[1] = 0x00
        putBe16(pkt, 2, paddedLen)
        pkt[4] = (inputType and 0xFF).toByte()
        putBe16(pkt, 5, bodyLen)
        pkt[7] = outPts.size.toByte()
        var off = 8
        for (p in outPts) {
            pkt[off++] = p.slotId.toByte()
            putBe16(pkt, off, normToPxX(p.normX))
            off += 2
            putBe16(pkt, off, normToPxY(p.normY))
            off += 2
        }
        enqueue(pkt)
    }

    private fun normToPxX(normX: Int): Int =
        ((normX.coerceIn(0, 32767).toLong() * (videoW - 1).coerceAtLeast(1)) / 32767L).toInt()

    private fun normToPxY(normY: Int): Int =
        ((normY.coerceIn(0, 32767).toLong() * (videoH - 1).coerceAtLeast(1)) / 32767L).toInt()

    private fun currentScanTime100Us(): Int {
        return (((System.currentTimeMillis() - startTimeMs) * 10L) and 0xFFFFL).toInt()
    }

    companion object {
        const val HID_IFACE_USB = 0x01
        const val HID_TYPE_KEYBOARD = 0x00
        const val HID_TYPE_MOUSE = 0x01
        const val HID_TYPE_MULTITOUCH = 0x03
        const val HID_TYPE_JOYSTICK = 0x04
        const val HID_TYPE_GESTURE = 0x06
        const val HID_TYPE_CONSUMER = 0x07

        const val HID_USAGE_REPORT = 0x00
        const val HID_USAGE_DESCRIPTOR = 0x01

        private const val MOVE_SLOT_TOUCH = 0
        private const val MOVE_SLOT_STYLUS = 1
        private const val MOVE_SLOT_GAMEPAD = 3
        private val WAKE_COALESCE_SENTINEL = ByteArray(0)

        const val GENERIC_TOUCH_DOWN = 0
        const val GENERIC_TOUCH_UP = 1
        const val GENERIC_TOUCH_MOVE = 2
        const val GENERIC_KEY_DOWN = 3
        const val GENERIC_KEY_UP = 4
        const val GENERIC_SCROLL_VERTICAL = 6
        const val GENERIC_SCROLL_HORIZONTAL = 7

        private val ALL_DEFAULT_CAPS = RtspSessionEngine.UibcCapabilities(
            port = 0,
            hasHidc = true,
            hasGeneric = true,
            hidcTypes = emptySet(),
            genericTypes = emptySet()
        )

        internal fun computeHatSwitch(hatX: Float, hatY: Float): Int {
            val left = hatX < -0.5f
            val right = hatX > 0.5f
            val up = hatY < -0.5f
            val down = hatY > 0.5f
            return when {
                up && right -> 2
                down && right -> 4
                down && left -> 6
                up && left -> 8
                up -> 1
                right -> 3
                down -> 5
                left -> 7
                else -> 0 // neutral (Logical 1..8 -> 0 = Null state)
            }
        }

        internal fun buildGamepadReportBytes(
            buttonsMask: Int,
            hat: Int,
            lx: Int,
            ly: Int,
            rx: Int,
            ry: Int,
            lt: Int,
            rt: Int
        ): ByteArray {
            // 17-byte W3C Standard 17-button + 6x16-bit Generic Desktop axes Gamepad Report (Report ID 0x2B):
            //   [0]=0x2B, [1..2]=X(LX), [3..4]=Y(LY), [5..6]=Z(RX), [7..8]=Rx(RY),
            //   [9..10]=Ry(LT centered 32768..65535), [11..12]=Rz(RT centered 32768..65535),
            //   [13]=Hat(1..8, 0=neutral), [14..16]=contiguous 17 W3C buttons (B0..B16) + 7 pad bits
            val report = ByteArray(17)
            report[0] = 0x2B
            putLe16(report, 1, lx.coerceIn(0, 65535))
            putLe16(report, 3, ly.coerceIn(0, 65535))
            putLe16(report, 5, rx.coerceIn(0, 65535))
            putLe16(report, 7, ry.coerceIn(0, 65535))
            val effLt = if (lt > 0) lt.coerceIn(0, 1023) else if ((buttonsMask and (1 shl 10)) != 0) 1023 else 0
            val effRt = if (rt > 0) rt.coerceIn(0, 1023) else if ((buttonsMask and (1 shl 11)) != 0) 1023 else 0
            val ltAxis = 32768 + ((effLt * 32767) / 1023)
            val rtAxis = 32768 + ((effRt * 32767) / 1023)
            putLe16(report, 9, ltAxis.coerceIn(32768, 65535))
            putLe16(report, 11, rtAxis.coerceIn(32768, 65535))
            val effHat = if (hat in 1..8) {
                hat
            } else {
                val dx = (if ((buttonsMask and (1 shl 15)) != 0) 1f else 0f) -
                    (if ((buttonsMask and (1 shl 14)) != 0) 1f else 0f)
                val dy = (if ((buttonsMask and (1 shl 13)) != 0) 1f else 0f) -
                    (if ((buttonsMask and (1 shl 12)) != 0) 1f else 0f)
                computeHatSwitch(dx, dy)
            }
            report[13] = (effHat and 0x0F).toByte()
            var w3cBtns = 0
            if ((buttonsMask and (1 shl 0)) != 0) w3cBtns = w3cBtns or (1 shl 0)   // B0: A
            if ((buttonsMask and (1 shl 1)) != 0) w3cBtns = w3cBtns or (1 shl 1)   // B1: B
            if ((buttonsMask and (1 shl 2)) != 0) w3cBtns = w3cBtns or (1 shl 2)   // B2: X
            if ((buttonsMask and (1 shl 3)) != 0) w3cBtns = w3cBtns or (1 shl 3)   // B3: Y
            if ((buttonsMask and (1 shl 4)) != 0) w3cBtns = w3cBtns or (1 shl 4)   // B4: LB
            if ((buttonsMask and (1 shl 5)) != 0) w3cBtns = w3cBtns or (1 shl 5)   // B5: RB
            if ((buttonsMask and (1 shl 10)) != 0 || effLt > 100) w3cBtns = w3cBtns or (1 shl 6) // B6: LT
            if ((buttonsMask and (1 shl 11)) != 0 || effRt > 100) w3cBtns = w3cBtns or (1 shl 7) // B7: RT
            if ((buttonsMask and (1 shl 6)) != 0) w3cBtns = w3cBtns or (1 shl 8)   // B8: View/Back
            if ((buttonsMask and (1 shl 7)) != 0) w3cBtns = w3cBtns or (1 shl 9)   // B9: Menu/Start
            if ((buttonsMask and (1 shl 8)) != 0) w3cBtns = w3cBtns or (1 shl 10)  // B10: L3
            if ((buttonsMask and (1 shl 9)) != 0) w3cBtns = w3cBtns or (1 shl 11)  // B11: R3
            val dpadUp = (buttonsMask and (1 shl 12)) != 0 || effHat == 1 || effHat == 2 || effHat == 8
            val dpadDown = (buttonsMask and (1 shl 13)) != 0 || effHat == 4 || effHat == 5 || effHat == 6
            val dpadLeft = (buttonsMask and (1 shl 14)) != 0 || effHat == 6 || effHat == 7 || effHat == 8
            val dpadRight = (buttonsMask and (1 shl 15)) != 0 || effHat == 2 || effHat == 3 || effHat == 4
            if (dpadUp) w3cBtns = w3cBtns or (1 shl 12)    // B12: D-Pad Up
            if (dpadDown) w3cBtns = w3cBtns or (1 shl 13)  // B13: D-Pad Down
            if (dpadLeft) w3cBtns = w3cBtns or (1 shl 14)  // B14: D-Pad Left
            if (dpadRight) w3cBtns = w3cBtns or (1 shl 15) // B15: D-Pad Right
            if ((buttonsMask and (1 shl 16)) != 0) w3cBtns = w3cBtns or (1 shl 16) // B16: Guide
            report[14] = (w3cBtns and 0xFF).toByte()
            report[15] = ((w3cBtns ushr 8) and 0xFF).toByte()
            report[16] = ((w3cBtns ushr 16) and 0x01).toByte()
            return report
        }

        private fun buildHidcDescriptorPacket(hidType: Int, payload: ByteArray): ByteArray =
            buildHidcPacket(
                hidType = hidType,
                usage = HID_USAGE_DESCRIPTOR,
                payload = payload,
                includeTimestamp = true,
                timestamp16 = (((System.currentTimeMillis() * 10L) and 0xFFFFL).toInt())
            )

        fun buildHidcPacket(
            hidType: Int,
            usage: Int,
            payload: ByteArray,
            includeTimestamp: Boolean = false,
            timestamp16: Int = 0,
            hidIface: Int = HID_IFACE_USB
        ): ByteArray {
            // Miracast v2.3 Section 4.11.1 (Page 65):
            // "The length of a UIBC message is variable, and has an even number of octets. Specifically, if a UIBC
            // message does not end at a 16-bit boundary, it is padded with up to one octet of value 0x00. The
            // Length field in the UIBC header indicates the number of octets in the UIBC message, including the padding."
            val hdrExtra = if (includeTimestamp) 2 else 0
            val rawLen = 4 + hdrExtra + 5 + payload.size
            val paddedLen = (rawLen + 1) and 0xFFFE
            val pkt = ByteArray(paddedLen)
            pkt[0] = if (includeTimestamp) 0x10.toByte() else 0x00 // Version=0, T=1 or 0
            pkt[1] = 0x01 // Input Category = HIDC (0x01)
            putBe16(pkt, 2, paddedLen)
            var off = 4
            if (includeTimestamp) {
                putBe16(pkt, off, timestamp16 and 0xFFFF)
                off += 2
            }
            pkt[off] = (hidIface and 0xFF).toByte()
            pkt[off + 1] = (hidType and 0xFF).toByte()
            pkt[off + 2] = (usage and 0xFF).toByte()
            putBe16(pkt, off + 3, payload.size)
            System.arraycopy(payload, 0, pkt, off + 5, payload.size)
            return pkt
        }

        internal fun buildGenericKeyPacket(pressed: Boolean, keyCode1: Int, keyCode2: Int = 0): ByteArray {
            // WFD Table 4-8: UIBC 4B hdr + 1B Type (3=Down, 4=Up) + 2B Len(5) + 1B reserved(0) + 2B key1 + 2B key2 = 12B (even)
            val pkt = ByteArray(12)
            pkt[0] = 0x00
            pkt[1] = 0x00 // GENERIC
            putBe16(pkt, 2, pkt.size)
            pkt[4] = (if (pressed) GENERIC_KEY_DOWN else GENERIC_KEY_UP).toByte()
            putBe16(pkt, 5, 5)
            pkt[7] = 0x00
            putBe16(pkt, 8, keyCode1 and 0xFFFF)
            putBe16(pkt, 10, keyCode2 and 0xFFFF)
            return pkt
        }

        internal fun buildGenericScrollPacket(isHorizontal: Boolean, delta: Int): ByteArray {
            // WFD Table 4-9: 4B UIBC hdr + 1B Type + 2B Len(2) + 2B scroll = 9B -> padded to 10B per Section 4.11.1
            val pkt = ByteArray(10)
            pkt[0] = 0x00
            pkt[1] = 0x00 // GENERIC
            putBe16(pkt, 2, pkt.size)
            pkt[4] = (if (isHorizontal) GENERIC_SCROLL_HORIZONTAL else GENERIC_SCROLL_VERTICAL).toByte()
            putBe16(pkt, 5, 2)
            val dirBit = if (isHorizontal) {
                if (delta < 0) 0x2000 else 0
            } else {
                if (delta > 0) 0x2000 else 0
            }
            val amount = kotlin.math.abs(delta).coerceIn(1, 0x1FFF)
            putBe16(pkt, 7, 0x4000 or dirBit or amount)
            return pkt
        }

        internal fun hidUsageToAscii(hidUsage: Int, modsMask: Int): Int {
            val shifted = (modsMask and 0x22) != 0
            val ctrl = (modsMask and 0x11) != 0
            if (ctrl && hidUsage in 0x04..0x1D) {
                return 1 + (hidUsage - 0x04)
            }
            return when (hidUsage) {
                in 0x04..0x1D -> (if (shifted) 'A'.code else 'a'.code) + (hidUsage - 0x04)
                in 0x1E..0x26 -> {
                    if (shifted) "!@#$%^&*("[hidUsage - 0x1E].code
                    else ('1'.code + (hidUsage - 0x1E))
                }
                0x27 -> if (shifted) ')'.code else '0'.code
                0x28, 0x58 -> 0x0D // Enter
                0x29 -> 0x1B       // Esc
                0x2A -> 0x08       // Backspace
                0x2B -> 0x09       // Tab
                0x2C -> ' '.code
                0x2D -> if (shifted) '_'.code else '-'.code
                0x2E -> if (shifted) '+'.code else '='.code
                0x2F -> if (shifted) '{'.code else '['.code
                0x30 -> if (shifted) '}'.code else ']'.code
                0x31 -> if (shifted) '|'.code else '\\'.code
                0x33 -> if (shifted) ':'.code else ';'.code
                0x34 -> if (shifted) '"'.code else '\''.code
                0x35 -> if (shifted) '~'.code else '`'.code
                0x36 -> if (shifted) '<'.code else ','.code
                0x37 -> if (shifted) '>'.code else '.'.code
                0x38, 0x87 -> if (shifted) '?'.code else '/'.code
                in 0x3A..0x45 -> 0xFFBE + (hidUsage - 0x3A) // F1..F12 (X11 KeySym)
                0x49 -> 0xFF63     // Insert
                0x4A -> 0xFF50     // Home
                0x4B -> 0xFF55     // Page Up
                0x4C -> 0x7F       // Delete
                0x4D -> 0xFF57     // End
                0x4E -> 0xFF56     // Page Down
                0x4F -> 0xFF53     // Right Arrow
                0x50 -> 0xFF51     // Left Arrow
                0x51 -> 0xFF54     // Down Arrow
                0x52 -> 0xFF52     // Up Arrow
                0xE0 -> 0xFFE3     // Left Ctrl
                0xE1 -> 0xFFE1     // Left Shift
                0xE2 -> 0xFFE9     // Left Alt
                0xE3 -> 0xFFEB     // Left Win/Super
                0xE4 -> 0xFFE4     // Right Ctrl
                0xE5 -> 0xFFE2     // Right Shift
                0xE6 -> 0xFFEA     // Right Alt
                0xE7 -> 0xFFEC     // Right Win/Super
                else -> 0
            }
        }

        private fun putBe16(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 1] = (value and 0xFF).toByte()
        }

        private fun putLe16(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        }

        private fun hex(s: String): ByteArray {
            val clean = s.replace(" ", "")
            val out = ByteArray(clean.length / 2)
            for (i in out.indices) {
                out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }

        // Standard 3-button + 5-bit pad Boot Relative Mouse + Wheel on Page 0x01 WITHOUT Report ID (52 bytes, 4-byte report [btn, dx, dy, wheel])
        val DESC_MOUSE_BOOT: ByteArray = hex(
            "05010902a1010901a1000509190129031500250195037501810295017505810105010930093109381581257f750895038106c0c0"
        )

        // Report ID 0x28: Extended Relative Mouse (buttons + X + Y + Wheel under Page 0x01; AC Pan under Page 0x0C, 57 bytes)
        val DESC_MOUSE: ByteArray = hex(
            "05010902a10185280901a1000509190129081500250195087501810205010930093109381581257f750895038106050c0a380295018106c0c0"
        )

        // Exact USB HID 1.11 Appendix E.6 Boot Keyboard Descriptor WITHOUT Report ID (63 bytes, ODD, 0 pad bytes, 8103/9103 WDA Const Var, 8-byte report [mod, 0x00, k1..k6])
        val DESC_KEYBOARD_BOOT: ByteArray = hex(
            "05010906a101050719e029e71500250175019508810295017508810395057501050819012905910295017503910395067508150025650507190029658100c0"
        )

        // Report ID 0x29: Exact Microsoft WDA (lazycast m2) Keyboard Descriptor with LED Output report (65 bytes, ODD, 0 pad bytes, 8103/9103 Const Var, 9-byte report [0x29, mod, 0x00, k1..k6])
        val DESC_KEYBOARD: ByteArray = hex(
            "05010906a1018529050719e029e71500250175019508810295017508810395057501050819012905910295017503910395067508150025650507190029658100c0"
        )

        // Report ID 0x29: Input-only Keyboard Descriptor without LEDs (47 bytes, ODD, 0 pad bytes, 8103 Const Var, 9-byte report [0x29, mod, 0x00, k1..k6])
        val DESC_KEYBOARD_INPUT_ONLY: ByteArray = hex(
            "05010906a1018529050719e029e71500250175019508810295017508810395067508150025650507190029658100c0"
        )

        // Report ID 0x2A: Consumer Control (media + volume + browser/AC Back/Home/Search up to 0x02FF)
        val DESC_CONSUMER: ByteArray = hex(
            "050c0901a101852a19002aff02150026ff02950175108100c0"
        )

        // Report ID 0x2B: W3C Standard 17-button + 6x16-bit Generic Desktop axes (X,Y,Z,Rx,Ry,Rz) + POV Hat Gamepad (92B EVEN for pairing, 17-byte report)
        private val DESC_GAMEPAD_EVEN: ByteArray = hex(
            "05010905a101852b0901a100093009310932093309340935150027ffff0000751095068102c00939150125083500463b01651475049501814235004500650075049501810305091901291115002501750195118102750795018103c0"
        )

        // Report ID 0x2B: Standalone W3C Standard 17-button + 6x16-bit axes + Hat Gamepad (93 bytes ODD, 0 pad bytes, 17-byte report)
        val DESC_GAMEPAD: ByteArray = hex(
            "05010905a101852b0901a100093009310932093309340935150027ffff0000751095068102c00939150125083500463b0166140075049501814235004500650075049501810305091901291115002501750195118102750795018103c0"
        )

        // Dual-TLC Mouse + W3C Gamepad HID Descriptor registered on HID_TYPE_MOUSE (0x01): 57 + 92 = 149 bytes (ODD, 0 pad bytes)
        val DESC_MOUSE_GAMEPAD: ByteArray = DESC_MOUSE + DESC_GAMEPAD_EVEN

        // Multi-TLC Composite HID Descriptor registered on HID_TYPE_MOUSE (0x01): 57 + 47 + 93 = 197 bytes (ODD, Input-Only 8103 Keyboard, 0 LED outputs)
        val DESC_MOUSE_COMPOSITE: ByteArray = DESC_MOUSE + DESC_KEYBOARD_INPUT_ONLY + DESC_GAMEPAD

        // Multi-TLC Composite WDA LED HID Descriptor registered on HID_TYPE_MOUSE (0x01): 57 + 65 + 93 = 215 bytes (ODD, WDA 8103/9103 Keyboard)
        val DESC_MOUSE_WDA_COMPOSITE: ByteArray = DESC_MOUSE + DESC_KEYBOARD + DESC_GAMEPAD

        // Multi-TLC Composite HID Descriptor registered on HID_TYPE_CONSUMER (0x07): 25 + 57 + 47 + 92 = 221 bytes (ODD, 0 pad bytes)
        val DESC_CONSUMER_COMPOSITE: ByteArray = DESC_CONSUMER + DESC_MOUSE + DESC_KEYBOARD_INPUT_ONLY + DESC_GAMEPAD_EVEN

        // Report ID 0x13 Input + 0x12 Feature: 5-finger Hybrid MultiTouch (supports 10 contacts via 0x12 Feature)
        val DESC_MULTITOUCH_5F: ByteArray = hex(
            "050d0904a1018513050d095495017508150025638102550c66011047ffff000027ffff00007510950109568102050d0922a102150025013500450055006500750195010942810209478102950481030600ff09109501750281027508050d095126630081027510550e651127ff7f00004640060948810209498102050109308102468403050109318102050d651447a08c000027a08c0000093f8102c0050d0922a102150025013500450055006500750195010942810209478102950481030600ff09109501750281027508050d095126630081027510550e651127ff7f00004640060948810209498102050109308102468403050109318102050d651447a08c000027a08c0000093f8102c0050d0922a102150025013500450055006500750195010942810209478102950481030600ff09109501750281027508050d095126630081027510550e651127ff7f00004640060948810209498102050109308102468403050109318102050d651447a08c000027a08c0000093f8102c0050d0922a102150025013500450055006500750195010942810209478102950481030600ff09109501750281027508050d095126630081027510550e651127ff7f00004640060948810209498102050109308102468403050109318102050d651447a08c000027a08c0000093f8102c0050d0922a102150025013500450055006500750195010942810209478102950481030600ff09109501750281027508050d095126630081027510550e651127ff7f00004640060948810209498102050109308102468403050109318102050d651447a08c000027a08c0000093f8102c0050d350045005500650085120955950175101500266400b102c0"
        )

        // Feature Report 0x12: Contact Count Maximum = 10
        val FEATURE_MT_MAX_CONTACTS_10: ByteArray = byteArrayOf(0x12, 0x0A, 0x00)

        // Report ID 0x14: Validated Windows Precision Stylus / Pen Descriptor (139 bytes with Global resets):
        //   flags(Tip, Barrel, Invert, Eraser, InRange), X(0..32767), Y(0..32767),
        //   TipPressure(0..4095), XTilt(-9000..9000), YTilt(-9000..9000), ScanTime(0..65535)
        val DESC_PEN_STYLUS: ByteArray = hex(
            "050d0902a10185140920a10009420944093c0945093215002501750195058102950381030501550e65110930350046000a26ff7f75109501810209314640068102050d6500550009303500450026ff0f8102550e6514093d16d8dc26282336d8dc4628238102093e8102550c6601100956150027ffff0000350047ffff000081023500450055006500c0c0"
        )
    }
}

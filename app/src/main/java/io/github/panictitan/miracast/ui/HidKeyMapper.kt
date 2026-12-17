package io.github.panictitan.miracast.ui

import android.view.KeyEvent

/**
 * Pure Kotlin Android KeyEvent -> USB HID Boot Keyboard (Page 0x07) & Consumer Control (Page 0x0C) mapper.
 */
object HidKeyMapper {

    /**
     * Converts Android KeyEvent.metaState into the 8-bit USB HID Boot Keyboard modifier mask:
     * bit0=LCtrl, bit1=LShift, bit2=LAlt, bit3=LGui, bit4=RCtrl, bit5=RShift, bit6=RAlt, bit7=RGui.
     */
    fun modifierMaskFromMetaState(metaState: Int): Int {
        var mask = 0
        val lCtrl = (metaState and KeyEvent.META_CTRL_LEFT_ON) != 0
        val rCtrl = (metaState and KeyEvent.META_CTRL_RIGHT_ON) != 0
        if (lCtrl || (!rCtrl && (metaState and KeyEvent.META_CTRL_ON) != 0)) mask = mask or 0x01
        if (rCtrl) mask = mask or 0x10

        val lShift = (metaState and KeyEvent.META_SHIFT_LEFT_ON) != 0
        val rShift = (metaState and KeyEvent.META_SHIFT_RIGHT_ON) != 0
        if (lShift || (!rShift && (metaState and KeyEvent.META_SHIFT_ON) != 0)) mask = mask or 0x02
        if (rShift) mask = mask or 0x20

        val lAlt = (metaState and KeyEvent.META_ALT_LEFT_ON) != 0
        val rAlt = (metaState and KeyEvent.META_ALT_RIGHT_ON) != 0
        if (lAlt || (!rAlt && (metaState and KeyEvent.META_ALT_ON) != 0)) mask = mask or 0x04
        if (rAlt) mask = mask or 0x40

        val lMeta = (metaState and KeyEvent.META_META_LEFT_ON) != 0
        val rMeta = (metaState and KeyEvent.META_META_RIGHT_ON) != 0
        if (lMeta || (!rMeta && (metaState and KeyEvent.META_META_ON) != 0)) mask = mask or 0x08
        if (rMeta) mask = mask or 0x80
        return mask
    }

    /**
     * Maps Android KeyEvent.KEYCODE_* to USB HID Keyboard/Keypad Page (0x07) usage ID, or 0 if unmapped.
     * Supports A-Z, 0-9, F1-F12, arrows, navigation, punctuation, Numpad, and L/R modifiers (0xE0..0xE7).
     */
    fun mapKeyCodeToHidUsage(keyCode: Int): Int {
        if (keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
            return 0x04 + (keyCode - KeyEvent.KEYCODE_A)
        }
        if (keyCode in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9) {
            return 0x1E + (keyCode - KeyEvent.KEYCODE_1)
        }
        if (keyCode in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12) {
            return 0x3A + (keyCode - KeyEvent.KEYCODE_F1)
        }
        if (keyCode in KeyEvent.KEYCODE_NUMPAD_1..KeyEvent.KEYCODE_NUMPAD_9) {
            return 0x59 + (keyCode - KeyEvent.KEYCODE_NUMPAD_1)
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_0 -> 0x27
            KeyEvent.KEYCODE_ENTER -> 0x28
            KeyEvent.KEYCODE_ESCAPE -> 0x29
            KeyEvent.KEYCODE_DEL -> 0x2A
            KeyEvent.KEYCODE_TAB -> 0x2B
            KeyEvent.KEYCODE_SPACE -> 0x2C
            KeyEvent.KEYCODE_MINUS -> 0x2D
            KeyEvent.KEYCODE_EQUALS -> 0x2E
            KeyEvent.KEYCODE_LEFT_BRACKET -> 0x2F
            KeyEvent.KEYCODE_RIGHT_BRACKET -> 0x30
            KeyEvent.KEYCODE_BACKSLASH -> 0x31
            KeyEvent.KEYCODE_SEMICOLON -> 0x33
            KeyEvent.KEYCODE_APOSTROPHE -> 0x34
            KeyEvent.KEYCODE_GRAVE -> 0x35
            KeyEvent.KEYCODE_COMMA -> 0x36
            KeyEvent.KEYCODE_PERIOD -> 0x37
            KeyEvent.KEYCODE_SLASH -> 0x38
            KeyEvent.KEYCODE_CAPS_LOCK -> 0x39
            KeyEvent.KEYCODE_SYSRQ -> 0x46
            KeyEvent.KEYCODE_SCROLL_LOCK -> 0x47
            KeyEvent.KEYCODE_BREAK -> 0x48
            KeyEvent.KEYCODE_INSERT -> 0x49
            KeyEvent.KEYCODE_MOVE_HOME -> 0x4A
            KeyEvent.KEYCODE_PAGE_UP -> 0x4B
            KeyEvent.KEYCODE_FORWARD_DEL -> 0x4C
            KeyEvent.KEYCODE_MOVE_END -> 0x4D
            KeyEvent.KEYCODE_PAGE_DOWN -> 0x4E
            KeyEvent.KEYCODE_DPAD_RIGHT -> 0x4F
            KeyEvent.KEYCODE_DPAD_LEFT -> 0x50
            KeyEvent.KEYCODE_DPAD_DOWN -> 0x51
            KeyEvent.KEYCODE_DPAD_UP -> 0x52
            KeyEvent.KEYCODE_NUM_LOCK -> 0x53
            KeyEvent.KEYCODE_NUMPAD_DIVIDE -> 0x54
            KeyEvent.KEYCODE_NUMPAD_MULTIPLY -> 0x55
            KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> 0x56
            KeyEvent.KEYCODE_NUMPAD_ADD -> 0x57
            KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x58
            KeyEvent.KEYCODE_NUMPAD_0 -> 0x62
            KeyEvent.KEYCODE_NUMPAD_DOT -> 0x63
            KeyEvent.KEYCODE_MENU -> 0x65
            KeyEvent.KEYCODE_NUMPAD_EQUALS -> 0x67
            KeyEvent.KEYCODE_NUMPAD_COMMA -> 0x85
            KeyEvent.KEYCODE_RO -> 0x87
            KeyEvent.KEYCODE_KATAKANA_HIRAGANA -> 0x88
            KeyEvent.KEYCODE_YEN -> 0x89
            KeyEvent.KEYCODE_NUMPAD_LEFT_PAREN -> 0xB6
            KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN -> 0xB7
            KeyEvent.KEYCODE_CTRL_LEFT -> 0xE0
            KeyEvent.KEYCODE_SHIFT_LEFT -> 0xE1
            KeyEvent.KEYCODE_ALT_LEFT -> 0xE2
            KeyEvent.KEYCODE_META_LEFT -> 0xE3
            KeyEvent.KEYCODE_CTRL_RIGHT -> 0xE4
            KeyEvent.KEYCODE_SHIFT_RIGHT -> 0xE5
            KeyEvent.KEYCODE_ALT_RIGHT -> 0xE6
            KeyEvent.KEYCODE_META_RIGHT -> 0xE7
            else -> 0
        }
    }

    /**
     * Fallback mapper from Linux evdev scan codes (`KeyEvent.scanCode`) to USB HID Keyboard Page (0x07)
     * usages. Ensures ABNT2 / international Bluetooth keyboards (including keys Android leaves as
     * `KEYCODE_UNKNOWN` or layout-shifted scancodes like ABNT2 `\ |` scanCode=86 and `/ ?` scanCode=89)
     * map to the exact physical HID key on Windows.
     */
    fun scanCodeToHidUsage(scanCode: Int): Int = when (scanCode) {
        1 -> 0x29 // Esc
        in 2..10 -> 0x1E + (scanCode - 2) // 1..9
        11 -> 0x27 // 0
        12 -> 0x2D // Minus
        13 -> 0x2E // Equal
        14 -> 0x2A // Backspace
        15 -> 0x2B // Tab
        16 -> 0x14 // Q
        17 -> 0x1A // W
        18 -> 0x08 // E
        19 -> 0x15 // R
        20 -> 0x17 // T
        21 -> 0x1C // Y
        22 -> 0x18 // U
        23 -> 0x0C // I
        24 -> 0x12 // O
        25 -> 0x13 // P
        26 -> 0x2F // Left Brace / ABNT2 ´ `
        27 -> 0x30 // Right Brace / ABNT2 [ {
        28 -> 0x28 // Enter
        29 -> 0xE0 // Left Ctrl
        30 -> 0x04 // A
        31 -> 0x16 // S
        32 -> 0x07 // D
        33 -> 0x09 // F
        34 -> 0x0A // G
        35 -> 0x0B // H
        36 -> 0x0D // J
        37 -> 0x0E // K
        38 -> 0x0F // L
        39 -> 0x33 // Semicolon / ABNT2 Ç
        40 -> 0x34 // Apostrophe / ABNT2 ~ ^
        41 -> 0x35 // Grave / ABNT2 ' "
        42 -> 0xE1 // Left Shift
        43 -> 0x31 // Backslash / ABNT2 ] }
        44 -> 0x1D // Z
        45 -> 0x1B // X
        46 -> 0x06 // C
        47 -> 0x19 // V
        48 -> 0x05 // B
        49 -> 0x11 // N
        50 -> 0x10 // M
        51 -> 0x36 // Comma
        52 -> 0x37 // Dot
        53 -> 0x38 // Slash / ABNT2 ; :
        54 -> 0xE5 // Right Shift
        55 -> 0x55 // Keypad *
        56 -> 0xE2 // Left Alt
        57 -> 0x2C // Space
        58 -> 0x39 // Caps Lock
        in 59..68 -> 0x3A + (scanCode - 59) // F1..F10
        69 -> 0x53 // Num Lock
        70 -> 0x47 // Scroll Lock
        71 -> 0x5F // Keypad 7
        72 -> 0x60 // Keypad 8
        73 -> 0x61 // Keypad 9
        74 -> 0x56 // Keypad -
        75 -> 0x5C // Keypad 4
        76 -> 0x5D // Keypad 5
        77 -> 0x5E // Keypad 6
        78 -> 0x57 // Keypad +
        79 -> 0x59 // Keypad 1
        80 -> 0x5A // Keypad 2
        81 -> 0x5B // Keypad 3
        82 -> 0x62 // Keypad 0
        83 -> 0x63 // Keypad .
        86 -> 0x64 // KEY_102ND (ABNT2 \ | next to LShift)
        87 -> 0x44 // F11
        88 -> 0x45 // F12
        89 -> 0x87 // KEY_RO (ABNT2 / ? next to RShift)
        96 -> 0x58 // Keypad Enter
        97 -> 0xE4 // Right Ctrl
        98 -> 0x54 // Keypad /
        99 -> 0x46 // SysRq / PrintScreen
        100 -> 0xE6 // Right Alt / AltGr
        102 -> 0x4A // Home
        103 -> 0x52 // Up
        104 -> 0x4B // Page Up
        105 -> 0x50 // Left
        106 -> 0x4F // Right
        107 -> 0x4D // End
        108 -> 0x51 // Down
        109 -> 0x4E // Page Down
        110 -> 0x49 // Insert
        111 -> 0x4C // Delete
        117 -> 0x67 // Keypad =
        119 -> 0x48 // Pause/Break
        121 -> 0x85 // Keypad ,
        124 -> 0x89 // Yen
        125 -> 0xE3 // Left Meta / Win
        126 -> 0xE7 // Right Meta / Win
        127 -> 0x65 // Compose / Menu
        else -> 0
    }

    /**
     * Maps media/volume/browser Android keycodes to USB HID Consumer Page (0x0C) 16-bit usages (<= 0x02FF), or 0 if unmapped.
     */
    fun mapKeyCodeToConsumerUsage(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BRIGHTNESS_UP -> 0x006F
        KeyEvent.KEYCODE_BRIGHTNESS_DOWN -> 0x0070
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 0x00B3
        KeyEvent.KEYCODE_MEDIA_REWIND -> 0x00B4
        KeyEvent.KEYCODE_MEDIA_NEXT -> 0x00B5
        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> 0x00B6
        KeyEvent.KEYCODE_MEDIA_STOP -> 0x00B7
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE -> 0x00CD
        KeyEvent.KEYCODE_VOLUME_MUTE -> 0x00E2
        KeyEvent.KEYCODE_VOLUME_UP -> 0x00E9
        KeyEvent.KEYCODE_VOLUME_DOWN -> 0x00EA
        KeyEvent.KEYCODE_CALCULATOR -> 0x0192
        KeyEvent.KEYCODE_EXPLORER -> 0x0194
        KeyEvent.KEYCODE_SEARCH -> 0x0221
        KeyEvent.KEYCODE_FORWARD -> 0x0225
        else -> 0
    }

    /**
     * Extracts a WFD UIBC GENERIC key code (ASCII / UTF-16 BMP) from an Android KeyEvent's keyCode & unicodeChar.
     */
    fun genericAsciiFromKeyEvent(keyCode: Int, unicodeChar: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D
        KeyEvent.KEYCODE_DEL -> 0x08
        KeyEvent.KEYCODE_TAB -> 0x09
        KeyEvent.KEYCODE_ESCAPE -> 0x1B
        KeyEvent.KEYCODE_SPACE -> 0x20
        KeyEvent.KEYCODE_FORWARD_DEL -> 0x7F
        else -> {
            val clean = unicodeChar and 0x7FFFFFFF
            if (clean in 1..0xFFFF) clean else 0
        }
    }

    /**
     * Maps a committed soft-keyboard US-ASCII character into `(modifierMask, hidUsageId)` pairs
     * for HID Boot Keyboard dispatch, or `null` if unmapped. Bit `0x02` represents Left Shift.
     */
    fun mapCharToHidKey(ch: Char): Pair<Int, Int>? = when (ch) {
        in 'a'..'z' -> 0x00 to (0x04 + (ch - 'a'))
        in 'A'..'Z' -> 0x02 to (0x04 + (ch - 'A'))
        in '1'..'9' -> 0x00 to (0x1E + (ch - '1'))
        '0' -> 0x00 to 0x27
        '!' -> 0x02 to 0x1E
        '@' -> 0x02 to 0x1F
        '#' -> 0x02 to 0x20
        '$' -> 0x02 to 0x21
        '%' -> 0x02 to 0x22
        '^' -> 0x02 to 0x23
        '&' -> 0x02 to 0x24
        '*' -> 0x02 to 0x25
        '(' -> 0x02 to 0x26
        ')' -> 0x02 to 0x27
        '\n', '\r' -> 0x00 to 0x28
        '\b' -> 0x00 to 0x2A
        '\t' -> 0x00 to 0x2B
        ' ' -> 0x00 to 0x2C
        '-' -> 0x00 to 0x2D
        '_' -> 0x02 to 0x2D
        '=' -> 0x00 to 0x2E
        '+' -> 0x02 to 0x2E
        '[' -> 0x00 to 0x2F
        '{' -> 0x02 to 0x2F
        ']' -> 0x00 to 0x30
        '}' -> 0x02 to 0x30
        '\\' -> 0x00 to 0x31
        '|' -> 0x02 to 0x31
        ';' -> 0x00 to 0x33
        ':' -> 0x02 to 0x33
        '\'' -> 0x00 to 0x34
        '"' -> 0x02 to 0x34
        '`' -> 0x00 to 0x35
        '~' -> 0x02 to 0x35
        ',' -> 0x00 to 0x36
        '<' -> 0x02 to 0x36
        '.' -> 0x00 to 0x37
        '>' -> 0x02 to 0x37
        '/' -> 0x00 to 0x38
        '?' -> 0x02 to 0x38
        else -> null
    }

    /**
     * Maps Android Gamepad / Controller key codes (`KeyEvent.KEYCODE_BUTTON_*` and `KEYCODE_DPAD_*`)
     * to `(gamepadButtonBit 0..16, emulatedKeyboardHidUsage)`. Returns `null` if not a gamepad button.
     */
    fun mapGamepadKeyCode(keyCode: Int): Pair<Int, Int>? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_1 -> 0 to 0x2C       // A -> Space
        KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_2 -> 1 to 0x29       // B -> Escape
        KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_3 -> 2 to 0x15       // X -> R
        KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_4 -> 3 to 0x09       // Y -> F
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_5 -> 4 to 0x14      // LB -> Q
        KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_6 -> 5 to 0x08      // RB -> E
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_7 -> 6 to 0x2B  // View/Back -> Tab
        KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_8 -> 7 to 0x28   // Menu/Start -> Enter
        KeyEvent.KEYCODE_BUTTON_MODE -> 16 to 0x29                              // Guide -> Escape
        KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_9 -> 8 to 0xE1  // L3 -> Left Shift
        KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.KEYCODE_BUTTON_10 -> 9 to 0xE0 // R3 -> Left Ctrl
        KeyEvent.KEYCODE_BUTTON_L2 -> 10 to 0x1D                                // L2 digital -> Z
        KeyEvent.KEYCODE_BUTTON_R2 -> 11 to 0x1B                                // R2 digital -> X
        KeyEvent.KEYCODE_DPAD_UP -> 12 to 0x52                                  // D-Pad Up -> Up Arrow
        KeyEvent.KEYCODE_DPAD_DOWN -> 13 to 0x51                                // D-Pad Down -> Down Arrow
        KeyEvent.KEYCODE_DPAD_LEFT -> 14 to 0x50                                // D-Pad Left -> Left Arrow
        KeyEvent.KEYCODE_DPAD_RIGHT -> 15 to 0x4F                               // D-Pad Right -> Right Arrow
        else -> null
    }
}

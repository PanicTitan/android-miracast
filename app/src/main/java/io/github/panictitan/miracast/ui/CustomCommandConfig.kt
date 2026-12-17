package io.github.panictitan.miracast.ui

import java.util.Locale

data class CustomCommand(
    val id: String,
    val name: String,
    val mods: Int,
    val hidUsage: Int
) {
    fun comboDisplay(): String = CustomCommandStore.formatCombo(mods, hidUsage)

    fun effectiveLabel(): String = name.trim().ifEmpty { comboDisplay() }
}

data class HidKeyOption(
    val usage: Int,
    val label: String,
    val category: String
)

/**
 * Pure-Kotlin catalog and serializer for user-defined keyboard shortcuts & single-key commands.
 * Encoded without `org.json` so JVM unit tests run without Android framework stubs.
 */
object CustomCommandStore {

    const val MOD_CTRL = 0x01
    const val MOD_SHIFT = 0x02
    const val MOD_ALT = 0x04
    const val MOD_WIN = 0x08

    val MOD_OPTIONS: List<Pair<Int, String>> = listOf(
        MOD_CTRL to "Ctrl",
        MOD_SHIFT to "Shift",
        MOD_ALT to "Alt",
        MOD_WIN to "Win"
    )

    val CATEGORIES: List<String> = listOf(
        "Nav",
        "A\u2013Z",
        "0\u20139",
        "F1\u2013F12",
        "Arrows",
        "Symbols",
        "Mod"
    )

    val KEY_OPTIONS: List<HidKeyOption> = buildList {
        // Modifiers only
        add(HidKeyOption(0x00, "None (Mod only)", "Mod"))

        // Nav / System
        add(HidKeyOption(0x28, "Enter", "Nav"))
        add(HidKeyOption(0x29, "Esc", "Nav"))
        add(HidKeyOption(0x2A, "Backspace", "Nav"))
        add(HidKeyOption(0x2B, "Tab", "Nav"))
        add(HidKeyOption(0x2C, "Space", "Nav"))
        add(HidKeyOption(0x46, "PrtSc", "Nav"))
        add(HidKeyOption(0x49, "Insert", "Nav"))
        add(HidKeyOption(0x4A, "Home", "Nav"))
        add(HidKeyOption(0x4B, "PgUp", "Nav"))
        add(HidKeyOption(0x4C, "Delete", "Nav"))
        add(HidKeyOption(0x4D, "End", "Nav"))
        add(HidKeyOption(0x4E, "PgDn", "Nav"))
        add(HidKeyOption(0x65, "Menu", "Nav"))

        // Arrows
        add(HidKeyOption(0x52, "Up", "Arrows"))
        add(HidKeyOption(0x51, "Down", "Arrows"))
        add(HidKeyOption(0x50, "Left", "Arrows"))
        add(HidKeyOption(0x4F, "Right", "Arrows"))

        // A-Z
        for (i in 0 until 26) {
            val ch = ('A'.code + i).toChar()
            add(HidKeyOption(0x04 + i, ch.toString(), "A\u2013Z"))
        }

        // 1-9, 0
        for (i in 1..9) {
            add(HidKeyOption(0x1E + (i - 1), i.toString(), "0\u20139"))
        }
        add(HidKeyOption(0x27, "0", "0\u20139"))

        // F1-F12
        for (i in 1..12) {
            add(HidKeyOption(0x3A + (i - 1), "F$i", "F1\u2013F12"))
        }

        // Symbols
        add(HidKeyOption(0x2D, "-", "Symbols"))
        add(HidKeyOption(0x2E, "=", "Symbols"))
        add(HidKeyOption(0x2F, "[", "Symbols"))
        add(HidKeyOption(0x30, "]", "Symbols"))
        add(HidKeyOption(0x31, "\\", "Symbols"))
        add(HidKeyOption(0x33, ";", "Symbols"))
        add(HidKeyOption(0x34, "'", "Symbols"))
        add(HidKeyOption(0x35, "`", "Symbols"))
        add(HidKeyOption(0x36, ",", "Symbols"))
        add(HidKeyOption(0x37, ".", "Symbols"))
        add(HidKeyOption(0x38, "/", "Symbols"))
    }

    private val USAGE_LABELS: Map<Int, String> = KEY_OPTIONS.associate { it.usage to it.label }

    fun keyLabelForUsage(usage: Int): String = when (val clean = usage and 0xFF) {
        0 -> ""
        else -> USAGE_LABELS[clean] ?: String.format(Locale.US, "0x%02X", clean)
    }

    fun formatCombo(mods: Int, hidUsage: Int): String {
        val parts = ArrayList<String>(5)
        if ((mods and MOD_CTRL) != 0) parts.add("Ctrl")
        if ((mods and MOD_SHIFT) != 0) parts.add("Shift")
        if ((mods and MOD_ALT) != 0) parts.add("Alt")
        if ((mods and MOD_WIN) != 0) parts.add("Win")
        val key = keyLabelForUsage(hidUsage)
        if (key.isNotEmpty()) parts.add(key)
        return if (parts.isEmpty()) "None" else parts.joinToString("+")
    }

    fun isCustomId(id: String?): Boolean =
        id != null && id.startsWith("custom_") && id.length > 7

    fun findById(commands: List<CustomCommand>, id: String): CustomCommand? =
        commands.firstOrNull { it.id == id }

    fun nextId(existing: List<CustomCommand>): String {
        val used = existing.mapTo(HashSet()) { it.id }
        var n = 1
        while ("custom_$n" in used) n++
        return "custom_$n"
    }

    fun categoryLabel(category: String): String = when (category) {
        "Nav" -> AppStrings.tr("Nav & Keys", "Navegação")
        "Arrows" -> AppStrings.tr("Arrows", "Setas")
        "Symbols" -> AppStrings.tr("Symbols", "Símbolos")
        "Mod" -> AppStrings.tr("Mod Only", "Só Mod")
        else -> category
    }

    private fun escapeField(raw: String): String =
        raw.replace("%", "%25")
            .replace(";", "%3B")
            .replace("\t", "%09")
            .replace("\n", "%0A")
            .replace("\r", "")

    private fun unescapeField(raw: String): String {
        if ('%' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                val code = raw.substring(i + 1, i + 3).uppercase(Locale.US)
                when (code) {
                    "25" -> { out.append('%'); i += 3; continue }
                    "3B" -> { out.append(';'); i += 3; continue }
                    "09" -> { out.append('\t'); i += 3; continue }
                    "0A" -> { out.append('\n'); i += 3; continue }
                }
            }
            out.append(raw[i])
            i++
        }
        return out.toString()
    }

    fun serialize(commands: List<CustomCommand>): String {
        if (commands.isEmpty()) return ""
        return commands.joinToString("\n") { c ->
            val safeId = c.id.replace(Regex("[^a-zA-Z0-9_]"), "_").ifBlank { "custom_1" }
            val safeName = escapeField(c.name.trim().ifEmpty { c.comboDisplay() }.take(28))
            "$safeId\t$safeName\t${c.mods and 0xFF}\t${c.hidUsage and 0xFF}"
        }
    }

    fun parse(raw: String?): List<CustomCommand> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<CustomCommand>()
        val seenIds = HashSet<String>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val cols = line.split('\t')
            if (cols.size < 4) continue
            val id = cols[0].trim()
            if (!isCustomId(id) || !seenIds.add(id)) continue
            val mods = cols[2].trim().toIntOrNull()?.and(0xFF) ?: 0
            val usage = cols[3].trim().toIntOrNull()?.and(0xFF) ?: 0
            if (mods == 0 && usage == 0) continue
            val name = unescapeField(cols[1]).trim().take(28)
                .ifEmpty { formatCombo(mods, usage) }
            out.add(CustomCommand(id = id, name = name, mods = mods, hidUsage = usage))
        }
        return out
    }
}

package io.github.panictitan.miracast.ui

import android.content.Context
import android.view.ViewGroup
import kotlin.math.max

enum class DockPlacement {
    MAIN,
    MORE,
    HIDDEN
}

enum class DockVisualTone {
    DEFAULT,
    PRIMARY,
    AUDIO,
    TOOL,
    DANGER,
    CUSTOM
}

data class ShortcutItemDef(
    val id: String,
    val label: String,
    val subtitleEn: String,
    val subtitlePt: String,
    val tone: DockVisualTone = DockVisualTone.DEFAULT,
    val isAudioOnly: Boolean = false,
    val isIconOnly: Boolean = false,
    val isCustom: Boolean = false
) {
    fun localizedSubtitle(): String = AppStrings.tr(subtitleEn, subtitlePt)
}

data class DockLayout(
    val mainIds: List<String>,
    val moreIds: List<String>,
    val hiddenIds: List<String>
) {
    fun placementOf(id: String): DockPlacement = when (id) {
        in mainIds -> DockPlacement.MAIN
        in moreIds -> DockPlacement.MORE
        else -> DockPlacement.HIDDEN
    }

    fun moveTo(
        id: String,
        target: DockPlacement,
        customCommands: List<CustomCommand> = emptyList()
    ): DockLayout {
        if (ShortcutDockConfig.findItem(id, customCommands) == null) return this
        val nextMain = mainIds.filter { it != id }.toMutableList()
        val nextMore = moreIds.filter { it != id }.toMutableList()
        val nextHidden = hiddenIds.filter { it != id }.toMutableList()
        when (target) {
            DockPlacement.MAIN -> nextMain.add(id)
            DockPlacement.MORE -> nextMore.add(id)
            DockPlacement.HIDDEN -> nextHidden.add(id)
        }
        return DockLayout(nextMain, nextMore, nextHidden)
    }

    fun moveStep(id: String, delta: Int): DockLayout {
        if (delta == 0) return this
        val placement = placementOf(id)
        val source = when (placement) {
            DockPlacement.MAIN -> mainIds
            DockPlacement.MORE -> moreIds
            DockPlacement.HIDDEN -> hiddenIds
        }
        val idx = source.indexOf(id)
        if (idx < 0) return this
        val targetIdx = idx + delta
        if (targetIdx !in source.indices) return this
        val reordered = source.toMutableList()
        reordered.removeAt(idx)
        reordered.add(targetIdx, id)
        return when (placement) {
            DockPlacement.MAIN -> copy(mainIds = reordered)
            DockPlacement.MORE -> copy(moreIds = reordered)
            DockPlacement.HIDDEN -> copy(hiddenIds = reordered)
        }
    }

    fun serialize(): String =
        "${mainIds.joinToString(",")}|${moreIds.joinToString(",")}|${hiddenIds.joinToString(",")}"

    fun isDefault(): Boolean = (this == ShortcutDockConfig.defaultLayout())

    fun summaryText(): String = buildString {
        append(AppStrings.tr("Main", "Principal"))
        append(": ${mainIds.size} • ")
        append(AppStrings.tr("More", "Mais"))
        append(": ${moreIds.size}")
        if (hiddenIds.isNotEmpty()) {
            append(" • ")
            append(AppStrings.tr("Hidden", "Ocultos"))
            append(": ${hiddenIds.size}")
        }
    }
}

/**
 * Defines all built-in + custom Shortcut Bar actions, the compact Option D default layout,
 * and serialization/normalization helpers for user-reordered layouts.
 */
object ShortcutDockConfig {

    val DEFAULT_MAIN_IDS: List<String> = listOf(
        "win",
        "ctrl_c",
        "ctrl_v",
        "enter",
        "prtsc",
        "esc",
        "keyboard"
    )

    val DEFAULT_MORE_IDS: List<String> = listOf(
        "win_k",
        "alt_tab",
        "win_d",
        "ctrl_z",
        "ctrl_y",
        "ctrl_s",
        "alt_f4",
        "paste",
        "vol_down",
        "vol_up",
        "mute",
        "audio_mode",
        "fix_input",
        "fix_frame"
    )

    val ALL_ITEMS: List<ShortcutItemDef> = listOf(
        ShortcutItemDef("win", "Win", "Open Windows Start menu", "Abrir menu Iniciar do Windows"),
        ShortcutItemDef("ctrl_c", "Ctrl+C", "Copy selection on PC", "Copiar seleção no PC"),
        ShortcutItemDef("ctrl_v", "Ctrl+V", "Paste inside Windows", "Colar no Windows"),
        ShortcutItemDef("enter", "Enter", "Send Enter key", "Enviar tecla Enter"),
        ShortcutItemDef("prtsc", "PrtSc", "Capture Windows screenshot", "Capturar tela do Windows"),
        ShortcutItemDef("esc", "Esc", "Send Escape key", "Enviar tecla Esc"),
        ShortcutItemDef(
            id = "keyboard",
            label = "Keyboard",
            subtitleEn = "Toggle tablet virtual keyboard",
            subtitlePt = "Abrir/fechar teclado virtual do tablet",
            tone = DockVisualTone.PRIMARY,
            isIconOnly = true
        ),
        ShortcutItemDef("win_k", "Win+K", "Open Windows Cast flyout", "Abrir painel Transmitir (Win+K)"),
        ShortcutItemDef("alt_tab", "Alt+Tab", "Switch open Windows apps", "Alternar janelas no Windows"),
        ShortcutItemDef("win_d", "Win+D", "Show / hide Windows desktop", "Mostrar / ocultar área de trabalho"),
        ShortcutItemDef("ctrl_z", "Ctrl+Z", "Undo last action", "Desfazer última ação"),
        ShortcutItemDef("ctrl_y", "Ctrl+Y", "Redo last action", "Refazer última ação"),
        ShortcutItemDef("ctrl_s", "Ctrl+S", "Save current document", "Salvar documento atual"),
        ShortcutItemDef(
            id = "alt_f4",
            label = "Alt+F4",
            subtitleEn = "Close active Windows app",
            subtitlePt = "Fechar aplicativo ativo no Windows",
            tone = DockVisualTone.DANGER
        ),
        ShortcutItemDef(
            id = "paste",
            label = "Paste",
            subtitleEn = "Type tablet clipboard text into Windows",
            subtitlePt = "Colar texto da área de transferência no Windows",
            tone = DockVisualTone.PRIMARY
        ),
        ShortcutItemDef(
            id = "vol_down",
            label = "Vol\u2212",
            subtitleEn = "PC Volume Down (shown when Sound ON)",
            subtitlePt = "Diminuir volume do PC (com Som ativo)",
            tone = DockVisualTone.AUDIO,
            isAudioOnly = true
        ),
        ShortcutItemDef(
            id = "vol_up",
            label = "Vol+",
            subtitleEn = "PC Volume Up (shown when Sound ON)",
            subtitlePt = "Aumentar volume do PC (com Som ativo)",
            tone = DockVisualTone.AUDIO,
            isAudioOnly = true
        ),
        ShortcutItemDef(
            id = "mute",
            label = "Mute",
            subtitleEn = "PC Audio Mute toggle (shown when Sound ON)",
            subtitlePt = "Silenciar áudio do PC (com Som ativo)",
            tone = DockVisualTone.AUDIO,
            isAudioOnly = true
        ),
        ShortcutItemDef(
            id = "audio_mode",
            label = "Audio: 120ms",
            subtitleEn = "Switch live Low vs 120ms audio buffer",
            subtitlePt = "Alternar buffer de áudio (Baixa latência / 120ms)",
            tone = DockVisualTone.AUDIO,
            isAudioOnly = true
        ),
        ShortcutItemDef(
            id = "fix_input",
            label = "Fix Input",
            subtitleEn = "Re-send USB HID descriptors",
            subtitlePt = "Reenviar descritores USB HID",
            tone = DockVisualTone.TOOL
        ),
        ShortcutItemDef(
            id = "fix_frame",
            label = "Fix Frame",
            subtitleEn = "Request clean IDR video keyframe",
            subtitlePt = "Solicitar quadro-chave de vídeo (IDR)",
            tone = DockVisualTone.TOOL
        )
    )

    private val BY_ID: Map<String, ShortcutItemDef> = ALL_ITEMS.associateBy { it.id }

    val DEFAULT_SERIALIZED: String =
        "${DEFAULT_MAIN_IDS.joinToString(",")}|${DEFAULT_MORE_IDS.joinToString(",")}|"

    fun toItemDef(cmd: CustomCommand): ShortcutItemDef {
        val combo = cmd.comboDisplay()
        return ShortcutItemDef(
            id = cmd.id,
            label = cmd.effectiveLabel(),
            subtitleEn = "Custom shortcut: $combo",
            subtitlePt = "Atalho personalizado: $combo",
            tone = DockVisualTone.CUSTOM,
            isCustom = true
        )
    }

    fun allItems(customCommands: List<CustomCommand> = emptyList()): List<ShortcutItemDef> {
        if (customCommands.isEmpty()) return ALL_ITEMS
        val out = ArrayList<ShortcutItemDef>(ALL_ITEMS.size + customCommands.size)
        out.addAll(ALL_ITEMS)
        for (c in customCommands) out.add(toItemDef(c))
        return out
    }

    fun findItem(id: String, customCommands: List<CustomCommand> = emptyList()): ShortcutItemDef? {
        BY_ID[id]?.let { return it }
        if (customCommands.isEmpty()) return null
        return CustomCommandStore.findById(customCommands, id)?.let { toItemDef(it) }
    }

    fun defaultLayout(): DockLayout = DockLayout(
        mainIds = DEFAULT_MAIN_IDS,
        moreIds = DEFAULT_MORE_IDS,
        hiddenIds = emptyList()
    )

    fun parse(raw: String?, customCommands: List<CustomCommand> = emptyList()): DockLayout {
        if (raw.isNullOrBlank()) {
            if (customCommands.isEmpty()) return defaultLayout()
            return DockLayout(
                mainIds = DEFAULT_MAIN_IDS,
                moreIds = DEFAULT_MORE_IDS + customCommands.map { it.id },
                hiddenIds = emptyList()
            )
        }
        val parts = raw.split("|", limit = 3)
        if (parts.size < 2) return parse(null, customCommands)

        val customIds = customCommands.mapTo(HashSet()) { it.id }
        val seen = LinkedHashSet<String>(ALL_ITEMS.size + customCommands.size)

        fun takeValid(section: String): MutableList<String> {
            val out = ArrayList<String>()
            for (token in section.split(",")) {
                val id = token.trim()
                val valid = BY_ID.containsKey(id) || customIds.contains(id)
                if (id.isNotEmpty() && valid && seen.add(id)) {
                    out.add(id)
                }
            }
            return out
        }

        val main = takeValid(parts[0])
        val more = takeValid(parts.getOrElse(1) { "" })
        val hidden = takeValid(parts.getOrElse(2) { "" })

        for (item in ALL_ITEMS) {
            if (seen.add(item.id)) {
                if (item.id in DEFAULT_MAIN_IDS) main.add(item.id)
                else more.add(item.id)
            }
        }
        for (cmd in customCommands) {
            if (seen.add(cmd.id)) {
                hidden.add(cmd.id)
            }
        }
        return DockLayout(mainIds = main, moreIds = more, hiddenIds = hidden)
    }
}

/**
 * Horizontal pill flow layout that wraps cleanly into centered rows without any horizontal scrollbar
 * and without allocating objects during measure/layout.
 */
class FlowWrapLayout(
    context: Context,
    private val hGapPx: Int,
    private val vGapPx: Int,
    private val centerRows: Boolean = true
) : ViewGroup(context) {

    private var rowStarts = IntArray(8)
    private var rowEnds = IntArray(8)
    private var rowWidths = IntArray(8)
    private var rowHeights = IntArray(8)
    private var rowCount = 0

    private fun pushRow(startIdx: Int, endIdx: Int, width: Int, height: Int) {
        if (rowCount >= rowStarts.size) {
            val newCap = rowStarts.size * 2
            rowStarts = rowStarts.copyOf(newCap)
            rowEnds = rowEnds.copyOf(newCap)
            rowWidths = rowWidths.copyOf(newCap)
            rowHeights = rowHeights.copyOf(newCap)
        }
        rowStarts[rowCount] = startIdx
        rowEnds[rowCount] = endIdx
        rowWidths[rowCount] = width
        rowHeights[rowCount] = height
        rowCount++
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val availWidth = if (widthMode == MeasureSpec.UNSPECIFIED) {
            Int.MAX_VALUE
        } else {
            (widthSize - paddingLeft - paddingRight).coerceAtLeast(1)
        }

        rowCount = 0
        var rowStart = 0
        var rowW = 0
        var rowH = 0
        var maxUsedW = 0
        var totalH = 0

        val childWSpec = if (widthMode == MeasureSpec.UNSPECIFIED) {
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        } else {
            MeasureSpec.makeMeasureSpec(availWidth, MeasureSpec.AT_MOST)
        }
        val childHSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            child.measure(childWSpec, childHSpec)
            val cw = child.measuredWidth
            val ch = child.measuredHeight
            val gap = if (rowW > 0) hGapPx else 0
            if (rowW > 0 && rowW + gap + cw > availWidth) {
                pushRow(rowStart, i, rowW, rowH)
                maxUsedW = max(maxUsedW, rowW)
                totalH += rowH + vGapPx
                rowStart = i
                rowW = cw
                rowH = ch
            } else {
                rowW += gap + cw
                rowH = max(rowH, ch)
            }
        }
        if (rowStart < childCount && (rowW > 0 || rowH > 0)) {
            pushRow(rowStart, childCount, rowW, rowH)
            maxUsedW = max(maxUsedW, rowW)
            totalH += rowH
        } else if (totalH > 0) {
            totalH -= vGapPx
        }

        val desiredW = maxUsedW + paddingLeft + paddingRight
        val desiredH = totalH + paddingTop + paddingBottom
        val finalW = when (widthMode) {
            MeasureSpec.EXACTLY -> widthSize
            MeasureSpec.AT_MOST -> desiredW.coerceAtMost(widthSize)
            else -> desiredW
        }
        val finalH = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(finalW, finalH)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val innerW = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        var y = paddingTop
        for (idx in 0 until rowCount) {
            val rStart = rowStarts[idx]
            val rEnd = rowEnds[idx]
            val rW = rowWidths[idx]
            val rH = rowHeights[idx]
            var x = if (centerRows) paddingLeft + ((innerW - rW) / 2).coerceAtLeast(0) else paddingLeft
            for (i in rStart until rEnd) {
                val child = getChildAt(i)
                if (child.visibility == GONE) continue
                val cw = child.measuredWidth
                val ch = child.measuredHeight
                val cy = y + ((rH - ch) / 2)
                child.layout(x, cy, x + cw, cy + ch)
                x += cw + hGapPx
            }
            y += rH + vGapPx
        }
    }
}

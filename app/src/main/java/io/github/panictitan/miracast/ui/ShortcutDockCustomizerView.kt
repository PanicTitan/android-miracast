package io.github.panictitan.miracast.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

private data class DockChipColors(val bg: Int, val stroke: Int, val fg: Int)

private fun colorsForTone(tone: DockVisualTone): DockChipColors = if (UiTheme.isLight) {
    when (tone) {
        DockVisualTone.PRIMARY -> DockChipColors(
            bg = Color.parseColor("#E0E7FF"),
            stroke = Color.parseColor("#6366F1"),
            fg = Color.parseColor("#312E81")
        )
        DockVisualTone.AUDIO -> DockChipColors(
            bg = Color.parseColor("#E0F2FE"),
            stroke = Color.parseColor("#0284C7"),
            fg = Color.parseColor("#0C4A6E")
        )
        DockVisualTone.TOOL -> DockChipColors(
            bg = Color.parseColor("#FEF3C7"),
            stroke = Color.parseColor("#D97706"),
            fg = Color.parseColor("#78350F")
        )
        DockVisualTone.DANGER -> DockChipColors(
            bg = Color.parseColor("#FEE2E2"),
            stroke = Color.parseColor("#DC2626"),
            fg = Color.parseColor("#991B1B")
        )
        DockVisualTone.CUSTOM -> DockChipColors(
            bg = Color.parseColor("#DCFCE7"),
            stroke = Color.parseColor("#16A34A"),
            fg = Color.parseColor("#14532D")
        )
        DockVisualTone.DEFAULT -> DockChipColors(
            bg = Color.parseColor("#F1F5F9"),
            stroke = Color.parseColor("#CBD5E1"),
            fg = Color.parseColor("#1E293B")
        )
    }
} else {
    when (tone) {
        DockVisualTone.PRIMARY -> DockChipColors(
            bg = Color.argb(68, 99, 102, 241),
            stroke = Color.argb(128, 165, 180, 252),
            fg = Color.parseColor("#EEF2FF")
        )
        DockVisualTone.AUDIO -> DockChipColors(
            bg = Color.argb(46, 56, 189, 248),
            stroke = Color.argb(95, 125, 211, 252),
            fg = Color.parseColor("#E0F2FE")
        )
        DockVisualTone.TOOL -> DockChipColors(
            bg = Color.argb(42, 245, 158, 11),
            stroke = Color.argb(95, 251, 191, 36),
            fg = Color.parseColor("#FEF3C7")
        )
        DockVisualTone.DANGER -> DockChipColors(
            bg = Color.argb(44, 239, 68, 68),
            stroke = Color.argb(95, 248, 113, 113),
            fg = Color.parseColor("#FECACA")
        )
        DockVisualTone.CUSTOM -> DockChipColors(
            bg = Color.argb(48, 16, 185, 129),
            stroke = Color.argb(115, 52, 211, 153),
            fg = Color.parseColor("#D1FAE5")
        )
        DockVisualTone.DEFAULT -> DockChipColors(
            bg = Color.argb(30, 255, 255, 255),
            stroke = Color.argb(46, 255, 255, 255),
            fg = Color.parseColor("#F1F5F9")
        )
    }
}

private fun makePillTextView(
    context: Context,
    label: String,
    colors: DockChipColors,
    compact: Boolean,
    onClick: (() -> Unit)?
): TextView {
    val radius = context.dpPxF(999f)
    val bg = roundRect(colors.bg, radius, colors.stroke, context.dpPx(1))
    return TextView(context).apply {
        text = label
        setTextColor(colors.fg)
        textSize = if (compact) 10.5f else 11.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = context.dpPx(if (compact) 26 else 31)
        val hPad = context.dpPx(if (compact) 8 else 10)
        val vPad = context.dpPx(if (compact) 3 else 5)
        setPadding(hPad, vPad, hPad, vPad)
        background = if (onClick != null) rippleOver(bg, radius) else bg
        isFocusable = false
        isClickable = onClick != null
        if (onClick != null) setOnClickListener { onClick() }
    }
}

fun createDockChipView(
    context: Context,
    item: ShortcutItemDef,
    audioLatencySafe: Boolean,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null
): View {
    val colors = colorsForTone(item.tone)
    if (item.isIconOnly && item.id == "keyboard") {
        val radius = context.dpPxF(999f)
        val bg = roundRect(colors.bg, radius, colors.stroke, context.dpPx(1))
        val h = context.dpPx(if (compact) 26 else 31)
        val w = context.dpPx(if (compact) 34 else 40)
        val iconSide = context.dpPx(if (compact) 15 else 17)
        return FrameLayout(context).apply {
            contentDescription = item.label
            minimumHeight = h
            minimumWidth = w
            background = if (onClick != null) rippleOver(bg, radius) else bg
            isFocusable = false
            isClickable = onClick != null
            if (onClick != null) setOnClickListener { onClick() }
            addView(
                IconView(context).apply {
                    icon = IconType.KEYBOARD
                    tint = colors.fg
                },
                FrameLayout.LayoutParams(iconSide, iconSide, Gravity.CENTER)
            )
        }
    }
    val text = when (item.id) {
        "audio_mode" -> if (audioLatencySafe) {
            AppStrings.tr("Audio: 120ms", "Áudio: 120ms")
        } else {
            AppStrings.tr("Audio: Low", "Áudio: Baixo")
        }
        "paste" -> AppStrings.tr("Paste", "Colar")
        "fix_input" -> AppStrings.tr("Fix Input", "Corr. Entrada")
        "fix_frame" -> AppStrings.tr("Fix Frame", "Corr. Quadro")
        else -> item.label
    }
    return makePillTextView(context, text, colors, compact, onClick)
}

fun createPinnedMoreChip(
    context: Context,
    expanded: Boolean,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null
): View {
    val colors = if (UiTheme.isLight) {
        DockChipColors(
            bg = Color.parseColor("#E2E8F0"),
            stroke = Color.parseColor("#94A3B8"),
            fg = Color.parseColor("#1E293B")
        )
    } else {
        DockChipColors(
            bg = Color.argb(42, 148, 163, 184),
            stroke = Color.argb(80, 148, 163, 184),
            fg = Color.parseColor("#E2E8F0")
        )
    }
    val radius = context.dpPxF(999f)
    val bg = roundRect(colors.bg, radius, colors.stroke, context.dpPx(1))
    val hPad = context.dpPx(if (compact) 8 else 10)
    val vPad = context.dpPx(if (compact) 3 else 5)
    val iconSide = context.dpPx(if (compact) 11 else 13)
    return LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dpPx(if (compact) 26 else 31)
        setPadding(hPad, vPad, hPad, vPad)
        background = if (onClick != null) rippleOver(bg, radius) else bg
        isFocusable = false
        isClickable = onClick != null
        if (onClick != null) setOnClickListener { onClick() }

        addView(TextView(context).apply {
            text = if (expanded) AppStrings.tr("Less", "Menos") else AppStrings.tr("More", "Mais")
            setTextColor(colors.fg)
            textSize = if (compact) 10.5f else 11.5f
            typeface = Typeface.DEFAULT_BOLD
        })
        addView(
            IconView(context).apply {
                icon = if (expanded) IconType.CHEVRON_DOWN else IconType.CHEVRON_UP
                tint = colors.fg
            },
            LinearLayout.LayoutParams(iconSide, iconSide).apply {
                marginStart = context.dpPx(3)
            }
        )
    }
}

fun createPinnedCloseChip(
    context: Context,
    compact: Boolean = false,
    onClick: (() -> Unit)? = null
): View {
    val colors = colorsForTone(DockVisualTone.DEFAULT)
    val radius = context.dpPxF(999f)
    val bg = roundRect(colors.bg, radius, colors.stroke, context.dpPx(1))
    val h = context.dpPx(if (compact) 26 else 31)
    val w = context.dpPx(if (compact) 28 else 32)
    val iconSide = context.dpPx(if (compact) 12 else 14)
    return FrameLayout(context).apply {
        contentDescription = AppStrings.tr("Close Shortcut Bar", "Fechar Barra de Atalhos")
        minimumHeight = h
        minimumWidth = w
        background = if (onClick != null) rippleOver(bg, radius) else bg
        isFocusable = false
        isClickable = onClick != null
        if (onClick != null) setOnClickListener { onClick() }
        addView(
            IconView(context).apply {
                icon = IconType.CLOSE
                tint = colors.fg
            },
            FrameLayout.LayoutParams(iconSide, iconSide, Gravity.CENTER)
        )
    }
}

/**
 * Compact settings card showing a live visual preview of the Main Strip alongside
 * Customize/Reorder, Custom Commands Manager, and Reset-to-Default buttons.
 */
class ShortcutDockSummaryCard(
    context: Context,
    private val onOpenCustomizer: () -> Unit,
    private val onOpenCustomCommands: () -> Unit,
    private val onResetDefault: () -> Unit
) : LinearLayout(context) {

    private val subtitleView = TextView(context)
    private val previewFlow = FlowWrapLayout(context, dpPx(5), dpPx(5))
    private val customCmdBtn = Button(context)
    private val resetBtn = Button(context)

    init {
        orientation = VERTICAL
        setPadding(dpPx(16), dpPx(12), dpPx(16), dpPx(14))

        addView(TextView(context).apply {
            text = AppStrings.tr(
                "Shortcut Bar Layout (Quick Strip + More Drawer)",
                "Layout da Barra de Atalhos (Barra Rápida + Gaveta Mais)"
            )
            setTextColor(UiTheme.onSurface)
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
        })
        subtitleView.apply {
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 12.5f
            setPadding(0, dpPx(2), 0, dpPx(10))
        }
        addView(subtitleView)

        val previewFrame = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dpPx(10), dpPx(9), dpPx(10), dpPx(9))
            background = roundRect(
                Color.parseColor("#0B1120"),
                context.dpPxF(14f),
                Color.parseColor("#487896D2"),
                dpPx(1)
            )
            addView(previewFlow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        addView(previewFrame, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val actionsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dpPx(10), 0, 0)
        }
        val customizeBtn = Button(context).apply {
            text = AppStrings.tr("Customize & Reorder", "Organizar Barra")
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiTheme.onPrimary)
            stateListAnimator = null
            background = rippleOver(roundRect(UiTheme.primary, context.dpPxF(10f)), context.dpPxF(10f))
            setPadding(dpPx(12), dpPx(8), dpPx(12), dpPx(8))
            setOnClickListener { onOpenCustomizer() }
        }
        customCmdBtn.apply {
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#D1FAE5"))
            stateListAnimator = null
            background = rippleOver(
                roundRect(Color.argb(48, 16, 185, 129), context.dpPxF(10f), Color.argb(115, 52, 211, 153), dpPx(1)),
                context.dpPxF(10f)
            )
            setPadding(dpPx(12), dpPx(8), dpPx(12), dpPx(8))
            setOnClickListener { onOpenCustomCommands() }
        }
        resetBtn.apply {
            text = AppStrings.tr("Reset", "Restaurar")
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            background = rippleOver(roundRect(UiTheme.surfaceHigh, context.dpPxF(10f), UiTheme.outlineSoft, dpPx(1)), context.dpPxF(10f))
            setPadding(dpPx(12), dpPx(8), dpPx(12), dpPx(8))
            setOnClickListener { onResetDefault() }
        }
        actionsRow.addView(customizeBtn, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        actionsRow.addView(customCmdBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpPx(6)
        })
        actionsRow.addView(resetBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = dpPx(6)
        })
        addView(actionsRow)

        render(ShortcutDockConfig.defaultLayout())
    }

    fun render(
        layout: DockLayout,
        audioLatencySafe: Boolean = true,
        customCommands: List<CustomCommand> = emptyList()
    ) {
        val customSuffix = if (customCommands.isNotEmpty()) {
            " • " + AppStrings.tr("${customCommands.size} custom", "${customCommands.size} pers.")
        } else {
            ""
        }
        subtitleView.text = "${layout.summaryText()}$customSuffix • " +
            AppStrings.tr("Tap Organize or create custom commands", "Toque para organizar ou criar comandos")
        customCmdBtn.text = if (customCommands.isEmpty()) {
            AppStrings.tr("+ Custom", "+ Comando")
        } else {
            AppStrings.tr("Custom (${customCommands.size})", "Comandos (${customCommands.size})")
        }

        previewFlow.removeAllViews()
        for (id in layout.mainIds) {
            val def = ShortcutDockConfig.findItem(id, customCommands) ?: continue
            previewFlow.addView(createDockChipView(context, def, audioLatencySafe, compact = true))
        }
        if (layout.moreIds.isNotEmpty()) {
            previewFlow.addView(createPinnedMoreChip(context, expanded = false, compact = true))
        }
        previewFlow.addView(createPinnedCloseChip(context, compact = true))

        val isDefault = layout.isDefault()
        resetBtn.isEnabled = !isDefault
        resetBtn.alpha = if (isDefault) 0.45f else 1.0f
        resetBtn.setTextColor(if (isDefault) UiTheme.onSurfaceDim else UiTheme.onSurface)
    }
}

/**
 * Interactive visual editor for customizing Option D Shortcut Bar placement (Main / More / Hidden)
 * and exact button order with a sticky interactive live preview + 1-tap Reset to Default.
 */
object ShortcutDockCustomizerDialog {

    private enum class FilterTab { ALL, MAIN, MORE, CUSTOM, HIDDEN }

    fun show(
        context: Context,
        initialLayout: DockLayout,
        customCommands: List<CustomCommand>,
        audioLatencySafe: Boolean,
        onOpenCustomCommands: ((DockLayout) -> Unit)? = null,
        onChanged: (DockLayout) -> Unit
    ) {
        val dlg = Dialog(context)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        var current = ShortcutDockConfig.parse(initialLayout.serialize(), customCommands)
        var activeFilter = FilterTab.ALL
        var previewMoreOpen = false
        var previewAudioOn = true

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, context.dpPxF(20f), UiTheme.outlineSoft, context.dpPx(1))
            setPadding(context.dpPx(16), context.dpPx(14), context.dpPx(16), context.dpPx(14))
        }

        // 1. Header bar
        val titleView = TextView(context).apply {
            text = AppStrings.tr("Customize Shortcut Bar", "Personalizar Barra de Atalhos")
            setTextColor(UiTheme.onSurface)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        val countsView = TextView(context).apply {
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 12f
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(countsView)
        }
        val customBtn = Button(context).apply {
            text = AppStrings.tr("+ Custom", "+ Comando")
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiTheme.good)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            visibility = if (onOpenCustomCommands != null) View.VISIBLE else View.GONE
            background = rippleOver(
                roundRect(UiTheme.goodContainer, context.dpPxF(10f), UiTheme.good, context.dpPx(1)),
                context.dpPxF(10f)
            )
            setPadding(context.dpPx(10), context.dpPx(6), context.dpPx(10), context.dpPx(6))
            setOnClickListener {
                dlg.dismiss()
                onOpenCustomCommands?.invoke(current)
            }
        }
        val resetBtn = Button(context).apply {
            text = AppStrings.tr("Reset Default", "Restaurar Padrão")
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            background = rippleOver(roundRect(UiTheme.surfaceHigh, context.dpPxF(10f), UiTheme.outlineSoft, context.dpPx(1)), context.dpPxF(10f))
            setPadding(context.dpPx(10), context.dpPx(6), context.dpPx(10), context.dpPx(6))
        }
        val doneBtn = Button(context).apply {
            text = AppStrings.tr("Done", "Concluir")
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiTheme.onPrimary)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            background = rippleOver(roundRect(UiTheme.primary, context.dpPxF(10f)), context.dpPxF(10f))
            setPadding(context.dpPx(14), context.dpPx(6), context.dpPx(14), context.dpPx(6))
            setOnClickListener { dlg.dismiss() }
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(customBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dpPx(6)
            })
            addView(resetBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dpPx(6)
            })
            addView(doneBtn)
        }
        root.addView(header)

        // 2. Sticky Interactive Preview Box
        val previewBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dpPx(10), context.dpPx(8), context.dpPx(10), context.dpPx(10))
            background = roundRect(
                UiTheme.field,
                context.dpPxF(14f),
                UiTheme.outlineSoft,
                context.dpPx(1)
            )
        }
        val previewCaption = TextView(context).apply {
            text = AppStrings.tr("LIVE PREVIEW (Tap More ▴ to test drawer)", "PRÉVIA AO VIVO (Toque em Mais ▴ para abrir gaveta)")
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        val soundPreviewChip = TextView(context).apply {
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(context.dpPx(8), context.dpPx(3), context.dpPx(8), context.dpPx(3))
        }
        val previewHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, context.dpPx(8))
            addView(previewCaption, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(soundPreviewChip)
        }
        val previewMoreFlow = FlowWrapLayout(context, context.dpPx(5), context.dpPx(5))
        val previewMoreCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dpPx(8), context.dpPx(7), context.dpPx(8), context.dpPx(7))
            background = roundRect(UiTheme.overlayBg, context.dpPxF(14f), UiTheme.overlayStroke, context.dpPx(1))
            addView(previewMoreFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val previewMainFlow = FlowWrapLayout(context, context.dpPx(5), context.dpPx(5))
        val previewMainCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dpPx(8), context.dpPx(7), context.dpPx(8), context.dpPx(7))
            background = roundRect(UiTheme.overlayBg, context.dpPxF(999f), UiTheme.overlayStroke, context.dpPx(1))
            addView(previewMainFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        previewBox.addView(previewHeader)
        previewBox.addView(previewMoreCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dpPx(6)
        })
        previewBox.addView(previewMainCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(previewBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dpPx(10)
        })

        // 3. Filter tabs row
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dpPx(10), 0, context.dpPx(6))
        }
        root.addView(filterRow)

        // 4. Scrollable list of shortcut rows
        val listBody = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(context).apply {
            addView(listBody, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        lateinit var renderAll: () -> Unit

        fun makeActionChip(
            label: String,
            active: Boolean,
            enabled: Boolean = true,
            onClick: () -> Unit
        ): TextView {
            val radius = context.dpPxF(8f)
            val bgColor = if (active) UiTheme.primary else UiTheme.surfaceHigh
            val fgColor = when {
                !enabled -> UiTheme.onSurfaceDim
                active -> UiTheme.onPrimary
                else -> UiTheme.onSurfaceMuted
            }
            return TextView(context).apply {
                text = label
                setTextColor(fgColor)
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = context.dpPx(28)
                setPadding(context.dpPx(8), context.dpPx(4), context.dpPx(8), context.dpPx(4))
                background = rippleOver(roundRect(bgColor, radius, UiTheme.outlineSoft, context.dpPx(1)), radius)
                alpha = if (enabled) 1f else 0.35f
                isEnabled = enabled
                isClickable = enabled
                if (enabled) setOnClickListener { onClick() }
            }
        }

        fun buildItemRow(id: String, indexInBucket: Int, bucketSize: Int, showReorder: Boolean = true): View? {
            val def = ShortcutDockConfig.findItem(id, customCommands) ?: return null
            val placement = current.placementOf(id)
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(context.dpPx(10), context.dpPx(7), context.dpPx(8), context.dpPx(7))
                background = roundRect(UiTheme.field, context.dpPxF(12f), UiTheme.outlineSoft, context.dpPx(1))
            }

            // Left: actual chip badge + subtitle
            val badgeHolder = FrameLayout(context).apply {
                addView(createDockChipView(context, def, audioLatencySafe, compact = true))
            }
            val infoCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(context.dpPx(10), 0, context.dpPx(6), 0)
                addView(TextView(context).apply {
                    text = def.localizedSubtitle()
                    setTextColor(UiTheme.onSurfaceMuted)
                    textSize = 11.5f
                })
                if (def.isAudioOnly) {
                    addView(TextView(context).apply {
                        text = AppStrings.tr("Auto-visible when Sound is ON", "Visível quando o Som está ativo")
                        setTextColor(UiTheme.primary)
                        textSize = 10f
                    })
                } else if (def.isCustom) {
                    addView(TextView(context).apply {
                        text = AppStrings.tr("Custom command", "Comando personalizado")
                        setTextColor(UiTheme.good)
                        textSize = 10f
                    })
                }
            }
            row.addView(badgeHolder)
            row.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

            // Middle-right: Main / More / Off quick placement
            val seg = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val gap = context.dpPx(3)
                val btnMain = makeActionChip(AppStrings.tr("Main", "Princ."), placement == DockPlacement.MAIN) {
                    if (placement != DockPlacement.MAIN) {
                        current = current.moveTo(id, DockPlacement.MAIN, customCommands)
                        onChanged(current)
                        renderAll()
                    }
                }
                val btnMore = makeActionChip(AppStrings.tr("More", "Mais"), placement == DockPlacement.MORE) {
                    if (placement != DockPlacement.MORE) {
                        current = current.moveTo(id, DockPlacement.MORE, customCommands)
                        onChanged(current)
                        renderAll()
                    }
                }
                val btnOff = makeActionChip(AppStrings.tr("Off", "Oculto"), placement == DockPlacement.HIDDEN) {
                    if (placement != DockPlacement.HIDDEN) {
                        current = current.moveTo(id, DockPlacement.HIDDEN, customCommands)
                        onChanged(current)
                        renderAll()
                    }
                }
                addView(btnMain)
                addView(btnMore, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = gap
                })
                addView(btnOff, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = gap
                })
            }
            row.addView(seg)

            // Far-right: Up / Down reorder arrows
            if (showReorder && placement != DockPlacement.HIDDEN) {
                val upBtn = makeActionChip("↑", active = false, enabled = indexInBucket > 0) {
                    current = current.moveStep(id, -1)
                    onChanged(current)
                    renderAll()
                }
                val downBtn = makeActionChip("↓", active = false, enabled = indexInBucket < bucketSize - 1) {
                    current = current.moveStep(id, +1)
                    onChanged(current)
                    renderAll()
                }
                row.addView(upBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dpPx(6)
                })
                row.addView(downBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = context.dpPx(3)
                })
            }

            return row
        }

        fun addSection(title: String, ids: List<String>, showReorder: Boolean = true) {
            listBody.addView(TextView(context).apply {
                text = title
                setTextColor(UiTheme.primary)
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(context.dpPx(4), context.dpPx(8), 0, context.dpPx(4))
            })
            if (ids.isEmpty()) {
                listBody.addView(TextView(context).apply {
                    text = AppStrings.tr("No buttons in this section", "Nenhum botão nesta seção")
                    setTextColor(UiTheme.onSurfaceDim)
                    textSize = 12f
                    setPadding(context.dpPx(8), context.dpPx(4), 0, context.dpPx(6))
                })
                return
            }
            for ((idx, id) in ids.withIndex()) {
                val rowView = buildItemRow(id, idx, ids.size, showReorder) ?: continue
                listBody.addView(rowView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = context.dpPx(5)
                })
            }
        }

        renderAll = {
            countsView.text = "${current.summaryText()} • " +
                AppStrings.tr("More & Close stay pinned on the right", "Mais e Fechar ficam fixos à direita")
            val isDef = current.isDefault()
            resetBtn.isEnabled = !isDef
            resetBtn.alpha = if (isDef) 0.42f else 1f
            resetBtn.setTextColor(if (isDef) UiTheme.onSurfaceDim else UiTheme.onSurface)

            // Sound preview toggle
            soundPreviewChip.text = if (previewAudioOn) {
                AppStrings.tr("Preview Sound: ON", "Prévia Som: ON")
            } else {
                AppStrings.tr("Preview Sound: OFF", "Prévia Som: OFF")
            }
            soundPreviewChip.setTextColor(if (previewAudioOn) UiTheme.onPrimaryContainer else UiTheme.onSurfaceMuted)
            val sBg = roundRect(
                if (previewAudioOn) UiTheme.primaryContainer else UiTheme.surfaceHigh,
                context.dpPxF(999f),
                if (previewAudioOn) UiTheme.primary else UiTheme.outlineSoft,
                context.dpPx(1)
            )
            soundPreviewChip.background = rippleOver(sBg, context.dpPxF(999f))
            soundPreviewChip.setOnClickListener {
                previewAudioOn = !previewAudioOn
                renderAll()
            }

            // Live preview flows
            val visMain = current.mainIds.filter { id ->
                val d = ShortcutDockConfig.findItem(id, customCommands) ?: return@filter false
                previewAudioOn || !d.isAudioOnly
            }
            val visMore = current.moreIds.filter { id ->
                val d = ShortcutDockConfig.findItem(id, customCommands) ?: return@filter false
                previewAudioOn || !d.isAudioOnly
            }
            previewMoreFlow.removeAllViews()
            for (id in visMore) {
                val d = ShortcutDockConfig.findItem(id, customCommands) ?: continue
                previewMoreFlow.addView(createDockChipView(context, d, audioLatencySafe, compact = true))
            }
            previewMoreCard.visibility = if (previewMoreOpen && visMore.isNotEmpty()) View.VISIBLE else View.GONE

            previewMainFlow.removeAllViews()
            for (id in visMain) {
                val d = ShortcutDockConfig.findItem(id, customCommands) ?: continue
                previewMainFlow.addView(createDockChipView(context, d, audioLatencySafe, compact = true))
            }
            if (visMore.isNotEmpty()) {
                previewMainFlow.addView(createPinnedMoreChip(context, expanded = previewMoreOpen, compact = true) {
                    previewMoreOpen = !previewMoreOpen
                    renderAll()
                })
            }
            previewMainFlow.addView(createPinnedCloseChip(context, compact = true))

            // Filter tabs
            filterRow.removeAllViews()
            val totalCount = ShortcutDockConfig.ALL_ITEMS.size + customCommands.size
            val tabs = listOf(
                FilterTab.ALL to AppStrings.tr("All ($totalCount)", "Todos ($totalCount)"),
                FilterTab.MAIN to AppStrings.tr("Main (${current.mainIds.size})", "Principal (${current.mainIds.size})"),
                FilterTab.MORE to AppStrings.tr("More (${current.moreIds.size})", "Mais (${current.moreIds.size})"),
                FilterTab.CUSTOM to AppStrings.tr("Custom (${customCommands.size})", "Pers. (${customCommands.size})"),
                FilterTab.HIDDEN to AppStrings.tr("Hidden (${current.hiddenIds.size})", "Ocultos (${current.hiddenIds.size})")
            )
            for ((idx, pair) in tabs.withIndex()) {
                val (tab, label) = pair
                val chip = makeActionChip(label, active = (activeFilter == tab)) {
                    activeFilter = tab
                    renderAll()
                }
                filterRow.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (idx > 0) marginStart = context.dpPx(6)
                })
            }

            // List items
            listBody.removeAllViews()
            when (activeFilter) {
                FilterTab.ALL -> {
                    addSection(
                        AppStrings.tr(
                            "MAIN BAR (Shown immediately, while More & Close stay pinned at end)",
                            "BARRA PRINCIPAL (Visível ao abrir, com Mais e Fechar fixos no fim)"
                        ),
                        current.mainIds
                    )
                    addSection(
                        AppStrings.tr(
                            "MORE DRAWER (Opens above bar when tapping More)",
                            "GAVETA MAIS (Abre acima da barra ao tocar em Mais)"
                        ),
                        current.moreIds
                    )
                    if (current.hiddenIds.isNotEmpty()) {
                        addSection(
                            AppStrings.tr("HIDDEN (Not shown in Shortcut Bar)", "OCULTOS (Não exibidos na Barra)"),
                            current.hiddenIds
                        )
                    }
                }
                FilterTab.MAIN -> addSection(AppStrings.tr("MAIN BAR ORDER", "ORDEM DA BARRA PRINCIPAL"), current.mainIds)
                FilterTab.MORE -> addSection(AppStrings.tr("MORE DRAWER ORDER", "ORDEM DA GAVETA MAIS"), current.moreIds)
                FilterTab.CUSTOM -> addSection(
                    AppStrings.tr("CUSTOM COMMANDS (Place into Main / More / Hidden)", "COMANDOS PERSONALIZADOS"),
                    customCommands.map { it.id },
                    showReorder = false
                )
                FilterTab.HIDDEN -> addSection(AppStrings.tr("HIDDEN SHORTCUTS", "ATALHOS OCULTOS"), current.hiddenIds)
            }
        }

        resetBtn.setOnClickListener {
            current = ShortcutDockConfig.parse(ShortcutDockConfig.DEFAULT_SERIALIZED, customCommands)
            onChanged(current)
            renderAll()
        }

        renderAll()

        dlg.setContentView(root)
        val dm = context.resources.displayMetrics
        val dialogW = (dm.widthPixels * 0.94f).toInt().coerceAtMost(context.dpPx(720))
        val dialogH = (dm.heightPixels * 0.88f).toInt()
        dlg.window?.setLayout(dialogW, dialogH)
        dlg.show()
    }
}

package io.github.panictitan.miracast.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.Editable
import android.text.InputFilter
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Interactive manager for creating, editing, deleting, and assigning custom keyboard
 * shortcuts/single-key commands to either the Option D Shortcut Bar or S-Pen side button.
 */
object CustomCommandManagerDialog {

    fun show(
        context: Context,
        initialCommands: List<CustomCommand>,
        initialLayout: DockLayout,
        initialSpenAction: String,
        onUpdated: (List<CustomCommand>, DockLayout, String) -> Unit
    ) {
        val dlg = Dialog(context)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val commands = initialCommands.toMutableList()
        var layout = initialLayout
        var spenAction = initialSpenAction

        // Draft editor state
        var editingId: String? = null
        var draftMods = 0
        var draftUsage = 0x28 // Enter
        var draftCategory = CustomCommandStore.CATEGORIES.first()
        var draftPlacement = DockPlacement.MAIN
        var assignToSpenOnSave = false
        var suppressNameSync = false

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, context.dpPxF(20f), UiTheme.outlineSoft, context.dpPx(1))
            setPadding(context.dpPx(16), context.dpPx(14), context.dpPx(16), context.dpPx(14))
        }

        // Header
        val titleView = TextView(context).apply {
            text = AppStrings.tr("Custom Action Manager", "Gerenciador de Ações Personalizadas")
            setTextColor(UiTheme.onSurface)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitleView = TextView(context).apply {
            text = AppStrings.tr(
                "Create keyboard combos or single keys for the Shortcut Bar & S-Pen",
                "Crie combos de teclado ou teclas únicas para a Barra de Atalhos e S-Pen"
            )
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 11.5f
        }
        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(titleView)
            addView(subtitleView)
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
            addView(doneBtn)
        }
        root.addView(header)

        // Scrollable content (Creator Card + Saved Commands List)
        val scrollBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, context.dpPx(10), 0, context.dpPx(6))
        }
        val scroll = ScrollView(context).apply {
            addView(
                scrollBody,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT)
            )
        }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        // Helper pill maker
        fun makeChip(
            label: String,
            active: Boolean,
            activeBg: Int = UiTheme.primary,
            activeFg: Int = UiTheme.onPrimary,
            onClick: () -> Unit
        ): TextView {
            val radius = context.dpPxF(8f)
            val bgColor = if (active) activeBg else UiTheme.surfaceHigh
            val fgColor = if (active) activeFg else UiTheme.onSurfaceMuted
            return TextView(context).apply {
                text = label
                setTextColor(fgColor)
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                minHeight = context.dpPx(30)
                setPadding(context.dpPx(10), context.dpPx(5), context.dpPx(10), context.dpPx(5))
                background = rippleOver(roundRect(bgColor, radius, UiTheme.outlineSoft, context.dpPx(1)), radius)
                isClickable = true
                setOnClickListener { onClick() }
            }
        }

        // --- Builder Card ---
        val builderCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dpPx(12), context.dpPx(10), context.dpPx(12), context.dpPx(12))
            background = roundRect(UiTheme.field, context.dpPxF(14f), UiTheme.outlineSoft, context.dpPx(1))
        }
        val builderTitle = TextView(context).apply {
            setTextColor(UiTheme.primary)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
        }
        builderCard.addView(builderTitle)

        // Preview row: live emerald pill + "Sends: ..."
        val previewBadgeHolder = FrameLayout(context)
        val previewComboText = TextView(context).apply {
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 12f
        }
        val previewRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, context.dpPx(6), 0, context.dpPx(8))
            addView(previewBadgeHolder)
            addView(previewComboText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = context.dpPx(10)
            })
        }
        builderCard.addView(previewRow)

        // Optional Name EditText
        val nameInput = EditText(context).apply {
            hint = AppStrings.tr("Button label (optional, e.g. Screenshot)", "Nome do botão (opcional, ex: Print)")
            setHintTextColor(UiTheme.onSurfaceDim)
            setTextColor(UiTheme.onSurface)
            textSize = 13.5f
            setSingleLine(true)
            filters = arrayOf(InputFilter.LengthFilter(28))
            background = roundRect(UiTheme.surface, context.dpPxF(10f), UiTheme.outline, context.dpPx(1))
            setPadding(context.dpPx(10), context.dpPx(8), context.dpPx(10), context.dpPx(8))
        }
        builderCard.addView(nameInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dpPx(8)
        })

        // Modifier Pills
        builderCard.addView(TextView(context).apply {
            text = AppStrings.tr("Modifiers (optional, combine any):", "Modificadores (opcional, combine quantos quiser):")
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 11.5f
            setPadding(0, 0, 0, context.dpPx(4))
        })
        val modFlow = FlowWrapLayout(context, context.dpPx(6), context.dpPx(6))
        builderCard.addView(modFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dpPx(8)
        })

        // Key Categories & Key Chips
        builderCard.addView(TextView(context).apply {
            text = AppStrings.tr("Key:", "Tecla:")
            setTextColor(UiTheme.onSurfaceMuted)
            textSize = 11.5f
            setPadding(0, 0, 0, context.dpPx(4))
        })
        val catFlow = FlowWrapLayout(context, context.dpPx(5), context.dpPx(5))
        builderCard.addView(catFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dpPx(6)
        })
        val keyFlow = FlowWrapLayout(context, context.dpPx(5), context.dpPx(5))
        val keyBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dpPx(6), context.dpPx(6), context.dpPx(6), context.dpPx(6))
            background = roundRect(UiTheme.surface, context.dpPxF(10f), UiTheme.outlineSoft, context.dpPx(1))
            addView(keyFlow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        builderCard.addView(keyBox, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dpPx(8)
        })

        // Initial Toolbar Placement + S-Pen assignment row
        val destRow = FlowWrapLayout(context, context.dpPx(5), context.dpPx(5))
        builderCard.addView(destRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = context.dpPx(10)
        })

        // Save / Cancel Edit buttons
        val cancelEditBtn = Button(context).apply {
            text = AppStrings.tr("Cancel Edit", "Cancelar Edição")
            isAllCaps = false
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiTheme.onSurface)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            visibility = View.GONE
            background = rippleOver(roundRect(UiTheme.surfaceHigh, context.dpPxF(10f), UiTheme.outlineSoft, context.dpPx(1)), context.dpPxF(10f))
            setPadding(context.dpPx(12), context.dpPx(8), context.dpPx(12), context.dpPx(8))
        }
        val saveBtn = Button(context).apply {
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiTheme.onPrimary)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            background = rippleOver(roundRect(UiTheme.primary, context.dpPxF(10f)), context.dpPxF(10f))
            setPadding(context.dpPx(14), context.dpPx(8), context.dpPx(14), context.dpPx(8))
        }
        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(cancelEditBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = context.dpPx(8)
            })
            addView(saveBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        builderCard.addView(btnRow)
        scrollBody.addView(builderCard)

        // --- Saved Commands List Header & Container ---
        val savedHeader = TextView(context).apply {
            setTextColor(UiTheme.primary)
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(context.dpPx(4), context.dpPx(12), 0, context.dpPx(6))
        }
        scrollBody.addView(savedHeader)
        val savedListCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scrollBody.addView(savedListCol)

        fun updatePreviewOnly() {
            val combo = CustomCommandStore.formatCombo(draftMods, draftUsage)
            val label = nameInput.text?.toString()?.trim().orEmpty().ifEmpty { combo }
            val tempDef = ShortcutItemDef(
                id = editingId ?: "custom_preview",
                label = label,
                subtitleEn = combo,
                subtitlePt = combo,
                tone = DockVisualTone.CUSTOM,
                isCustom = true
            )
            previewBadgeHolder.removeAllViews()
            previewBadgeHolder.addView(createDockChipView(context, tempDef, audioLatencySafe = true, compact = true))
            previewComboText.text = AppStrings.tr("Sends: $combo", "Envia: $combo")
        }

        lateinit var renderAll: () -> Unit

        nameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (!suppressNameSync) updatePreviewOnly()
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })

        fun resetDraft() {
            editingId = null
            draftMods = 0
            draftUsage = 0x28
            draftCategory = CustomCommandStore.CATEGORIES.first()
            draftPlacement = DockPlacement.MAIN
            assignToSpenOnSave = false
            suppressNameSync = true
            nameInput.setText("")
            suppressNameSync = false
        }

        renderAll = {
            builderTitle.text = if (editingId == null) {
                AppStrings.tr("NEW CUSTOM COMMAND", "NOVO COMANDO PERSONALIZADO")
            } else {
                AppStrings.tr("EDITING CUSTOM COMMAND", "EDITANDO COMANDO PERSONALIZADO")
            }
            cancelEditBtn.visibility = if (editingId != null) View.VISIBLE else View.GONE
            saveBtn.text = if (editingId == null) {
                AppStrings.tr("+ Add Custom Command", "+ Adicionar Comando")
            } else {
                AppStrings.tr("Save Changes", "Salvar Alterações")
            }

            updatePreviewOnly()

            modFlow.removeAllViews()
            for ((bit, label) in CustomCommandStore.MOD_OPTIONS) {
                val active = (draftMods and bit) != 0
                modFlow.addView(makeChip(label, active) {
                    draftMods = draftMods xor bit
                    renderAll()
                })
            }

            catFlow.removeAllViews()
            for (cat in CustomCommandStore.CATEGORIES) {
                catFlow.addView(makeChip(CustomCommandStore.categoryLabel(cat), draftCategory == cat) {
                    draftCategory = cat
                    renderAll()
                })
            }

            keyFlow.removeAllViews()
            for (opt in CustomCommandStore.KEY_OPTIONS) {
                if (opt.category != draftCategory) continue
                keyFlow.addView(makeChip(opt.label, draftUsage == opt.usage) {
                    draftUsage = opt.usage
                    renderAll()
                })
            }

            destRow.removeAllViews()
            destRow.addView(makeChip(
                AppStrings.tr("Bar: Main", "Barra: Principal"),
                draftPlacement == DockPlacement.MAIN
            ) {
                draftPlacement = DockPlacement.MAIN
                renderAll()
            })
            destRow.addView(makeChip(
                AppStrings.tr("Bar: More", "Barra: Mais"),
                draftPlacement == DockPlacement.MORE
            ) {
                draftPlacement = DockPlacement.MORE
                renderAll()
            })
            destRow.addView(makeChip(
                AppStrings.tr("Bar: Hidden", "Barra: Oculto"),
                draftPlacement == DockPlacement.HIDDEN
            ) {
                draftPlacement = DockPlacement.HIDDEN
                renderAll()
            })
            destRow.addView(makeChip(
                AppStrings.tr("Use on S-Pen Button", "Usar no Botão da S-Pen"),
                assignToSpenOnSave,
                activeBg = Color.argb(180, 16, 185, 129),
                activeFg = Color.parseColor("#022C22")
            ) {
                assignToSpenOnSave = !assignToSpenOnSave
                renderAll()
            })

            // Render saved list
            savedHeader.text = AppStrings.tr(
                "SAVED CUSTOM COMMANDS (${commands.size})",
                "COMANDOS PERSONALIZADOS SALVOS (${commands.size})"
            )
            savedListCol.removeAllViews()
            if (commands.isEmpty()) {
                savedListCol.addView(TextView(context).apply {
                    text = AppStrings.tr(
                        "No custom commands yet. Build one above and tap '+ Add Custom Command'.",
                        "Nenhum comando personalizado ainda. Crie um acima e toque em '+ Adicionar Comando'."
                    )
                    setTextColor(UiTheme.onSurfaceDim)
                    textSize = 12f
                    setPadding(context.dpPx(6), context.dpPx(4), context.dpPx(6), context.dpPx(8))
                })
            } else {
                for (cmd in commands) {
                    val placement = layout.placementOf(cmd.id)
                    val placeText = when (placement) {
                        DockPlacement.MAIN -> AppStrings.tr("Main", "Principal")
                        DockPlacement.MORE -> AppStrings.tr("More", "Mais")
                        DockPlacement.HIDDEN -> AppStrings.tr("Hidden", "Oculto")
                    }
                    val isSpen = (spenAction == cmd.id)
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(context.dpPx(10), context.dpPx(8), context.dpPx(8), context.dpPx(8))
                        background = roundRect(UiTheme.field, context.dpPxF(12f), UiTheme.outlineSoft, context.dpPx(1))
                    }
                    val badge = createDockChipView(context, ShortcutDockConfig.toItemDef(cmd), audioLatencySafe = true, compact = true)
                    val info = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(context.dpPx(10), 0, context.dpPx(6), 0)
                        addView(TextView(context).apply {
                            text = cmd.comboDisplay()
                            setTextColor(UiTheme.onSurface)
                            textSize = 12f
                            typeface = Typeface.DEFAULT_BOLD
                        })
                        addView(TextView(context).apply {
                            val spenTag = if (isSpen) " • S-Pen" else ""
                            text = AppStrings.tr("Toolbar: $placeText$spenTag", "Barra: $placeText$spenTag")
                            setTextColor(if (isSpen) Color.parseColor("#6EE7B7") else UiTheme.onSurfaceMuted)
                            textSize = 11f
                        })
                    }
                    val spenBtn = makeChip(
                        "S-Pen",
                        active = isSpen,
                        activeBg = Color.argb(180, 16, 185, 129),
                        activeFg = Color.parseColor("#022C22")
                    ) {
                        spenAction = if (spenAction == cmd.id) "right_click" else cmd.id
                        onUpdated(commands.toList(), layout, spenAction)
                        renderAll()
                    }
                    val editBtn = makeChip(AppStrings.tr("Edit", "Editar"), active = editingId == cmd.id) {
                        editingId = cmd.id
                        draftMods = cmd.mods
                        draftUsage = cmd.hidUsage
                        draftPlacement = layout.placementOf(cmd.id)
                        assignToSpenOnSave = (spenAction == cmd.id)
                        val matchCat = CustomCommandStore.KEY_OPTIONS.firstOrNull { it.usage == cmd.hidUsage }?.category
                        if (matchCat != null) draftCategory = matchCat
                        suppressNameSync = true
                        nameInput.setText(cmd.name)
                        suppressNameSync = false
                        renderAll()
                    }
                    val delBtn = makeChip(
                        "×",
                        active = true,
                        activeBg = Color.argb(60, 239, 68, 68),
                        activeFg = Color.parseColor("#FECACA")
                    ) {
                        commands.removeAll { it.id == cmd.id }
                        if (editingId == cmd.id) resetDraft()
                        if (spenAction == cmd.id) spenAction = "right_click"
                        layout = ShortcutDockConfig.parse(layout.serialize(), commands)
                        onUpdated(commands.toList(), layout, spenAction)
                        renderAll()
                    }
                    row.addView(badge)
                    row.addView(info, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(spenBtn)
                    row.addView(editBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.dpPx(4)
                    })
                    row.addView(delBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        marginStart = context.dpPx(4)
                    })
                    savedListCol.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = context.dpPx(5)
                    })
                }
            }
        }

        cancelEditBtn.setOnClickListener {
            resetDraft()
            renderAll()
        }

        saveBtn.setOnClickListener {
            if (draftMods == 0 && draftUsage == 0) {
                Toast.makeText(
                    context,
                    AppStrings.tr("Select at least a key or modifier", "Selecione ao menos uma tecla ou modificador"),
                    Toast.LENGTH_SHORT
                ).show()
                return@setOnClickListener
            }
            val combo = CustomCommandStore.formatCombo(draftMods, draftUsage)
            val label = nameInput.text?.toString()?.trim().orEmpty().ifEmpty { combo }.take(28)
            val targetId = editingId ?: CustomCommandStore.nextId(commands)
            val newCmd = CustomCommand(id = targetId, name = label, mods = draftMods, hidUsage = draftUsage)
            val idx = commands.indexOfFirst { it.id == targetId }
            if (idx >= 0) commands[idx] = newCmd else commands.add(newCmd)

            layout = ShortcutDockConfig.parse(layout.serialize(), commands)
                .moveTo(targetId, draftPlacement, commands)
            if (assignToSpenOnSave) {
                spenAction = targetId
            } else if (editingId == targetId && spenAction == targetId) {
                spenAction = "right_click"
            }

            onUpdated(commands.toList(), layout, spenAction)
            resetDraft()
            renderAll()
        }

        renderAll()

        dlg.setContentView(root)
        val dm = context.resources.displayMetrics
        val dialogW = (dm.widthPixels * 0.94f).toInt().coerceAtMost(context.dpPx(740))
        val dialogH = (dm.heightPixels * 0.90f).toInt()
        dlg.window?.setLayout(dialogW, dialogH)
        dlg.show()
    }
}

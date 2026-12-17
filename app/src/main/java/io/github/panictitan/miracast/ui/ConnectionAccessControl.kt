package io.github.panictitan.miracast.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

enum class AccessDecision { ALLOW, DENY, ASK }

data class PeerTrustEntry(
    val id: String,
    val name: String,
    val addedAtMs: Long
)

/**
 * Pure-Kotlin trust list catalog (Allowed / Denied PCs) for optional Connection Access Control.
 */
object ConnectionAccessStore {

    private val MAC_REGEX = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")

    fun normalizeId(mac: String, name: String, ip: String): String {
        val cleanMac = mac.trim().lowercase(Locale.US)
        if (MAC_REGEX.matches(cleanMac)) return cleanMac
        val cleanIp = ip.trim().substringBefore('%')
        if (cleanIp.isNotEmpty() && cleanIp != "0.0.0.0") return "ip:$cleanIp"
        val cleanName = name.trim().lowercase(Locale.US)
        if (cleanName.isNotEmpty() && cleanName != "?") return "name:$cleanName"
        return ""
    }

    private fun escape(raw: String): String =
        raw.replace("%", "%25")
            .replace("\t", "%09")
            .replace("\n", "%0A")
            .replace("\r", "")

    private fun unescape(raw: String): String {
        if ('%' !in raw) return raw
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            if (raw[i] == '%' && i + 2 < raw.length) {
                when (raw.substring(i + 1, i + 3).uppercase(Locale.US)) {
                    "25" -> { out.append('%'); i += 3; continue }
                    "09" -> { out.append('\t'); i += 3; continue }
                    "0A" -> { out.append('\n'); i += 3; continue }
                }
            }
            out.append(raw[i])
            i++
        }
        return out.toString()
    }

    fun serialize(entries: List<PeerTrustEntry>): String {
        if (entries.isEmpty()) return ""
        return entries.joinToString("\n") { e ->
            val safeId = escape(e.id.trim().lowercase(Locale.US))
            val safeName = escape(e.name.trim().ifEmpty { e.id }.take(48))
            "$safeId\t$safeName\t${e.addedAtMs}"
        }
    }

    fun parse(raw: String?): List<PeerTrustEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<PeerTrustEntry>()
        val seen = HashSet<String>()
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val cols = line.split('\t')
            if (cols.size < 2) continue
            val id = unescape(cols[0]).trim().lowercase(Locale.US)
            if (id.isEmpty() || !seen.add(id)) continue
            val name = unescape(cols[1]).trim().take(48).ifEmpty { id }
            val ts = cols.getOrNull(2)?.trim()?.toLongOrNull() ?: 0L
            out.add(PeerTrustEntry(id = id, name = name, addedAtMs = ts))
        }
        return out
    }

    private fun matchesEntry(entry: PeerTrustEntry, mac: String, name: String, ip: String): Boolean {
        val cleanMac = mac.trim().lowercase(Locale.US)
        if (cleanMac.isNotEmpty() && entry.id == cleanMac) return true
        val cleanIp = ip.trim().substringBefore('%')
        if (cleanIp.isNotEmpty() && entry.id == "ip:$cleanIp") return true
        val cleanName = name.trim().lowercase(Locale.US)
        if (cleanName.isNotEmpty() && cleanName != "?") {
            if (entry.id == "name:$cleanName") return true
            if (cleanMac.isEmpty() && entry.name.trim().lowercase(Locale.US) == cleanName) return true
        }
        return false
    }

    fun evaluate(
        enabled: Boolean,
        allowed: List<PeerTrustEntry>,
        denied: List<PeerTrustEntry>,
        mac: String,
        name: String,
        ip: String
    ): AccessDecision {
        if (!enabled) return AccessDecision.ALLOW
        if (denied.any { matchesEntry(it, mac, name, ip) }) return AccessDecision.DENY
        if (allowed.any { matchesEntry(it, mac, name, ip) }) return AccessDecision.ALLOW
        return AccessDecision.ASK
    }

    fun addOrUpdate(list: List<PeerTrustEntry>, entry: PeerTrustEntry): List<PeerTrustEntry> {
        val cleanId = entry.id.trim().lowercase(Locale.US)
        if (cleanId.isEmpty()) return list
        val next = list.filterNot { it.id == cleanId }.toMutableList()
        next.add(0, entry.copy(id = cleanId))
        return next
    }

    fun removeById(list: List<PeerTrustEntry>, id: String): List<PeerTrustEntry> {
        val cleanId = id.trim().lowercase(Locale.US)
        return list.filterNot { it.id == cleanId }
    }
}

/**
 * Interactive dialog for viewing, switching, deleting, or clearing Allowed & Denied PC lists.
 */
object ConnectionAccessDialog {

    fun show(
        context: Context,
        initialAllowed: List<PeerTrustEntry>,
        initialDenied: List<PeerTrustEntry>,
        onUpdated: (List<PeerTrustEntry>, List<PeerTrustEntry>) -> Unit
    ) {
        val dlg = Dialog(context)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dlg.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

        var allowed = initialAllowed
        var denied = initialDenied

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundRect(UiTheme.surface, context.dpPxF(20f), UiTheme.outlineSoft, context.dpPx(1))
            setPadding(context.dpPx(16), context.dpPx(14), context.dpPx(16), context.dpPx(14))
        }

        val titleView = TextView(context).apply {
            text = AppStrings.tr("Connection Access Control", "Controle de Acesso de Conexões")
            setTextColor(UiTheme.onSurface)
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
        }
        val subtitleView = TextView(context).apply {
            text = AppStrings.tr(
                "Manage trusted (Allowed) and blocked (Denied) PCs",
                "Gerencie PCs confiáveis (Permitidos) e bloqueados (Negados)"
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

        val listContainer = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val scrollView = ScrollView(context).apply {
            addView(listContainer, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val maxListHeight = (context.resources.displayMetrics.heightPixels * 0.56f).toInt()
        root.addView(scrollView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, maxListHeight).apply {
            topMargin = context.dpPx(10)
            bottomMargin = context.dpPx(10)
        })

        val clearAllowedBtn = Button(context)
        val clearDeniedBtn = Button(context)

        fun commitChange() {
            onUpdated(allowed, denied)
        }

        fun makeActionChip(label: String, bgColor: Int, fgColor: Int, onClick: () -> Unit): Button = Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fgColor)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            minWidth = 0
            minimumWidth = 0
            background = rippleOver(roundRect(bgColor, context.dpPxF(8f), UiTheme.outlineSoft, context.dpPx(1)), context.dpPxF(8f))
            setPadding(context.dpPx(10), context.dpPx(5), context.dpPx(10), dpPxSafe(context, 5))
            setOnClickListener { onClick() }
        }

        lateinit var renderLists: () -> Unit
        renderLists = {
            listContainer.removeAllViews()

            fun addSectionHeader(label: String, color: Int, count: Int) {
                listContainer.addView(TextView(context).apply {
                    text = "$label ($count)"
                    setTextColor(color)
                    textSize = 13f
                    typeface = Typeface.DEFAULT_BOLD
                    setPadding(context.dpPx(4), context.dpPx(8), context.dpPx(4), context.dpPx(6))
                })
            }

            fun addEntryCard(entry: PeerTrustEntry, isAllowedList: Boolean) {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundRect(
                        UiTheme.surfaceHigh,
                        context.dpPxF(12f),
                        if (isAllowedList) UiTheme.good else UiTheme.danger,
                        context.dpPx(1)
                    )
                    setPadding(context.dpPx(12), context.dpPx(10), context.dpPx(10), context.dpPx(10))
                }
                val infoCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(context).apply {
                        text = entry.name
                        setTextColor(UiTheme.onSurface)
                        textSize = 14f
                        typeface = Typeface.DEFAULT_BOLD
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    addView(TextView(context).apply {
                        text = entry.id
                        setTextColor(UiTheme.onSurfaceMuted)
                        textSize = 11.5f
                        typeface = Typeface.MONOSPACE
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                }
                card.addView(infoCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = context.dpPx(8)
                })

                val switchBtn = if (isAllowedList) {
                    makeActionChip(AppStrings.tr("Deny", "Bloquear"), UiTheme.warnContainer, UiTheme.warn) {
                        allowed = ConnectionAccessStore.removeById(allowed, entry.id)
                        denied = ConnectionAccessStore.addOrUpdate(denied, entry)
                        commitChange()
                        renderLists()
                    }
                } else {
                    makeActionChip(AppStrings.tr("Allow", "Permitir"), UiTheme.goodContainer, UiTheme.good) {
                        denied = ConnectionAccessStore.removeById(denied, entry.id)
                        allowed = ConnectionAccessStore.addOrUpdate(allowed, entry)
                        commitChange()
                        renderLists()
                    }
                }
                card.addView(switchBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = context.dpPx(6)
                })

                val removeBtn = makeActionChip("\u00d7", UiTheme.dangerContainer, UiTheme.danger) {
                    if (isAllowedList) {
                        allowed = ConnectionAccessStore.removeById(allowed, entry.id)
                    } else {
                        denied = ConnectionAccessStore.removeById(denied, entry.id)
                    }
                    commitChange()
                    renderLists()
                }
                card.addView(removeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

                listContainer.addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = context.dpPx(6)
                })
            }

            addSectionHeader(AppStrings.tr("Allowed PCs", "PCs Permitidos"), UiTheme.good, allowed.size)
            if (allowed.isEmpty()) {
                listContainer.addView(TextView(context).apply {
                    text = AppStrings.tr(
                        "No allowed PCs saved yet. New PCs will prompt on first connect.",
                        "Nenhum PC permitido salvo. Novos PCs pedirão confirmação ao conectar."
                    )
                    setTextColor(UiTheme.onSurfaceDim)
                    textSize = 12f
                    setPadding(context.dpPx(6), 0, context.dpPx(6), context.dpPx(8))
                })
            } else {
                for (e in allowed) addEntryCard(e, isAllowedList = true)
            }

            addSectionHeader(AppStrings.tr("Denied / Blocked PCs", "PCs Negados / Bloqueados"), UiTheme.danger, denied.size)
            if (denied.isEmpty()) {
                listContainer.addView(TextView(context).apply {
                    text = AppStrings.tr("No blocked PCs.", "Nenhum PC bloqueado.")
                    setTextColor(UiTheme.onSurfaceDim)
                    textSize = 12f
                    setPadding(context.dpPx(6), 0, context.dpPx(6), context.dpPx(8))
                })
            } else {
                for (e in denied) addEntryCard(e, isAllowedList = false)
            }

            clearAllowedBtn.isEnabled = allowed.isNotEmpty()
            clearAllowedBtn.alpha = if (allowed.isNotEmpty()) 1f else 0.45f
            clearDeniedBtn.isEnabled = denied.isNotEmpty()
            clearDeniedBtn.alpha = if (denied.isNotEmpty()) 1f else 0.45f
        }

        clearAllowedBtn.apply {
            text = AppStrings.tr("Clear Allowed", "Limpar Permitidos")
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiTheme.onSurface)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            background = rippleOver(roundRect(UiTheme.surfaceHigh, context.dpPxF(10f), UiTheme.outlineSoft, context.dpPx(1)), context.dpPxF(10f))
            setPadding(context.dpPx(10), context.dpPx(8), context.dpPx(10), context.dpPx(8))
            setOnClickListener {
                allowed = emptyList()
                commitChange()
                renderLists()
            }
        }
        clearDeniedBtn.apply {
            text = AppStrings.tr("Clear Denied", "Limpar Bloqueados")
            isAllCaps = false
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(UiTheme.danger)
            stateListAnimator = null
            minHeight = 0
            minimumHeight = 0
            background = rippleOver(roundRect(UiTheme.dangerContainer, context.dpPxF(10f), UiTheme.danger, context.dpPx(1)), context.dpPxF(10f))
            setPadding(context.dpPx(10), context.dpPx(8), context.dpPx(10), context.dpPx(8))
            setOnClickListener {
                denied = emptyList()
                commitChange()
                renderLists()
            }
        }
        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(clearAllowedBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dpPx(8)
            })
            addView(clearDeniedBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(footer)

        renderLists()
        dlg.setContentView(root)
        dlg.window?.let { win ->
            val maxW = minOf(context.dpPx(540), (context.resources.displayMetrics.widthPixels * 0.94f).toInt())
            win.setLayout(maxW, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        dlg.show()
    }

    private fun dpPxSafe(context: Context, dp: Int): Int = context.dpPx(dp)
}

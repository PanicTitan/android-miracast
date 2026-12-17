package io.github.panictitan.miracast.ui

import android.content.Context
import android.os.Build
import java.util.Locale

/**
 * Runtime localization helper supporting English (`en`) and Brazilian Portuguese (`pt-BR`),
 * defaulting to the Android system language (`system`).
 */
object AppStrings {

    const val LANG_SYSTEM = "system"
    const val LANG_EN = "en"
    const val LANG_PT_BR = "pt-BR"

    @Volatile
    var isPortuguese: Boolean = false
        private set

    fun normalizeLanguage(raw: String?): String {
        return when (raw?.trim()?.lowercase(Locale.US)) {
            "en", "en-us", "en_us" -> LANG_EN
            "pt", "pt-br", "pt_br", "pt-pt" -> LANG_PT_BR
            else -> LANG_SYSTEM
        }
    }

    /**
     * Resolves [code] (`"system"`, `"en"`, or `"pt-BR"`) against the device locale when `"system"`
     * is selected and updates [isPortuguese]. Returns `true` if the active language changed.
     */
    fun applyLanguage(code: String, context: Context? = null): Boolean {
        val norm = normalizeLanguage(code)
        val pt = when (norm) {
            LANG_PT_BR -> true
            LANG_EN -> false
            else -> {
                val loc = if (context != null) {
                    val cfg = context.resources.configuration
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        if (!cfg.locales.isEmpty) cfg.locales[0] else Locale.getDefault()
                    } else {
                        @Suppress("DEPRECATION")
                        cfg.locale ?: Locale.getDefault()
                    }
                } else {
                    Locale.getDefault()
                }
                loc.language.equals("pt", ignoreCase = true)
            }
        }
        val changed = (isPortuguese != pt)
        isPortuguese = pt
        return changed
    }

    fun tr(en: String, pt: String): String = if (isPortuguese) pt else en
}

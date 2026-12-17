package io.github.panictitan.miracast.ui

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import java.util.Locale

/**
 * Shared colour tokens + tiny drawable helpers for the native UI (settings screen, floating toolbar,
 * stats bar). Neutral Material-3-style adaptive palette supporting System Default, Light, and Dark
 * modes, while keeping video-overlay HUD chrome dark-translucent for contrast over any desktop stream.
 */
internal object UiTheme {
    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"

    @Volatile
    var isLight: Boolean = false
        private set

    fun normalizeTheme(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
        THEME_LIGHT -> THEME_LIGHT
        THEME_DARK -> THEME_DARK
        else -> THEME_SYSTEM
    }

    /** Applies the requested theme preference and returns true if effective light/dark mode changed. */
    fun applyTheme(themePref: String, context: Context? = null): Boolean {
        val norm = normalizeTheme(themePref)
        val nextLight = when (norm) {
            THEME_LIGHT -> true
            THEME_DARK -> false
            else -> {
                if (context == null) {
                    false
                } else {
                    val nightMask = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
                    nightMask != Configuration.UI_MODE_NIGHT_YES
                }
            }
        }
        val changed = (isLight != nextLight)
        isLight = nextLight
        return changed
    }

    /** Settings screen scrim. */
    val screenBg: Int
        get() = if (isLight) Color.argb(248, 244, 246, 250) else Color.argb(246, 18, 19, 22)

    val surface: Int
        get() = if (isLight) Color.parseColor("#FFFFFF") else Color.parseColor("#1E2025")
    val surfaceHigh: Int
        get() = if (isLight) Color.parseColor("#EEF2F7") else Color.parseColor("#2B2E35")
    val field: Int
        get() = if (isLight) Color.parseColor("#F6F8FB") else Color.parseColor("#15161A")
    val outline: Int
        get() = if (isLight) Color.parseColor("#B8C1CE") else Color.parseColor("#454952")
    val outlineSoft: Int
        get() = if (isLight) Color.parseColor("#DCE2EC") else Color.parseColor("#2E3138")

    val onSurface: Int
        get() = if (isLight) Color.parseColor("#161B24") else Color.parseColor("#E7E9ED")
    val onSurfaceMuted: Int
        get() = if (isLight) Color.parseColor("#525C6E") else Color.parseColor("#A9ADB6")
    val onSurfaceDim: Int
        get() = if (isLight) Color.parseColor("#7B8496") else Color.parseColor("#7C808A")

    val primary: Int
        get() = if (isLight) Color.parseColor("#1A65D6") else Color.parseColor("#8AB4F8")
    val onPrimary: Int
        get() = if (isLight) Color.parseColor("#FFFFFF") else Color.parseColor("#0A2A5E")
    val primaryContainer: Int
        get() = if (isLight) Color.parseColor("#DBEAFE") else Color.parseColor("#27456F")
    val onPrimaryContainer: Int
        get() = if (isLight) Color.parseColor("#0F3A7D") else Color.parseColor("#D6E4FF")

    val good: Int
        get() = if (isLight) Color.parseColor("#157A42") else Color.parseColor("#81C995")
    val goodContainer: Int
        get() = if (isLight) Color.parseColor("#DCFCE7") else Color.parseColor("#1B3A2A")
    val warn: Int
        get() = if (isLight) Color.parseColor("#9A5B00") else Color.parseColor("#FDD663")
    val warnContainer: Int
        get() = if (isLight) Color.parseColor("#FEF3C7") else Color.parseColor("#3D3418")
    val danger: Int
        get() = if (isLight) Color.parseColor("#C62828") else Color.parseColor("#F28B82")
    val dangerContainer: Int
        get() = if (isLight) Color.parseColor("#FEE2E2") else Color.parseColor("#4B2321")

    /** Floating overlay chrome (toolbar bar / handle). Adapts cleanly to Light & Dark modes. */
    val overlayBg: Int
        get() = if (isLight) Color.argb(242, 255, 255, 255) else Color.argb(236, 26, 28, 33)
    val overlayStroke: Int
        get() = if (isLight) Color.argb(56, 15, 23, 42) else Color.argb(90, 255, 255, 255)
    val overlayIcon: Int
        get() = if (isLight) Color.parseColor("#1E2430") else Color.parseColor("#ECEEF2")
    val overlayActive: Int
        get() = if (isLight) Color.parseColor("#1A65D6") else Color.argb(255, 138, 180, 248)
    val overlayActiveBg: Int
        get() = if (isLight) Color.argb(38, 26, 101, 214) else Color.argb(70, 138, 180, 248)

    /** Stats bar: translucent capsule adapting to Light & Dark modes. */
    val statsBg: Int
        get() = if (isLight) Color.argb(232, 255, 255, 255) else Color.argb(150, 14, 15, 18)
    val statsStroke: Int
        get() = if (isLight) Color.argb(54, 15, 23, 42) else Color.argb(46, 255, 255, 255)
}

internal fun Context.dpPx(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

internal fun Context.dpPxF(value: Float): Float = value * resources.displayMetrics.density

internal fun View.dpPx(value: Int): Int = context.dpPx(value)

internal fun roundRect(color: Int, radiusPx: Float, strokeColor: Int? = null, strokePx: Int = 0): GradientDrawable {
    return GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusPx
        if (strokeColor != null && strokePx > 0) setStroke(strokePx, strokeColor)
    }
}

/** Ripple (touch feedback) that is clipped to a rounded shape, wrapping [content]. */
internal fun rippleOver(content: Drawable?, radiusPx: Float, rippleColor: Int? = null): Drawable {
    val effRipple = rippleColor ?: if (UiTheme.isLight) {
        Color.argb(32, 15, 23, 42)
    } else {
        Color.argb(46, 255, 255, 255)
    }
    val mask = GradientDrawable().apply {
        setColor(Color.WHITE)
        cornerRadius = radiusPx
    }
    return RippleDrawable(ColorStateList.valueOf(effRipple), content, mask)
}

/** Plain rectangular ripple, for list rows (the rounded group clips it via outline). */
internal fun rowRipple(): Drawable {
    val ripple = if (UiTheme.isLight) Color.argb(24, 15, 23, 42) else Color.argb(30, 255, 255, 255)
    return RippleDrawable(
        ColorStateList.valueOf(ripple),
        null,
        ColorDrawable(Color.WHITE)
    )
}

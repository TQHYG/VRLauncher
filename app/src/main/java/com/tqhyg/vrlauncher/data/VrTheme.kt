package com.tqhyg.vrlauncher.data

import android.content.Context
import android.graphics.Color
import androidx.core.content.ContextCompat

/**
 * Provides the frosted translucent white VR UI palette + Android 12+ Material You dynamic accent color
 * (or user-selected custom accent color).
 */
class VrTheme(
    private val context: Context,
    private val prefs: VrPreferences
) {
    /** Frosted translucent white panel background (allows starfield to subtly shine through). */
    val panelBg: Int = Color.argb(218, 244, 247, 252)
    val headerBg: Int = Color.argb(232, 255, 255, 255)
    val cardBg: Int = Color.argb(228, 255, 255, 255)
    val cardPausedBg: Int = Color.argb(195, 224, 228, 236)
    val footerBg: Int = Color.argb(226, 236, 240, 248)
    val hudBarBg: Int = Color.argb(215, 250, 252, 255)

    val textPrimary: Int = Color.parseColor("#111827")
    val textSecondary: Int = Color.parseColor("#4B5563")
    val dividerColor: Int = Color.argb(60, 15, 23, 42)
    val dangerColor: Int = Color.parseColor("#D93025")

    val accentColor: Int
        get() {
            if (prefs.useDynamicColor) {
                val dynamic = runCatching {
                    ContextCompat.getColor(context, android.R.color.system_accent1_600)
                }.getOrNull()
                if (dynamic != null && dynamic != 0) return dynamic
            }
            return VrPreferences.CUSTOM_ACCENTS[prefs.customAccentIndex].second
        }

    val accentSoftBg: Int
        get() {
            val base = accentColor
            return Color.argb(42, Color.red(base), Color.green(base), Color.blue(base))
        }

    val accentLabel: String
        get() = if (prefs.useDynamicColor) {
            "系统动态取色 (Material You)"
        } else {
            "自定义：${VrPreferences.CUSTOM_ACCENTS[prefs.customAccentIndex].first}"
        }

    fun getAccentGlRgb(): FloatArray {
        val c = accentColor
        return floatArrayOf(
            Color.red(c) / 255f,
            Color.green(c) / 255f,
            Color.blue(c) / 255f
        )
    }
}

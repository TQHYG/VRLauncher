package com.tqhyg.vrlauncher.data

import android.content.Context
import android.content.SharedPreferences

enum class PrivilegeBackend(val key: String, val label: String) {
    AUTO("auto", "自动优先 (Root > Shizuku/Sui)"),
    ROOT("root", "强制 Root (Magisk / KernelSU)"),
    SHIZUKU("shizuku", "强制 Shizuku / Sui");

    companion object {
        fun fromKey(key: String?): PrivilegeBackend =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class ScrollMode(val key: String, val label: String) {
    TOUCH_SWIPE("touch_swipe", "模拟手指滑动 (兼容性最好)"),
    MOUSE_WHEEL("mouse_wheel", "原生滚轮事件 (AXIS_VSCROLL)");

    companion object {
        fun fromKey(key: String?): ScrollMode =
            entries.firstOrNull { it.key == key } ?: TOUCH_SWIPE
    }
}

/**
 * Persistent preferences shared between the 2D SettingsActivity and in-VR Settings panel.
 */
class VrPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var onboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()

    /** VirtualDisplay resolution width (default 960x1280 or 1280x720; landscape 1280x720 fits VR panels cleanly). */
    var virtualDisplayWidth: Int
        get() = prefs.getInt(KEY_VD_WIDTH, 1280)
        set(value) = prefs.edit().putInt(KEY_VD_WIDTH, value.coerceIn(480, 2560)).apply()

    var virtualDisplayHeight: Int
        get() = prefs.getInt(KEY_VD_HEIGHT, 720)
        set(value) = prefs.edit().putInt(KEY_VD_HEIGHT, value.coerceIn(480, 2560)).apply()

    var virtualDisplayDpi: Int
        get() = prefs.getInt(KEY_VD_DPI, 240)
        set(value) = prefs.edit().putInt(KEY_VD_DPI, value.coerceIn(120, 640)).apply()

    /**
     * Xbox A/B layout:
     * true  = A Back, B Confirm (default per user preference)
     * false = A Confirm, B Back (standard Xbox layout)
     */
    var xboxABackBConfirm: Boolean
        get() = prefs.getBoolean(KEY_XBOX_A_BACK_B_CONFIRM, true)
        set(value) = prefs.edit().putBoolean(KEY_XBOX_A_BACK_B_CONFIRM, value).apply()

    /** Maximum number of concurrently rendered 3rd-party app panels before LRU apps are parked into App Switcher. */
    var maxActiveApps: Int
        get() = prefs.getInt(KEY_MAX_ACTIVE_APPS, 3)
        set(value) = prefs.edit().putInt(KEY_MAX_ACTIVE_APPS, value.coerceIn(1, 8)).apply()

    var panelDistance: Float
        get() = prefs.getFloat(KEY_PANEL_DISTANCE, 2.3f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_DISTANCE, value.coerceIn(1.2f, 4.5f)).apply()

    var panelScale: Float
        get() = prefs.getFloat(KEY_PANEL_SCALE, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_SCALE, value.coerceIn(0.6f, 1.8f)).apply()

    var panelCurvature: Float
        get() = prefs.getFloat(KEY_PANEL_CURVATURE, 0.35f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_CURVATURE, value.coerceIn(0.0f, 0.8f)).apply()

    var cursorSensitivity: Float
        get() = prefs.getFloat(KEY_CURSOR_SENSITIVITY, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_CURSOR_SENSITIVITY, value.coerceIn(0.3f, 2.5f)).apply()

    var scrollSpeed: Float
        get() = prefs.getFloat(KEY_SCROLL_SPEED, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_SCROLL_SPEED, value.coerceIn(0.3f, 2.5f)).apply()

    var scrollMode: ScrollMode
        get() = ScrollMode.fromKey(prefs.getString(KEY_SCROLL_MODE, ScrollMode.TOUCH_SWIPE.key))
        set(value) = prefs.edit().putString(KEY_SCROLL_MODE, value.key).apply()

    var privilegeBackend: PrivilegeBackend
        get() = PrivilegeBackend.fromKey(prefs.getString(KEY_PRIV_BACKEND, PrivilegeBackend.AUTO.key))
        set(value) = prefs.edit().putString(KEY_PRIV_BACKEND, value.key).apply()

    companion object {
        private const val PREFS_NAME = "vrlauncher_prefs"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_VD_WIDTH = "vd_width"
        private const val KEY_VD_HEIGHT = "vd_height"
        private const val KEY_VD_DPI = "vd_dpi"
        private const val KEY_XBOX_A_BACK_B_CONFIRM = "xbox_a_back_b_confirm"
        private const val KEY_MAX_ACTIVE_APPS = "max_active_apps"
        private const val KEY_PANEL_DISTANCE = "panel_distance"
        private const val KEY_PANEL_SCALE = "panel_scale"
        private const val KEY_PANEL_CURVATURE = "panel_curvature"
        private const val KEY_CURSOR_SENSITIVITY = "cursor_sensitivity"
        private const val KEY_SCROLL_SPEED = "scroll_speed"
        private const val KEY_SCROLL_MODE = "scroll_mode"
        private const val KEY_PRIV_BACKEND = "privilege_backend"

        val RESOLUTION_PRESETS = listOf(
            Pair(960, 540),
            Pair(1280, 720),
            Pair(1600, 900),
            Pair(1920, 1080),
            Pair(720, 1280),
            Pair(1080, 1920)
        )

        val DPI_PRESETS = listOf(160, 200, 240, 320, 420)
    }
}

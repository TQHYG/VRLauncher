package com.tqhyg.vrlauncher.data

import android.content.Context
import android.content.SharedPreferences

enum class PrivilegeBackend(val key: String, val label: String) {
    AUTO("auto", "自动 (Root 优先)"),
    ROOT("root", "仅 Root (Magisk / KernelSU)"),
    SHIZUKU("shizuku", "仅 Shizuku / Sui");

    companion object {
        fun fromKey(key: String?): PrivilegeBackend =
            entries.firstOrNull { it.key == key } ?: AUTO
    }
}

enum class ScrollMode(val key: String, val label: String) {
    TOUCH_SWIPE("touch_swipe", "模拟滑动（兼容性佳）"),
    MOUSE_WHEEL("mouse_wheel", "原生滚轮");

    companion object {
        fun fromKey(key: String?): ScrollMode =
            entries.firstOrNull { it.key == key } ?: TOUCH_SWIPE
    }
}

enum class OrientationOverride(val key: String, val label: String) {
    DEFAULT("default", "自动（应用默认）"),
    PORTRAIT("portrait", "强制竖屏"),
    LANDSCAPE("landscape", "强制横屏");

    companion object {
        fun fromKey(key: String?): OrientationOverride =
            entries.firstOrNull { it.key == key } ?: DEFAULT
    }
}

data class ResolutionTier(val id: String, val label: String, val shortSide: Int, val longSide: Int)

data class AppLaunchConfig(
    val orientation: OrientationOverride = OrientationOverride.DEFAULT,
    val resolutionTierId: String = "default", // "default" or ResolutionTier.id
    val showCursor: Boolean = true // true = show virtual mouse cursor; false = Android TV / D-Pad mode
)

/**
 * Persistent preferences shared between 2D SettingsActivity and in-VR Settings panel.
 */
class VrPreferences(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var onboardingCompleted: Boolean
        get() = prefs.getBoolean(KEY_ONBOARDING_DONE, false)
        set(value) = prefs.edit().putBoolean(KEY_ONBOARDING_DONE, value).apply()

    var resolutionTierId: String
        get() = prefs.getString(KEY_VD_RES_TIER, "720p") ?: "720p"
        set(value) = prefs.edit().putString(KEY_VD_RES_TIER, value).apply()

    val currentResolutionTier: ResolutionTier
        get() = getResolutionTier(resolutionTierId)

    var virtualDisplayDpi: Int
        get() = prefs.getInt(KEY_VD_DPI, 280)
        set(value) = prefs.edit().putInt(KEY_VD_DPI, value.coerceIn(120, 640)).apply()

    /**
     * Xbox A/B layout:
     * true  = A Back, B Confirm (default per user preference)
     * false = A Confirm, B Back (standard Xbox layout)
     */
    var xboxABackBConfirm: Boolean
        get() = prefs.getBoolean(KEY_XBOX_A_BACK_B_CONFIRM, true)
        set(value) = prefs.edit().putBoolean(KEY_XBOX_A_BACK_B_CONFIRM, value).apply()

    var maxActiveApps: Int
        get() = prefs.getInt(KEY_MAX_ACTIVE_APPS, 3)
        set(value) = prefs.edit().putInt(KEY_MAX_ACTIVE_APPS, value.coerceIn(1, 8)).apply()

    var panelDistance: Float
        get() = prefs.getFloat(KEY_PANEL_DISTANCE, 2.2f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_DISTANCE, value.coerceIn(1.2f, 4.5f)).apply()

    var panelScale: Float
        get() = prefs.getFloat(KEY_PANEL_SCALE, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_PANEL_SCALE, value.coerceIn(0.6f, 1.8f)).apply()

    var panelCurvature: Float
        get() = prefs.getFloat(KEY_PANEL_CURVATURE, 0.30f)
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

    var useDynamicColor: Boolean
        get() = prefs.getBoolean(KEY_USE_DYNAMIC_COLOR, true)
        set(value) = prefs.edit().putBoolean(KEY_USE_DYNAMIC_COLOR, value).apply()

    /** Display IME policy for VirtualDisplays: 2 = HIDE (default, never covers VR), 0 = LOCAL (inside panel). */
    var imeDisplayPolicy: Int
        get() = prefs.getInt(KEY_IME_POLICY, 2)
        set(value) = prefs.edit().putInt(KEY_IME_POLICY, value).apply()

    /** Customizable favorite app package names for the LT Radial Wheel slots. */
    var favoriteApp1Pkg: String?
        get() = prefs.getString(KEY_FAV_APP_1, null)
        set(value) = prefs.edit().putString(KEY_FAV_APP_1, value).apply()

    var favoriteApp2Pkg: String?
        get() = prefs.getString(KEY_FAV_APP_2, null)
        set(value) = prefs.edit().putString(KEY_FAV_APP_2, value).apply()

    var customAccentIndex: Int
        get() = prefs.getInt(KEY_CUSTOM_ACCENT_INDEX, 0).coerceIn(0, CUSTOM_ACCENTS.lastIndex)
        set(value) = prefs.edit().putInt(KEY_CUSTOM_ACCENT_INDEX, value.coerceIn(0, CUSTOM_ACCENTS.lastIndex)).apply()

    fun getAppLaunchConfig(packageName: String): AppLaunchConfig {
        val orient = OrientationOverride.fromKey(prefs.getString("app_orient_$packageName", null))
        val res = prefs.getString("app_res_$packageName", "default") ?: "default"
        val cursor = prefs.getBoolean("app_cursor_$packageName", true)
        return AppLaunchConfig(orient, res, cursor)
    }

    fun setAppLaunchConfig(packageName: String, config: AppLaunchConfig) {
        prefs.edit()
            .putString("app_orient_$packageName", config.orientation.key)
            .putString("app_res_$packageName", config.resolutionTierId)
            .putBoolean("app_cursor_$packageName", config.showCursor)
            .apply()
    }

    fun resolveAppDisplaySize(app: AppInfo): Pair<Int, Int> {
        val cfg = getAppLaunchConfig(app.packageName)
        val portrait = when (cfg.orientation) {
            OrientationOverride.PORTRAIT -> true
            OrientationOverride.LANDSCAPE -> false
            OrientationOverride.DEFAULT -> app.defaultPortrait
        }
        val tier = if (cfg.resolutionTierId == "default") {
            getResolutionTier(resolutionTierId)
        } else {
            getResolutionTier(cfg.resolutionTierId)
        }
        return if (portrait) Pair(tier.shortSide, tier.longSide) else Pair(tier.longSide, tier.shortSide)
    }

    companion object {
        private const val PREFS_NAME = "vrlauncher_prefs"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_VD_RES_TIER = "vd_res_tier"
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
        private const val KEY_USE_DYNAMIC_COLOR = "use_dynamic_color"
        private const val KEY_CUSTOM_ACCENT_INDEX = "custom_accent_index"
        private const val KEY_IME_POLICY = "ime_display_policy"
        private const val KEY_FAV_APP_1 = "fav_app_1_pkg"
        private const val KEY_FAV_APP_2 = "fav_app_2_pkg"

        val RESOLUTION_TIERS = listOf(
            ResolutionTier("540p", "540p (540×960)", 540, 960),
            ResolutionTier("720p", "720p (720×1280)", 720, 1280),
            ResolutionTier("900p", "900p (900×1600)", 900, 1600),
            ResolutionTier("1080p", "1080p (1080×1920)", 1080, 1920)
        )

        fun getResolutionTier(id: String): ResolutionTier =
            RESOLUTION_TIERS.firstOrNull { it.id == id } ?: RESOLUTION_TIERS[1]

        val DPI_PRESETS = listOf(180, 240, 280, 320, 420)

        val CUSTOM_ACCENTS = listOf(
            Pair("科技蓝", 0xFF1A73E8.toInt()),
            Pair("薄荷青", 0xFF00897B.toInt()),
            Pair("星云紫", 0xFF6D4AFF.toInt()),
            Pair("琥珀橙", 0xFFEF6C00.toInt()),
            Pair("珊瑚红", 0xFFE53935.toInt()),
            Pair("极光绿", 0xFF2E7D32.toInt())
        )
    }
}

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

enum class HeadFollowMode(val key: String, val label: String, val shortLabel: String) {
    FIXED("fixed", "空间固定（转头看四周）", "空间固定"),
    SMOOTH_FOLLOW("smooth", "缓动跟随（歪头缓追）", "缓动跟随"),
    LOCKED("locked", "锁定视角（躺看免转头）", "锁定视角");

    fun next(): HeadFollowMode = entries[(ordinal + 1) % entries.size]

    companion object {
        fun fromKey(key: String?): HeadFollowMode =
            entries.firstOrNull { it.key == key } ?: FIXED
    }
}

data class ResolutionTier(val id: String, val label: String, val shortSide: Int, val longSide: Int)

data class AppLaunchConfig(
    val orientation: OrientationOverride = OrientationOverride.DEFAULT,
    val resolutionTierId: String = "default", // "default" or ResolutionTier.id
    val dpi: Int = 0,                         // 0 = follow global virtualDisplayDpi
    val refreshRateHz: Int = 0,               // 0 = follow global virtualDisplayRefreshRateHz
    val showCursor: Boolean = true            // true = show virtual mouse cursor; false = Android TV / D-Pad mode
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

    /** VRLauncher host display refresh rate lock: 0 = auto highest available Hz, >0 = specific locked Hz. */
    var appRefreshRateHz: Int
        get() = prefs.getInt(KEY_APP_REFRESH_HZ, 0).coerceIn(0, 240)
        set(value) = prefs.edit().putInt(KEY_APP_REFRESH_HZ, value.coerceIn(0, 240)).apply()

    /** Global default VirtualDisplay refresh rate: 0 = follow host refresh rate, >0 = specific Hz (30/60/90/120...). */
    var virtualDisplayRefreshRateHz: Int
        get() = prefs.getInt(KEY_VD_REFRESH_HZ, 0).coerceIn(0, 240)
        set(value) = prefs.edit().putInt(KEY_VD_REFRESH_HZ, value.coerceIn(0, 240)).apply()

    /** Show live VR FPS and focused app FPS on the Top Status Bar. */
    var showFpsInTopBar: Boolean
        get() = prefs.getBoolean(KEY_SHOW_FPS_TOP_BAR, false)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_FPS_TOP_BAR, value).apply()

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

    /** Per-session VR window brightness percentage (5..100). */
    var vrBrightnessPct: Int
        get() = prefs.getInt(KEY_VR_BRIGHTNESS_PCT, 60).coerceIn(5, 100)
        set(value) = prefs.edit().putInt(KEY_VR_BRIGHTNESS_PCT, value.coerceIn(5, 100)).apply()

    /** Screen follow mode: FIXED, SMOOTH_FOLLOW, or LOCKED. */
    var headFollowMode: HeadFollowMode
        get() = HeadFollowMode.fromKey(prefs.getString(KEY_HEAD_FOLLOW_MODE, HeadFollowMode.FIXED.key))
        set(value) = prefs.edit().putString(KEY_HEAD_FOLLOW_MODE, value.key).apply()

    /** Custom optical calibration parameters for generic VR headsets without Cardboard QR codes. */
    var useCustomOptics: Boolean
        get() = prefs.getBoolean(KEY_OPTICS_USE_CUSTOM, false)
        set(value) = prefs.edit().putBoolean(KEY_OPTICS_USE_CUSTOM, value).apply()

    var opticsIpdMm: Float
        get() = prefs.getFloat(KEY_OPTICS_IPD_MM, 63.0f).coerceIn(55.0f, 75.0f)
        set(value) = prefs.edit().putFloat(KEY_OPTICS_IPD_MM, value.coerceIn(55.0f, 75.0f)).apply()

    var opticsVerticalOffsetMm: Float
        get() = prefs.getFloat(KEY_OPTICS_VERT_OFFSET_MM, 0.0f).coerceIn(-10.0f, 10.0f)
        set(value) = prefs.edit().putFloat(KEY_OPTICS_VERT_OFFSET_MM, value.coerceIn(-10.0f, 10.0f)).apply()

    var opticsDistortionK1: Float
        get() = prefs.getFloat(KEY_OPTICS_K1, 0.34f).coerceIn(0.0f, 0.80f)
        set(value) = prefs.edit().putFloat(KEY_OPTICS_K1, value.coerceIn(0.0f, 0.80f)).apply()

    var opticsDistortionK2: Float
        get() = prefs.getFloat(KEY_OPTICS_K2, 0.15f).coerceIn(0.0f, 0.80f)
        set(value) = prefs.edit().putFloat(KEY_OPTICS_K2, value.coerceIn(0.0f, 0.80f)).apply()

    var opticsScreenToLensMm: Float
        get() = prefs.getFloat(KEY_OPTICS_SCREEN_LENS_MM, 42.0f).coerceIn(30.0f, 65.0f)
        set(value) = prefs.edit().putFloat(KEY_OPTICS_SCREEN_LENS_MM, value.coerceIn(30.0f, 65.0f)).apply()

    var opticsViewportScale: Float
        get() = prefs.getFloat(KEY_OPTICS_VIEWPORT_SCALE, 1.00f).coerceIn(0.75f, 1.00f)
        set(value) = prefs.edit().putFloat(KEY_OPTICS_VIEWPORT_SCALE, value.coerceIn(0.75f, 1.00f)).apply()

    val hasSavedOpticsPreset: Boolean
        get() = prefs.getBoolean(KEY_PRESET_SAVED, false)

    /** Saves ONLY the optical calibration parameters into "我的盒子预设"; all other settings remain independent. */
    fun saveCustomOpticsPreset() {
        prefs.edit()
            .putBoolean(KEY_PRESET_SAVED, true)
            .putFloat(KEY_PRESET_IPD, opticsIpdMm)
            .putFloat(KEY_PRESET_VERT, opticsVerticalOffsetMm)
            .putFloat(KEY_PRESET_K1, opticsDistortionK1)
            .putFloat(KEY_PRESET_K2, opticsDistortionK2)
            .putFloat(KEY_PRESET_S2L, opticsScreenToLensMm)
            .putFloat(KEY_PRESET_SCALE, opticsViewportScale)
            .apply()
    }

    /** Loads ONLY the optical calibration parameters from "我的盒子预设". */
    fun loadCustomOpticsPreset(): Boolean {
        if (!hasSavedOpticsPreset) return false
        useCustomOptics = true
        opticsIpdMm = prefs.getFloat(KEY_PRESET_IPD, 63.0f)
        opticsVerticalOffsetMm = prefs.getFloat(KEY_PRESET_VERT, 0.0f)
        opticsDistortionK1 = prefs.getFloat(KEY_PRESET_K1, 0.34f)
        opticsDistortionK2 = prefs.getFloat(KEY_PRESET_K2, 0.15f)
        opticsScreenToLensMm = prefs.getFloat(KEY_PRESET_S2L, 42.0f)
        opticsViewportScale = prefs.getFloat(KEY_PRESET_SCALE, 1.00f)
        return true
    }

    fun getAppLaunchConfig(packageName: String): AppLaunchConfig {
        val orient = OrientationOverride.fromKey(prefs.getString("app_orient_$packageName", null))
        val res = prefs.getString("app_res_$packageName", "default") ?: "default"
        val dpi = prefs.getInt("app_dpi_$packageName", 0)
        val fps = prefs.getInt("app_fps_$packageName", 0)
        val cursor = prefs.getBoolean("app_cursor_$packageName", true)
        return AppLaunchConfig(orient, res, dpi, fps, cursor)
    }

    fun setAppLaunchConfig(packageName: String, config: AppLaunchConfig) {
        prefs.edit()
            .putString("app_orient_$packageName", config.orientation.key)
            .putString("app_res_$packageName", config.resolutionTierId)
            .putInt("app_dpi_$packageName", config.dpi)
            .putInt("app_fps_$packageName", config.refreshRateHz)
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

    fun resolveAppDpi(app: AppInfo): Int {
        val cfg = getAppLaunchConfig(app.packageName)
        return if (cfg.dpi > 0) cfg.dpi.coerceIn(120, 640) else virtualDisplayDpi
    }

    fun resolveAppRefreshRateHz(app: AppInfo, hostRefreshRateHz: Int): Int {
        val cfg = getAppLaunchConfig(app.packageName)
        val raw = if (cfg.refreshRateHz > 0) cfg.refreshRateHz else virtualDisplayRefreshRateHz
        return if (raw > 0) raw else hostRefreshRateHz.coerceAtLeast(60)
    }

    companion object {
        private const val PREFS_NAME = "vrlauncher_prefs"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_VD_RES_TIER = "vd_res_tier"
        private const val KEY_VD_DPI = "vd_dpi"
        private const val KEY_APP_REFRESH_HZ = "app_refresh_rate_hz"
        private const val KEY_VD_REFRESH_HZ = "vd_refresh_rate_hz"
        private const val KEY_SHOW_FPS_TOP_BAR = "show_fps_top_bar"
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
        private const val KEY_VR_BRIGHTNESS_PCT = "vr_brightness_pct"
        private const val KEY_HEAD_FOLLOW_MODE = "head_follow_mode"
        private const val KEY_OPTICS_USE_CUSTOM = "optics_use_custom"
        private const val KEY_OPTICS_IPD_MM = "optics_ipd_mm"
        private const val KEY_OPTICS_VERT_OFFSET_MM = "optics_vert_offset_mm"
        private const val KEY_OPTICS_K1 = "optics_k1"
        private const val KEY_OPTICS_K2 = "optics_k2"
        private const val KEY_OPTICS_SCREEN_LENS_MM = "optics_screen_lens_mm"
        private const val KEY_OPTICS_VIEWPORT_SCALE = "optics_viewport_scale"
        private const val KEY_PRESET_SAVED = "optics_preset_saved"
        private const val KEY_PRESET_IPD = "optics_preset_ipd"
        private const val KEY_PRESET_VERT = "optics_preset_vert"
        private const val KEY_PRESET_K1 = "optics_preset_k1"
        private const val KEY_PRESET_K2 = "optics_preset_k2"
        private const val KEY_PRESET_S2L = "optics_preset_s2l"
        private const val KEY_PRESET_SCALE = "optics_preset_scale"

        val RESOLUTION_TIERS = listOf(
            ResolutionTier("540p", "540p (540×960)", 540, 960),
            ResolutionTier("720p", "720p (720×1280)", 720, 1280),
            ResolutionTier("900p", "900p (900×1600)", 900, 1600),
            ResolutionTier("1080p", "1080p (1080×1920)", 1080, 1920)
        )

        fun getResolutionTier(id: String): ResolutionTier =
            RESOLUTION_TIERS.firstOrNull { it.id == id } ?: RESOLUTION_TIERS[1]

        val DPI_PRESETS = listOf(180, 240, 280, 320, 420)

        fun buildVirtualDisplayFpsOptions(systemRates: List<Int>): List<Int> {
            val set = linkedSetOf(0, 30, 60)
            systemRates.filter { it >= 30 }.forEach { set.add(it) }
            val maxSys = systemRates.maxOrNull() ?: 120
            if (maxSys >= 90) set.add(90)
            if (maxSys >= 120) set.add(120)
            return set.toList().sorted()
        }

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

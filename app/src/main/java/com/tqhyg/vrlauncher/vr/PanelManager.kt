package com.tqhyg.vrlauncher.vr

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import com.tqhyg.vrlauncher.data.AppInfo
import com.tqhyg.vrlauncher.data.AppRepository
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.input.GamepadMapping
import com.tqhyg.vrlauncher.notification.VrNotificationItem
import com.tqhyg.vrlauncher.notification.VrNotificationListener
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Coordinates all VR panels, 3D card flip (App Launcher <-> Settings),
 * wide LT Radial Wheel with separate D-Pad & ABXY wings, flying HUD bars,
 * Soft Keyboard, auto-rotation polling, self-exit auto-reclaim, and safe VirtualDisplay lifecycle.
 */
class PanelManager(
    private val context: Context,
    private val prefs: VrPreferences,
    val theme: VrTheme,
    private val privilegeManager: PrivilegeManager,
    val supportedRefreshRates: List<Int> = listOf(60),
    private val onScanCardboardQr: () -> Unit,
    private val onExitVr: () -> Unit,
    private val onApplyWindowBrightness: (Int) -> Unit,
    private val onRefreshRateChanged: () -> Unit = {}
) {
    val builtinRenderer = BuiltinPanelRenderer(prefs, theme)
    private val gamepadMapping = GamepadMapping(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    val appListPanel = VrPanel("builtin_app_list", PanelType.APP_LIST, "应用桌面", 1280, 720)
    val appSwitcherPanel = VrPanel("builtin_switcher", PanelType.APP_SWITCHER, "已打开应用", 1280, 720)
    val settingsPanel = VrPanel("builtin_settings", PanelType.SETTINGS, "设置", 1280, 720)
    val controlCenterPanel = VrPanel("builtin_control_center", PanelType.CONTROL_CENTER, "控制中心", 1280, 720)

    val topStatusBarPanel = VrPanel("hud_top_status", PanelType.TOP_STATUS_BAR, "状态栏", 1280, 104)
    val bottomHintBarPanel = VrPanel("hud_bottom_hint", PanelType.BOTTOM_HINT_BAR, "操作提示", 1280, 92)
    val softKeyboardPanel = VrPanel("hud_soft_keyboard", PanelType.SOFT_KEYBOARD, "软键盘", 1280, 500)
    val radialWheelPanel = VrPanel("hud_radial_wheel", PanelType.RADIAL_WHEEL, "快捷轮盘", 1680, 840)
    val toastBannerPanel = VrPanel("hud_toast_banner", PanelType.TOAST_BANNER, "Toast浮条", 1120, 148)
    val hudMeterPanel = VrPanel("hud_meter", PanelType.HUD_METER, "实时进度条", 760, 112)

    /** All recent/running 3rd-party app panels (includes active, paused, and self-exited Recents cards). */
    val thirdPartyPanels = CopyOnWriteArrayList<VrPanel>()

    /** Queues processed strictly on the OpenGL render thread. */
    val pendingGlInitPanels = CopyOnWriteArrayList<VrPanel>()
    private val pendingGlReleasePanels = CopyOnWriteArrayList<VrPanel>()

    @Volatile
    var installedApps: List<AppInfo> = emptyList()
        private set

    @Volatile
    var isAppsLoading: Boolean = true
        private set

    @Volatile
    var isAppListFlippedToSettings: Boolean = false
        private set

    @Volatile
    var showControlCenter: Boolean = false
        private set

    @Volatile
    var showSoftKeyboard: Boolean = false
        private set

    @Volatile
    var showRadialWheel: Boolean = false
        private set

    @Volatile
    var radialWheelSelectedIndex: Int = -1
        private set

    @Volatile
    var overviewMode: Boolean = false
        private set

    @Volatile
    var focusedPanelId: String = appListPanel.id
        private set

    @Volatile
    var hudToast: String? = null
        private set

    data class VrToastItem(
        val appLabel: String?,
        val text: String,
        val durationMs: Long,
        val isCustomFallback: Boolean
    )

    private val toastQueue = ArrayDeque<VrToastItem>()
    private val toastLock = Any()
    @Volatile
    private var activeToastItem: VrToastItem? = null
    @Volatile
    private var activeToastExpireMs: Long = 0L
    @Volatile
    private var lastQueuedToastKey: String = ""
    @Volatile
    private var lastQueuedToastMs: Long = 0L

    @Volatile
    var toastBannerAlpha: Float = 0f
        private set

    @Volatile
    var showCalibrationGrid: Boolean = false

    @Volatile
    var activeHostRefreshRateHz: Int = supportedRefreshRates.maxOrNull() ?: 60

    @Volatile
    var currentVrFps: Int = 0
        private set

    @Volatile
    var focusedAppFps: Int = -1
        private set

    fun updateLiveFps(vrFps: Int, appFps: Int) {
        val changed = (vrFps != currentVrFps || appFps != focusedAppFps)
        currentVrFps = vrFps
        focusedAppFps = appFps
        if (prefs.showFpsInTopBar && changed) {
            topStatusBarPanel.needsCanvasRedraw = true
        }
    }

    @Volatile
    private var hudMeterKind: String = "volume"
    @Volatile
    private var hudMeterPct: Int = 50
    @Volatile
    private var hudMeterExpireMs: Long = 0L
    @Volatile
    var hudMeterAlpha: Float = 0f
        private set

    @Volatile
    var gamepadGrabbed: Boolean = false

    @Volatile
    var gamepadHandoverActive: Boolean = false
        private set

    @Volatile
    var gamepadHandoverDisplayId: Int = -1
        private set

    fun enterGamepadHandover(panel: VrPanel) {
        if (panel.type != PanelType.THIRD_PARTY_APP || panel.displayId < 0) return
        if (gamepadHandoverActive) return
        showSoftKeyboard = false
        showRadialWheel = false
        gamepadHandoverActive = true
        gamepadHandoverDisplayId = panel.displayId
        val homeCode = gamepadMapping.getHomeLinuxCode()
        val startCode = gamepadMapping.getStartLinuxCode()
        Thread {
            runCatching { privilegeManager.service?.setGamepadPassthrough(true, homeCode, startCode) }
        }.start()
        topStatusBarPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
        showToast("手柄已移交至 ${panel.title}（按 Home 或长按 Start 恢复）")
    }

    fun exitGamepadHandover(showFeedback: Boolean = true) {
        if (!gamepadHandoverActive) return
        gamepadHandoverActive = false
        gamepadHandoverDisplayId = -1
        val homeCode = gamepadMapping.getHomeLinuxCode()
        val startCode = gamepadMapping.getStartLinuxCode()
        Thread {
            runCatching { privilegeManager.service?.setGamepadPassthrough(false, homeCode, startCode) }
        }.start()
        topStatusBarPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
        if (showFeedback) {
            showToast("已恢复手柄控制")
        }
    }

    /** Called when the privileged service disconnects unexpectedly so stale VirtualDisplays & grab state reset cleanly. */
    fun onPrivilegedServiceLost() {
        gamepadGrabbed = false
        if (gamepadHandoverActive) {
            gamepadHandoverActive = false
            gamepadHandoverDisplayId = -1
        }
        var invalidated = false
        for (p in thirdPartyPanels) {
            if (p.displayId >= 0) {
                p.displayId = -1
                p.isSelfExited = true
                p.isParked = false
                invalidated = true
            }
        }
        if (invalidated) {
            appSwitcherPanel.needsCanvasRedraw = true
            appListPanel.needsCanvasRedraw = true
        }
        topStatusBarPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
    }

    @Volatile
    var wifiOn: Boolean = true

    @Volatile
    var btOn: Boolean = true

    @Volatile
    var vpnOn: Boolean = false

    @Volatile
    var mediaVolumePct: Int = 50

    @Volatile
    var brightnessLevel: Int = 140

    private var lastStatusPollMs: Long = 0L
    private var lastRotationPollMs: Long = 0L
    private var lastHintSignature: String = ""

    init {
        mediaVolumePct = readSystemMediaVolumePct()
        brightnessLevel = readSystemBrightness()
    }

    fun loadInstalledAppsAsync() {
        isAppsLoading = true
        appListPanel.needsCanvasRedraw = true
        Thread {
            installedApps = AppRepository.loadLaunchableApps(context)
            isAppsLoading = false
            appListPanel.needsCanvasRedraw = true
            radialWheelPanel.needsCanvasRedraw = true
        }.start()
    }

    /**
     * Self-exited apps have their VirtualDisplay & 3D panel reclaimed immediately (no black tile in arc),
     * while staying in `thirdPartyPanels` so they remain visible as recent cards in App Switcher.
     */
    fun getVisiblePanels(): List<VrPanel> {
        val list = mutableListOf<VrPanel>()
        list.add(appListPanel)
        list.add(appSwitcherPanel)
        list.addAll(thirdPartyPanels.filter { !it.isSelfExited })
        if (showControlCenter) {
            list.add(controlCenterPanel)
        }
        return list
    }

    fun getFocusedPanel(): VrPanel {
        val visible = getVisiblePanels()
        return visible.firstOrNull { it.id == focusedPanelId } ?: appListPanel.also {
            focusedPanelId = it.id
        }
    }

    fun getActiveNavPanel(): VrPanel {
        val focused = getFocusedPanel()
        return if (focused.id == appListPanel.id && isAppListFlippedToSettings) {
            settingsPanel
        } else {
            focused
        }
    }

    fun triggerAppListZoom() {
        appListPanel.currentScale = 0.84f
        appListPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
    }

    fun toggleAppListSettingsFlip() {
        isAppListFlippedToSettings = !isAppListFlippedToSettings
        appListPanel.targetFlipDeg = if (isAppListFlippedToSettings) 180f else 0f
        builtinRenderer.appMenuTarget = null
        builtinRenderer.alphabetPickerOpen = false
        builtinRenderer.settingsOpticsSubmenuOpen = false
        settingsPanel.needsCanvasRedraw = true
        appListPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
    }

    fun openSettingsCard() {
        overviewMode = false
        showControlCenter = false
        showSoftKeyboard = false
        focusPanel(appListPanel)
        if (!isAppListFlippedToSettings) {
            toggleAppListSettingsFlip()
        }
    }

    fun focusPanelByDelta(delta: Int) {
        val visible = getVisiblePanels()
        if (visible.isEmpty()) return
        val idx = visible.indexOfFirst { it.id == focusedPanelId }.coerceAtLeast(0)
        val nextIdx = (idx + delta + visible.size) % visible.size
        focusPanel(visible[nextIdx])
    }

    fun focusPanel(panel: VrPanel) {
        if (panel.isSelfExited) {
            relaunchSelfExitedPanel(panel)
            return
        }
        if (panel.isParked) {
            resumeAppPanel(panel)
        }
        focusedPanelId = panel.id
        panel.lastUsedMs = System.currentTimeMillis()
        if (panel.type != PanelType.THIRD_PARTY_APP) {
            showSoftKeyboard = false
        }
        updateLayoutTargets()
        bottomHintBarPanel.needsCanvasRedraw = true
        topStatusBarPanel.needsCanvasRedraw = true
    }

    fun focusHome() {
        overviewMode = false
        showControlCenter = false
        showSoftKeyboard = false
        showRadialWheel = false
        isAppListFlippedToSettings = false
        appListPanel.targetFlipDeg = 0f
        builtinRenderer.appMenuTarget = null
        builtinRenderer.alphabetPickerOpen = false
        builtinRenderer.settingsOpticsSubmenuOpen = false
        focusPanel(appListPanel)
        appListPanel.needsCanvasRedraw = true
    }

    fun toggleOverview() {
        overviewMode = !overviewMode
        showSoftKeyboard = false
        updateLayoutTargets()
        bottomHintBarPanel.needsCanvasRedraw = true
    }

    fun toggleControlCenter() {
        showControlCenter = !showControlCenter
        showSoftKeyboard = false
        if (showControlCenter) {
            overviewMode = false
            mediaVolumePct = readSystemMediaVolumePct()
            controlCenterPanel.needsCanvasRedraw = true
            focusPanel(controlCenterPanel)
        } else {
            if (focusedPanelId == controlCenterPanel.id) {
                focusPanel(appListPanel)
            }
            updateLayoutTargets()
        }
        bottomHintBarPanel.needsCanvasRedraw = true
    }

    fun setSoftKeyboardVisible(visible: Boolean) {
        if (showSoftKeyboard == visible) return
        showSoftKeyboard = visible
        if (visible) {
            softKeyboardPanel.needsCanvasRedraw = true
        }
        bottomHintBarPanel.needsCanvasRedraw = true
    }

    fun toggleSoftKeyboard() {
        setSoftKeyboardVisible(!showSoftKeyboard)
    }

    fun setRadialWheelVisible(visible: Boolean) {
        if (showRadialWheel == visible) return
        showRadialWheel = visible
        radialWheelSelectedIndex = -1
        radialWheelPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
    }

    fun updateRadialWheelSelection(rx: Float, ry: Float) {
        val mag = hypot(rx.toDouble(), ry.toDouble()).toFloat()
        val nextIdx = if (mag < 0.30f) {
            -1
        } else {
            val deg = (atan2(rx.toDouble(), -ry.toDouble()) * (180.0 / PI) + 360.0) % 360.0
            (((deg + 22.5) / 45.0).toInt()) % 8
        }
        if (nextIdx != radialWheelSelectedIndex) {
            radialWheelSelectedIndex = nextIdx
            radialWheelPanel.needsCanvasRedraw = true
        }
    }

    fun executeRadialWheelSector(idx: Int, onRecenterView: () -> Unit) {
        when (idx) {
            0 -> focusHome()
            1 -> launchFavoriteSlot(1)
            2 -> {
                overviewMode = false
                focusPanel(appSwitcherPanel)
            }
            3 -> toggleSoftKeyboard()
            4 -> toggleControlCenter()
            5 -> cycleHeadFollowMode()
            6 -> {
                onRecenterView()
                showToast("视角已回正")
            }
            7 -> launchFavoriteSlot(2)
        }
    }

    fun cycleHeadFollowMode() {
        prefs.headFollowMode = prefs.headFollowMode.next()
        radialWheelPanel.needsCanvasRedraw = true
        settingsPanel.needsCanvasRedraw = true
        showToast("视角模式：${prefs.headFollowMode.shortLabel}")
    }

    fun showLiveMeter(kind: String, pct: Int) {
        hudMeterKind = kind
        hudMeterPct = pct.coerceIn(0, 100)
        hudMeterExpireMs = System.currentTimeMillis() + 1700L
        hudMeterPanel.needsCanvasRedraw = true
    }

    fun adjustPanelDistance(delta: Float) {
        prefs.panelDistance = prefs.panelDistance + delta
        updateLayoutTargets()
        settingsPanel.needsCanvasRedraw = true
        showToast(String.format("面板视距：%.1f m", prefs.panelDistance))
    }

    fun adjustPanelScale(delta: Float) {
        prefs.panelScale = prefs.panelScale + delta
        updateLayoutTargets()
        settingsPanel.needsCanvasRedraw = true
        showToast(String.format("面板缩放：%.0f%%", prefs.panelScale * 100f))
    }

    fun setMediaVolumePercent(pct: Int) {
        val clamped = pct.coerceIn(0, 100)
        mediaVolumePct = clamped
        val am = audioManager
        if (am != null) {
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val targetIdx = ((clamped / 100f) * maxVol).roundToInt().coerceIn(0, maxVol)
            runCatching { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0) }
        }
        controlCenterPanel.needsCanvasRedraw = true
        showLiveMeter("volume", clamped)
    }

    fun adjustMediaVolumeByPercent(deltaPct: Int) {
        mediaVolumePct = readSystemMediaVolumePct()
        setMediaVolumePercent(mediaVolumePct + deltaPct)
    }

    fun adjustBrightnessByStep(delta: Int) {
        val stepPct = if (delta >= 0) 5 else -5
        val nextPct = (prefs.vrBrightnessPct + stepPct).coerceIn(5, 100)
        prefs.vrBrightnessPct = nextPct
        brightnessLevel = ((nextPct / 100f) * 255f).roundToInt().coerceIn(12, 255)
        onApplyWindowBrightness(nextPct)
        showLiveMeter("brightness", nextPct)
    }

    private fun readSystemMediaVolumePct(): Int {
        val am = audioManager ?: return mediaVolumePct
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return ((cur * 100f) / max).roundToInt().coerceIn(0, 100)
    }

    private fun readSystemBrightness(): Int = runCatching {
        Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, brightnessLevel)
    }.getOrDefault(brightnessLevel).coerceIn(15, 255)

    fun pinFavoriteApp(slot: Int, app: AppInfo) {
        if (slot == 1) {
            prefs.favoriteApp1Pkg = app.packageName
        } else {
            prefs.favoriteApp2Pkg = app.packageName
        }
        radialWheelPanel.needsCanvasRedraw = true
        appListPanel.needsCanvasRedraw = true
        showToast("已绑定常用 $slot：${app.label}")
    }

    private fun launchFavoriteSlot(slot: Int) {
        val pkg = if (slot == 1) prefs.favoriteApp1Pkg else prefs.favoriteApp2Pkg
        if (pkg.isNullOrBlank()) {
            showToast("常用 $slot 未设置（桌面按 Y 绑定）")
            return
        }
        val app = installedApps.firstOrNull { it.packageName == pkg }
        if (app == null) {
            showToast("未找到常用应用 $slot，请重新绑定")
            return
        }
        launchOrFocusApp(app)
    }

    private fun findFavoriteLabel(slot: Int): String {
        val pkg = if (slot == 1) prefs.favoriteApp1Pkg else prefs.favoriteApp2Pkg
        if (pkg.isNullOrBlank()) return "常用 $slot (未设)"
        return installedApps.firstOrNull { it.packageName == pkg }?.label ?: "常用 $slot"
    }

    fun applyImePolicyToAllDisplays(policy: Int) {
        val displays = thirdPartyPanels.map { it.displayId }.filter { it >= 0 }
        if (displays.isEmpty()) return
        Thread {
            val svc = privilegeManager.service ?: return@Thread
            displays.forEach { did ->
                runCatching { svc.setDisplayImePolicy(did, policy) }
            }
        }.start()
    }

    fun dismissNotification(item: VrNotificationItem) {
        VrNotificationListener.dismiss(item.key)
        controlCenterPanel.needsCanvasRedraw = true
    }

    fun openNotification(item: VrNotificationItem) {
        showControlCenter = false
        controlCenterPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true

        val app = resolveAppInfoForPackage(item.packageName, item.appName)
        if (app == null) {
            showToast("无法打开 ${item.appName}")
            return
        }

        val existing = thirdPartyPanels.firstOrNull { it.appInfo?.packageName == app.packageName }
        if (existing != null && !existing.isSelfExited && existing.displayId >= 0) {
            overviewMode = false
            focusPanel(existing)
            val did = existing.displayId
            Thread {
                val sent = sendPendingIntentOnDisplay(item.contentIntent, did)
                if (!sent) {
                    runCatching {
                        privilegeManager.service?.launchAppOnDisplay(app.packageName, app.activityName, did)
                    }
                }
            }.start()
        } else if (existing != null) {
            existing.pendingNotificationIntent = item.contentIntent
            relaunchSelfExitedPanel(existing)
        } else {
            enforceConcurrencyLimit(reservingOneSlot = true)
            val (w, h) = prefs.resolveAppDisplaySize(app)
            val dpi = prefs.resolveAppDpi(app)
            val fps = prefs.resolveAppRefreshRateHz(app, activeHostRefreshRateHz)
            val panel = VrPanel(
                id = "app_${app.packageName}_${System.currentTimeMillis()}",
                type = PanelType.THIRD_PARTY_APP,
                title = app.label,
                widthPx = w,
                heightPx = h,
                appInfo = app,
                targetDpi = dpi,
                targetRefreshRateHz = fps
            ).apply {
                pendingNotificationIntent = item.contentIntent
            }
            thirdPartyPanels.add(panel)
            pendingGlInitPanels.add(panel)
            overviewMode = false
            focusedPanelId = panel.id
            appListPanel.needsCanvasRedraw = true
            appSwitcherPanel.needsCanvasRedraw = true
            topStatusBarPanel.needsCanvasRedraw = true
            bottomHintBarPanel.needsCanvasRedraw = true
            updateLayoutTargets()
        }

        if (item.autoCancel) {
            VrNotificationListener.dismiss(item.key)
        }
    }

    private fun resolveAppInfoForPackage(packageName: String, fallbackLabel: String): AppInfo? {
        installedApps.firstOrNull { it.packageName == packageName }?.let { return it }
        val pm = context.packageManager
        val launchIntent = pm.getLaunchIntentForPackage(packageName)
        val activityName = launchIntent?.component?.className.orEmpty()
        val label = runCatching {
            pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
        }.getOrDefault(fallbackLabel.ifBlank { packageName })
        val firstChar = label.firstOrNull()?.uppercaseChar() ?: '#'
        return AppInfo(
            label = label,
            packageName = packageName,
            activityName = activityName,
            icon = null,
            initialLetter = if (firstChar in 'A'..'Z') firstChar else '#'
        )
    }

    private fun sendPendingIntentOnDisplay(intent: PendingIntent?, displayId: Int): Boolean {
        if (intent == null || displayId < 0) return false
        return runCatching {
            val opts = ActivityOptions.makeBasic().apply {
                launchDisplayId = displayId
                if (Build.VERSION.SDK_INT >= 34) {
                    setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                    )
                }
            }
            intent.send(context, 0, null, null, null, null, opts.toBundle())
            true
        }.onFailure {
            Log.w(TAG, "PendingIntent launch on display $displayId failed: ${it.message}")
        }.getOrDefault(false)
    }

    fun launchOrFocusApp(app: AppInfo) {
        val existing = thirdPartyPanels.firstOrNull { it.appInfo?.packageName == app.packageName }
        if (existing != null) {
            overviewMode = false
            if (existing.isSelfExited) {
                relaunchSelfExitedPanel(existing)
            } else {
                focusPanel(existing)
            }
            return
        }

        enforceConcurrencyLimit(reservingOneSlot = true)

        val (w, h) = prefs.resolveAppDisplaySize(app)
        val dpi = prefs.resolveAppDpi(app)
        val fps = prefs.resolveAppRefreshRateHz(app, activeHostRefreshRateHz)
        val panel = VrPanel(
            id = "app_${app.packageName}_${System.currentTimeMillis()}",
            type = PanelType.THIRD_PARTY_APP,
            title = app.label,
            widthPx = w,
            heightPx = h,
            appInfo = app,
            targetDpi = dpi,
            targetRefreshRateHz = fps
        )
        thirdPartyPanels.add(panel)
        pendingGlInitPanels.add(panel)
        overviewMode = false
        focusedPanelId = panel.id
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        topStatusBarPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
        updateLayoutTargets()
    }

    private fun relaunchSelfExitedPanel(panel: VrPanel) {
        enforceConcurrencyLimit(reservingOneSlot = true)
        pendingGlReleasePanels.remove(panel)
        panel.isSelfExited = false
        panel.isParked = false
        panel.displayId = -1
        panel.displayRotation = 0
        panel.emptyActivityChecks = 0
        panel.appInfo?.let { app ->
            panel.targetDpi = prefs.resolveAppDpi(app)
            panel.targetRefreshRateHz = prefs.resolveAppRefreshRateHz(app, activeHostRefreshRateHz)
        }
        panel.launchTimeMs = System.currentTimeMillis()
        panel.lastUsedMs = System.currentTimeMillis()
        panel.targetLandscapeFactor = if (panel.widthPx >= panel.heightPx) 1f else 0f
        pendingGlInitPanels.add(panel)
        overviewMode = false
        focusedPanelId = panel.id
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        topStatusBarPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
        updateLayoutTargets()
    }

    private fun resumeAppPanel(panel: VrPanel) {
        if (!panel.isParked) return
        enforceConcurrencyLimit(reservingOneSlot = true)
        panel.isParked = false
        panel.lastUsedMs = System.currentTimeMillis()
        panel.hasNewFrame = true
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        topStatusBarPanel.needsCanvasRedraw = true
    }

    fun enforceConcurrencyLimit(reservingOneSlot: Boolean = false) {
        val maxActive = prefs.maxActiveApps.coerceAtLeast(1)
        val allowed = if (reservingOneSlot) (maxActive - 1).coerceAtLeast(0) else maxActive
        val activeApps = thirdPartyPanels.filter { !it.isParked && !it.isSelfExited }.sortedBy { it.lastUsedMs }
        val toPauseCount = activeApps.size - allowed
        if (toPauseCount > 0) {
            for (i in 0 until toPauseCount) {
                val victim = activeApps[i]
                victim.isParked = true
            }
            appListPanel.needsCanvasRedraw = true
            appSwitcherPanel.needsCanvasRedraw = true
            topStatusBarPanel.needsCanvasRedraw = true
        }
    }

    /**
     * Closes and removes an app card from App Switcher AND Android's system Recents.
     * Completely safe even if the app already self-exited and its VirtualDisplay was already reclaimed!
     */
    fun closeAndKillAppPanel(panel: VrPanel) {
        thirdPartyPanels.remove(panel)
        pendingGlInitPanels.remove(panel)
        val pkg = panel.appInfo?.packageName
        val did = panel.displayId
        if (gamepadHandoverDisplayId == did && did >= 0) {
            exitGamepadHandover(false)
        }
        panel.displayId = -1
        panel.isSelfExited = true
        pendingGlReleasePanels.add(panel)

        Thread {
            val svc = privilegeManager.service ?: return@Thread
            if (did >= 0) {
                runCatching { svc.releaseVirtualDisplay(did, pkg) }
            } else if (!pkg.isNullOrBlank()) {
                // VirtualDisplay was already reclaimed (self-exited app): only remove from Android Recents & kill
                runCatching { svc.removeAppFromRecentsAndKill(pkg) }
            }
        }.start()

        if (focusedPanelId == panel.id) {
            focusPanel(appSwitcherPanel)
        }
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        topStatusBarPanel.needsCanvasRedraw = true
        updateLayoutTargets()
        showToast("已关闭 ${panel.title}")
    }

    fun processGlInitializations() {
        listOf(
            appListPanel, appSwitcherPanel, settingsPanel, controlCenterPanel,
            topStatusBarPanel, bottomHintBarPanel, softKeyboardPanel, radialWheelPanel, toastBannerPanel, hudMeterPanel
        ).forEach {
            it.initGlSurfaceOnRenderThread()
        }

        // Safely release GL surfaces queued for reclamation on the GL thread
        val toRelease = pendingGlReleasePanels.toList()
        for (p in toRelease) {
            pendingGlReleasePanels.remove(p)
            p.releaseGlSurface()
        }

        val pending = pendingGlInitPanels.toList()
        for (panel in pending) {
            pendingGlInitPanels.remove(panel)
            if (panel.isSelfExited) continue
            panel.initGlSurfaceOnRenderThread()
            val surface = panel.surface ?: continue
            val app = panel.appInfo ?: continue
            Thread {
                val svc = privilegeManager.service
                if (svc == null) {
                    showToast("特权服务未连接，无法启动应用")
                    return@Thread
                }
                val displayId = runCatching {
                    svc.createVirtualDisplay(
                        "VR_${app.packageName}",
                        panel.widthPx,
                        panel.heightPx,
                        panel.targetDpi,
                        panel.targetRefreshRateHz.toFloat(),
                        surface
                    )
                }.getOrDefault(-1)

                if (displayId >= 0) {
                    panel.displayId = displayId
                    panel.launchTimeMs = System.currentTimeMillis()
                    panel.emptyActivityChecks = 0
                    runCatching { svc.setDisplayImePolicy(displayId, prefs.imeDisplayPolicy) }
                    val pendingNotif = panel.pendingNotificationIntent
                    panel.pendingNotificationIntent = null
                    var launched = false
                    if (pendingNotif != null) {
                        launched = sendPendingIntentOnDisplay(pendingNotif, displayId)
                    }
                    if (!launched && app.activityName.isNotBlank()) {
                        launched = runCatching {
                            svc.launchAppOnDisplay(app.packageName, app.activityName, displayId)
                        }.getOrDefault(false)
                    }
                    if (!launched) {
                        showToast("启动 ${app.label} 失败")
                    }
                    appSwitcherPanel.needsCanvasRedraw = true
                } else {
                    Log.e(TAG, "createVirtualDisplay failed for ${app.packageName}")
                    showToast("启动应用失败，请检查权限")
                }
            }.start()
        }
    }

    fun pollSystemStatusIfNeeded() {
        val now = System.currentTimeMillis()

        // 1. Fast rotation polling (~350ms)
        if (now - lastRotationPollMs >= 350L) {
            lastRotationPollMs = now
            val svc = privilegeManager.service
            val activeApps = thirdPartyPanels.filter { !it.isSelfExited && !it.isParked && it.displayId >= 0 }
            if (svc != null && activeApps.isNotEmpty()) {
                Thread {
                    for (p in activeApps) {
                        val rot = runCatching { svc.getDisplayRotation(p.displayId) }.getOrDefault(0)
                        if (rot != p.displayRotation) {
                            p.applyDisplayRotation(rot)
                            updateLayoutTargets()
                            appSwitcherPanel.needsCanvasRedraw = true
                        }
                    }
                }.start()
            }
        }

        // 2. Normal status + self-exit detection (~1.2s)
        if (now - lastStatusPollMs < 1200L) return
        lastStatusPollMs = now

        vpnOn = detectVpnActive()
        mediaVolumePct = readSystemMediaVolumePct()
        topStatusBarPanel.needsCanvasRedraw = true
        val svc = privilegeManager.service ?: return
        val candidates = thirdPartyPanels.filter { !it.isSelfExited && it.displayId >= 0 }
        Thread {
            runCatching {
                wifiOn = svc.isWifiEnabled
                btOn = svc.isBluetoothEnabled
            }
            for (p in candidates) {
                if (now - p.launchTimeMs < 4500L) continue
                val did = p.displayId
                if (did < 0 || p.isSelfExited) continue
                val hasActivity = runCatching { svc.hasActiveActivityOnDisplay(did) }.getOrDefault(true)
                if (!hasActivity) {
                    p.emptyActivityChecks++
                    if (p.emptyActivityChecks >= 2 && !p.isSelfExited) {
                        p.isSelfExited = true
                        p.isParked = true
                        p.displayId = -1
                        pendingGlReleasePanels.add(p)
                        runCatching { svc.releaseVirtualDisplay(did, null) }
                        mainHandler.post {
                            if (focusedPanelId == p.id) {
                                focusPanel(appListPanel)
                            }
                            appSwitcherPanel.needsCanvasRedraw = true
                            topStatusBarPanel.needsCanvasRedraw = true
                            appListPanel.needsCanvasRedraw = true
                            updateLayoutTargets()
                            if (gamepadHandoverDisplayId == did) exitGamepadHandover(false)
                            showToast("${p.title} 已退出")
                        }
                    }
                } else {
                    p.emptyActivityChecks = 0
                }
            }
        }.start()
    }

    private fun detectVpnActive(): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }.getOrDefault(false)
    }

    fun redrawDirtyBuiltinPanels() {
        val activeCount = thirdPartyPanels.count { !it.isParked && !it.isSelfExited }
        val pausedCount = thirdPartyPanels.count { it.isParked && !it.isSelfExited }

        if (appListPanel.needsCanvasRedraw) {
            builtinRenderer.renderAppList(
                panel = appListPanel,
                allApps = installedApps,
                isAppsLoading = isAppsLoading,
                activeAppCount = activeCount,
                pausedAppCount = pausedCount,
                privilegeStatus = privilegeManager.status.value,
                hudToast = hudToast,
                supportedRefreshRates = supportedRefreshRates,
                onLaunchApp = { launchOrFocusApp(it) },
                onPinFavorite = { slot, app -> pinFavoriteApp(slot, app) },
                onAlphabetChanged = { triggerAppListZoom() }
            )
        }
        if (appSwitcherPanel.needsCanvasRedraw) {
            builtinRenderer.renderAppSwitcher(
                panel = appSwitcherPanel,
                runningApps = thirdPartyPanels.toList(),
                onFocusOrRestore = {
                    overviewMode = false
                    focusPanel(it)
                }
            )
        }
        if (settingsPanel.needsCanvasRedraw) {
            builtinRenderer.renderSettings(
                panel = settingsPanel,
                supportedRefreshRates = supportedRefreshRates,
                activeHostRefreshRateHz = activeHostRefreshRateHz,
                showCalibrationGrid = showCalibrationGrid,
                onToggleCalibrationGrid = {
                    showCalibrationGrid = !showCalibrationGrid
                    settingsPanel.needsCanvasRedraw = true
                },
                onSaveOpticsPreset = {
                    prefs.saveCustomOpticsPreset()
                    settingsPanel.needsCanvasRedraw = true
                    showToast("已保存盒子预设")
                },
                onLoadOpticsPreset = {
                    if (prefs.loadCustomOpticsPreset()) {
                        settingsPanel.needsCanvasRedraw = true
                        showToast("已加载盒子预设")
                    } else {
                        showToast("尚未保存盒子预设")
                    }
                },
                onRefreshRateChanged = {
                    onRefreshRateChanged()
                    settingsPanel.needsCanvasRedraw = true
                    topStatusBarPanel.needsCanvasRedraw = true
                },
                onSettingsChanged = {
                    enforceConcurrencyLimit(reservingOneSlot = false)
                    updateLayoutTargets()
                    markAllBuiltinDirty()
                },
                onImePolicyChanged = { policy ->
                    applyImePolicyToAllDisplays(policy)
                },
                onScanCardboardQr = onScanCardboardQr
            )
        }
        if (showControlCenter && controlCenterPanel.needsCanvasRedraw) {
            builtinRenderer.renderControlCenter(
                panel = controlCenterPanel,
                notifications = VrNotificationListener.notifications.value,
                wifiOn = wifiOn,
                btOn = btOn,
                vpnOn = vpnOn,
                volumePct = mediaVolumePct,
                onToggleWifi = {
                    wifiOn = !wifiOn
                    Thread { runCatching { privilegeManager.service?.setWifiEnabled(wifiOn) } }.start()
                    controlCenterPanel.needsCanvasRedraw = true
                    topStatusBarPanel.needsCanvasRedraw = true
                },
                onToggleBluetooth = {
                    btOn = !btOn
                    Thread { runCatching { privilegeManager.service?.setBluetoothEnabled(btOn) } }.start()
                    controlCenterPanel.needsCanvasRedraw = true
                    topStatusBarPanel.needsCanvasRedraw = true
                },
                onVolumeStep = { delta -> adjustMediaVolumeByPercent(delta) },
                onToggleKeyboard = { toggleSoftKeyboard() },
                onExitVr = onExitVr,
                onOpenNotification = { item -> openNotification(item) },
                onDismissNotification = { key ->
                    VrNotificationListener.dismiss(key)
                    controlCenterPanel.needsCanvasRedraw = true
                },
                onClearAllNotifications = {
                    VrNotificationListener.clearAll()
                    controlCenterPanel.needsCanvasRedraw = true
                }
            )
        }
        if (topStatusBarPanel.needsCanvasRedraw) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            val battery = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.coerceIn(0, 100) ?: 100
            builtinRenderer.renderTopStatusBar(
                panel = topStatusBarPanel,
                timeStr = timeFmt.format(Date()),
                batteryPct = battery,
                wifiOn = wifiOn,
                btOn = btOn,
                vpnOn = vpnOn,
                gamepadGrabbed = gamepadGrabbed,
                gamepadHandover = gamepadHandoverActive,
                activeApps = activeCount,
                maxApps = prefs.maxActiveApps,
                showFps = prefs.showFpsInTopBar,
                vrFps = currentVrFps,
                focusedAppFps = focusedAppFps
            )
        }
        val chips = buildContextHintChips()
        val sig = chips.joinToString("|") { "${it.badge}:${it.label}" }
        if (bottomHintBarPanel.needsCanvasRedraw || sig != lastHintSignature) {
            lastHintSignature = sig
            builtinRenderer.renderBottomHintBar(bottomHintBarPanel, chips)
        }
        if (showSoftKeyboard && softKeyboardPanel.needsCanvasRedraw) {
            builtinRenderer.renderSoftKeyboard(
                panel = softKeyboardPanel,
                onKeyPress = { keyCode, shift ->
                    val target = getFocusedPanel()
                    if (target.type == PanelType.THIRD_PARTY_APP && target.displayId >= 0) {
                        val meta = if (shift) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
                        Thread {
                            runCatching {
                                privilegeManager.service?.injectKeyEventWithMeta(
                                    target.displayId, keyCode, KeyEvent.ACTION_DOWN, meta
                                )
                                privilegeManager.service?.injectKeyEventWithMeta(
                                    target.displayId, keyCode, KeyEvent.ACTION_UP, meta
                                )
                            }
                        }.start()
                    }
                },
                onDismissKeyboard = { setSoftKeyboardVisible(false) }
            )
        }
        if (toastBannerPanel.needsCanvasRedraw) {
            val item = activeToastItem
            builtinRenderer.renderToastBanner(
                panel = toastBannerPanel,
                appLabel = item?.appLabel,
                text = item?.text.orEmpty(),
                isCustomFallback = item?.isCustomFallback == true,
                alpha = toastBannerAlpha
            )
        }
        if (hudMeterPanel.needsCanvasRedraw) {
            builtinRenderer.renderHudMeter(
                panel = hudMeterPanel,
                kind = hudMeterKind,
                pct = hudMeterPct,
                alpha = hudMeterAlpha
            )
        }
        if (showRadialWheel && radialWheelPanel.needsCanvasRedraw) {
            builtinRenderer.renderRadialWheel(
                panel = radialWheelPanel,
                selectedIndex = radialWheelSelectedIndex,
                fav1Label = findFavoriteLabel(1),
                fav2Label = findFavoriteLabel(2),
                followModeShortLabel = prefs.headFollowMode.shortLabel
            )
        }
    }

    private fun buildContextHintChips(): List<BuiltinPanelRenderer.HintChip> {
        val confirm = if (prefs.xboxABackBConfirm) "B" else "A"
        val back = if (prefs.xboxABackBConfirm) "A" else "B"
        if (gamepadHandoverActive) {
            return listOf(
                BuiltinPanelRenderer.HintChip("Home 键", "恢复手柄控制"),
                BuiltinPanelRenderer.HintChip("长按 Start", "恢复手柄控制")
            )
        }
        if (showRadialWheel) {
            return listOf(
                BuiltinPanelRenderer.HintChip("RS", "选扇区松LT执行"),
                BuiltinPanelRenderer.HintChip("D-PAD", "视距/缩放"),
                BuiltinPanelRenderer.HintChip("X/B", "音量-/+"),
                BuiltinPanelRenderer.HintChip("Y/A", "亮度+/-")
            )
        }
        if (showSoftKeyboard) {
            return listOf(
                BuiltinPanelRenderer.HintChip("D-PAD", "选键"),
                BuiltinPanelRenderer.HintChip(confirm, "输入"),
                BuiltinPanelRenderer.HintChip("X", "退格"),
                BuiltinPanelRenderer.HintChip(back, "收起"),
                BuiltinPanelRenderer.HintChip("LS", "收起键盘")
            )
        }
        if (overviewMode) {
            return listOf(
                BuiltinPanelRenderer.HintChip("LB/RB", "选择面板"),
                BuiltinPanelRenderer.HintChip(confirm, "进入"),
                BuiltinPanelRenderer.HintChip(back, "退出概览"),
                BuiltinPanelRenderer.HintChip("LT", "快捷轮盘")
            )
        }
        return when (getActiveNavPanel().type) {
            PanelType.APP_LIST -> if (builtinRenderer.alphabetPickerOpen) {
                listOf(
                    BuiltinPanelRenderer.HintChip("D-PAD", "选首字母"),
                    BuiltinPanelRenderer.HintChip(confirm, "应用筛选"),
                    BuiltinPanelRenderer.HintChip(back, "关闭字母表")
                )
            } else {
                listOf(
                    BuiltinPanelRenderer.HintChip(confirm, "启动"),
                    BuiltinPanelRenderer.HintChip(back, "字母筛选"),
                    BuiltinPanelRenderer.HintChip("X", "翻转设置"),
                    BuiltinPanelRenderer.HintChip("Y", "应用配置"),
                    BuiltinPanelRenderer.HintChip("LB/RB", "切面板"),
                    BuiltinPanelRenderer.HintChip("LT", "轮盘")
                )
            }
            PanelType.SETTINGS -> if (builtinRenderer.settingsOpticsSubmenuOpen) {
                listOf(
                    BuiltinPanelRenderer.HintChip("D-PAD", "选择"),
                    BuiltinPanelRenderer.HintChip(confirm, "微调/执行"),
                    BuiltinPanelRenderer.HintChip(back, "返回主设置"),
                    BuiltinPanelRenderer.HintChip("X", "翻回桌面"),
                    BuiltinPanelRenderer.HintChip("LT", "轮盘")
                )
            } else {
                listOf(
                    BuiltinPanelRenderer.HintChip("D-PAD", "选择"),
                    BuiltinPanelRenderer.HintChip(confirm, "修改/进入"),
                    BuiltinPanelRenderer.HintChip("X", "翻回桌面"),
                    BuiltinPanelRenderer.HintChip(back, "翻回桌面"),
                    BuiltinPanelRenderer.HintChip("LT", "轮盘")
                )
            }
            PanelType.APP_SWITCHER -> listOf(
                BuiltinPanelRenderer.HintChip("D-PAD", "选卡片"),
                BuiltinPanelRenderer.HintChip(confirm, "切换/重开"),
                BuiltinPanelRenderer.HintChip("长按X", "关闭应用"),
                BuiltinPanelRenderer.HintChip("LB/RB", "切面板"),
                BuiltinPanelRenderer.HintChip("LT", "轮盘")
            )
            PanelType.THIRD_PARTY_APP -> listOf(
                BuiltinPanelRenderer.HintChip(confirm, "确认"),
                BuiltinPanelRenderer.HintChip(back, "返回"),
                BuiltinPanelRenderer.HintChip("Y", "移交手柄"),
                BuiltinPanelRenderer.HintChip("LS", "键盘"),
                BuiltinPanelRenderer.HintChip("LB/RB", "切面板"),
                BuiltinPanelRenderer.HintChip("LT", "轮盘")
            )
            PanelType.CONTROL_CENTER -> listOf(
                BuiltinPanelRenderer.HintChip("D-PAD", "选通知/滑音量"),
                BuiltinPanelRenderer.HintChip(confirm, "打开通知/切换"),
                BuiltinPanelRenderer.HintChip("X", "删除通知"),
                BuiltinPanelRenderer.HintChip(back, "隐藏")
            )
            else -> listOf(
                BuiltinPanelRenderer.HintChip("LB/RB", "切面板"),
                BuiltinPanelRenderer.HintChip("LT", "快捷轮盘"),
                BuiltinPanelRenderer.HintChip("RS", "回正")
            )
        }
    }

    fun updateLayoutTargets() {
        val visible = getVisiblePanels()
        val focusedIdx = visible.indexOfFirst { it.id == focusedPanelId }.coerceAtLeast(0)
        if (overviewMode) {
            val cols = 3
            val spacingX = 28f
            val spacingY = 20f
            visible.forEachIndexed { idx, panel ->
                val row = idx / cols
                val col = idx % cols
                val colCenter = (minOf(cols, visible.size - row * cols) - 1) / 2f
                panel.targetAngleDeg = (col - colCenter) * spacingX
                panel.targetElevDeg = (0.5f - row) * spacingY
                panel.targetScale = if (idx == focusedIdx) 0.72f else 0.58f
            }
        } else {
            val baseDist = prefs.panelDistance.coerceAtLeast(1.2f)
            val baseScale = prefs.panelScale.coerceIn(0.6f, 1.8f)

            fun halfAngleDeg(panel: VrPanel, isFocused: Boolean): Float {
                val w = VrSceneRenderer.PORTRAIT_W +
                    (VrSceneRenderer.LANDSCAPE_W - VrSceneRenderer.PORTRAIT_W) * panel.targetLandscapeFactor
                val scale = baseScale * (if (isFocused) 1.0f else 0.85f)
                val dist = if (isFocused) baseDist * 0.92f else baseDist * 1.08f
                val halfW = (w * scale) * 0.5f
                return (kotlin.math.atan2(halfW.toDouble(), dist.toDouble()) * (180.0 / PI)).toFloat()
            }

            val angles = FloatArray(visible.size)
            angles[focusedIdx] = 0f
            for (i in (focusedIdx + 1) until visible.size) {
                val prevHalf = halfAngleDeg(visible[i - 1], (i - 1) == focusedIdx)
                val curHalf = halfAngleDeg(visible[i], false)
                val step = (prevHalf + curHalf + 6.5f).coerceIn(38f, 78f)
                angles[i] = angles[i - 1] + step
            }
            for (i in (focusedIdx - 1) downTo 0) {
                val nextHalf = halfAngleDeg(visible[i + 1], (i + 1) == focusedIdx)
                val curHalf = halfAngleDeg(visible[i], false)
                val step = (nextHalf + curHalf + 6.5f).coerceIn(38f, 78f)
                angles[i] = angles[i + 1] - step
            }

            visible.forEachIndexed { idx, panel ->
                panel.targetAngleDeg = angles[idx]
                panel.targetElevDeg = 0f
                panel.targetScale = if (idx == focusedIdx) 1.0f else 0.85f
            }
        }
    }

    fun stepAnimations(dtSec: Float) {
        val alpha = (dtSec * 10f).coerceIn(0.05f, 1.0f)
        val rotAlpha = (dtSec * 8.5f).coerceIn(0.04f, 1.0f)
        for (panel in getVisiblePanels()) {
            panel.currentAngleDeg += (panel.targetAngleDeg - panel.currentAngleDeg) * alpha
            panel.currentElevDeg += (panel.targetElevDeg - panel.currentElevDeg) * alpha
            panel.currentScale += (panel.targetScale - panel.currentScale) * alpha
            panel.currentRollDeg += (panel.targetRollDeg - panel.currentRollDeg) * rotAlpha
            if (kotlin.math.abs(panel.currentRollDeg - panel.targetRollDeg) < 0.15f) {
                panel.currentRollDeg = panel.targetRollDeg
            }
            panel.currentFlipDeg += (panel.targetFlipDeg - panel.currentFlipDeg) * rotAlpha
            if (kotlin.math.abs(panel.currentFlipDeg - panel.targetFlipDeg) < 0.15f) {
                panel.currentFlipDeg = panel.targetFlipDeg
            }
            panel.currentLandscapeFactor += (panel.targetLandscapeFactor - panel.currentLandscapeFactor) * rotAlpha
        }
        stepToastBannerAnimation(dtSec)
        stepHudMeterAnimation(dtSec)
    }

    private fun stepToastBannerAnimation(dtSec: Float) {
        val now = System.currentTimeMillis()
        var current = activeToastItem
        if (current != null && now >= activeToastExpireMs) {
            synchronized(toastLock) {
                if (toastQueue.isNotEmpty()) {
                    val next = toastQueue.removeFirst()
                    activeToastItem = next
                    activeToastExpireMs = now + next.durationMs
                    current = next
                    toastBannerPanel.needsCanvasRedraw = true
                } else {
                    // Wait until faded out to clear activeToastItem
                }
            }
        } else if (current == null) {
            synchronized(toastLock) {
                if (toastQueue.isNotEmpty()) {
                    val next = toastQueue.removeFirst()
                    activeToastItem = next
                    activeToastExpireMs = now + next.durationMs
                    current = next
                    toastBannerPanel.needsCanvasRedraw = true
                }
            }
        }

        val shouldShow = current != null && now < activeToastExpireMs
        val targetAlpha = if (shouldShow) 1f else 0f
        val prevAlpha = toastBannerAlpha
        val speed = if (shouldShow) 12f else 7.5f
        toastBannerAlpha += (targetAlpha - toastBannerAlpha) * (dtSec * speed).coerceIn(0.05f, 1f)
        if (kotlin.math.abs(toastBannerAlpha - targetAlpha) < 0.015f) {
            toastBannerAlpha = targetAlpha
        }
        if (toastBannerAlpha == 0f && !shouldShow && activeToastItem != null) {
            activeToastItem = null
            toastBannerPanel.needsCanvasRedraw = true
        } else if (kotlin.math.abs(toastBannerAlpha - prevAlpha) > 0.008f) {
            toastBannerPanel.needsCanvasRedraw = true
        }
    }

    private fun stepHudMeterAnimation(dtSec: Float) {
        val now = System.currentTimeMillis()
        val shouldShow = now < hudMeterExpireMs
        val target = if (shouldShow) 1f else 0f
        val prev = hudMeterAlpha
        val speed = if (shouldShow) 16f else 7.5f
        hudMeterAlpha += (target - hudMeterAlpha) * (dtSec * speed).coerceIn(0.06f, 1f)
        if (kotlin.math.abs(hudMeterAlpha - target) < 0.015f) {
            hudMeterAlpha = target
        }
        if (kotlin.math.abs(hudMeterAlpha - prev) > 0.008f) {
            hudMeterPanel.needsCanvasRedraw = true
        }
    }

    fun markAllBuiltinDirty() {
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        settingsPanel.needsCanvasRedraw = true
        controlCenterPanel.needsCanvasRedraw = true
        topStatusBarPanel.needsCanvasRedraw = true
        bottomHintBarPanel.needsCanvasRedraw = true
        softKeyboardPanel.needsCanvasRedraw = true
        radialWheelPanel.needsCanvasRedraw = true
        toastBannerPanel.needsCanvasRedraw = true
        hudMeterPanel.needsCanvasRedraw = true
    }

    fun showToast(message: String) {
        hudToast = message
        appListPanel.needsCanvasRedraw = true
        enqueueToastInternal(
            appLabel = null,
            text = message,
            durationMs = 2600L,
            isCustomFallback = false
        )
        mainHandler.postDelayed({
            if (hudToast == message) {
                hudToast = null
                appListPanel.needsCanvasRedraw = true
            }
        }, 3500L)
    }

    fun enqueueExternalToast(
        packageName: String,
        text: String,
        duration: Int,
        isCustomFallback: Boolean
    ) {
        val label = resolveAppLabel(packageName)
        val displayText = if (text.isNotBlank()) {
            text
        } else if (isCustomFallback) {
            "有一条自定义样式提示"
        } else {
            return
        }
        val durationMs = if (duration == 1) 3800L else 2400L
        enqueueToastInternal(
            appLabel = label,
            text = displayText,
            durationMs = durationMs,
            isCustomFallback = isCustomFallback
        )
    }

    private fun enqueueToastInternal(
        appLabel: String?,
        text: String,
        durationMs: Long,
        isCustomFallback: Boolean
    ) {
        val now = System.currentTimeMillis()
        val key = "${appLabel.orEmpty()}|$text"
        synchronized(toastLock) {
            if (key == lastQueuedToastKey && now - lastQueuedToastMs < 1500L) {
                // Extend current display slightly instead of spamming duplicates
                if (activeToastItem?.text == text && activeToastItem?.appLabel == appLabel) {
                    activeToastExpireMs = (now + durationMs).coerceAtLeast(activeToastExpireMs)
                }
                return
            }
            lastQueuedToastKey = key
            lastQueuedToastMs = now

            val item = VrToastItem(appLabel, text, durationMs, isCustomFallback)
            if (activeToastItem == null || now >= activeToastExpireMs) {
                activeToastItem = item
                activeToastExpireMs = now + durationMs
                toastBannerPanel.needsCanvasRedraw = true
            } else {
                if (toastQueue.size >= 6) toastQueue.removeFirst()
                toastQueue.addLast(item)
            }
        }
    }

    private fun resolveAppLabel(packageName: String): String {
        if (packageName.isBlank()) return "应用提示"
        installedApps.firstOrNull { it.packageName == packageName }?.let { return it.label }
        return runCatching {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(ai).toString()
        }.getOrElse { packageName.substringAfterLast('.') }
    }

    fun releaseAllOnExit() {
        runCatching { privilegeManager.service?.stopGamepadGrab() }
        privilegeManager.disconnect(releaseDisplaysKeepApps = true)
        listOf(
            appListPanel, appSwitcherPanel, settingsPanel, controlCenterPanel,
            topStatusBarPanel, bottomHintBarPanel, softKeyboardPanel, radialWheelPanel, toastBannerPanel, hudMeterPanel
        ).forEach {
            it.releaseGlSurface()
        }
        thirdPartyPanels.forEach { it.releaseGlSurface() }
        thirdPartyPanels.clear()
        pendingGlReleasePanels.clear()
    }

    companion object {
        private const val TAG = "PanelManager"
    }
}

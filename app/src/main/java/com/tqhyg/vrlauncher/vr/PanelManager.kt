package com.tqhyg.vrlauncher.vr

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import com.tqhyg.vrlauncher.data.AppInfo
import com.tqhyg.vrlauncher.data.AppRepository
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.notification.VrNotificationListener
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Coordinates all VR panels, 3D card flip (App Launcher <-> Settings),
 * LT Radial Wheel, persistent flying HUD bars, Soft Keyboard, auto-rotation polling,
 * and safe VirtualDisplay lifecycle.
 */
class PanelManager(
    private val context: Context,
    private val prefs: VrPreferences,
    val theme: VrTheme,
    private val privilegeManager: PrivilegeManager,
    private val onScanCardboardQr: () -> Unit,
    private val onExitVr: () -> Unit
) {
    val builtinRenderer = BuiltinPanelRenderer(prefs, theme)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    val appListPanel = VrPanel("builtin_app_list", PanelType.APP_LIST, "应用桌面", 1280, 720)
    val appSwitcherPanel = VrPanel("builtin_switcher", PanelType.APP_SWITCHER, "已打开应用", 1280, 720)
    val settingsPanel = VrPanel("builtin_settings", PanelType.SETTINGS, "设置", 1280, 720)
    val controlCenterPanel = VrPanel("builtin_control_center", PanelType.CONTROL_CENTER, "控制中心", 1280, 720)

    // Persistent floating HUD bars, Soft Keyboard & LT Radial Wheel
    val topStatusBarPanel = VrPanel("hud_top_status", PanelType.TOP_STATUS_BAR, "状态栏", 1280, 104)
    val bottomHintBarPanel = VrPanel("hud_bottom_hint", PanelType.BOTTOM_HINT_BAR, "操作提示", 1280, 92)
    val softKeyboardPanel = VrPanel("hud_soft_keyboard", PanelType.SOFT_KEYBOARD, "软键盘", 1280, 500)
    val radialWheelPanel = VrPanel("hud_radial_wheel", PanelType.RADIAL_WHEEL, "快捷轮盘", 900, 900)

    /** All 3rd-party app panels (both active and paused/grayed-out stay in the tile arc!). */
    val thirdPartyPanels = CopyOnWriteArrayList<VrPanel>()

    /** Pending panels waiting for GL thread to create their SurfaceTexture & VirtualDisplay. */
    val pendingGlInitPanels = CopyOnWriteArrayList<VrPanel>()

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

    @Volatile
    var gamepadGrabbed: Boolean = false

    @Volatile
    var wifiOn: Boolean = true

    @Volatile
    var btOn: Boolean = true

    @Volatile
    var vpnOn: Boolean = false

    private var lastStatusPollMs: Long = 0L
    private var lastRotationPollMs: Long = 0L
    private var lastHintSignature: String = ""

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
     * Settings panel is hidden from the always-visible arc and lives on the back of App Launcher
     * (3D-flipped via X on App Launcher or LT+Y).
     */
    fun getVisiblePanels(): List<VrPanel> {
        val list = mutableListOf<VrPanel>()
        list.add(appListPanel)
        list.add(appSwitcherPanel)
        list.addAll(thirdPartyPanels)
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

    /** Returns settingsPanel when App Launcher is focused and flipped 180° to its back side. */
    fun getActiveNavPanel(): VrPanel {
        val focused = getFocusedPanel()
        return if (focused.id == appListPanel.id && isAppListFlippedToSettings) {
            settingsPanel
        } else {
            focused
        }
    }

    fun toggleAppListSettingsFlip() {
        isAppListFlippedToSettings = !isAppListFlippedToSettings
        appListPanel.targetFlipDeg = if (isAppListFlippedToSettings) 180f else 0f
        builtinRenderer.appMenuTarget = null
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
            // 0 = Up (0°), clockwise every 45°; ry is negative when pushing stick UP
            val deg = (atan2(rx.toDouble(), -ry.toDouble()) * (180.0 / PI) + 360.0) % 360.0
            (((deg + 22.5) / 45.0).toInt()) % 8
        }
        if (nextIdx != radialWheelSelectedIndex) {
            radialWheelSelectedIndex = nextIdx
            radialWheelPanel.needsCanvasRedraw = true
        }
    }

    fun executeRadialWheelSector(idx: Int) {
        when (idx) {
            0 -> focusHome()
            1 -> launchFavoriteSlot(1)
            2 -> adjustPanelDistance(0.25f)
            3 -> toggleSoftKeyboard()
            4 -> toggleControlCenter()
            5 -> toggleOverview()
            6 -> adjustPanelDistance(-0.25f)
            7 -> launchFavoriteSlot(2)
        }
    }

    fun adjustPanelDistance(delta: Float) {
        prefs.panelDistance = prefs.panelDistance + delta
        settingsPanel.needsCanvasRedraw = true
        showToast(String.format("面板视距：%.1f m", prefs.panelDistance))
    }

    fun adjustPanelScale(delta: Float) {
        prefs.panelScale = prefs.panelScale + delta
        settingsPanel.needsCanvasRedraw = true
        showToast(String.format("面板缩放：%.0f%%", prefs.panelScale * 100f))
    }

    fun pinFavoriteApp(slot: Int, app: AppInfo) {
        if (slot == 1) {
            prefs.favoriteApp1Pkg = app.packageName
        } else {
            prefs.favoriteApp2Pkg = app.packageName
        }
        radialWheelPanel.needsCanvasRedraw = true
        appListPanel.needsCanvasRedraw = true
        showToast("已将 ${app.label} 设为轮盘常用应用 $slot")
    }

    private fun launchFavoriteSlot(slot: Int) {
        val pkg = if (slot == 1) prefs.favoriteApp1Pkg else prefs.favoriteApp2Pkg
        if (pkg.isNullOrBlank()) {
            showToast("常用应用 $slot 未设置：在桌面选中应用按 Y 键即可绑定")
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

    fun launchOrFocusApp(app: AppInfo) {
        val existing = thirdPartyPanels.firstOrNull { it.appInfo?.packageName == app.packageName }
        if (existing != null) {
            overviewMode = false
            focusPanel(existing)
            showToast("已切换至 ${app.label}")
            return
        }

        enforceConcurrencyLimit(reservingOneSlot = true)

        val (w, h) = prefs.resolveAppDisplaySize(app)
        val panel = VrPanel(
            id = "app_${app.packageName}_${System.currentTimeMillis()}",
            type = PanelType.THIRD_PARTY_APP,
            title = app.label,
            widthPx = w,
            heightPx = h,
            appInfo = app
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
        showToast("正在虚拟屏(${w}x${h})启动 ${app.label}...")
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
        showToast("已恢复渲染 ${panel.title}")
    }

    fun enforceConcurrencyLimit(reservingOneSlot: Boolean = false) {
        val maxActive = prefs.maxActiveApps.coerceAtLeast(1)
        val allowed = if (reservingOneSlot) (maxActive - 1).coerceAtLeast(0) else maxActive
        val activeApps = thirdPartyPanels.filter { !it.isParked }.sortedBy { it.lastUsedMs }
        val toPauseCount = activeApps.size - allowed
        if (toPauseCount > 0) {
            for (i in 0 until toPauseCount) {
                val victim = activeApps[i]
                victim.isParked = true
                showToast("超上限：${victim.title} 已置灰暂停（LB/RB切回即恢复）")
            }
            appListPanel.needsCanvasRedraw = true
            appSwitcherPanel.needsCanvasRedraw = true
            topStatusBarPanel.needsCanvasRedraw = true
        }
    }

    fun closeAndKillAppPanel(panel: VrPanel) {
        thirdPartyPanels.remove(panel)
        val pkg = panel.appInfo?.packageName
        val did = panel.displayId
        if (did >= 0) {
            Thread {
                runCatching { privilegeManager.service?.releaseVirtualDisplay(did, pkg) }
            }.start()
        }
        panel.releaseGlSurface()
        if (focusedPanelId == panel.id) {
            focusPanel(appSwitcherPanel)
        }
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        topStatusBarPanel.needsCanvasRedraw = true
        updateLayoutTargets()
        showToast("已关闭并回收 ${panel.title}")
    }

    fun processGlInitializations() {
        listOf(
            appListPanel, appSwitcherPanel, settingsPanel, controlCenterPanel,
            topStatusBarPanel, bottomHintBarPanel, softKeyboardPanel, radialWheelPanel
        ).forEach {
            it.initGlSurfaceOnRenderThread()
        }

        val pending = pendingGlInitPanels.toList()
        for (panel in pending) {
            pendingGlInitPanels.remove(panel)
            panel.initGlSurfaceOnRenderThread()
            val surface = panel.surface ?: continue
            val app = panel.appInfo ?: continue
            Thread {
                val svc = privilegeManager.service
                if (svc == null) {
                    showToast("特权服务未连接，无法创建虚拟屏")
                    return@Thread
                }
                val displayId = runCatching {
                    svc.createVirtualDisplay(
                        "VR_${app.packageName}",
                        panel.widthPx,
                        panel.heightPx,
                        prefs.virtualDisplayDpi,
                        surface
                    )
                }.getOrDefault(-1)

                if (displayId >= 0) {
                    panel.displayId = displayId
                    // Prevent system IME from popping up on Display 0 over the VR screen!
                    runCatching { svc.setDisplayImePolicy(displayId, prefs.imeDisplayPolicy) }
                    val launched = runCatching {
                        svc.launchAppOnDisplay(app.packageName, app.activityName, displayId)
                    }.getOrDefault(false)
                    if (!launched) {
                        showToast("启动 ${app.label} 失败")
                    } else {
                        showToast("${app.label} 已运行在虚拟屏 #$displayId")
                    }
                    appSwitcherPanel.needsCanvasRedraw = true
                } else {
                    Log.e(TAG, "createVirtualDisplay failed for ${app.packageName}")
                    showToast("创建虚拟屏失败，请检查 Root/Shizuku 权限")
                }
            }.start()
        }
    }

    /**
     * Polls:
     * 1) Fast (~350ms): VirtualDisplay rotation for active 3rd-party apps (auto-rotation + animation)
     * 2) Normal (~1200ms): Wi-Fi, Bluetooth, VPN, Clock
     */
    fun pollSystemStatusIfNeeded() {
        val now = System.currentTimeMillis()

        // 1. Fast rotation polling for active 3rd-party apps
        if (now - lastRotationPollMs >= 350L) {
            lastRotationPollMs = now
            val svc = privilegeManager.service
            val activeApps = thirdPartyPanels.filter { !it.isParked && it.displayId >= 0 }
            if (svc != null && activeApps.isNotEmpty()) {
                Thread {
                    for (p in activeApps) {
                        val rot = runCatching { svc.getDisplayRotation(p.displayId) }.getOrDefault(0)
                        if (rot != p.displayRotation) {
                            p.applyDisplayRotation(rot)
                            appSwitcherPanel.needsCanvasRedraw = true
                        }
                    }
                }.start()
            }
        }

        // 2. Status bar polling (1.2s)
        if (now - lastStatusPollMs < 1200L) return
        lastStatusPollMs = now

        vpnOn = detectVpnActive()
        topStatusBarPanel.needsCanvasRedraw = true
        val svc = privilegeManager.service ?: return
        Thread {
            runCatching {
                wifiOn = svc.isWifiEnabled
                btOn = svc.isBluetoothEnabled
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
        val activeCount = thirdPartyPanels.count { !it.isParked }
        val pausedCount = thirdPartyPanels.count { it.isParked }

        if (appListPanel.needsCanvasRedraw) {
            builtinRenderer.renderAppList(
                panel = appListPanel,
                allApps = installedApps,
                isAppsLoading = isAppsLoading,
                activeAppCount = activeCount,
                pausedAppCount = pausedCount,
                privilegeStatus = privilegeManager.status.value,
                hudToast = hudToast,
                onLaunchApp = { launchOrFocusApp(it) },
                onPinFavorite = { slot, app -> pinFavoriteApp(slot, app) }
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
                onVolumeDown = {
                    Thread { runCatching { privilegeManager.service?.adjustMediaVolume(-2) } }.start()
                },
                onVolumeUp = {
                    Thread { runCatching { privilegeManager.service?.adjustMediaVolume(2) } }.start()
                },
                onToggleKeyboard = { toggleSoftKeyboard() },
                onExitVr = onExitVr,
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
                activeApps = activeCount,
                maxApps = prefs.maxActiveApps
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
        if (showRadialWheel && radialWheelPanel.needsCanvasRedraw) {
            builtinRenderer.renderRadialWheel(
                panel = radialWheelPanel,
                selectedIndex = radialWheelSelectedIndex,
                fav1Label = findFavoriteLabel(1),
                fav2Label = findFavoriteLabel(2)
            )
        }
    }

    private fun buildContextHintChips(): List<BuiltinPanelRenderer.HintChip> {
        val confirm = if (prefs.xboxABackBConfirm) "B" else "A"
        val back = if (prefs.xboxABackBConfirm) "A" else "B"
        if (showRadialWheel) {
            return listOf(
                BuiltinPanelRenderer.HintChip("RS", "选择扇区松开执行"),
                BuiltinPanelRenderer.HintChip("D-PAD", "缩放/视距"),
                BuiltinPanelRenderer.HintChip("A", "回正"),
                BuiltinPanelRenderer.HintChip("B", "软键盘"),
                BuiltinPanelRenderer.HintChip("X", "控制中心"),
                BuiltinPanelRenderer.HintChip("Y", "设置")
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
            PanelType.APP_LIST -> listOf(
                BuiltinPanelRenderer.HintChip(confirm, "启动"),
                BuiltinPanelRenderer.HintChip("X", "翻转设置"),
                BuiltinPanelRenderer.HintChip("Y", "应用配置"),
                BuiltinPanelRenderer.HintChip("LB/RB", "切面板"),
                BuiltinPanelRenderer.HintChip("LT", "轮盘"),
                BuiltinPanelRenderer.HintChip("RS", "回正")
            )
            PanelType.SETTINGS -> listOf(
                BuiltinPanelRenderer.HintChip("D-PAD", "选择"),
                BuiltinPanelRenderer.HintChip(confirm, "修改"),
                BuiltinPanelRenderer.HintChip("X", "翻回桌面"),
                BuiltinPanelRenderer.HintChip(back, "翻回桌面"),
                BuiltinPanelRenderer.HintChip("LT", "轮盘")
            )
            PanelType.APP_SWITCHER -> listOf(
                BuiltinPanelRenderer.HintChip("D-PAD", "选卡片"),
                BuiltinPanelRenderer.HintChip(confirm, "切换/恢复"),
                BuiltinPanelRenderer.HintChip("长按X", "关闭回收"),
                BuiltinPanelRenderer.HintChip("LB/RB", "切面板"),
                BuiltinPanelRenderer.HintChip("LT", "轮盘")
            )
            PanelType.THIRD_PARTY_APP -> listOf(
                BuiltinPanelRenderer.HintChip("LS+RT", "点击"),
                BuiltinPanelRenderer.HintChip("RS", "滚动/回正"),
                BuiltinPanelRenderer.HintChip(back, "返回"),
                BuiltinPanelRenderer.HintChip("Y", "软键盘"),
                BuiltinPanelRenderer.HintChip("LB/RB", "切面板"),
                BuiltinPanelRenderer.HintChip("LT", "轮盘")
            )
            PanelType.CONTROL_CENTER -> listOf(
                BuiltinPanelRenderer.HintChip(confirm, "切换/清通知"),
                BuiltinPanelRenderer.HintChip(back, "隐藏"),
                BuiltinPanelRenderer.HintChip("LT", "轮盘")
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
            val arcStepDeg = 42f
            visible.forEachIndexed { idx, panel ->
                val offset = idx - focusedIdx
                panel.targetAngleDeg = offset * arcStepDeg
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
    }

    fun showToast(message: String) {
        hudToast = message
        appListPanel.needsCanvasRedraw = true
        mainHandler.postDelayed({
            if (hudToast == message) {
                hudToast = null
                appListPanel.needsCanvasRedraw = true
            }
        }, 3500L)
    }

    fun releaseAllOnExit() {
        runCatching { privilegeManager.service?.stopGamepadGrab() }
        privilegeManager.disconnect(releaseDisplaysKeepApps = true)
        listOf(
            appListPanel, appSwitcherPanel, settingsPanel, controlCenterPanel,
            topStatusBarPanel, bottomHintBarPanel, softKeyboardPanel, radialWheelPanel
        ).forEach {
            it.releaseGlSurface()
        }
        thirdPartyPanels.forEach { it.releaseGlSurface() }
        thirdPartyPanels.clear()
    }

    companion object {
        private const val TAG = "PanelManager"
    }
}

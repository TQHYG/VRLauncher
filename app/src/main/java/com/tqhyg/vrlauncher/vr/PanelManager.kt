package com.tqhyg.vrlauncher.vr

import android.content.Context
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

/**
 * Coordinates all VR panels, persistent Top Status Bar, Bottom Gamepad Hint Bar,
 * Soft Keyboard overlay, paused-in-place tiles, Overview mode, and safe VirtualDisplay cleanup.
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

    // Persistent floating HUD bars & Soft Keyboard
    val topStatusBarPanel = VrPanel("hud_top_status", PanelType.TOP_STATUS_BAR, "状态栏", 1280, 100)
    val bottomHintBarPanel = VrPanel("hud_bottom_hint", PanelType.BOTTOM_HINT_BAR, "操作提示", 1280, 88)
    val softKeyboardPanel = VrPanel("hud_soft_keyboard", PanelType.SOFT_KEYBOARD, "软键盘", 1280, 500)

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
    var showControlCenter: Boolean = false
        private set

    @Volatile
    var showSoftKeyboard: Boolean = false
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

    private var lastStatusPollMs: Long = 0L
    private var lastImeVisible: Boolean = false
    private var lastHintText: String = ""

    fun loadInstalledAppsAsync() {
        isAppsLoading = true
        appListPanel.needsCanvasRedraw = true
        Thread {
            installedApps = AppRepository.loadLaunchableApps(context)
            isAppsLoading = false
            appListPanel.needsCanvasRedraw = true
        }.start()
    }

    /**
     * Returns ordered list of tiled panels in the 3D arc.
     * Paused (isParked) 3rd-party apps STAY in the tile arc (rendered grayed out)
     * so LB/RB can switch straight back to them and resume rendering!
     */
    fun getVisiblePanels(): List<VrPanel> {
        val list = mutableListOf<VrPanel>()
        list.add(appListPanel)
        list.add(appSwitcherPanel)
        list.addAll(thirdPartyPanels)
        list.add(settingsPanel)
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
        builtinRenderer.alphabetPickerOpen = false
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
            topStatusBarPanel, bottomHintBarPanel, softKeyboardPanel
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

    /** Periodic background poll (~1.2s) for Wi-Fi/BT state, clock, and IME auto-popup detection. */
    fun pollSystemStatusIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastStatusPollMs < 1200L) return
        lastStatusPollMs = now

        topStatusBarPanel.needsCanvasRedraw = true
        val svc = privilegeManager.service ?: return
        val focused = getFocusedPanel()
        Thread {
            runCatching {
                wifiOn = svc.isWifiEnabled
                btOn = svc.isBluetoothEnabled
                if (focused.type == PanelType.THIRD_PARTY_APP && focused.displayId >= 0) {
                    val imeNow = svc.isImeVisible
                    if (imeNow && !lastImeVisible) {
                        setSoftKeyboardVisible(true)
                    }
                    lastImeVisible = imeNow
                } else {
                    lastImeVisible = false
                }
            }
        }.start()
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
                onLaunchApp = { launchOrFocusApp(it) }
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
                onScanCardboardQr = onScanCardboardQr
            )
        }
        if (showControlCenter && controlCenterPanel.needsCanvasRedraw) {
            builtinRenderer.renderControlCenter(
                panel = controlCenterPanel,
                notifications = VrNotificationListener.notifications.value,
                wifiOn = wifiOn,
                btOn = btOn,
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
                gamepadGrabbed = gamepadGrabbed,
                activeApps = activeCount,
                maxApps = prefs.maxActiveApps
            )
        }
        val currentHint = buildContextHint()
        if (bottomHintBarPanel.needsCanvasRedraw || currentHint != lastHintText) {
            lastHintText = currentHint
            builtinRenderer.renderBottomHintBar(bottomHintBarPanel, currentHint)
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
    }

    private fun buildContextHint(): String {
        val confirmKey = if (prefs.xboxABackBConfirm) "B" else "A"
        val backKey = if (prefs.xboxABackBConfirm) "A" else "B"
        if (showSoftKeyboard) {
            return "软键盘模式：十字键/左摇杆选键 | $confirmKey/RT 输入 | 1-5 选中文候选 | $backKey/LS 收起键盘"
        }
        if (overviewMode) {
            return "概览模式：十字键/LB/RB 选择面板 | $confirmKey 进入面板 | $backKey/Select 退出概览"
        }
        return when (getFocusedPanel().type) {
            PanelType.APP_LIST -> "应用桌面：Y 26字母/拼音筛选 | X 分辨率与横竖屏菜单 | $confirmKey 启动 | LB/RB 切面板 | RS 回正"
            PanelType.APP_SWITCHER -> "应用切换器：十字键选卡片 | $confirmKey 切换/恢复 | 长按X 关闭回收 | LB/RB 切面板"
            PanelType.THIRD_PARTY_APP -> "应用中：左摇杆+RT 点击 | 右摇杆滚动 | ${confirmKey}确认 ${backKey}返回 | Y/LS 软键盘 | 长按Start 控制中心"
            PanelType.SETTINGS -> "动态设置：十字键/左摇杆调节 | $confirmKey/RT 修改 | LB/RB 切面板 | RS 回正"
            PanelType.CONTROL_CENTER -> "控制中心：$confirmKey/RT 切换开关或清通知 | $backKey/长按Start 隐藏"
            else -> "LB/RB 切面板 | Select 概览 | Start 主页 | 长按Start 控制中心 | RS 回正"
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
        for (panel in getVisiblePanels()) {
            panel.currentAngleDeg += (panel.targetAngleDeg - panel.currentAngleDeg) * alpha
            panel.currentElevDeg += (panel.targetElevDeg - panel.currentElevDeg) * alpha
            panel.currentScale += (panel.targetScale - panel.currentScale) * alpha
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
            topStatusBarPanel, bottomHintBarPanel, softKeyboardPanel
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

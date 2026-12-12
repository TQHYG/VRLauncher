package com.tqhyg.vrlauncher.vr

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.tqhyg.vrlauncher.data.AppInfo
import com.tqhyg.vrlauncher.data.AppRepository
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.notification.VrNotificationListener
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Coordinates all VR panels, tiled arc positioning, LRU parking when exceeding maxActiveApps,
 * Overview mode, and safe VirtualDisplay release on exit.
 */
class PanelManager(
    private val context: Context,
    private val prefs: VrPreferences,
    private val privilegeManager: PrivilegeManager,
    private val onScanCardboardQr: () -> Unit,
    private val onExitVr: () -> Unit
) {
    val builtinRenderer = BuiltinPanelRenderer(prefs)
    private val mainHandler = Handler(Looper.getMainLooper())

    val appListPanel = VrPanel("builtin_app_list", PanelType.APP_LIST, "应用桌面", 1280, 720)
    val appSwitcherPanel = VrPanel("builtin_switcher", PanelType.APP_SWITCHER, "已打开应用", 1280, 720)
    val settingsPanel = VrPanel("builtin_settings", PanelType.SETTINGS, "设置", 1280, 720)
    val controlCenterPanel = VrPanel("builtin_control_center", PanelType.CONTROL_CENTER, "控制中心", 1280, 720)

    /** All 3rd-party app panels (both active and parked). */
    val thirdPartyPanels = CopyOnWriteArrayList<VrPanel>()

    /** Pending panels waiting for GL thread to create their SurfaceTexture & VirtualDisplay. */
    val pendingGlInitPanels = CopyOnWriteArrayList<VrPanel>()

    @Volatile
    var installedApps: List<AppInfo> = emptyList()
        private set

    @Volatile
    var showControlCenter: Boolean = false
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

    private var wifiToggleState = true
    private var btToggleState = true

    fun loadInstalledAppsAsync() {
        Thread {
            installedApps = AppRepository.loadLaunchableApps(context)
            appListPanel.needsCanvasRedraw = true
        }.start()
    }

    /** Returns ordered list of panels currently displayed in the 3D tiled arc. */
    fun getVisiblePanels(): List<VrPanel> {
        val list = mutableListOf<VrPanel>()
        list.add(appListPanel)
        list.add(appSwitcherPanel)
        thirdPartyPanels.filterTo(list) { !it.isParked }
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
            unparkAppPanel(panel)
        }
        focusedPanelId = panel.id
        panel.lastUsedMs = System.currentTimeMillis()
        updateLayoutTargets()
    }

    fun focusHome() {
        overviewMode = false
        showControlCenter = false
        focusPanel(appListPanel)
    }

    fun toggleOverview() {
        overviewMode = !overviewMode
        updateLayoutTargets()
    }

    fun toggleControlCenter() {
        showControlCenter = !showControlCenter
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
    }

    fun launchOrFocusApp(app: AppInfo) {
        // If already open (active or parked), focus/restore it!
        val existing = thirdPartyPanels.firstOrNull { it.appInfo?.packageName == app.packageName }
        if (existing != null) {
            overviewMode = false
            focusPanel(existing)
            showToast("已切换至 ${app.label}")
            return
        }

        // Enforce maxActiveApps by parking LRU active app into App Switcher
        enforceConcurrencyLimit(reservingOneSlot = true)

        val panel = VrPanel(
            id = "app_${app.packageName}_${System.currentTimeMillis()}",
            type = PanelType.THIRD_PARTY_APP,
            title = app.label,
            widthPx = prefs.virtualDisplayWidth,
            heightPx = prefs.virtualDisplayHeight,
            appInfo = app
        )
        thirdPartyPanels.add(panel)
        pendingGlInitPanels.add(panel)
        overviewMode = false
        focusedPanelId = panel.id
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        updateLayoutTargets()
        showToast("正在虚拟屏启动 ${app.label}...")
    }

    private fun unparkAppPanel(panel: VrPanel) {
        if (!panel.isParked) return
        enforceConcurrencyLimit(reservingOneSlot = true)
        panel.isParked = false
        panel.lastUsedMs = System.currentTimeMillis()
        panel.hasNewFrame = true
        appListPanel.needsCanvasRedraw = true
        appSwitcherPanel.needsCanvasRedraw = true
        showToast("已从切换器恢复 ${panel.title}")
    }

    fun enforceConcurrencyLimit(reservingOneSlot: Boolean = false) {
        val maxActive = prefs.maxActiveApps.coerceAtLeast(1)
        val allowed = if (reservingOneSlot) (maxActive - 1).coerceAtLeast(0) else maxActive
        val activeApps = thirdPartyPanels.filter { !it.isParked }.sortedBy { it.lastUsedMs }
        val toParkCount = activeApps.size - allowed
        if (toParkCount > 0) {
            for (i in 0 until toParkCount) {
                val victim = activeApps[i]
                victim.isParked = true
                showToast("超出上限，已收纳 ${victim.title} 至应用切换器")
            }
            appListPanel.needsCanvasRedraw = true
            appSwitcherPanel.needsCanvasRedraw = true
        }
    }

    /**
     * Explicit close from App Switcher: releases VirtualDisplay AND force-stops the app process.
     */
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
        updateLayoutTargets()
        showToast("已关闭并回收 ${panel.title}")
    }

    /**
     * Called on GL thread each frame to initialize pending built-in & 3rd-party panel surfaces.
     */
    fun processGlInitializations() {
        listOf(appListPanel, appSwitcherPanel, settingsPanel, controlCenterPanel).forEach {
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

    /**
     * Redraws any built-in Canvas panels marked dirty.
     */
    fun redrawDirtyBuiltinPanels() {
        val activeCount = thirdPartyPanels.count { !it.isParked }
        val parkedCount = thirdPartyPanels.count { it.isParked }

        if (appListPanel.needsCanvasRedraw) {
            builtinRenderer.renderAppList(
                panel = appListPanel,
                apps = installedApps,
                activeAppCount = activeCount,
                parkedAppCount = parkedCount,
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
                },
                onCloseAndKill = { closeAndKillAppPanel(it) }
            )
        }
        if (settingsPanel.needsCanvasRedraw) {
            builtinRenderer.renderSettings(
                panel = settingsPanel,
                onSettingsChanged = {
                    enforceConcurrencyLimit(reservingOneSlot = false)
                    updateLayoutTargets()
                    appListPanel.needsCanvasRedraw = true
                    appSwitcherPanel.needsCanvasRedraw = true
                    settingsPanel.needsCanvasRedraw = true
                },
                onScanCardboardQr = onScanCardboardQr
            )
        }
        if (showControlCenter && controlCenterPanel.needsCanvasRedraw) {
            builtinRenderer.renderControlCenter(
                panel = controlCenterPanel,
                notifications = VrNotificationListener.notifications.value,
                wifiOn = wifiToggleState,
                btOn = btToggleState,
                onToggleWifi = {
                    wifiToggleState = !wifiToggleState
                    Thread { runCatching { privilegeManager.service?.setWifiEnabled(wifiToggleState) } }.start()
                    controlCenterPanel.needsCanvasRedraw = true
                },
                onToggleBluetooth = {
                    btToggleState = !btToggleState
                    Thread { runCatching { privilegeManager.service?.setBluetoothEnabled(btToggleState) } }.start()
                    controlCenterPanel.needsCanvasRedraw = true
                },
                onVolumeDown = {
                    Thread { runCatching { privilegeManager.service?.adjustMediaVolume(-2) } }.start()
                },
                onVolumeUp = {
                    Thread { runCatching { privilegeManager.service?.adjustMediaVolume(2) } }.start()
                },
                onScanQr = onScanCardboardQr,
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
    }

    fun updateLayoutTargets() {
        val visible = getVisiblePanels()
        val focusedIdx = visible.indexOfFirst { it.id == focusedPanelId }.coerceAtLeast(0)
        if (overviewMode) {
            // Panoramic 2-row overview grid so all panels are visible simultaneously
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
            // Curved horizontal tile arc: focused panel strictly front-center (angle = 0)
            val arcStepDeg = 44f
            visible.forEachIndexed { idx, panel ->
                val offset = idx - focusedIdx
                panel.targetAngleDeg = offset * arcStepDeg
                panel.targetElevDeg = 0f
                panel.targetScale = if (idx == focusedIdx) 1.0f else 0.86f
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

    /**
     * Releases all GL surfaces and all VirtualDisplays WITHOUT killing apps inside them.
     */
    fun releaseAllOnExit() {
        privilegeManager.disconnect(releaseDisplaysKeepApps = true)
        listOf(appListPanel, appSwitcherPanel, settingsPanel, controlCenterPanel).forEach {
            it.releaseGlSurface()
        }
        thirdPartyPanels.forEach { it.releaseGlSurface() }
        thirdPartyPanels.clear()
    }

    companion object {
        private const val TAG = "PanelManager"
    }
}

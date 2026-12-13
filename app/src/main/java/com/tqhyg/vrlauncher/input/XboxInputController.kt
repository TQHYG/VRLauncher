package com.tqhyg.vrlauncher.input

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.tqhyg.vrlauncher.data.AppInfo
import com.tqhyg.vrlauncher.data.ScrollMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.notification.VrNotificationItem
import com.tqhyg.vrlauncher.privileged.EvdevGamepadGrabber
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.vr.PanelManager
import com.tqhyg.vrlauncher.vr.PanelType
import com.tqhyg.vrlauncher.vr.VrPanel
import kotlin.math.abs

/**
 * Handles Xbox Bluetooth gamepad input using user-calibrated GamepadMapping from:
 * 1) Primary: kernel-level exclusive EVIOCGRAB raw evdev stream
 * 2) Fallback: Activity KeyEvent/MotionEvent
 */
class XboxInputController(
    private val prefs: VrPreferences,
    private val mapping: GamepadMapping,
    private val privilegeManager: PrivilegeManager,
    private val panelManager: PanelManager,
    private val onRecenterView: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var evdevGrabActive: Boolean = false

    private var leftStickX = 0f
    private var leftStickY = 0f
    private var rightStickX = 0f
    private var rightStickY = 0f

    private var lastHatX = 0
    private var lastHatY = 0

    @Volatile
    var isRtPressed: Boolean = false
        private set

    @Volatile
    var isLtPressed: Boolean = false
        private set
    private var ltComboUsed: Boolean = false

    private var activeTouchDownTime: Long = 0L
    private var lastTouchInjectMs: Long = 0L
    private var lastScrollInjectMs: Long = 0L

    // Start long-press (>= 500ms => Notification & Control Center)
    private var startDownTime: Long = 0L
    private var startLongPressTriggered: Boolean = false
    private val startLongPressRunnable = Runnable {
        startLongPressTriggered = true
        panelManager.toggleControlCenter()
    }

    // Fallback Start long-press (>= 800ms) during handover when evdev grab is unavailable
    private val handoverStartReclaimRunnable = Runnable {
        if (panelManager.gamepadHandoverActive) {
            panelManager.exitGamepadHandover(true)
        }
    }

    // X long-press (>= 550ms on App Switcher => Close & Kill selected app)
    private var xDownTime: Long = 0L
    private var xLongPressTriggered: Boolean = false
    private val xLongPressRunnable = Runnable {
        xLongPressTriggered = true
        val focused = panelManager.getFocusedPanel()
        if (focused.type == PanelType.APP_SWITCHER) {
            val selectedPanel = panelManager.builtinRenderer.getSelectedPayload(focused.id) as? VrPanel
            if (selectedPanel != null) {
                panelManager.closeAndKillAppPanel(selectedPanel)
            }
        }
    }

    // ==================== PRIMARY: RAW EVDEV + USER-CALIBRATED MAPPING ====================

    fun onRawEvdevKey(linuxCode: Int, value: Int) {
        if (value == 2) return
        val isDown = value == 1

        // Native evdev reclaim (Home key press OR Start long-press >= 800ms)
        if (panelManager.gamepadHandoverActive) {
            val homeCode = mapping.getHomeLinuxCode()
            if (isDown && (linuxCode == EvdevGamepadGrabber.RECLAIM_TRIGGER_CODE ||
                    linuxCode == homeCode || linuxCode == 316 || linuxCode == 172 || linuxCode == 102)
            ) {
                mainHandler.post { panelManager.exitGamepadHandover(true) }
            }
            return
        }

        when (linuxCode) {
            544 -> { if (isDown) mainHandler.post { handleDpad(0, -1, KeyEvent.KEYCODE_DPAD_UP) }; return }
            545 -> { if (isDown) mainHandler.post { handleDpad(0, 1, KeyEvent.KEYCODE_DPAD_DOWN) }; return }
            546 -> { if (isDown) mainHandler.post { handleDpad(-1, 0, KeyEvent.KEYCODE_DPAD_LEFT) }; return }
            547 -> { if (isDown) mainHandler.post { handleDpad(1, 0, KeyEvent.KEYCODE_DPAD_RIGHT) }; return }
        }

        val action = mapping.findActionForKey(linuxCode) ?: return
        mainHandler.post {
            if (isDown) dispatchActionDown(action) else dispatchActionUp(action)
        }
    }

    fun onRawEvdevAxis(linuxCode: Int, normCentered: Float, normTrigger: Float, rawValue: Int) {
        if (panelManager.gamepadHandoverActive) return
        val matches = mapping.findActionsForAxis(linuxCode)
        for ((action, binding) in matches) {
            val signed = if (binding.inverted) -normCentered else normCentered
            when (action) {
                GamepadAction.AXIS_LX -> leftStickX = applyDeadzone(signed)
                GamepadAction.AXIS_LY -> leftStickY = applyDeadzone(signed)
                GamepadAction.AXIS_RX -> rightStickX = applyDeadzone(signed)
                GamepadAction.AXIS_RY -> rightStickY = applyDeadzone(signed)
                GamepadAction.BTN_RT -> {
                    if (!isRtPressed && normTrigger > 0.55f) {
                        mainHandler.post { beginRtClick() }
                    } else if (isRtPressed && normTrigger < 0.30f) {
                        mainHandler.post { endRtClick() }
                    }
                }
                GamepadAction.BTN_LT -> {
                    if (!isLtPressed && normTrigger > 0.45f) {
                        mainHandler.post { beginLtHold() }
                    } else if (isLtPressed && normTrigger < 0.25f) {
                        mainHandler.post { endLtHold() }
                    }
                }
                GamepadAction.AXIS_HAT_X -> {
                    val rawDir = if (rawValue < 0) -1 else if (rawValue > 0) 1 else 0
                    val hatX = if (binding.inverted) -rawDir else rawDir
                    if (hatX != lastHatX) {
                        lastHatX = hatX
                        if (hatX == -1) mainHandler.post { handleDpad(-1, 0, KeyEvent.KEYCODE_DPAD_LEFT) }
                        if (hatX == 1) mainHandler.post { handleDpad(1, 0, KeyEvent.KEYCODE_DPAD_RIGHT) }
                    }
                }
                GamepadAction.AXIS_HAT_Y -> {
                    val rawDir = if (rawValue < 0) -1 else if (rawValue > 0) 1 else 0
                    val hatY = if (binding.inverted) -rawDir else rawDir
                    if (hatY != lastHatY) {
                        lastHatY = hatY
                        if (hatY == -1) mainHandler.post { handleDpad(0, -1, KeyEvent.KEYCODE_DPAD_UP) }
                        if (hatY == 1) mainHandler.post { handleDpad(0, 1, KeyEvent.KEYCODE_DPAD_DOWN) }
                    }
                }
                else -> {}
            }
        }
    }

    // ==================== FALLBACK: ACTIVITY INPUT EVENTS ====================

    fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (panelManager.gamepadHandoverActive) {
            if (keyCode == KeyEvent.KEYCODE_BUTTON_MODE || keyCode == KeyEvent.KEYCODE_HOME) {
                mainHandler.removeCallbacks(handoverStartReclaimRunnable)
                panelManager.exitGamepadHandover(true)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_BUTTON_START && event.repeatCount == 0) {
                mainHandler.removeCallbacks(handoverStartReclaimRunnable)
                mainHandler.postDelayed(handoverStartReclaimRunnable, LONG_PRESS_HANDOVER_RECLAIM_MS)
            }
            if (isGamepadEvent(event) || isNavKey(keyCode)) {
                val did = panelManager.gamepadHandoverDisplayId
                if (did >= 0) {
                    val copy = KeyEvent(event)
                    injectAsync { privilegeManager.service?.injectRawKeyEvent(did, copy) }
                }
                return true
            }
            return false
        }
        if (evdevGrabActive) return true
        if (!isGamepadEvent(event) && !isNavKey(keyCode)) return false
        if (event.repeatCount > 0 && keyCode !in setOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT
            )
        ) return true

        val mapped = androidKeyToAction(keyCode)
        if (mapped != null) {
            dispatchActionDown(mapped)
            return true
        }
        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> { handleDpad(0, -1, KeyEvent.KEYCODE_DPAD_UP); true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { handleDpad(0, 1, KeyEvent.KEYCODE_DPAD_DOWN); true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { handleDpad(-1, 0, KeyEvent.KEYCODE_DPAD_LEFT); true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { handleDpad(1, 0, KeyEvent.KEYCODE_DPAD_RIGHT); true }
            else -> false
        }
    }

    fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (panelManager.gamepadHandoverActive) {
            if (keyCode == KeyEvent.KEYCODE_BUTTON_MODE || keyCode == KeyEvent.KEYCODE_HOME) {
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_BUTTON_START) {
                mainHandler.removeCallbacks(handoverStartReclaimRunnable)
            }
            if (isGamepadEvent(event) || isNavKey(keyCode)) {
                val did = panelManager.gamepadHandoverDisplayId
                if (did >= 0) {
                    val copy = KeyEvent(event)
                    injectAsync { privilegeManager.service?.injectRawKeyEvent(did, copy) }
                }
                return true
            }
            return false
        }
        if (evdevGrabActive) return true
        if (!isGamepadEvent(event) && !isNavKey(keyCode)) return false
        val mapped = androidKeyToAction(keyCode)
        if (mapped != null) {
            dispatchActionUp(mapped)
            return true
        }
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (panelManager.gamepadHandoverActive) {
            if ((event.source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
                (event.source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD
            ) {
                val did = panelManager.gamepadHandoverDisplayId
                if (did >= 0) {
                    val copy = MotionEvent.obtain(event)
                    injectAsync {
                        try {
                            privilegeManager.service?.injectRawMotionEvent(did, copy)
                        } finally {
                            copy.recycle()
                        }
                    }
                }
                return true
            }
            return false
        }
        if (evdevGrabActive) return true
        if ((event.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK &&
            (event.source and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD
        ) return false

        leftStickX = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X))
        leftStickY = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y))
        rightStickX = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        rightStickY = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ))
        val rt = maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS))
        if (!isRtPressed && rt > 0.55f) beginRtClick()
        else if (isRtPressed && rt < 0.30f) endRtClick()

        val lt = maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE))
        if (!isLtPressed && lt > 0.45f) beginLtHold()
        else if (isLtPressed && lt < 0.25f) endLtHold()

        val hatX = when {
            event.getAxisValue(MotionEvent.AXIS_HAT_X) < -0.5f -> -1
            event.getAxisValue(MotionEvent.AXIS_HAT_X) > 0.5f -> 1
            else -> 0
        }
        val hatY = when {
            event.getAxisValue(MotionEvent.AXIS_HAT_Y) < -0.5f -> -1
            event.getAxisValue(MotionEvent.AXIS_HAT_Y) > 0.5f -> 1
            else -> 0
        }
        if (hatX != lastHatX) {
            lastHatX = hatX
            if (hatX == -1) handleDpad(-1, 0, KeyEvent.KEYCODE_DPAD_LEFT)
            if (hatX == 1) handleDpad(1, 0, KeyEvent.KEYCODE_DPAD_RIGHT)
        }
        if (hatY != lastHatY) {
            lastHatY = hatY
            if (hatY == -1) handleDpad(0, -1, KeyEvent.KEYCODE_DPAD_UP)
            if (hatY == 1) handleDpad(0, 1, KeyEvent.KEYCODE_DPAD_DOWN)
        }
        return true
    }

    private fun androidKeyToAction(keyCode: Int): GamepadAction? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> GamepadAction.BTN_A
        KeyEvent.KEYCODE_BUTTON_B -> GamepadAction.BTN_B
        KeyEvent.KEYCODE_BUTTON_X -> GamepadAction.BTN_X
        KeyEvent.KEYCODE_BUTTON_Y -> GamepadAction.BTN_Y
        KeyEvent.KEYCODE_BUTTON_L1 -> GamepadAction.BTN_LB
        KeyEvent.KEYCODE_BUTTON_R1 -> GamepadAction.BTN_RB
        KeyEvent.KEYCODE_BUTTON_L2 -> GamepadAction.BTN_LT
        KeyEvent.KEYCODE_BUTTON_R2 -> GamepadAction.BTN_RT
        KeyEvent.KEYCODE_BUTTON_THUMBL -> GamepadAction.BTN_LS
        KeyEvent.KEYCODE_BUTTON_THUMBR -> GamepadAction.BTN_RS
        KeyEvent.KEYCODE_BUTTON_SELECT -> GamepadAction.BTN_SELECT
        KeyEvent.KEYCODE_BUTTON_START -> GamepadAction.BTN_START
        KeyEvent.KEYCODE_BUTTON_MODE -> GamepadAction.BTN_HOME
        else -> null
    }

    // ==================== UNIFIED ACTION DISPATCH ====================

    private fun beginLtHold() {
        isLtPressed = true
        ltComboUsed = false
        panelManager.setRadialWheelVisible(true)
    }

    private fun endLtHold() {
        isLtPressed = false
        val selectedSector = panelManager.radialWheelSelectedIndex
        panelManager.setRadialWheelVisible(false)
        if (!ltComboUsed && selectedSector >= 0) {
            panelManager.executeRadialWheelSector(selectedSector, onRecenterView)
        }
    }

    private fun dispatchActionDown(action: GamepadAction) {
        // LT + ABXY physical diamond shortcuts: X(left)=Vol-, B(right)=Vol+, Y(top)=Bright+, A(bottom)=Bright-
        if (isLtPressed && action != GamepadAction.BTN_LT) {
            when (action) {
                GamepadAction.BTN_X -> {
                    ltComboUsed = true
                    panelManager.adjustMediaVolumeByPercent(-10)
                    return
                }
                GamepadAction.BTN_B -> {
                    ltComboUsed = true
                    panelManager.adjustMediaVolumeByPercent(10)
                    return
                }
                GamepadAction.BTN_Y -> {
                    ltComboUsed = true
                    panelManager.adjustBrightnessByStep(26)
                    return
                }
                GamepadAction.BTN_A -> {
                    ltComboUsed = true
                    panelManager.adjustBrightnessByStep(-26)
                    return
                }
                else -> {}
            }
        }

        when (action) {
            GamepadAction.BTN_LT -> if (!isLtPressed) beginLtHold()
            GamepadAction.BTN_LB -> panelManager.focusPanelByDelta(-1)
            GamepadAction.BTN_RB -> panelManager.focusPanelByDelta(1)
            GamepadAction.BTN_RS -> {
                onRecenterView()
                panelManager.showToast("视角已回正")
            }
            GamepadAction.BTN_LS -> panelManager.toggleSoftKeyboard()
            GamepadAction.BTN_SELECT -> panelManager.toggleOverview()
            GamepadAction.BTN_START -> {
                if (startDownTime == 0L) {
                    startDownTime = SystemClock.uptimeMillis()
                    startLongPressTriggered = false
                    mainHandler.postDelayed(startLongPressRunnable, LONG_PRESS_START_MS)
                }
            }
            GamepadAction.BTN_A -> if (prefs.xboxABackBConfirm) handleBack() else handleConfirm()
            GamepadAction.BTN_B -> if (prefs.xboxABackBConfirm) handleConfirm() else handleBack()
            GamepadAction.BTN_X -> {
                if (xDownTime == 0L) {
                    xDownTime = SystemClock.uptimeMillis()
                    xLongPressTriggered = false
                    if (panelManager.getFocusedPanel().type == PanelType.APP_SWITCHER) {
                        mainHandler.postDelayed(xLongPressRunnable, LONG_PRESS_X_MS)
                    }
                }
            }
            GamepadAction.BTN_Y -> handleYButton()
            GamepadAction.BTN_RT -> if (!isRtPressed) beginRtClick()
            else -> {}
        }
    }

    private fun dispatchActionUp(action: GamepadAction) {
        when (action) {
            GamepadAction.BTN_LT -> if (isLtPressed) endLtHold()
            GamepadAction.BTN_START -> {
                mainHandler.removeCallbacks(startLongPressRunnable)
                if (!startLongPressTriggered && startDownTime > 0L) {
                    panelManager.focusHome()
                }
                startDownTime = 0L
                startLongPressTriggered = false
            }
            GamepadAction.BTN_X -> {
                mainHandler.removeCallbacks(xLongPressRunnable)
                if (!xLongPressTriggered && xDownTime > 0L) {
                    handleXShortPress()
                }
                xDownTime = 0L
                xLongPressTriggered = false
            }
            GamepadAction.BTN_RT -> if (isRtPressed) endRtClick()
            else -> {}
        }
    }

    fun tick(dtSec: Float) {
        if (panelManager.gamepadHandoverActive) return
        if (isLtPressed && panelManager.showRadialWheel) {
            panelManager.updateRadialWheelSelection(rightStickX, rightStickY)
            return
        }

        val activeTarget = if (panelManager.showSoftKeyboard) {
            panelManager.softKeyboardPanel
        } else {
            panelManager.getActiveNavPanel()
        }

        // Only move virtual mouse cursor on 3rd-party app panels that have showCursor enabled
        val cursorEnabledOnTarget = activeTarget.type == PanelType.THIRD_PARTY_APP &&
            (activeTarget.appInfo == null || prefs.getAppLaunchConfig(activeTarget.appInfo.packageName).showCursor)

        if (cursorEnabledOnTarget && (leftStickX != 0f || leftStickY != 0f)) {
            val speed = 0.72f * prefs.cursorSensitivity
            activeTarget.cursorU = (activeTarget.cursorU + leftStickX * speed * dtSec).coerceIn(0f, 1f)
            activeTarget.cursorV = (activeTarget.cursorV + leftStickY * speed * dtSec).coerceIn(0f, 1f)

            if (isRtPressed && activeTarget.displayId >= 0) {
                val now = SystemClock.uptimeMillis()
                if (now - lastTouchInjectMs >= 8L) {
                    lastTouchInjectMs = now
                    val x = activeTarget.cursorU * activeTarget.effectiveWidthPx
                    val y = activeTarget.cursorV * activeTarget.effectiveHeightPx
                    injectAsync {
                        privilegeManager.service?.injectTouchEvent(
                            activeTarget.displayId,
                            MotionEvent.ACTION_MOVE,
                            x,
                            y,
                            activeTouchDownTime
                        )
                    }
                }
            }
        }

        if (!panelManager.showSoftKeyboard && (rightStickY != 0f || rightStickX != 0f)) {
            val now = SystemClock.uptimeMillis()
            if (activeTarget.type != PanelType.THIRD_PARTY_APP) {
                if (abs(rightStickY) > 0.01f) {
                    panelManager.builtinRenderer.scrollPanel(
                        activeTarget,
                        rightStickY * 620f * prefs.scrollSpeed * dtSec
                    )
                }
            } else if (activeTarget.displayId >= 0 && now - lastScrollInjectMs >= 70L) {
                lastScrollInjectMs = now
                performThirdPartyScroll(activeTarget, rightStickX, rightStickY)
            }
        }
    }

    private fun beginRtClick() {
        isRtPressed = true
        if (panelManager.showSoftKeyboard) {
            panelManager.builtinRenderer.activateFocusedItem(panelManager.softKeyboardPanel)
            return
        }
        val active = panelManager.getActiveNavPanel()
        if (panelManager.overviewMode) {
            panelManager.toggleOverview()
            return
        }
        if (active.type != PanelType.THIRD_PARTY_APP) {
            panelManager.builtinRenderer.activateFocusedItem(active)
        } else if (active.displayId >= 0) {
            val cursorEnabled = active.appInfo == null || prefs.getAppLaunchConfig(active.appInfo.packageName).showCursor
            if (!cursorEnabled) {
                injectKeyTap(active.displayId, KeyEvent.KEYCODE_DPAD_CENTER)
                return
            }
            activeTouchDownTime = SystemClock.uptimeMillis()
            val x = active.cursorU * active.effectiveWidthPx
            val y = active.cursorV * active.effectiveHeightPx
            injectAsync {
                privilegeManager.service?.injectTouchEvent(
                    active.displayId,
                    MotionEvent.ACTION_DOWN,
                    x,
                    y,
                    activeTouchDownTime
                )
            }
        }
    }

    private fun endRtClick() {
        isRtPressed = false
        if (panelManager.showSoftKeyboard) return
        val active = panelManager.getActiveNavPanel()
        if (active.type == PanelType.THIRD_PARTY_APP && active.displayId >= 0) {
            val cursorEnabled = active.appInfo == null || prefs.getAppLaunchConfig(active.appInfo.packageName).showCursor
            if (!cursorEnabled) return
            val x = active.cursorU * active.effectiveWidthPx
            val y = active.cursorV * active.effectiveHeightPx
            val downTime = activeTouchDownTime
            injectAsync {
                privilegeManager.service?.injectTouchEvent(
                    active.displayId,
                    MotionEvent.ACTION_UP,
                    x,
                    y,
                    downTime
                )
            }
        }
    }

    private fun handleConfirm() {
        if (panelManager.showSoftKeyboard) {
            panelManager.builtinRenderer.activateFocusedItem(panelManager.softKeyboardPanel)
            return
        }
        if (panelManager.overviewMode) {
            panelManager.toggleOverview()
            return
        }
        val active = panelManager.getActiveNavPanel()
        if (active.type != PanelType.THIRD_PARTY_APP) {
            panelManager.builtinRenderer.activateFocusedItem(active)
        } else if (active.displayId >= 0) {
            injectKeyTap(active.displayId, KeyEvent.KEYCODE_DPAD_CENTER)
        }
    }

    private fun handleBack() {
        if (panelManager.showSoftKeyboard) {
            panelManager.setSoftKeyboardVisible(false)
            return
        }
        if (panelManager.builtinRenderer.appMenuTarget != null) {
            panelManager.builtinRenderer.appMenuTarget = null
            panelManager.builtinRenderer.resetSelection(panelManager.appListPanel.id)
            panelManager.appListPanel.needsCanvasRedraw = true
            return
        }
        if (panelManager.getFocusedPanel().id == panelManager.appListPanel.id &&
            panelManager.isAppListFlippedToSettings
        ) {
            if (panelManager.builtinRenderer.settingsOpticsSubmenuOpen) {
                panelManager.builtinRenderer.settingsOpticsSubmenuOpen = false
                panelManager.builtinRenderer.resetSelection(panelManager.settingsPanel.id)
                panelManager.settingsPanel.needsCanvasRedraw = true
                panelManager.bottomHintBarPanel.needsCanvasRedraw = true
                return
            }
            panelManager.toggleAppListSettingsFlip()
            return
        }
        if (panelManager.overviewMode) {
            panelManager.toggleOverview()
            return
        }
        if (panelManager.showControlCenter) {
            panelManager.toggleControlCenter()
            return
        }
        val focused = panelManager.getFocusedPanel()
        if (focused.type == PanelType.APP_LIST) {
            // On App Launcher: Back button (A by default, or B if A/B swapped) toggles 26-letter picker with zoom animation!
            panelManager.builtinRenderer.alphabetPickerOpen = !panelManager.builtinRenderer.alphabetPickerOpen
            panelManager.builtinRenderer.resetSelection(focused.id)
            panelManager.triggerAppListZoom()
            return
        }
        if (focused.type == PanelType.THIRD_PARTY_APP && focused.displayId >= 0) {
            injectKeyTap(focused.displayId, KeyEvent.KEYCODE_BACK)
        } else {
            panelManager.focusHome()
        }
    }

    private fun handleXShortPress() {
        if (panelManager.showSoftKeyboard) {
            val target = panelManager.getFocusedPanel()
            if (target.type == PanelType.THIRD_PARTY_APP && target.displayId >= 0) {
                injectKeyTap(target.displayId, KeyEvent.KEYCODE_DEL)
            }
            return
        }
        if (panelManager.showControlCenter) {
            val notif = panelManager.builtinRenderer.getSelectedPayload(panelManager.controlCenterPanel.id) as? VrNotificationItem
            if (notif != null) {
                panelManager.dismissNotification(notif)
            }
            return
        }
        val focused = panelManager.getFocusedPanel()
        when (focused.type) {
            PanelType.APP_LIST -> panelManager.toggleAppListSettingsFlip()
            PanelType.APP_SWITCHER -> panelManager.showToast("长按 X 键关闭选中的应用")
            PanelType.THIRD_PARTY_APP -> if (focused.displayId >= 0) injectKeyTap(focused.displayId, KeyEvent.KEYCODE_MENU)
            else -> panelManager.focusPanel(panelManager.appSwitcherPanel)
        }
    }

    private fun handleYButton() {
        val focused = panelManager.getFocusedPanel()
        when (focused.type) {
            PanelType.APP_LIST -> {
                if (panelManager.isAppListFlippedToSettings) {
                    panelManager.toggleAppListSettingsFlip()
                    return
                }
                if (panelManager.builtinRenderer.appMenuTarget != null) {
                    panelManager.builtinRenderer.appMenuTarget = null
                    panelManager.builtinRenderer.resetSelection(focused.id)
                } else {
                    val app = panelManager.builtinRenderer.getSelectedPayload(focused.id) as? AppInfo
                    if (app != null) {
                        panelManager.builtinRenderer.alphabetPickerOpen = false
                        panelManager.builtinRenderer.appMenuTarget = app
                        panelManager.builtinRenderer.resetSelection(focused.id)
                    }
                }
                focused.needsCanvasRedraw = true
            }
            PanelType.THIRD_PARTY_APP -> panelManager.enterGamepadHandover(focused)
            else -> if (panelManager.showSoftKeyboard) panelManager.setSoftKeyboardVisible(false)
        }
    }

    private fun handleDpad(dCol: Int, dRow: Int, keyCode: Int) {
        // LT + D-Pad: Up = closer (-0.2m), Down = farther (+0.2m), Left = smaller (-10%), Right = larger (+10%)
        if (isLtPressed) {
            ltComboUsed = true
            if (dRow < 0) panelManager.adjustPanelDistance(-0.2f)
            else if (dRow > 0) panelManager.adjustPanelDistance(0.2f)
            if (dCol < 0) panelManager.adjustPanelScale(-0.1f)
            else if (dCol > 0) panelManager.adjustPanelScale(0.1f)
            return
        }
        if (panelManager.showSoftKeyboard) {
            panelManager.builtinRenderer.moveFocus(panelManager.softKeyboardPanel, dCol, dRow)
            return
        }
        if (panelManager.overviewMode) {
            if (dCol != 0) panelManager.focusPanelByDelta(dCol)
            if (dRow != 0) panelManager.focusPanelByDelta(dRow * 3)
            return
        }
        val active = panelManager.getActiveNavPanel()
        // Control Center Volume Slider: D-Pad Left/Right slides media volume smoothly when focused
        if (active.type == PanelType.CONTROL_CENTER &&
            dCol != 0 &&
            panelManager.builtinRenderer.getSelectedRegionId(active.id) == "volume_slider"
        ) {
            panelManager.adjustMediaVolumeByPercent(dCol * 5)
            return
        }
        if (active.type != PanelType.THIRD_PARTY_APP) {
            panelManager.builtinRenderer.moveFocus(active, dCol, dRow)
        } else if (active.displayId >= 0) {
            injectKeyTap(active.displayId, keyCode)
        }
    }

    private fun performThirdPartyScroll(panel: VrPanel, rx: Float, ry: Float) {
        val did = panel.displayId
        val cx = panel.cursorU * panel.effectiveWidthPx
        val cy = panel.cursorV * panel.effectiveHeightPx
        val speed = prefs.scrollSpeed

        if (prefs.scrollMode == ScrollMode.MOUSE_WHEEL) {
            injectAsync {
                privilegeManager.service?.injectScrollEvent(did, cx, cy, -ry * 2.5f * speed, rx * 2.5f * speed)
            }
        } else {
            val dx = -rx * 90f * speed
            val dy = -ry * 130f * speed
            injectAsync {
                val svc = privilegeManager.service ?: return@injectAsync
                val downTime = SystemClock.uptimeMillis()
                svc.injectTouchEvent(did, MotionEvent.ACTION_DOWN, cx, cy, downTime)
                for (step in 1..4) {
                    val f = step / 4f
                    svc.injectTouchEvent(did, MotionEvent.ACTION_MOVE, cx + dx * f, cy + dy * f, downTime)
                    Thread.sleep(10)
                }
                svc.injectTouchEvent(did, MotionEvent.ACTION_UP, cx + dx, cy + dy, downTime)
            }
        }
    }

    private fun injectKeyTap(displayId: Int, keyCode: Int) {
        injectAsync {
            val svc = privilegeManager.service ?: return@injectAsync
            svc.injectKeyEvent(displayId, keyCode, KeyEvent.ACTION_DOWN)
            svc.injectKeyEvent(displayId, keyCode, KeyEvent.ACTION_UP)
        }
    }

    private fun injectAsync(block: () -> Unit) {
        Thread { runCatching(block) }.start()
    }

    private fun applyDeadzone(value: Float): Float =
        if (abs(value) < DEADZONE) 0f else value

    private fun isGamepadEvent(event: KeyEvent): Boolean {
        val src = event.source
        return (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK ||
            (src and InputDevice.SOURCE_DPAD) == InputDevice.SOURCE_DPAD
    }

    private fun isNavKey(keyCode: Int): Boolean = keyCode in setOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B,
        KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1,
        KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
        KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR,
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START
    )

    companion object {
        private const val DEADZONE = 0.16f
        private const val LONG_PRESS_START_MS = 500L
        private const val LONG_PRESS_HANDOVER_RECLAIM_MS = 800L
        private const val LONG_PRESS_X_MS = 550L
    }
}

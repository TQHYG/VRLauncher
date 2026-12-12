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
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.vr.PanelManager
import com.tqhyg.vrlauncher.vr.PanelType
import com.tqhyg.vrlauncher.vr.VrPanel
import kotlin.math.abs

/**
 * Handles Xbox Bluetooth gamepad input from BOTH:
 * 1) Primary: kernel-level exclusive EVIOCGRAB stream (immune to 3rd-party VirtualDisplay focus stealing!)
 * 2) Fallback: Activity KeyEvent/MotionEvent (when running without Root / evdev access)
 */
class XboxInputController(
    private val prefs: VrPreferences,
    private val privilegeManager: PrivilegeManager,
    private val panelManager: PanelManager,
    private val onRecenterView: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    /** When true, events arrive exclusively via EVIOCGRAB; Activity key/motion fallbacks are ignored. */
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

    // X long-press (>= 600ms on App Switcher => Close & Kill selected app)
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

    // ==================== PRIMARY: EVIOCGRAB CALLBACKS ====================

    fun onEvdevKey(keyCode: Int, action: Int) {
        mainHandler.post {
            if (action == KeyEvent.ACTION_DOWN) {
                handleKeyDownInternal(keyCode, repeatCount = 0)
            } else if (action == KeyEvent.ACTION_UP) {
                handleKeyUpInternal(keyCode)
            }
        }
    }

    fun onEvdevMotion(lx: Float, ly: Float, rx: Float, ry: Float, rt: Float, hatX: Int, hatY: Int) {
        leftStickX = applyDeadzone(lx)
        leftStickY = applyDeadzone(ly)
        rightStickX = applyDeadzone(rx)
        rightStickY = applyDeadzone(ry)

        if (!isRtPressed && rt > 0.55f) {
            mainHandler.post { beginRtClick() }
        } else if (isRtPressed && rt < 0.30f) {
            mainHandler.post { endRtClick() }
        }

        if (hatX != lastHatX) {
            val dir = hatX
            lastHatX = hatX
            if (dir == -1) mainHandler.post { handleDpad(-1, 0, KeyEvent.KEYCODE_DPAD_LEFT) }
            if (dir == 1) mainHandler.post { handleDpad(1, 0, KeyEvent.KEYCODE_DPAD_RIGHT) }
        }
        if (hatY != lastHatY) {
            val dir = hatY
            lastHatY = hatY
            if (dir == -1) mainHandler.post { handleDpad(0, -1, KeyEvent.KEYCODE_DPAD_UP) }
            if (dir == 1) mainHandler.post { handleDpad(0, 1, KeyEvent.KEYCODE_DPAD_DOWN) }
        }
    }

    // ==================== FALLBACK: ACTIVITY INPUT EVENTS ====================

    fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (evdevGrabActive) return true
        if (!isGamepadEvent(event) && !isNavKey(keyCode)) return false
        return handleKeyDownInternal(keyCode, event.repeatCount)
    }

    fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (evdevGrabActive) return true
        if (!isGamepadEvent(event) && !isNavKey(keyCode)) return false
        return handleKeyUpInternal(keyCode)
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (evdevGrabActive) return true
        if ((event.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK &&
            (event.source and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD
        ) {
            return false
        }
        val lx = event.getAxisValue(MotionEvent.AXIS_X)
        val ly = event.getAxisValue(MotionEvent.AXIS_Y)
        val rx = event.getAxisValue(MotionEvent.AXIS_Z)
        val ry = event.getAxisValue(MotionEvent.AXIS_RZ)
        val rt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        )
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
        onEvdevMotion(lx, ly, rx, ry, rt, hatX, hatY)
        return true
    }

    // ==================== UNIFIED BUTTON LOGIC ====================

    private fun handleKeyDownInternal(keyCode: Int, repeatCount: Int): Boolean {
        if (repeatCount > 0 && keyCode !in setOf(
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT
            )
        ) {
            return true
        }

        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_L1 -> {
                panelManager.focusPanelByDelta(-1)
                return true
            }
            KeyEvent.KEYCODE_BUTTON_R1 -> {
                panelManager.focusPanelByDelta(1)
                return true
            }
            KeyEvent.KEYCODE_BUTTON_THUMBR -> {
                onRecenterView()
                panelManager.showToast("视角已回正")
                return true
            }
            KeyEvent.KEYCODE_BUTTON_THUMBL -> {
                // LS press: toggle VR Soft Keyboard anytime
                panelManager.toggleSoftKeyboard()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_SELECT -> {
                panelManager.toggleOverview()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_START -> {
                if (startDownTime == 0L) {
                    startDownTime = SystemClock.uptimeMillis()
                    startLongPressTriggered = false
                    mainHandler.postDelayed(startLongPressRunnable, LONG_PRESS_START_MS)
                }
                return true
            }
            KeyEvent.KEYCODE_BUTTON_A -> {
                if (prefs.xboxABackBConfirm) handleBack() else handleConfirm()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_B -> {
                if (prefs.xboxABackBConfirm) handleConfirm() else handleBack()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_X -> {
                if (xDownTime == 0L) {
                    xDownTime = SystemClock.uptimeMillis()
                    xLongPressTriggered = false
                    if (panelManager.getFocusedPanel().type == PanelType.APP_SWITCHER) {
                        mainHandler.postDelayed(xLongPressRunnable, LONG_PRESS_X_MS)
                    }
                }
                return true
            }
            KeyEvent.KEYCODE_BUTTON_Y -> {
                handleYButton()
                return true
            }
            KeyEvent.KEYCODE_BUTTON_R2 -> {
                if (!isRtPressed) beginRtClick()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                handleDpad(0, -1, KeyEvent.KEYCODE_DPAD_UP)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                handleDpad(0, 1, KeyEvent.KEYCODE_DPAD_DOWN)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                handleDpad(-1, 0, KeyEvent.KEYCODE_DPAD_LEFT)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                handleDpad(1, 0, KeyEvent.KEYCODE_DPAD_RIGHT)
                return true
            }
        }
        return false
    }

    private fun handleKeyUpInternal(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_START -> {
                mainHandler.removeCallbacks(startLongPressRunnable)
                if (!startLongPressTriggered && startDownTime > 0L) {
                    panelManager.focusHome()
                }
                startDownTime = 0L
                startLongPressTriggered = false
                return true
            }
            KeyEvent.KEYCODE_BUTTON_X -> {
                mainHandler.removeCallbacks(xLongPressRunnable)
                if (!xLongPressTriggered && xDownTime > 0L) {
                    handleXShortPress()
                }
                xDownTime = 0L
                xLongPressTriggered = false
                return true
            }
            KeyEvent.KEYCODE_BUTTON_R2 -> {
                if (isRtPressed) endRtClick()
                return true
            }
        }
        return true
    }

    fun tick(dtSec: Float) {
        val activeTarget = if (panelManager.showSoftKeyboard) {
            panelManager.softKeyboardPanel
        } else {
            panelManager.getFocusedPanel()
        }

        // 1. Left stick moves virtual mouse cursor
        if (leftStickX != 0f || leftStickY != 0f) {
            val speed = 0.72f * prefs.cursorSensitivity
            activeTarget.cursorU = (activeTarget.cursorU + leftStickX * speed * dtSec).coerceIn(0f, 1f)
            activeTarget.cursorV = (activeTarget.cursorV + leftStickY * speed * dtSec).coerceIn(0f, 1f)

            if (isRtPressed && activeTarget.type == PanelType.THIRD_PARTY_APP && activeTarget.displayId >= 0) {
                val now = SystemClock.uptimeMillis()
                if (now - lastTouchInjectMs >= 16L) {
                    lastTouchInjectMs = now
                    val x = activeTarget.cursorU * activeTarget.widthPx
                    val y = activeTarget.cursorV * activeTarget.heightPx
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

        // 2. Right stick scrolling (disabled while Soft Keyboard is open)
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
            val kb = panelManager.softKeyboardPanel
            panelManager.builtinRenderer.clickAtNormalized(kb, kb.cursorU, kb.cursorV)
            return
        }
        val focused = panelManager.getFocusedPanel()
        if (panelManager.overviewMode) {
            panelManager.toggleOverview()
            return
        }
        if (focused.type != PanelType.THIRD_PARTY_APP) {
            panelManager.builtinRenderer.clickAtNormalized(focused, focused.cursorU, focused.cursorV)
        } else if (focused.displayId >= 0) {
            activeTouchDownTime = SystemClock.uptimeMillis()
            val x = focused.cursorU * focused.widthPx
            val y = focused.cursorV * focused.heightPx
            injectAsync {
                privilegeManager.service?.injectTouchEvent(
                    focused.displayId,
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
        val focused = panelManager.getFocusedPanel()
        if (focused.type == PanelType.THIRD_PARTY_APP && focused.displayId >= 0) {
            val x = focused.cursorU * focused.widthPx
            val y = focused.cursorV * focused.heightPx
            val downTime = activeTouchDownTime
            injectAsync {
                privilegeManager.service?.injectTouchEvent(
                    focused.displayId,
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
        val focused = panelManager.getFocusedPanel()
        if (focused.type != PanelType.THIRD_PARTY_APP) {
            panelManager.builtinRenderer.activateFocusedItem(focused)
        } else if (focused.displayId >= 0) {
            injectKeyTap(focused.displayId, KeyEvent.KEYCODE_DPAD_CENTER)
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
        if (panelManager.builtinRenderer.alphabetPickerOpen) {
            panelManager.builtinRenderer.alphabetPickerOpen = false
            panelManager.builtinRenderer.resetSelection(panelManager.appListPanel.id)
            panelManager.appListPanel.needsCanvasRedraw = true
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
        if (focused.type == PanelType.THIRD_PARTY_APP && focused.displayId >= 0) {
            injectKeyTap(focused.displayId, KeyEvent.KEYCODE_BACK)
        } else {
            panelManager.focusHome()
        }
    }

    private fun handleXShortPress() {
        if (panelManager.showSoftKeyboard) {
            // Quick Backspace on X while typing
            val target = panelManager.getFocusedPanel()
            if (target.type == PanelType.THIRD_PARTY_APP && target.displayId >= 0) {
                injectKeyTap(target.displayId, KeyEvent.KEYCODE_DEL)
            }
            return
        }
        val focused = panelManager.getFocusedPanel()
        when (focused.type) {
            PanelType.APP_LIST -> {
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
            PanelType.APP_SWITCHER -> {
                panelManager.showToast("提示：长按 X 键关闭并回收当前选中的应用")
            }
            PanelType.THIRD_PARTY_APP -> {
                if (focused.displayId >= 0) {
                    injectKeyTap(focused.displayId, KeyEvent.KEYCODE_MENU)
                }
            }
            else -> panelManager.focusPanel(panelManager.appSwitcherPanel)
        }
    }

    private fun handleYButton() {
        val focused = panelManager.getFocusedPanel()
        when (focused.type) {
            PanelType.APP_LIST -> {
                panelManager.builtinRenderer.appMenuTarget = null
                panelManager.builtinRenderer.alphabetPickerOpen = !panelManager.builtinRenderer.alphabetPickerOpen
                panelManager.builtinRenderer.resetSelection(focused.id)
                focused.needsCanvasRedraw = true
            }
            PanelType.THIRD_PARTY_APP -> {
                panelManager.toggleSoftKeyboard()
            }
            else -> {
                if (panelManager.showSoftKeyboard) {
                    panelManager.setSoftKeyboardVisible(false)
                }
            }
        }
    }

    private fun handleDpad(dCol: Int, dRow: Int, keyCode: Int) {
        if (panelManager.showSoftKeyboard) {
            panelManager.builtinRenderer.moveFocus(panelManager.softKeyboardPanel, dCol, dRow)
            return
        }
        if (panelManager.overviewMode) {
            if (dCol != 0) panelManager.focusPanelByDelta(dCol)
            if (dRow != 0) panelManager.focusPanelByDelta(dRow * 3)
            return
        }
        val focused = panelManager.getFocusedPanel()
        if (focused.type != PanelType.THIRD_PARTY_APP) {
            panelManager.builtinRenderer.moveFocus(focused, dCol, dRow)
        } else if (focused.displayId >= 0) {
            injectKeyTap(focused.displayId, keyCode)
        }
    }

    private fun performThirdPartyScroll(panel: VrPanel, rx: Float, ry: Float) {
        val did = panel.displayId
        val cx = panel.cursorU * panel.widthPx
        val cy = panel.cursorV * panel.heightPx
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
        KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_THUMBL,
        KeyEvent.KEYCODE_BUTTON_THUMBR,
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START
    )

    companion object {
        private const val DEADZONE = 0.16f
        private const val LONG_PRESS_START_MS = 500L
        private const val LONG_PRESS_X_MS = 600L
    }
}

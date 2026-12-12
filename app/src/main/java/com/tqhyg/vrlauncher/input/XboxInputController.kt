package com.tqhyg.vrlauncher.input

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import com.tqhyg.vrlauncher.data.ScrollMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.vr.PanelManager
import com.tqhyg.vrlauncher.vr.PanelType
import com.tqhyg.vrlauncher.vr.VrPanel
import kotlin.math.abs

/**
 * Captures and translates Bluetooth Xbox controller KeyEvents and MotionEvents
 * into VR panel navigation, virtual mouse cursor + RT click/drag, D-pad focus navigation,
 * right-stick scrolling, RS recenter, Select overview, and Start short/long press actions.
 */
class XboxInputController(
    private val prefs: VrPreferences,
    private val privilegeManager: PrivilegeManager,
    private val panelManager: PanelManager,
    private val onRecenterView: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    // Continuous analog stick states
    private var leftStickX = 0f
    private var leftStickY = 0f
    private var rightStickX = 0f
    private var rightStickY = 0f

    // Hat D-pad edge detection (many Bluetooth Xbox controllers report D-pad via AXIS_HAT_X/Y)
    private var lastHatX = 0
    private var lastHatY = 0

    // RT click/drag state
    @Volatile
    var isRtPressed: Boolean = false
        private set
    private var activeTouchDownTime: Long = 0L
    private var lastTouchInjectMs: Long = 0L

    // Right-stick swipe scroll state
    private var lastScrollInjectMs: Long = 0L

    // Start button long-press detection (>= 500ms => Notification & Control Center)
    private var startDownTime: Long = 0L
    private var startLongPressTriggered: Boolean = false
    private val startLongPressRunnable = Runnable {
        startLongPressTriggered = true
        panelManager.toggleControlCenter()
    }

    fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!isGamepadEvent(event) && !isNavKey(keyCode)) return false
        if (event.repeatCount > 0 && keyCode != KeyEvent.KEYCODE_DPAD_UP &&
            keyCode != KeyEvent.KEYCODE_DPAD_DOWN &&
            keyCode != KeyEvent.KEYCODE_DPAD_LEFT &&
            keyCode != KeyEvent.KEYCODE_DPAD_RIGHT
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
                // RS press -> recenter VR view forward!
                onRecenterView()
                panelManager.showToast("视角已回正")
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
                    mainHandler.postDelayed(startLongPressRunnable, LONG_PRESS_MS)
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
                handleMenu()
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

    fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (!isGamepadEvent(event) && !isNavKey(keyCode)) return false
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
            KeyEvent.KEYCODE_BUTTON_R2 -> {
                if (isRtPressed) endRtClick()
                return true
            }
        }
        return true
    }

    fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if ((event.source and InputDevice.SOURCE_JOYSTICK) != InputDevice.SOURCE_JOYSTICK &&
            (event.source and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD
        ) {
            return false
        }

        leftStickX = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_X))
        leftStickY = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Y))

        // Right stick on Xbox Bluetooth controllers maps to AXIS_Z / AXIS_RZ
        rightStickX = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_Z))
        rightStickY = applyDeadzone(event.getAxisValue(MotionEvent.AXIS_RZ))

        // RT trigger (AXIS_RTRIGGER or AXIS_GAS)
        val rt = maxOf(
            event.getAxisValue(MotionEvent.AXIS_RTRIGGER),
            event.getAxisValue(MotionEvent.AXIS_GAS)
        )
        if (!isRtPressed && rt > 0.55f) {
            beginRtClick()
        } else if (isRtPressed && rt < 0.30f) {
            endRtClick()
        }

        // Hat D-pad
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
            if (hatX == -1) handleDpad(-1, 0, KeyEvent.KEYCODE_DPAD_LEFT)
            if (hatX == 1) handleDpad(1, 0, KeyEvent.KEYCODE_DPAD_RIGHT)
            lastHatX = hatX
        }
        if (hatY != lastHatY) {
            if (hatY == -1) handleDpad(0, -1, KeyEvent.KEYCODE_DPAD_UP)
            if (hatY == 1) handleDpad(0, 1, KeyEvent.KEYCODE_DPAD_DOWN)
            lastHatY = hatY
        }
        return true
    }

    /** Called every GL frame to move virtual cursor, drag while RT held, and scroll via right stick. */
    fun tick(dtSec: Float) {
        val focused = panelManager.getFocusedPanel()

        // 1. Left stick moves virtual mouse cursor
        if (leftStickX != 0f || leftStickY != 0f) {
            val speed = 0.72f * prefs.cursorSensitivity
            focused.cursorU = (focused.cursorU + leftStickX * speed * dtSec).coerceIn(0f, 1f)
            focused.cursorV = (focused.cursorV + leftStickY * speed * dtSec).coerceIn(0f, 1f)

            // If RT is held on a 3rd-party app, send ACTION_MOVE for smooth dragging
            if (isRtPressed && focused.type == PanelType.THIRD_PARTY_APP && focused.displayId >= 0) {
                val now = SystemClock.uptimeMillis()
                if (now - lastTouchInjectMs >= 16L) {
                    lastTouchInjectMs = now
                    val x = focused.cursorU * focused.widthPx
                    val y = focused.cursorV * focused.heightPx
                    injectAsync {
                        privilegeManager.service?.injectTouchEvent(
                            focused.displayId,
                            MotionEvent.ACTION_MOVE,
                            x,
                            y,
                            activeTouchDownTime
                        )
                    }
                }
            }
        }

        // 2. Right stick scrolling
        if (rightStickY != 0f || rightStickX != 0f) {
            val now = SystemClock.uptimeMillis()
            if (focused.type != PanelType.THIRD_PARTY_APP) {
                if (abs(rightStickY) > 0.01f) {
                    panelManager.builtinRenderer.scrollPanel(focused, rightStickY * 620f * prefs.scrollSpeed * dtSec)
                }
            } else if (focused.displayId >= 0 && now - lastScrollInjectMs >= 70L) {
                lastScrollInjectMs = now
                performThirdPartyScroll(focused, rightStickX, rightStickY)
            }
        }
    }

    private fun beginRtClick() {
        isRtPressed = true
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

    private fun handleMenu() {
        val focused = panelManager.getFocusedPanel()
        if (focused.type == PanelType.THIRD_PARTY_APP && focused.displayId >= 0) {
            injectKeyTap(focused.displayId, KeyEvent.KEYCODE_MENU)
        } else {
            panelManager.focusPanel(panelManager.appSwitcherPanel)
        }
    }

    private fun handleDpad(dCol: Int, dRow: Int, keyCode: Int) {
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
            // Short synthetic swipe gesture around cursor (far wider compatibility across Android apps)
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
        KeyEvent.KEYCODE_BUTTON_R2, KeyEvent.KEYCODE_BUTTON_THUMBR,
        KeyEvent.KEYCODE_BUTTON_SELECT, KeyEvent.KEYCODE_BUTTON_START
    )

    companion object {
        private const val DEADZONE = 0.16f
        private const val LONG_PRESS_MS = 500L
    }
}

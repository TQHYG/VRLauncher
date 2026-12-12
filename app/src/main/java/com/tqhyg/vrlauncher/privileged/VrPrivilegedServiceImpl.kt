package com.tqhyg.vrlauncher.privileged

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Core privileged implementation of IVrPrivilegedService.
 * Runs inside either Shizuku/Sui UserService (UID 2000/0) or libsu RootService (UID 0).
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
class VrPrivilegedServiceImpl(private val context: Context?) : IVrPrivilegedService.Stub() {

    private val virtualDisplays = ConcurrentHashMap<Int, VirtualDisplay>()
    private val evdevGrabber = EvdevGamepadGrabber()

    private var cachedInputManager: Any? = null
    private var cachedInjectMethod: Method? = null
    private var cachedSetDisplayIdMethod: Method? = null

    override fun getUid(): Int = Process.myUid()

    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface
    ): Int {
        val ctx = resolveContext() ?: run {
            Log.e(TAG, "Cannot resolve Context for VirtualDisplay creation")
            return -1
        }
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return -1

        // Intentionally OMIT VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL (1 << 8)
        // so that releasing a VirtualDisplay preserves running apps and moves them to default display.
        val baseFlags =
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
                VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH or
                VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT

        // Do NOT set VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP (1 << 11):
        // Putting virtual displays in a separate DisplayGroup leaves them in STATE_OFF (mCurrentLayerStack=-1)
        // on Android 14-16 / ColorOS 16, causing SurfaceFlinger to never composite frames (black screen).
        // Keeping them in Display Group 0 inherits Display 0's STATE_ON automatically.
        val fullTrustedFlags =
            baseFlags or
                VIRTUAL_DISPLAY_FLAG_TRUSTED or
                VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED

        val flagAttempts = listOf(
            fullTrustedFlags,
            baseFlags or VIRTUAL_DISPLAY_FLAG_TRUSTED,
            baseFlags
        )

        for (flags in flagAttempts) {
            try {
                val vd = dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
                if (vd != null) {
                    val displayId = vd.display.displayId
                    virtualDisplays[displayId] = vd
                    Log.i("VRLauncherDiag", "Created VirtualDisplay '$name' id=$displayId (${width}x$height@$dpi) flags=0x${flags.toString(16)} uid=${Process.myUid()}")
                    return displayId
                }
            } catch (se: SecurityException) {
                Log.w("VRLauncherDiag", "createVirtualDisplay rejected flags=0x${flags.toString(16)}: ${se.message}")
            } catch (t: Throwable) {
                Log.e(TAG, "createVirtualDisplay failed with flags=0x${flags.toString(16)}", t)
            }
        }
        return -1
    }

    override fun releaseVirtualDisplay(displayId: Int, killPackage: String?) {
        // If closing/killing an app, force-stop BEFORE releasing the VirtualDisplay!
        // Otherwise Android moves the still-alive Activity to Display 0 (flashing over VRSpaceActivity).
        if (!killPackage.isNullOrBlank()) {
            execShell("am force-stop $killPackage")
            try { Thread.sleep(60) } catch (_: InterruptedException) {}
        }
        val vd = virtualDisplays.remove(displayId)
        try {
            vd?.release()
            Log.i(TAG, "Released VirtualDisplay id=$displayId (killPackage=$killPackage)")
        } catch (t: Throwable) {
            Log.e(TAG, "Error releasing VirtualDisplay id=$displayId", t)
        }
    }

    override fun getDisplayRotation(displayId: Int): Int {
        val vd = virtualDisplays[displayId] ?: return 0
        return runCatching { vd.display?.rotation ?: 0 }.getOrDefault(0)
    }

    override fun setDisplayImePolicy(displayId: Int, policy: Int): Boolean {
        // Policy: 0 = LOCAL (render IME inside virtual display), 1 = FALLBACK (Display 0), 2 = HIDE
        val reflected = runCatching {
            val wmg = Class.forName("android.view.WindowManagerGlobal")
            val wm = wmg.getMethod("getWindowManagerService").invoke(null) ?: return@runCatching false
            val m = wm.javaClass.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            m.invoke(wm, displayId, policy)
            true
        }.getOrDefault(false)
        if (reflected) {
            Log.i("VRLauncherDiag", "setDisplayImePolicy(display=$displayId, policy=$policy) via IWindowManager OK")
            return true
        }
        val mode = when (policy) {
            0 -> "local"
            2 -> "hide"
            else -> "fallback"
        }
        val ok = execShell("wm set-display-ime-policy $displayId $mode")
        Log.i("VRLauncherDiag", "setDisplayImePolicy(display=$displayId, mode=$mode) via wm shell ok=$ok")
        return ok
    }

    override fun releaseAllVirtualDisplaysKeepApps() {
        val ids = virtualDisplays.keys().toList()
        for (id in ids) {
            releaseVirtualDisplay(id, null)
        }
    }

    override fun launchAppOnDisplay(packageName: String, activityName: String, displayId: Int): Boolean {
        val componentArg = "$packageName/$activityName"
        val cmd = "am start --display $displayId -n $componentArg -f 0x10200000 2>&1"
        val out = execShellOutput(cmd)
        Log.i("VRLauncherDiag", "launchAppOnDisplay cmd=[$cmd] out=[${out.trim()}]")
        if (out.isNotEmpty() && !out.contains("Error") && !out.contains("Exception")) {
            return true
        }
        return try {
            val ctx = resolveContext() ?: return false
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setComponent(ComponentName(packageName, activityName))
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            }
            val options = ActivityOptions.makeBasic()
            options.launchDisplayId = displayId
            ctx.startActivity(intent, options.toBundle())
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Fallback launchAppOnDisplay failed for $packageName on display $displayId", t)
            false
        }
    }

    override fun injectTouchEvent(
        displayId: Int,
        action: Int,
        x: Float,
        y: Float,
        downTime: Long
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val effectiveDownTime = if (downTime > 0L) downTime else now
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
            size = 0.05f
        })
        val event = MotionEvent.obtain(
            effectiveDownTime,
            now,
            action,
            1,
            props,
            coords,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
        return try {
            injectInputEventForDisplay(event, displayId)
        } finally {
            event.recycle()
        }
    }

    override fun injectKeyEvent(displayId: Int, keyCode: Int, action: Int): Boolean {
        return injectKeyEventWithMeta(displayId, keyCode, action, 0)
    }

    override fun injectKeyEventWithMeta(
        displayId: Int,
        keyCode: Int,
        action: Int,
        metaState: Int
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val event = KeyEvent(
            now,
            now,
            action,
            keyCode,
            0,
            metaState,
            -1,
            0,
            KeyEvent.FLAG_FROM_SYSTEM,
            InputDevice.SOURCE_KEYBOARD or InputDevice.SOURCE_DPAD
        )
        return injectInputEventForDisplay(event, displayId)
    }

    override fun injectScrollEvent(
        displayId: Int,
        x: Float,
        y: Float,
        vScroll: Float,
        hScroll: Float
    ): Boolean {
        val now = SystemClock.uptimeMillis()
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            setAxisValue(MotionEvent.AXIS_VSCROLL, vScroll)
            setAxisValue(MotionEvent.AXIS_HSCROLL, hScroll)
        })
        val event = MotionEvent.obtain(
            now,
            now,
            MotionEvent.ACTION_SCROLL,
            1,
            props,
            coords,
            0,
            0,
            1.0f,
            1.0f,
            0,
            0,
            InputDevice.SOURCE_MOUSE,
            0
        )
        return try {
            injectInputEventForDisplay(event, displayId)
        } finally {
            event.recycle()
        }
    }

    override fun startGamepadGrab(callback: IGamepadCallback?): Boolean {
        if (callback == null) return false
        return evdevGrabber.start(callback)
    }

    override fun stopGamepadGrab() {
        evdevGrabber.stop()
    }

    override fun isImeVisible(): Boolean {
        val out = execShellOutput("dumpsys input_method | grep -m 1 mInputShown")
        return out.contains("mInputShown=true")
    }

    override fun isWifiEnabled(): Boolean {
        val out = execShellOutput("settings get global wifi_on").trim()
        return out == "1" || out == "2"
    }

    override fun isBluetoothEnabled(): Boolean {
        val out = execShellOutput("settings get global bluetooth_on").trim()
        return out == "1"
    }

    override fun setWifiEnabled(enabled: Boolean): Boolean =
        execShell("svc wifi ${if (enabled) "enable" else "disable"}")

    override fun setBluetoothEnabled(enabled: Boolean): Boolean =
        execShell("svc bluetooth ${if (enabled) "enable" else "disable"}")

    override fun setBrightness(level0To255: Int): Boolean {
        val clamped = level0To255.coerceIn(10, 255)
        return execShell("settings put system screen_brightness $clamped")
    }

    override fun adjustMediaVolume(deltaSteps: Int): Boolean {
        val keyCode = if (deltaSteps >= 0) KeyEvent.KEYCODE_VOLUME_UP else KeyEvent.KEYCODE_VOLUME_DOWN
        var ok = true
        repeat(kotlin.math.abs(deltaSteps).coerceIn(1, 5)) {
            ok = ok && injectKeyEvent(0, keyCode, KeyEvent.ACTION_DOWN)
            ok = ok && injectKeyEvent(0, keyCode, KeyEvent.ACTION_UP)
        }
        return ok
    }

    override fun destroy() {
        evdevGrabber.stop()
        releaseAllVirtualDisplaysKeepApps()
    }

    private fun injectInputEventForDisplay(event: InputEvent, displayId: Int): Boolean {
        return try {
            ensureInputManager()
            val im = cachedInputManager ?: return false
            val inject = cachedInjectMethod ?: return false
            cachedSetDisplayIdMethod?.invoke(event, displayId)
            (inject.invoke(im, event, INJECT_INPUT_EVENT_MODE_ASYNC) as? Boolean) ?: false
        } catch (t: Throwable) {
            Log.e(TAG, "injectInputEvent failed for display=$displayId", t)
            false
        }
    }

    private fun ensureInputManager() {
        if (cachedInputManager != null && cachedInjectMethod != null) return
        if (cachedSetDisplayIdMethod == null) {
            cachedSetDisplayIdMethod = runCatching {
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            }.getOrNull()
        }

        val candidateClasses = if (Build.VERSION.SDK_INT >= 34) {
            listOf("android.hardware.input.InputManagerGlobal", "android.hardware.input.InputManager")
        } else {
            listOf("android.hardware.input.InputManager", "android.hardware.input.InputManagerGlobal")
        }

        for (className in candidateClasses) {
            try {
                val clazz = Class.forName(className)
                val instance = clazz.getMethod("getInstance").invoke(null) ?: continue
                val method = clazz.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                cachedInputManager = instance
                cachedInjectMethod = method
                return
            } catch (_: Throwable) {
            }
        }
    }

    private fun resolveContext(): Context? {
        if (context != null) return context
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
            (atClass.getMethod("getSystemContext").invoke(currentAt) as? Context)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to obtain systemContext via ActivityThread", t)
            null
        }
    }

    private fun execShell(command: String): Boolean {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            process.waitFor() == 0
        } catch (t: Throwable) {
            Log.e(TAG, "Shell command failed: $command", t)
            false
        }
    }

    private fun execShellOutput(command: String): String {
        return try {
            val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val text = reader.readText()
            process.waitFor()
            text
        } catch (_: Throwable) {
            ""
        }
    }

    companion object {
        private const val TAG = "VrPrivilegedService"
        private const val INJECT_INPUT_EVENT_MODE_ASYNC = 0
        private const val VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT = 1 shl 7
        private const val VIRTUAL_DISPLAY_FLAG_TRUSTED = 1 shl 10
        private const val VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED = 1 shl 12
    }
}

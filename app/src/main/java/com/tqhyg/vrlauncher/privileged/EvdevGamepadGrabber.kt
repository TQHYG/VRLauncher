package com.tqhyg.vrlauncher.privileged

import android.util.Log
import androidx.annotation.Keep

/**
 * JNI wrapper for libvrlauncher_evdev.so.
 * Exclusively grabs Bluetooth Xbox/gamepad /dev/input/event* via EVIOCGRAB when running as Root
 * so focused 3rd-party VirtualDisplay apps can NEVER steal controller input from VRLauncher.
 */
@Keep
class EvdevGamepadGrabber {

    @Volatile
    private var callback: IGamepadCallback? = null

    fun start(cb: IGamepadCallback): Boolean {
        if (!loaded) return false
        callback = cb
        return runCatching { nativeStart(this) }.getOrDefault(false)
    }

    fun stop() {
        if (!loaded) return
        runCatching { nativeStop() }
        callback = null
    }

    @Keep
    fun onEvdevKey(keyCode: Int, action: Int) {
        runCatching { callback?.onGamepadKey(keyCode, action) }
    }

    @Keep
    fun onEvdevMotion(lx: Float, ly: Float, rx: Float, ry: Float, rt: Float, hatX: Int, hatY: Int) {
        runCatching { callback?.onGamepadMotion(lx, ly, rx, ry, rt, hatX, hatY) }
    }

    @Keep
    fun onEvdevGrabState(grabbed: Boolean, deviceName: String) {
        runCatching { callback?.onGamepadGrabStateChanged(grabbed, deviceName) }
    }

    private external fun nativeStart(listener: EvdevGamepadGrabber): Boolean
    private external fun nativeStop()

    companion object {
        private const val TAG = "EvdevGamepadGrabber"
        val loaded: Boolean = try {
            System.loadLibrary("vrlauncher_evdev")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not load libvrlauncher_evdev: ${t.message}")
            false
        }
    }
}

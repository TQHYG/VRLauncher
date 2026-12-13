package com.tqhyg.vrlauncher.privileged

import android.util.Log
import androidx.annotation.Keep

@Keep
class EvdevGamepadGrabber {

    @Volatile
    private var callback: IGamepadCallback? = null

    fun start(cb: IGamepadCallback): Boolean {
        if (!loaded) return false
        callback = cb
        return runCatching { nativeStart(this) }.getOrDefault(false)
    }

    fun setPassthrough(passthrough: Boolean, homeLinuxCode: Int = 316, startLinuxCode: Int = 315): Boolean {
        if (!loaded) return false
        return runCatching { nativeSetPassthrough(passthrough, homeLinuxCode, startLinuxCode) }.getOrDefault(false)
    }

    fun stop() {
        if (!loaded) return
        runCatching { nativeStop() }
        callback = null
    }

    @Keep
    fun onRawEvdevKey(linuxCode: Int, value: Int) {
        runCatching { callback?.onRawEvdevKey(linuxCode, value) }
    }

    @Keep
    fun onRawEvdevAxis(linuxCode: Int, normCentered: Float, normTrigger: Float, rawValue: Int) {
        runCatching { callback?.onRawEvdevAxis(linuxCode, normCentered, normTrigger, rawValue) }
    }

    @Keep
    fun onEvdevGrabState(grabbed: Boolean, deviceName: String) {
        runCatching { callback?.onGamepadGrabStateChanged(grabbed, deviceName) }
    }

    private external fun nativeStart(listener: EvdevGamepadGrabber): Boolean
    private external fun nativeSetPassthrough(passthrough: Boolean, homeLinuxCode: Int, startLinuxCode: Int): Boolean
    private external fun nativeStop()

    companion object {
        private const val TAG = "EvdevGamepadGrabber"
        const val RECLAIM_TRIGGER_CODE = -100
        val loaded: Boolean = try {
            System.loadLibrary("vrlauncher_evdev")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Could not load libvrlauncher_evdev: ${t.message}")
            false
        }
    }
}

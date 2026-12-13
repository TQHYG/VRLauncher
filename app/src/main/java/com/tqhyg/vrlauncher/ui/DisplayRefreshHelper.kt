package com.tqhyg.vrlauncher.ui

import android.app.Activity
import android.os.Build
import android.view.Display
import android.view.Surface
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Enumerates system display refresh rate tiers and locks high refresh rate on
 * WindowManager (preferredDisplayModeId / preferredRefreshRate),
 * Surface (FRAME_RATE_COMPATIBILITY_DEFAULT + CHANGE_FRAME_RATE_ALWAYS),
 * and Android 15/16 ARR View frame rate voting (View.setRequestedFrameRate)
 * for ColorOS / HyperOS / OriginOS / AOSP LTPO compatibility.
 */
object DisplayRefreshHelper {

    fun getSupportedRefreshRates(activity: Activity): List<Int> {
        val display = resolveDisplay(activity) ?: return listOf(60)
        val cur = display.mode
        val modes = display.supportedModes.filter {
            it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight
        }.ifEmpty { display.supportedModes.toList() }

        val rates = modes
            .map { it.refreshRate.roundToInt() }
            .filter { it in 24..240 }
            .distinct()
            .sorted()

        return rates.ifEmpty { listOf(cur.refreshRate.roundToInt().coerceIn(60, 240)) }
    }

    /**
     * Applies user-selected refresh rate (0 = highest available) to the Activity Window,
     * Android 15/16 View ARR vote, and GLSurfaceView Surface.
     * Always re-applies WindowManager attributes so OEM DisplayModeDirector receives a fresh vote.
     */
    fun applyWindowAndSurfaceRefreshRate(
        activity: Activity,
        requestedHz: Int,
        surface: Surface? = null,
        targetView: View? = null
    ): Float {
        val display = resolveDisplay(activity) ?: return 60f
        val cur = display.mode
        val sameResModes = display.supportedModes.filter {
            it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight
        }.ifEmpty { display.supportedModes.toList() }

        val targetMode: Display.Mode = if (requestedHz <= 0) {
            sameResModes.maxByOrNull { it.refreshRate } ?: cur
        } else {
            sameResModes.minByOrNull { abs(it.refreshRate - requestedHz.toFloat()) } ?: cur
        }

        val lp = activity.window.attributes
        lp.preferredDisplayModeId = targetMode.modeId
        lp.preferredRefreshRate = targetMode.refreshRate
        activity.window.attributes = lp

        if (Build.VERSION.SDK_INT >= 35) {
            runCatching {
                activity.window.decorView.requestedFrameRate = targetMode.refreshRate
                targetView?.requestedFrameRate = targetMode.refreshRate
            }
        }

        applySurfaceFrameRate(surface, targetMode.refreshRate)
        return targetMode.refreshRate
    }

    fun applySurfaceFrameRate(surface: Surface?, refreshRateHz: Float) {
        if (surface == null || !surface.isValid || refreshRateHz <= 0f) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                surface.setFrameRate(
                    refreshRateHz,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                    Surface.CHANGE_FRAME_RATE_ALWAYS
                )
            } else {
                surface.setFrameRate(
                    refreshRateHz,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                )
            }
        }
    }

    private fun resolveDisplay(activity: Activity): Display? {
        return runCatching { activity.display }.getOrNull()
    }
}

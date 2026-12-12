package com.tqhyg.vrlauncher.vr

import android.content.Context

/**
 * JNI wrapper around Google Cardboard OSS SDK (libGfxPluginCardboard.so).
 */
class CardboardNative(context: Context) {

    private var handle: Long = 0L

    init {
        handle = nativeCreate(context)
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        if (handle != 0L) nativeOnSurfaceChanged(handle, width, height)
    }

    fun pause() {
        if (handle != 0L) nativePause(handle)
    }

    fun resume() {
        if (handle != 0L) nativeResume(handle)
    }

    fun recenter() {
        if (handle != 0L) nativeRecenter(handle)
    }

    fun getHeadPose(outPos3: FloatArray, outQuat4: FloatArray): Boolean {
        return handle != 0L && nativeGetHeadPose(handle, outPos3, outQuat4)
    }

    fun getEyeMatrices(
        eye: Int,
        zNear: Float,
        zFar: Float,
        outEyeFromHead16: FloatArray,
        outProjection16: FloatArray
    ): Boolean {
        return handle != 0L && nativeGetEyeMatrices(
            handle, eye, zNear, zFar, outEyeFromHead16, outProjection16
        )
    }

    fun renderEyeToDisplay(leftTexId: Int, rightTexId: Int) {
        if (handle != 0L) nativeRenderEyeToDisplay(handle, leftTexId, rightTexId)
    }

    fun destroy() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(context: Context): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeOnSurfaceChanged(handle: Long, width: Int, height: Int)
    private external fun nativePause(handle: Long)
    private external fun nativeResume(handle: Long)
    private external fun nativeRecenter(handle: Long)
    private external fun nativeScanQrCode()
    private external fun nativeGetHeadPose(
        handle: Long,
        outPosition3: FloatArray,
        outQuat4: FloatArray
    ): Boolean

    private external fun nativeGetEyeMatrices(
        handle: Long,
        eye: Int,
        zNear: Float,
        zFar: Float,
        outEyeFromHead16: FloatArray,
        outProjection16: FloatArray
    ): Boolean

    private external fun nativeRenderEyeToDisplay(
        handle: Long,
        leftTexId: Int,
        rightTexId: Int
    )

    companion object {
        init {
            System.loadLibrary("vrlauncher_cardboard")
        }

        fun launchQrCodeScanner() {
            // Static helper invokes native CardboardQrCode_scanQrCodeAndSaveDeviceParams()
            // Requires Cardboard_initializeAndroid to have been called first.
            nativeScanQrCodeStatic()
        }

        @JvmStatic
        private external fun nativeScanQrCodeStatic()
    }
}

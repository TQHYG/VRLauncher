package com.tqhyg.vrlauncher.privileged

import android.content.Context
import androidx.annotation.Keep

@Keep
class VrShizukuService : IVrPrivilegedService.Stub {

    private val impl: VrPrivilegedServiceImpl

    constructor() {
        impl = VrPrivilegedServiceImpl(null)
    }

    constructor(context: Context) {
        impl = VrPrivilegedServiceImpl(context)
    }

    override fun getUid(): Int = impl.uid
    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        refreshRateHz: Float,
        surface: android.view.Surface
    ): Int = impl.createVirtualDisplay(name, width, height, dpi, refreshRateHz, surface)

    override fun releaseVirtualDisplay(displayId: Int, killPackage: String?) =
        impl.releaseVirtualDisplay(displayId, killPackage)

    override fun releaseAllVirtualDisplaysKeepApps() = impl.releaseAllVirtualDisplaysKeepApps()

    override fun removeAppFromRecentsAndKill(packageName: String?) =
        impl.removeAppFromRecentsAndKill(packageName)

    override fun hasActiveActivityOnDisplay(displayId: Int): Boolean =
        impl.hasActiveActivityOnDisplay(displayId)

    override fun launchAppOnDisplay(packageName: String, activityName: String, displayId: Int): Boolean =
        impl.launchAppOnDisplay(packageName, activityName, displayId)

    override fun injectTouchEvent(displayId: Int, action: Int, x: Float, y: Float, downTime: Long): Boolean =
        impl.injectTouchEvent(displayId, action, x, y, downTime)

    override fun injectKeyEvent(displayId: Int, keyCode: Int, action: Int): Boolean =
        impl.injectKeyEvent(displayId, keyCode, action)

    override fun injectKeyEventWithMeta(displayId: Int, keyCode: Int, action: Int, metaState: Int): Boolean =
        impl.injectKeyEventWithMeta(displayId, keyCode, action, metaState)

    override fun injectScrollEvent(displayId: Int, x: Float, y: Float, vScroll: Float, hScroll: Float): Boolean =
        impl.injectScrollEvent(displayId, x, y, vScroll, hScroll)

    override fun injectRawKeyEvent(displayId: Int, event: android.view.KeyEvent?): Boolean =
        impl.injectRawKeyEvent(displayId, event)

    override fun injectRawMotionEvent(displayId: Int, event: android.view.MotionEvent?): Boolean =
        impl.injectRawMotionEvent(displayId, event)

    override fun startGamepadGrab(callback: IGamepadCallback?): Boolean =
        impl.startGamepadGrab(callback)

    override fun setGamepadPassthrough(passthrough: Boolean, homeLinuxCode: Int, startLinuxCode: Int): Boolean =
        impl.setGamepadPassthrough(passthrough, homeLinuxCode, startLinuxCode)

    override fun stopGamepadGrab() = impl.stopGamepadGrab()

    override fun getDisplayRotation(displayId: Int): Int = impl.getDisplayRotation(displayId)
    override fun setDisplayImePolicy(displayId: Int, policy: Int): Boolean = impl.setDisplayImePolicy(displayId, policy)

    override fun isImeVisible(): Boolean = impl.isImeVisible()
    override fun isWifiEnabled(): Boolean = impl.isWifiEnabled()
    override fun isBluetoothEnabled(): Boolean = impl.isBluetoothEnabled()
    override fun setWifiEnabled(enabled: Boolean): Boolean = impl.setWifiEnabled(enabled)
    override fun setBluetoothEnabled(enabled: Boolean): Boolean = impl.setBluetoothEnabled(enabled)
    override fun setBrightness(level0To255: Int): Boolean = impl.setBrightness(level0To255)
    override fun adjustMediaVolume(deltaSteps: Int): Boolean = impl.adjustMediaVolume(deltaSteps)
    override fun setVrToastLeaseUntil(epochMs: Long): Boolean = impl.setVrToastLeaseUntil(epochMs)

    override fun destroy() {
        impl.destroy()
        System.exit(0)
    }
}

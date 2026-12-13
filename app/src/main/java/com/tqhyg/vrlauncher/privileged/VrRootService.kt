package com.tqhyg.vrlauncher.privileged

import android.content.Intent
import android.os.IBinder
import com.topjohnwu.superuser.ipc.RootService

/**
 * Magisk / KernelSU RootService entry point powered by libsu.
 */
class VrRootService : RootService() {

    private var impl: VrPrivilegedServiceImpl? = null

    override fun onBind(intent: Intent): IBinder {
        val service = impl ?: VrPrivilegedServiceImpl(this).also { impl = it }
        return service.asBinder()
    }

    override fun onUnbind(intent: Intent): Boolean {
        impl?.stopGamepadGrab()
        impl?.releaseAllVirtualDisplaysKeepApps()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        impl?.destroy()
        impl = null
        super.onDestroy()
    }
}

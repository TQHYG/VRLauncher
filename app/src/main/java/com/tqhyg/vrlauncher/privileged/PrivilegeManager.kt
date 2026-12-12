package com.tqhyg.vrlauncher.privileged

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.util.Log
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.ipc.RootService
import com.tqhyg.vrlauncher.BuildConfig
import com.tqhyg.vrlauncher.data.PrivilegeBackend
import com.tqhyg.vrlauncher.data.VrPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import rikka.shizuku.Shizuku

enum class PrivilegeStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED_ROOT,
    CONNECTED_SHIZUKU_ROOT,
    CONNECTED_SHIZUKU_SHELL,
    ERROR
}

/**
 * Unified privilege coordinator supporting Magisk/KernelSU RootService and Shizuku/Sui UserService.
 */
class PrivilegeManager(private val context: Context) {

    private val prefs = VrPreferences(context)

    private val _status = MutableStateFlow(PrivilegeStatus.DISCONNECTED)
    val status: StateFlow<PrivilegeStatus> = _status

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    @Volatile
    var service: IVrPrivilegedService? = null
        private set

    private var boundViaRootService = false
    private var boundViaShizuku = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context.packageName, VrShizukuService::class.java.name))
            .daemon(false)
            .processNameSuffix("vr_priv_service")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val rootConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IVrPrivilegedService.Stub.asInterface(binder)
            service = svc
            boundViaRootService = true
            _status.value = PrivilegeStatus.CONNECTED_ROOT
            _lastError.value = null
            Log.i(TAG, "Connected via libsu RootService (uid=${runCatching { svc.uid }.getOrDefault(-1)})")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            boundViaRootService = false
            _status.value = PrivilegeStatus.DISCONNECTED
        }
    }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IVrPrivilegedService.Stub.asInterface(binder)
            service = svc
            boundViaShizuku = true
            val uid = runCatching { svc.uid }.getOrDefault(2000)
            _status.value = if (uid == 0) {
                PrivilegeStatus.CONNECTED_SHIZUKU_ROOT
            } else {
                PrivilegeStatus.CONNECTED_SHIZUKU_SHELL
            }
            _lastError.value = null
            Log.i(TAG, "Connected via Shizuku/Sui UserService (uid=$uid)")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            boundViaShizuku = false
            _status.value = PrivilegeStatus.DISCONNECTED
        }
    }

    fun isRootAvailable(): Boolean {
        return runCatching { Shell.getShell().isRoot }.getOrDefault(false)
    }

    fun isShizukuAvailable(): Boolean {
        return runCatching { Shizuku.pingBinder() }.getOrDefault(false)
    }

    fun hasShizukuPermission(): Boolean {
        return runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestShizukuPermission(requestCode: Int = 1001) {
        if (isShizukuAvailable() && !hasShizukuPermission()) {
            Shizuku.requestPermission(requestCode)
        }
    }

    fun connect() {
        if (service != null) return
        _status.value = PrivilegeStatus.CONNECTING
        _lastError.value = null

        val backend = prefs.privilegeBackend
        when (backend) {
            PrivilegeBackend.ROOT -> {
                if (!tryBindRootService()) {
                    _status.value = PrivilegeStatus.ERROR
                    _lastError.value = "未获取到 Magisk / KernelSU Root 权限"
                }
            }
            PrivilegeBackend.SHIZUKU -> {
                if (!tryBindShizuku()) {
                    _status.value = PrivilegeStatus.ERROR
                    _lastError.value = "Shizuku / Sui 未运行或未授权"
                }
            }
            PrivilegeBackend.AUTO -> {
                if (tryBindRootService()) return
                if (tryBindShizuku()) return
                _status.value = PrivilegeStatus.ERROR
                _lastError.value = "未检测到 Root (Magisk/KSU) 或已授权的 Shizuku/Sui"
            }
        }
    }

    private fun tryBindRootService(): Boolean {
        if (!isRootAvailable()) return false
        return try {
            val intent = Intent(context, VrRootService::class.java)
            RootService.bind(intent, rootConnection)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "RootService bind failed", t)
            false
        }
    }

    private fun tryBindShizuku(): Boolean {
        if (!hasShizukuPermission()) return false
        return try {
            Shizuku.bindUserService(userServiceArgs, shizukuConnection)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Shizuku bindUserService failed", t)
            false
        }
    }

    fun disconnect(releaseDisplaysKeepApps: Boolean = true) {
        if (releaseDisplaysKeepApps) {
            runCatching { service?.releaseAllVirtualDisplaysKeepApps() }
        }
        if (boundViaRootService) {
            runCatching { RootService.unbind(rootConnection) }
            boundViaRootService = false
        }
        if (boundViaShizuku) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, shizukuConnection, true) }
            boundViaShizuku = false
        }
        service = null
        _status.value = PrivilegeStatus.DISCONNECTED
    }

    companion object {
        private const val TAG = "PrivilegeManager"
    }
}

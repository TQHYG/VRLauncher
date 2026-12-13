package com.tqhyg.vrlauncher.privileged

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
 * Unified privilege coordinator supporting Magisk/KernelSU RootService and Shizuku/Sui UserService,
 * with automatic exponential-backoff restart/reconnection if the privileged service process crashes.
 */
class PrivilegeManager(private val context: Context) {

    private val prefs = VrPreferences(context)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _status = MutableStateFlow(PrivilegeStatus.DISCONNECTED)
    val status: StateFlow<PrivilegeStatus> = _status

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError

    /** Incremented whenever the service automatically recovers after an unexpected disconnect/crash. */
    private val _reconnectCount = MutableStateFlow(0)
    val reconnectCount: StateFlow<Int> = _reconnectCount

    @Volatile
    var service: IVrPrivilegedService? = null
        private set

    private var boundViaRootService = false
    private var boundViaShizuku = false

    @Volatile
    private var userRequestedDisconnect = false

    @Volatile
    private var hadUnexpectedDisconnect = false

    private var reconnectAttempts = 0
    private var linkedServiceBinder: IBinder? = null

    private val serviceDeathRecipient = IBinder.DeathRecipient {
        mainHandler.post {
            Log.w(TAG, "Privileged service binder died unexpectedly")
            handleUnexpectedDisconnect()
        }
    }

    private val reconnectRunnable = Runnable {
        if (userRequestedDisconnect || service != null) return@Runnable
        Log.i(TAG, "Auto-restarting privileged service (attempt $reconnectAttempts)...")
        connectInternal(isAutoReconnect = true)
    }

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(context.packageName, VrShizukuService::class.java.name))
            .daemon(false)
            .processNameSuffix("vr_priv_service")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private fun linkServiceBinder(binder: IBinder?) {
        unlinkServiceBinder()
        if (binder == null) return
        runCatching {
            binder.linkToDeath(serviceDeathRecipient, 0)
            linkedServiceBinder = binder
        }
    }

    private fun unlinkServiceBinder() {
        val b = linkedServiceBinder ?: return
        runCatching { b.unlinkToDeath(serviceDeathRecipient, 0) }
        linkedServiceBinder = null
    }

    private fun onConnectedCommon(binder: IBinder?, svc: IVrPrivilegedService, newStatus: PrivilegeStatus) {
        mainHandler.removeCallbacks(reconnectRunnable)
        linkServiceBinder(binder)
        service = svc
        _status.value = newStatus
        _lastError.value = null
        reconnectAttempts = 0
        if (hadUnexpectedDisconnect) {
            hadUnexpectedDisconnect = false
            _reconnectCount.value = _reconnectCount.value + 1
        }
    }

    private fun handleUnexpectedDisconnect() {
        if (userRequestedDisconnect) return
        unlinkServiceBinder()
        val wasRoot = boundViaRootService
        val wasShizuku = boundViaShizuku
        service = null
        boundViaRootService = false
        boundViaShizuku = false
        _status.value = PrivilegeStatus.DISCONNECTED
        hadUnexpectedDisconnect = true

        // Unbind stale connection so the next bind cleanly spawns a fresh privileged process
        if (wasRoot) {
            runCatching { RootService.unbind(rootConnection) }
        }
        if (wasShizuku) {
            runCatching { Shizuku.unbindUserService(userServiceArgs, shizukuConnection, true) }
        }
        scheduleAutoReconnect()
    }

    private fun scheduleAutoReconnect() {
        if (userRequestedDisconnect) return
        if (reconnectAttempts >= MAX_AUTO_RECONNECT_ATTEMPTS) {
            _status.value = PrivilegeStatus.ERROR
            _lastError.value = "特权服务多次重启失败，请返回检查 Root / Shizuku"
            return
        }
        reconnectAttempts++
        val delayMs = when (reconnectAttempts) {
            1 -> 600L
            2 -> 1200L
            3 -> 2500L
            else -> 4000L
        }
        Log.w(TAG, "Scheduling privileged service auto-restart in ${delayMs}ms (attempt $reconnectAttempts)")
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private val rootConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IVrPrivilegedService.Stub.asInterface(binder)
            boundViaRootService = true
            onConnectedCommon(binder, svc, PrivilegeStatus.CONNECTED_ROOT)
            Log.i(TAG, "Connected via libsu RootService (uid=${runCatching { svc.uid }.getOrDefault(-1)})")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "RootService disconnected")
            handleUnexpectedDisconnect()
        }
    }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IVrPrivilegedService.Stub.asInterface(binder)
            boundViaShizuku = true
            val uid = runCatching { svc.uid }.getOrDefault(2000)
            val newStatus = if (uid == 0) {
                PrivilegeStatus.CONNECTED_SHIZUKU_ROOT
            } else {
                PrivilegeStatus.CONNECTED_SHIZUKU_SHELL
            }
            onConnectedCommon(binder, svc, newStatus)
            Log.i(TAG, "Connected via Shizuku/Sui UserService (uid=$uid)")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Shizuku UserService disconnected")
            handleUnexpectedDisconnect()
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
        userRequestedDisconnect = false
        reconnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        connectInternal(isAutoReconnect = false)
    }

    private fun connectInternal(isAutoReconnect: Boolean) {
        if (service != null) return
        _status.value = PrivilegeStatus.CONNECTING
        _lastError.value = null

        val backend = prefs.privilegeBackend
        val initiated = when (backend) {
            PrivilegeBackend.ROOT -> tryBindRootService()
            PrivilegeBackend.SHIZUKU -> tryBindShizuku()
            PrivilegeBackend.AUTO -> tryBindRootService() || tryBindShizuku()
        }

        if (!initiated) {
            if (isAutoReconnect) {
                scheduleAutoReconnect()
            } else {
                _status.value = PrivilegeStatus.ERROR
                _lastError.value = when (backend) {
                    PrivilegeBackend.ROOT -> "未获取到 Magisk / KernelSU Root 权限"
                    PrivilegeBackend.SHIZUKU -> "Shizuku / Sui 未运行或未授权"
                    PrivilegeBackend.AUTO -> "未检测到 Root (Magisk/KSU) 或已授权的 Shizuku/Sui"
                }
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
        userRequestedDisconnect = true
        hadUnexpectedDisconnect = false
        mainHandler.removeCallbacks(reconnectRunnable)
        unlinkServiceBinder()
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
        private const val MAX_AUTO_RECONNECT_ATTEMPTS = 12
    }
}

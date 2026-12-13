package com.tqhyg.vrlauncher.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.input.GamepadMapping
import com.tqhyg.vrlauncher.input.XboxInputController
import com.tqhyg.vrlauncher.notification.VrNotificationListener
import com.tqhyg.vrlauncher.privileged.IGamepadCallback
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus
import com.tqhyg.vrlauncher.vr.CardboardNative
import com.tqhyg.vrlauncher.vr.MagYawDriftCorrector
import com.tqhyg.vrlauncher.vr.PanelManager
import com.tqhyg.vrlauncher.vr.VrSceneRenderer
import com.tqhyg.vrlauncher.xposed.VrToastContract
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class VrSpaceActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var themePalette: VrTheme
    private lateinit var gamepadMapping: GamepadMapping
    private lateinit var privilegeManager: PrivilegeManager
    private lateinit var cardboard: CardboardNative
    private lateinit var magYawCorrector: MagYawDriftCorrector
    private lateinit var panelManager: PanelManager
    private lateinit var inputController: XboxInputController
    private lateinit var glSurfaceView: GLSurfaceView

    private val leaseHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var isVrForeground = false
    private var toastReceiverRegistered = false
    @Volatile
    private var activeRefreshRateHz: Float = 60f

    private val toastLeaseRunnable = object : Runnable {
        override fun run() {
            if (!isVrForeground) return
            renewVrToastLeaseAsync()
            leaseHandler.postDelayed(this, VrToastContract.LEASE_RENEW_INTERVAL_MS)
        }
    }

    private val vrToastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != VrToastContract.ACTION_VR_TOAST) return
            val pkg = intent.getStringExtra(VrToastContract.EXTRA_PACKAGE).orEmpty()
            val text = intent.getStringExtra(VrToastContract.EXTRA_TEXT).orEmpty()
            val duration = intent.getIntExtra(VrToastContract.EXTRA_DURATION, 0)
            val isCustom = intent.getBooleanExtra(VrToastContract.EXTRA_IS_CUSTOM, false)
            panelManager.enqueueExternalToast(
                packageName = pkg,
                text = text,
                duration = duration,
                isCustomFallback = isCustom
            )
        }
    }

    private val gamepadCallback = object : IGamepadCallback.Stub() {
        override fun onRawEvdevKey(linuxCode: Int, value: Int) {
            inputController.onRawEvdevKey(linuxCode, value)
        }

        override fun onRawEvdevAxis(
            linuxCode: Int,
            normCentered: Float,
            normTrigger: Float,
            rawValue: Int
        ) {
            inputController.onRawEvdevAxis(linuxCode, normCentered, normTrigger, rawValue)
        }

        override fun onGamepadGrabStateChanged(grabbed: Boolean, deviceName: String?) {
            inputController.evdevGrabActive = grabbed
            panelManager.gamepadGrabbed = grabbed
            panelManager.topStatusBarPanel.needsCanvasRedraw = true
            if (grabbed && !deviceName.isNullOrBlank() && !panelManager.gamepadHandoverActive) {
                panelManager.showToast("手柄已连接：$deviceName")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterImmersiveFullscreen()

        prefs = VrPreferences(this)
        themePalette = VrTheme(this, prefs)
        gamepadMapping = GamepadMapping(this)
        privilegeManager = PrivilegeManager(this)
        cardboard = CardboardNative(this)
        cardboard.applyOpticsFromPrefs(prefs)
        magYawCorrector = MagYawDriftCorrector(this)

        val supportedRates = DisplayRefreshHelper.getSupportedRefreshRates(this)

        panelManager = PanelManager(
            context = this,
            prefs = prefs,
            theme = themePalette,
            privilegeManager = privilegeManager,
            supportedRefreshRates = supportedRates,
            onScanCardboardQr = {
                runOnUiThread {
                    CardboardNative.launchQrCodeScanner()
                }
            },
            onExitVr = {
                runOnUiThread { finish() }
            },
            onApplyWindowBrightness = { pct ->
                runOnUiThread { applyWindowBrightness(pct) }
            },
            onRefreshRateChanged = {
                runOnUiThread { applyHostRefreshRateLock() }
            }
        )

        inputController = XboxInputController(
            prefs = prefs,
            mapping = gamepadMapping,
            privilegeManager = privilegeManager,
            panelManager = panelManager,
            onRecenterView = {
                cardboard.recenter()
                magYawCorrector.reset()
            }
        )

        glSurfaceView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            preserveEGLContextOnPause = true
            setRenderer(VrSceneRenderer(cardboard, prefs, panelManager, inputController, magYawCorrector))
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            isFocusable = true
            isFocusableInTouchMode = true
        }
        glSurfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                applyHostRefreshRateLock()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                applyHostRefreshRateLock()
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
        setContentView(glSurfaceView)
        glSurfaceView.requestFocus()
        applyHostRefreshRateLock()

        panelManager.loadInstalledAppsAsync()
        privilegeManager.connect()

        lifecycleScope.launch {
            privilegeManager.status.collect { status ->
                panelManager.markAllBuiltinDirty()
                when (status) {
                    PrivilegeStatus.CONNECTED_ROOT,
                    PrivilegeStatus.CONNECTED_SHIZUKU_ROOT,
                    PrivilegeStatus.CONNECTED_SHIZUKU_SHELL -> {
                        if (isVrForeground) {
                            startExclusiveGamepadGrab()
                            renewVrToastLeaseAsync()
                        }
                    }
                    PrivilegeStatus.DISCONNECTED -> {
                        inputController.evdevGrabActive = false
                        panelManager.onPrivilegedServiceLost()
                    }
                    else -> {}
                }
            }
        }
        lifecycleScope.launch {
            privilegeManager.reconnectCount.collect { count ->
                if (count > 0 && isVrForeground) {
                    panelManager.showToast("特权服务已自动重启恢复")
                }
            }
        }
        lifecycleScope.launch {
            VrNotificationListener.notifications.collect {
                panelManager.controlCenterPanel.needsCanvasRedraw = true
            }
        }
    }

    private fun applyHostRefreshRateLock() {
        val surface = if (::glSurfaceView.isInitialized) glSurfaceView.holder?.surface else null
        val targetView = if (::glSurfaceView.isInitialized) glSurfaceView else null
        val effectiveHz = DisplayRefreshHelper.applyWindowAndSurfaceRefreshRate(
            activity = this,
            requestedHz = prefs.appRefreshRateHz,
            surface = surface,
            targetView = targetView
        )
        activeRefreshRateHz = effectiveHz
        cardboard.setDisplayRefreshRate(effectiveHz)
        if (::panelManager.isInitialized) {
            panelManager.activeHostRefreshRateHz = effectiveHz.roundToInt().coerceAtLeast(60)
        }
    }

    private fun startExclusiveGamepadGrab() {
        Thread {
            runCatching {
                privilegeManager.service?.startGamepadGrab(gamepadCallback)
            }
        }.start()
    }

    private fun stopExclusiveGamepadGrab() {
        inputController.evdevGrabActive = false
        panelManager.gamepadGrabbed = false
        Thread {
            runCatching {
                privilegeManager.service?.stopGamepadGrab()
            }
        }.start()
    }

    private fun renewVrToastLeaseAsync() {
        val until = System.currentTimeMillis() + VrToastContract.LEASE_DURATION_MS
        Thread {
            runCatching {
                privilegeManager.service?.setVrToastLeaseUntil(until)
            }
        }.start()
    }

    private fun clearVrToastLeaseAsync() {
        Thread {
            runCatching {
                privilegeManager.service?.setVrToastLeaseUntil(0L)
            }
        }.start()
    }

    private fun registerVrToastReceiver() {
        if (toastReceiverRegistered) return
        runCatching {
            ContextCompat.registerReceiver(
                this,
                vrToastReceiver,
                IntentFilter(VrToastContract.ACTION_VR_TOAST),
                ContextCompat.RECEIVER_EXPORTED
            )
            toastReceiverRegistered = true
        }
    }

    private fun unregisterVrToastReceiver() {
        if (!toastReceiverRegistered) return
        runCatching { unregisterReceiver(vrToastReceiver) }
        toastReceiverRegistered = false
    }

    override fun onResume() {
        super.onResume()
        isVrForeground = true
        enterImmersiveFullscreen()
        registerVrToastReceiver()
        leaseHandler.removeCallbacks(toastLeaseRunnable)
        leaseHandler.post(toastLeaseRunnable)

        applyHostRefreshRateLock()
        cardboard.applyOpticsFromPrefs(prefs)
        applyWindowBrightness(prefs.vrBrightnessPct)
        cardboard.resume()
        magYawCorrector.start()
        glSurfaceView.onResume()
        if (privilegeManager.service != null) {
            startExclusiveGamepadGrab()
        }
        panelManager.markAllBuiltinDirty()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            enterImmersiveFullscreen()
            applyHostRefreshRateLock()
        }
    }

    override fun onPause() {
        isVrForeground = false
        leaseHandler.removeCallbacks(toastLeaseRunnable)
        clearVrToastLeaseAsync()
        unregisterVrToastReceiver()
        panelManager.exitGamepadHandover(false)
        stopExclusiveGamepadGrab()
        glSurfaceView.onPause()
        magYawCorrector.stop()
        cardboard.pause()
        super.onPause()
    }

    override fun onDestroy() {
        isVrForeground = false
        leaseHandler.removeCallbacks(toastLeaseRunnable)
        clearVrToastLeaseAsync()
        unregisterVrToastReceiver()
        stopExclusiveGamepadGrab()
        magYawCorrector.stop()
        panelManager.releaseAllOnExit()
        cardboard.destroy()
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val handled = when (event.action) {
            KeyEvent.ACTION_DOWN -> inputController.onKeyDown(event.keyCode, event)
            KeyEvent.ACTION_UP -> inputController.onKeyUp(event.keyCode, event)
            else -> false
        }
        return if (handled) true else super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        if (inputController.onGenericMotionEvent(ev)) {
            return true
        }
        return super.dispatchGenericMotionEvent(ev)
    }

    private fun applyWindowBrightness(pct: Int) {
        val lp = window.attributes
        lp.screenBrightness = (pct / 100f).coerceIn(0.02f, 1.0f)
        window.attributes = lp
    }

    private fun enterImmersiveFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

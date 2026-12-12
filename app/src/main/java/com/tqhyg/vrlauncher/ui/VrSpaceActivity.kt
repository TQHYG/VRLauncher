package com.tqhyg.vrlauncher.ui

import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.input.XboxInputController
import com.tqhyg.vrlauncher.notification.VrNotificationListener
import com.tqhyg.vrlauncher.privileged.IGamepadCallback
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus
import com.tqhyg.vrlauncher.vr.CardboardNative
import com.tqhyg.vrlauncher.vr.PanelManager
import com.tqhyg.vrlauncher.vr.VrSceneRenderer
import kotlinx.coroutines.launch

/**
 * Fullscreen stereo VR desktop Activity powered by Google Cardboard OSS SDK.
 * Exclusively grabs Bluetooth Xbox controller via EVIOCGRAB (Root) so 3rd-party VirtualDisplay
 * apps can never steal controller ownership from VRLauncher.
 */
class VrSpaceActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var themePalette: VrTheme
    private lateinit var privilegeManager: PrivilegeManager
    private lateinit var cardboard: CardboardNative
    private lateinit var panelManager: PanelManager
    private lateinit var inputController: XboxInputController
    private lateinit var glSurfaceView: GLSurfaceView

    private val gamepadCallback = object : IGamepadCallback.Stub() {
        override fun onGamepadKey(keyCode: Int, action: Int) {
            inputController.onEvdevKey(keyCode, action)
        }

        override fun onGamepadMotion(
            lx: Float,
            ly: Float,
            rx: Float,
            ry: Float,
            rt: Float,
            hatX: Int,
            hatY: Int
        ) {
            inputController.onEvdevMotion(lx, ly, rx, ry, rt, hatX, hatY)
        }

        override fun onGamepadGrabStateChanged(grabbed: Boolean, deviceName: String?) {
            inputController.evdevGrabActive = grabbed
            panelManager.gamepadGrabbed = grabbed
            panelManager.topStatusBarPanel.needsCanvasRedraw = true
            if (grabbed && !deviceName.isNullOrBlank()) {
                panelManager.showToast("已独占接管手柄：$deviceName")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterImmersiveFullscreen()

        prefs = VrPreferences(this)
        themePalette = VrTheme(this, prefs)
        privilegeManager = PrivilegeManager(this)
        cardboard = CardboardNative(this)

        panelManager = PanelManager(
            context = this,
            prefs = prefs,
            theme = themePalette,
            privilegeManager = privilegeManager,
            onScanCardboardQr = {
                runOnUiThread {
                    CardboardNative.launchQrCodeScanner()
                }
            },
            onExitVr = {
                runOnUiThread { finish() }
            }
        )

        inputController = XboxInputController(
            prefs = prefs,
            privilegeManager = privilegeManager,
            panelManager = panelManager,
            onRecenterView = { cardboard.recenter() }
        )

        glSurfaceView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(3)
            preserveEGLContextOnPause = true
            setRenderer(VrSceneRenderer(cardboard, prefs, panelManager, inputController))
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            isFocusable = true
            isFocusableInTouchMode = true
        }
        setContentView(glSurfaceView)
        glSurfaceView.requestFocus()

        panelManager.loadInstalledAppsAsync()
        privilegeManager.connect()

        lifecycleScope.launch {
            privilegeManager.status.collect { status ->
                panelManager.markAllBuiltinDirty()
                if (status == PrivilegeStatus.CONNECTED_ROOT ||
                    status == PrivilegeStatus.CONNECTED_SHIZUKU_ROOT ||
                    status == PrivilegeStatus.CONNECTED_SHIZUKU_SHELL
                ) {
                    startExclusiveGamepadGrab()
                }
            }
        }
        lifecycleScope.launch {
            VrNotificationListener.notifications.collect {
                panelManager.controlCenterPanel.needsCanvasRedraw = true
            }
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

    override fun onResume() {
        super.onResume()
        enterImmersiveFullscreen()
        cardboard.resume()
        glSurfaceView.onResume()
        if (privilegeManager.service != null) {
            startExclusiveGamepadGrab()
        }
        panelManager.markAllBuiltinDirty()
    }

    override fun onPause() {
        // Release EVIOCGRAB while backgrounded so user can use controller outside VRLauncher
        stopExclusiveGamepadGrab()
        glSurfaceView.onPause()
        cardboard.pause()
        super.onPause()
    }

    override fun onDestroy() {
        stopExclusiveGamepadGrab()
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

    private fun enterImmersiveFullscreen() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

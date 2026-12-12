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
import com.tqhyg.vrlauncher.input.XboxInputController
import com.tqhyg.vrlauncher.notification.VrNotificationListener
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.vr.CardboardNative
import com.tqhyg.vrlauncher.vr.PanelManager
import com.tqhyg.vrlauncher.vr.VrSceneRenderer
import kotlinx.coroutines.launch

/**
 * Fullscreen stereo VR desktop Activity powered by Google Cardboard OSS SDK.
 * Captures Bluetooth Xbox controller input and renders VirtualDisplay panels in 3D space.
 */
class VrSpaceActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var privilegeManager: PrivilegeManager
    private lateinit var cardboard: CardboardNative
    private lateinit var panelManager: PanelManager
    private lateinit var inputController: XboxInputController
    private lateinit var glSurfaceView: GLSurfaceView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterImmersiveFullscreen()

        prefs = VrPreferences(this)
        privilegeManager = PrivilegeManager(this)
        cardboard = CardboardNative(this)

        panelManager = PanelManager(
            context = this,
            prefs = prefs,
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
            privilegeManager.status.collect {
                panelManager.markAllBuiltinDirty()
            }
        }
        lifecycleScope.launch {
            VrNotificationListener.notifications.collect {
                panelManager.controlCenterPanel.needsCanvasRedraw = true
            }
        }
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveFullscreen()
        cardboard.resume()
        glSurfaceView.onResume()
        panelManager.markAllBuiltinDirty()
    }

    override fun onPause() {
        glSurfaceView.onPause()
        cardboard.pause()
        super.onPause()
    }

    override fun onDestroy() {
        // Release all VirtualDisplays cleanly while preserving running apps outside VRLauncher!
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

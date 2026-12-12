package com.tqhyg.vrlauncher.vr

import android.graphics.SurfaceTexture
import android.view.Surface
import com.tqhyg.vrlauncher.data.AppInfo
import java.util.concurrent.atomic.AtomicBoolean

enum class PanelType {
    APP_LIST,
    APP_SWITCHER,
    THIRD_PARTY_APP,
    SETTINGS,
    CONTROL_CENTER,
    TOP_STATUS_BAR,
    BOTTOM_HINT_BAR,
    SOFT_KEYBOARD
}

/**
 * Represents a single 3D curved panel or floating HUD strip in VR space
 * backed by an OpenGL ES external SurfaceTexture.
 */
class VrPanel(
    val id: String,
    val type: PanelType,
    var title: String,
    val widthPx: Int,
    val heightPx: Int,
    val appInfo: AppInfo? = null
) {
    var glTextureId: Int = 0
    var surfaceTexture: SurfaceTexture? = null
    var surface: Surface? = null

    /** Assigned VirtualDisplay ID for THIRD_PARTY_APP panels (-1 for built-in Canvas panels). */
    var displayId: Int = -1

    /**
     * True when this 3rd-party app exceeded maxActiveApps:
     * it STAYS in the tile arc, pauses texture updates, and renders desaturated/grayed out,
     * resuming automatically when focused again via LB/RB or App Switcher!
     */
    var isParked: Boolean = false

    /** Last timestamp this panel was focused or interacted with (for LRU pausing). */
    var lastUsedMs: Long = System.currentTimeMillis()

    /** Virtual mouse cursor position normalized in [0f, 1f] (0,0 = top-left, 1,1 = bottom-right). */
    var cursorU: Float = 0.5f
    var cursorV: Float = 0.5f

    /** Smoothly animated spherical layout coordinates. */
    var currentAngleDeg: Float = 0f
    var targetAngleDeg: Float = 0f
    var currentElevDeg: Float = 0f
    var targetElevDeg: Float = 0f
    var currentScale: Float = 1f
    var targetScale: Float = 1f

    /** Texture coordinate transform matrix updated by SurfaceTexture. */
    val texMatrix = FloatArray(16).apply {
        android.opengl.Matrix.setIdentityM(this, 0)
    }

    private val frameAvailable = AtomicBoolean(true)
    @Volatile
    var receivedFrameCount: Int = 0
        private set

    var hasNewFrame: Boolean
        get() = frameAvailable.get()
        set(value) = frameAvailable.set(value)

    @Volatile
    var needsCanvasRedraw: Boolean = true

    val aspectRatio: Float
        get() = widthPx.toFloat() / heightPx.coerceAtLeast(1).toFloat()

    fun initGlSurfaceOnRenderThread() {
        if (glTextureId != 0) return
        glTextureId = GlUtils.createExternalTexture()
        val st = SurfaceTexture(glTextureId)
        st.setDefaultBufferSize(widthPx, heightPx)
        st.setOnFrameAvailableListener {
            receivedFrameCount++
            if (type == PanelType.THIRD_PARTY_APP && receivedFrameCount <= 3) {
                android.util.Log.i("VRLauncherDiag", "onFrameAvailable panel=$title displayId=$displayId count=$receivedFrameCount")
            }
            frameAvailable.set(true)
        }
        surfaceTexture = st
        surface = Surface(st)
    }

    fun updateTextureIfReady() {
        if (isParked) return
        val st = surfaceTexture ?: return
        if (frameAvailable.compareAndSet(true, false)) {
            runCatching {
                st.updateTexImage()
                st.getTransformMatrix(texMatrix)
            }
        }
    }

    fun releaseGlSurface() {
        runCatching { surface?.release() }
        runCatching { surfaceTexture?.release() }
        surface = null
        surfaceTexture = null
        glTextureId = 0
    }
}

package com.tqhyg.vrlauncher.vr

import android.app.PendingIntent
import android.graphics.SurfaceTexture
import android.view.Surface
import com.tqhyg.vrlauncher.data.AppInfo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

enum class PanelType {
    APP_LIST,
    APP_SWITCHER,
    THIRD_PARTY_APP,
    SETTINGS,
    CONTROL_CENTER,
    TOP_STATUS_BAR,
    BOTTOM_HINT_BAR,
    SOFT_KEYBOARD,
    RADIAL_WHEEL,
    TOAST_BANNER,
    HUD_METER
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
    val appInfo: AppInfo? = null,
    var targetDpi: Int = 280,
    var targetRefreshRateHz: Int = 60
) {
    var glTextureId: Int = 0
    var surfaceTexture: SurfaceTexture? = null
    var surface: Surface? = null

    /** Assigned VirtualDisplay ID for THIRD_PARTY_APP panels (-1 when not active or already reclaimed). */
    @Volatile
    var displayId: Int = -1

    /** Optional notification PendingIntent to fire onto this panel's VirtualDisplay once created. */
    @Volatile
    var pendingNotificationIntent: PendingIntent? = null

    /** Current logical rotation of the VirtualDisplay (Surface.ROTATION_0..3). */
    @Volatile
    var displayRotation: Int = 0

    /** Smoothly animated Z-roll offset in degrees for auto-rotation transition. */
    var currentRollDeg: Float = 0f
    var targetRollDeg: Float = 0f

    /** Smoothly animated Y-flip angle in degrees (0° = front App List, 180° = back Settings). */
    var currentFlipDeg: Float = 0f
    var targetFlipDeg: Float = 0f

    /** Smoothly interpolated orientation factor: 0f = portrait mesh, 1f = landscape mesh. */
    var currentLandscapeFactor: Float = if (widthPx >= heightPx) 1f else 0f
    var targetLandscapeFactor: Float = if (widthPx >= heightPx) 1f else 0f

    /** True when this 3rd-party app exceeded maxActiveApps (grayed out in tile arc). */
    @Volatile
    var isParked: Boolean = false

    /**
     * True when the 3rd-party app exited itself (e.g., via Back key).
     * Its VirtualDisplay and 3D panel are reclaimed immediately, while a Recents card remains in App Switcher.
     */
    @Volatile
    var isSelfExited: Boolean = false

    /** Timestamp of last launch/relaunch (grace period before checking self-exit). */
    @Volatile
    var launchTimeMs: Long = System.currentTimeMillis()

    /** Consecutive polls observing 0 active Activities on this panel's VirtualDisplay. */
    @Volatile
    var emptyActivityChecks: Int = 0

    /** Last timestamp this panel was focused or interacted with (for LRU pausing). */
    var lastUsedMs: Long = System.currentTimeMillis()

    /** Virtual mouse cursor position normalized in [0f, 1f]. */
    var cursorU: Float = 0.5f
    var cursorV: Float = 0.5f

    /** Smoothly animated spherical layout coordinates. */
    var currentAngleDeg: Float = 0f
    var targetAngleDeg: Float = 0f
    var currentElevDeg: Float = 0f
    var targetElevDeg: Float = 0f
    var currentScale: Float = 1f
    var targetScale: Float = 1f

    val texMatrix = FloatArray(16).apply {
        android.opengl.Matrix.setIdentityM(this, 0)
    }

    private val frameAvailable = AtomicBoolean(true)
    @Volatile
    var receivedFrameCount: Int = 0
        private set

    // Rolling ~500ms FPS counter for 3rd-party VirtualDisplay apps
    private val fpsWindowFrames = AtomicInteger(0)
    @Volatile
    private var fpsWindowStartNs: Long = System.nanoTime()
    @Volatile
    private var lastFrameProducedNs: Long = 0L
    @Volatile
    var currentAppFps: Int = 0
        private set

    var hasNewFrame: Boolean
        get() = frameAvailable.get()
        set(value) = frameAvailable.set(value)

    @Volatile
    var needsCanvasRedraw: Boolean = true

    val isRotated90Or270: Boolean
        get() = displayRotation == 1 || displayRotation == 3

    val effectiveWidthPx: Int
        get() = if (isRotated90Or270) heightPx else widthPx

    val effectiveHeightPx: Int
        get() = if (isRotated90Or270) widthPx else heightPx

    val aspectRatio: Float
        get() = effectiveWidthPx.toFloat() / effectiveHeightPx.coerceAtLeast(1).toFloat()

    fun sampleAppFps(nowNs: Long): Int {
        if (isParked || isSelfExited || displayId < 0) {
            currentAppFps = 0
            fpsWindowFrames.set(0)
            fpsWindowStartNs = nowNs
            return 0
        }
        val elapsedNs = nowNs - fpsWindowStartNs
        if (elapsedNs >= 500_000_000L) {
            val frames = fpsWindowFrames.getAndSet(0)
            fpsWindowStartNs = nowNs
            currentAppFps = if (frames == 0 && (nowNs - lastFrameProducedNs) > 1_100_000_000L) {
                0
            } else {
                ((frames * 1_000_000_000.0) / elapsedNs).roundToInt().coerceAtLeast(0)
            }
        }
        return currentAppFps
    }

    fun applyDisplayRotation(newRot: Int) {
        val norm = ((newRot % 4) + 4) % 4
        if (norm == displayRotation) return
        val deltaSteps = ((norm - displayRotation) + 4) % 4
        currentRollDeg += when (deltaSteps) {
            1 -> -90f
            3 -> 90f
            2 -> 180f
            else -> 0f
        }
        targetRollDeg = 0f
        displayRotation = norm
        targetLandscapeFactor = if (effectiveWidthPx >= effectiveHeightPx) 1f else 0f
    }

    fun initGlSurfaceOnRenderThread() {
        if (glTextureId != 0) return
        glTextureId = GlUtils.createExternalTexture()
        val st = SurfaceTexture(glTextureId)
        st.setDefaultBufferSize(widthPx, heightPx)
        st.setOnFrameAvailableListener {
            receivedFrameCount++
            fpsWindowFrames.incrementAndGet()
            lastFrameProducedNs = System.nanoTime()
            frameAvailable.set(true)
        }
        surfaceTexture = st
        surface = Surface(st)
    }

    fun updateTextureIfReady() {
        if (isParked || isSelfExited) return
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
        currentAppFps = 0
    }
}

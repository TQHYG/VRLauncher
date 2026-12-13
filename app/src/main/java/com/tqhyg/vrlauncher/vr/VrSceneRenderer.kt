package com.tqhyg.vrlauncher.vr

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.tqhyg.vrlauncher.data.HeadFollowMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.input.XboxInputController
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * OpenGL ES 3.0 stereo VR renderer powered by Google Cardboard OSS SDK.
 */
class VrSceneRenderer(
    private val cardboard: CardboardNative,
    private val prefs: VrPreferences,
    private val panelManager: PanelManager,
    private val inputController: XboxInputController,
    private val magYawCorrector: MagYawDriftCorrector? = null
) : GLSurfaceView.Renderer {

    private var screenWidth = 1920
    private var screenHeight = 1080
    private var eyeWidth = 960
    private var eyeHeight = 1080

    private val eyeFbos = IntArray(2)
    private val eyeTextures = IntArray(2)
    private val eyeDepthRbs = IntArray(2)

    private var starProgram = 0
    private var panelProgram = 0
    private var gridProgram = 0
    private var gridVertexBuffer: FloatBuffer? = null
    private var gridVertexCount = 0

    private lateinit var starfield: StarfieldMesh
    private var lastCurvature = -1f
    private var unitCurvedMesh: CurvedPanelMesh? = null
    private var cachedTopBarMesh: CurvedPanelMesh? = null
    private var cachedBottomBarMesh: CurvedPanelMesh? = null
    private var cachedKeyboardMesh: CurvedPanelMesh? = null
    private var cachedRadialMesh: CurvedPanelMesh? = null
    private var cachedToastBannerMesh: CurvedPanelMesh? = null
    private var cachedHudMeterMesh: CurvedPanelMesh? = null

    // Smoothly animated flying HUD vertical offsets
    private var currentHudTopY = 0.64f
    private var currentHudBottomY = -0.63f

    private val headPos = FloatArray(3)
    private val rawHeadQuat = FloatArray(4)
    private val filteredHeadQuat = floatArrayOf(0f, 0f, 0f, 1f)
    private var filteredHeadInitialized = false
    private val followQuat = floatArrayOf(0f, 0f, 0f, 1f)
    private var followQuatInitialized = false
    private val relQuat = FloatArray(4)
    private val headRotMat = FloatArray(16)
    private val headViewMat = FloatArray(16)
    private val eyeFromHeadMat = FloatArray(16)
    private val eyeViewMat = FloatArray(16)
    private val projMat = FloatArray(16)
    private val modelMat = FloatArray(16)
    private val mvMat = FloatArray(16)
    private val mvpMat = FloatArray(16)

    private var lastFrameNs = System.nanoTime()
    private var fpsWindowStartNs = System.nanoTime()
    private var fpsWindowFrames = 0

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.01f, 0.02f, 0.05f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        starfield = StarfieldMesh(starCount = 950, radius = 35f)
        starProgram = GlUtils.linkProgram(STAR_VERTEX_SHADER, STAR_FRAGMENT_SHADER)
        panelProgram = GlUtils.linkProgram(PANEL_VERTEX_SHADER, PANEL_FRAGMENT_SHADER)
        gridProgram = GlUtils.linkProgram(GRID_VERTEX_SHADER, GRID_FRAGMENT_SHADER)
        buildCalibrationGrid()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        screenWidth = width.coerceAtLeast(1)
        screenHeight = height.coerceAtLeast(1)
        eyeWidth = (screenWidth / 2).coerceAtLeast(512)
        eyeHeight = screenHeight.coerceAtLeast(512)

        setupEyeFbos(eyeWidth, eyeHeight)
        cardboard.onSurfaceChanged(screenWidth, screenHeight)
    }

    override fun onDrawFrame(gl: GL10?) {
        val nowNs = System.nanoTime()
        val dtSec = ((nowNs - lastFrameNs) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
        lastFrameNs = nowNs

        // Live VR & Focused-App FPS sampling (~500ms window)
        fpsWindowFrames++
        val fpsElapsedNs = nowNs - fpsWindowStartNs
        if (fpsElapsedNs >= 500_000_000L) {
            val vrFps = ((fpsWindowFrames * 1_000_000_000.0) / fpsElapsedNs).roundToInt().coerceAtLeast(1)
            fpsWindowFrames = 0
            fpsWindowStartNs = nowNs
            val focusedPanel = panelManager.getFocusedPanel()
            val appFps = if (focusedPanel.type == PanelType.THIRD_PARTY_APP) {
                focusedPanel.sampleAppFps(nowNs)
            } else {
                -1
            }
            panelManager.updateLiveFps(vrFps, appFps)
        }

        cardboard.applyOpticsFromPrefs(prefs)
        inputController.tick(dtSec)
        panelManager.processGlInitializations()
        panelManager.pollSystemStatusIfNeeded()
        panelManager.redrawDirtyBuiltinPanels()
        panelManager.stepAnimations(dtSec)

        // Smooth flying animation for Top Status Bar & Bottom Hint Bar
        val baseScale = prefs.panelScale
        val focused = panelManager.getFocusedPanel()
        val focusedHeightM = lerp(PORTRAIT_H, LANDSCAPE_H, focused.currentLandscapeFactor)
        val targetTopY = (focusedHeightM * 0.5f + 0.14f) * baseScale
        val targetBottomY = -(focusedHeightM * 0.5f + 0.13f) * baseScale
        val hudAlpha = (dtSec * 9.5f).coerceIn(0.05f, 1.0f)
        currentHudTopY += (targetTopY - currentHudTopY) * hudAlpha
        currentHudBottomY += (targetBottomY - currentHudBottomY) * hudAlpha

        val visiblePanels = panelManager.getVisiblePanels()
        for (panel in visiblePanels) {
            panel.updateTextureIfReady()
        }
        if (panelManager.appListPanel.currentFlipDeg > 1f) {
            panelManager.settingsPanel.updateTextureIfReady()
        }
        panelManager.topStatusBarPanel.updateTextureIfReady()
        panelManager.bottomHintBarPanel.updateTextureIfReady()
        if (panelManager.showSoftKeyboard) {
            panelManager.softKeyboardPanel.updateTextureIfReady()
        }
        if (panelManager.showRadialWheel) {
            panelManager.radialWheelPanel.updateTextureIfReady()
        }
        if (panelManager.toastBannerAlpha > 0.01f) {
            panelManager.toastBannerPanel.updateTextureIfReady()
        }
        if (panelManager.hudMeterAlpha > 0.01f) {
            panelManager.hudMeterPanel.updateTextureIfReady()
        }

        val curvature = prefs.panelCurvature
        if (curvature != lastCurvature || unitCurvedMesh == null) {
            lastCurvature = curvature
            unitCurvedMesh = CurvedPanelMesh(width = 1.0f, height = 1.0f, curvature = curvature)
            cachedTopBarMesh = CurvedPanelMesh(width = 1.50f, height = 0.125f, curvature = curvature * 0.45f)
            cachedBottomBarMesh = CurvedPanelMesh(width = 1.66f, height = 0.115f, curvature = curvature * 0.45f)
            cachedKeyboardMesh = CurvedPanelMesh(width = 1.42f, height = 0.55f, curvature = curvature * 0.4f)
            cachedRadialMesh = CurvedPanelMesh(width = 1.96f, height = 0.98f, curvature = curvature * 0.35f)
            cachedToastBannerMesh = CurvedPanelMesh(width = 1.26f, height = 0.165f, curvature = curvature * 0.40f)
            cachedHudMeterMesh = CurvedPanelMesh(width = 0.88f, height = 0.132f, curvature = curvature * 0.30f)
        }

        when (prefs.headFollowMode) {
            HeadFollowMode.LOCKED -> {
                Matrix.setIdentityM(headViewMat, 0)
                followQuatInitialized = false
                filteredHeadInitialized = false
                magYawCorrector?.reset()
            }
            HeadFollowMode.FIXED -> {
                followQuatInitialized = false
                if (cardboard.getHeadPose(headPos, rawHeadQuat)) {
                    applyAdaptiveAntiJitterFilter(rawHeadQuat, dtSec)
                    GlUtils.quaternionToRotationMatrix(filteredHeadQuat, headRotMat)
                    System.arraycopy(headRotMat, 0, headViewMat, 0, 16)
                    magYawCorrector?.applyToHeadViewMatrix(headViewMat, dtSec)
                } else {
                    Matrix.setIdentityM(headViewMat, 0)
                }
            }
            HeadFollowMode.SMOOTH_FOLLOW -> {
                magYawCorrector?.reset()
                if (cardboard.getHeadPose(headPos, rawHeadQuat)) {
                    applyAdaptiveAntiJitterFilter(rawHeadQuat, dtSec)
                    if (!followQuatInitialized) {
                        System.arraycopy(filteredHeadQuat, 0, followQuat, 0, 4)
                        followQuatInitialized = true
                    } else {
                        val dot = followQuat[0] * filteredHeadQuat[0] + followQuat[1] * filteredHeadQuat[1] +
                            followQuat[2] * filteredHeadQuat[2] + followQuat[3] * filteredHeadQuat[3]
                        val sign = if (dot < 0f) -1f else 1f
                        val t = (dtSec * 1.65f).coerceIn(0.01f, 0.25f)
                        followQuat[0] += (filteredHeadQuat[0] * sign - followQuat[0]) * t
                        followQuat[1] += (filteredHeadQuat[1] * sign - followQuat[1]) * t
                        followQuat[2] += (filteredHeadQuat[2] * sign - followQuat[2]) * t
                        followQuat[3] += (filteredHeadQuat[3] * sign - followQuat[3]) * t
                        val norm = sqrt(
                            followQuat[0] * followQuat[0] + followQuat[1] * followQuat[1] +
                                followQuat[2] * followQuat[2] + followQuat[3] * followQuat[3]
                        ).coerceAtLeast(1e-6f)
                        followQuat[0] /= norm
                        followQuat[1] /= norm
                        followQuat[2] /= norm
                        followQuat[3] /= norm
                    }
                    // relQuat = filteredHead * inverse(followQuat)
                    val ix = -followQuat[0]
                    val iy = -followQuat[1]
                    val iz = -followQuat[2]
                    val iw = followQuat[3]
                    val hx = filteredHeadQuat[0]
                    val hy = filteredHeadQuat[1]
                    val hz = filteredHeadQuat[2]
                    val hw = filteredHeadQuat[3]
                    relQuat[0] = hw * ix + hx * iw + hy * iz - hz * iy
                    relQuat[1] = hw * iy - hx * iz + hy * iw + hz * ix
                    relQuat[2] = hw * iz + hx * iy - hy * ix + hz * iw
                    relQuat[3] = hw * iw - hx * ix - hy * iy - hz * iz
                    GlUtils.quaternionToRotationMatrix(relQuat, headRotMat)
                    System.arraycopy(headRotMat, 0, headViewMat, 0, 16)
                } else {
                    Matrix.setIdentityM(headViewMat, 0)
                }
            }
        }

        val accentRgb = panelManager.theme.getAccentGlRgb()

        for (eye in 0..1) {
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, eyeFbos[eye])
            GLES30.glViewport(0, 0, eyeWidth, eyeHeight)
            GLES30.glClearColor(0.01f, 0.018f, 0.045f, 1.0f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

            if (!cardboard.getEyeMatrices(eye, 0.1f, 100f, eyeFromHeadMat, projMat)) {
                Matrix.setIdentityM(eyeFromHeadMat, 0)
                Matrix.perspectiveM(projMat, 0, 90f, eyeWidth.toFloat() / eyeHeight.toFloat(), 0.1f, 100f)
            }
            Matrix.multiplyMM(eyeViewMat, 0, eyeFromHeadMat, 0, headViewMat, 0)

            drawStarfield(eyeViewMat, projMat)
            drawTiledPanels(visiblePanels, eyeViewMat, projMat, accentRgb)
            drawPersistentHudAndOverlays(eyeViewMat, projMat, accentRgb)
            if (panelManager.showCalibrationGrid) {
                drawCalibrationGrid(eyeFromHeadMat, projMat)
            }
        }

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        cardboard.renderEyeToDisplay(eyeTextures[0], eyeTextures[1])
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    /**
     * Angular-velocity-adaptive quaternion filter (One-Euro inspired):
     * - Suppresses sub-0.015° MEMS white noise when head is still (prevents 90/120Hz text shimmer).
     * - Smoothly opens cutoff from 6 Hz (stationary) to 45 Hz (turning) and passes through 1:1 above 30°/s.
     */
    private fun applyAdaptiveAntiJitterFilter(raw: FloatArray, dtSec: Float) {
        if (!filteredHeadInitialized) {
            System.arraycopy(raw, 0, filteredHeadQuat, 0, 4)
            filteredHeadInitialized = true
            return
        }
        var dot = filteredHeadQuat[0] * raw[0] + filteredHeadQuat[1] * raw[1] +
            filteredHeadQuat[2] * raw[2] + filteredHeadQuat[3] * raw[3]
        val sign = if (dot < 0f) -1f else 1f
        dot = abs(dot).coerceIn(0f, 1f)

        val angleRad = 2.0 * acos(dot.toDouble())
        val angleDeg = (angleRad * (180.0 / PI)).toFloat()
        val omegaDegPerSec = angleDeg / dtSec.coerceAtLeast(0.001f)

        // Micro-deadzone when completely still
        if (angleDeg < 0.015f && omegaDegPerSec < 1.5f) {
            return
        }

        val alpha = if (omegaDegPerSec >= 30f) {
            1.0f
        } else {
            val u = ((omegaDegPerSec - 1.5f) / (25f - 1.5f)).coerceIn(0f, 1f)
            val smoothU = u * u * (3f - 2f * u)
            val cutoffHz = 6.0f + (45.0f - 6.0f) * smoothU
            (1.0 - exp(-2.0 * PI * cutoffHz * dtSec)).toFloat().coerceIn(0.12f, 1.0f)
        }

        filteredHeadQuat[0] += (raw[0] * sign - filteredHeadQuat[0]) * alpha
        filteredHeadQuat[1] += (raw[1] * sign - filteredHeadQuat[1]) * alpha
        filteredHeadQuat[2] += (raw[2] * sign - filteredHeadQuat[2]) * alpha
        filteredHeadQuat[3] += (raw[3] * sign - filteredHeadQuat[3]) * alpha

        val norm = sqrt(
            filteredHeadQuat[0] * filteredHeadQuat[0] + filteredHeadQuat[1] * filteredHeadQuat[1] +
                filteredHeadQuat[2] * filteredHeadQuat[2] + filteredHeadQuat[3] * filteredHeadQuat[3]
        ).coerceAtLeast(1e-6f)
        filteredHeadQuat[0] /= norm
        filteredHeadQuat[1] /= norm
        filteredHeadQuat[2] /= norm
        filteredHeadQuat[3] /= norm
    }

    private fun drawStarfield(viewMat: FloatArray, projMat: FloatArray) {
        GLES30.glUseProgram(starProgram)
        GLES30.glDepthMask(false)

        Matrix.multiplyMM(mvpMat, 0, projMat, 0, viewMat, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(starProgram, "uMvp"), 1, false, mvpMat, 0)

        val aPos = GLES30.glGetAttribLocation(starProgram, "aPos")
        val aColor = GLES30.glGetAttribLocation(starProgram, "aColor")
        val aSize = GLES30.glGetAttribLocation(starProgram, "aSize")

        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, 0, starfield.vertexBuffer)
        GLES30.glEnableVertexAttribArray(aColor)
        GLES30.glVertexAttribPointer(aColor, 4, GLES30.GL_FLOAT, false, 0, starfield.colorBuffer)
        GLES30.glEnableVertexAttribArray(aSize)
        GLES30.glVertexAttribPointer(aSize, 1, GLES30.GL_FLOAT, false, 0, starfield.sizeBuffer)

        GLES30.glDrawArrays(GLES30.GL_POINTS, 0, starfield.count)

        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glDisableVertexAttribArray(aColor)
        GLES30.glDisableVertexAttribArray(aSize)
        GLES30.glDepthMask(true)
    }

    private fun drawTiledPanels(
        panels: List<VrPanel>,
        viewMat: FloatArray,
        projMat: FloatArray,
        accentRgb: FloatArray
    ) {
        val baseDist = if (panelManager.overviewMode) prefs.panelDistance * 1.35f else prefs.panelDistance
        val baseScale = prefs.panelScale
        val focusedId = panelManager.focusedPanelId
        val overlayActive = panelManager.showSoftKeyboard || panelManager.showRadialWheel
        val unitMesh = unitCurvedMesh ?: return

        // Draw non-focused panels first (outermost to innermost), then focused panel last
        val nonFocused = panels.filter { it.id != focusedId }.sortedByDescending { abs(it.currentAngleDeg) }
        val focusedPanel = panels.firstOrNull { it.id == focusedId }

        fun drawOne(panel: VrPanel, isFocused: Boolean) {
            if (panel.glTextureId == 0) return
            val panelW = lerp(PORTRAIT_W, LANDSCAPE_W, panel.currentLandscapeFactor)
            val panelH = lerp(PORTRAIT_H, LANDSCAPE_H, panel.currentLandscapeFactor)

            val yawRad = panel.currentAngleDeg * (PI / 180.0)
            val elevRad = panel.currentElevDeg * (PI / 180.0)
            val dist = if (panelManager.overviewMode) {
                if (isFocused) baseDist * 0.96f else baseDist
            } else if (isFocused) {
                baseDist * 0.92f
            } else {
                // Recede non-focused cards slightly behind the focused card so close distances never collide
                val angleFactor = (abs(panel.currentAngleDeg) / 45f).coerceIn(0.6f, 3.0f)
                baseDist * (1.06f + 0.04f * angleFactor)
            }

            val px = (dist * sin(yawRad) * cos(elevRad)).toFloat()
            val py = (dist * sin(elevRad)).toFloat()
            val pz = (-dist * cos(yawRad) * cos(elevRad)).toFloat()

            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(modelMat, 0, px, py, pz)
            Matrix.rotateM(modelMat, 0, -panel.currentAngleDeg, 0f, 1f, 0f)
            Matrix.rotateM(modelMat, 0, panel.currentElevDeg, 1f, 0f, 0f)

            var renderPanel = panel
            if (panel.type == PanelType.APP_LIST && panel.currentFlipDeg > 0.1f) {
                if (panel.currentFlipDeg >= 90f && panelManager.settingsPanel.glTextureId != 0) {
                    renderPanel = panelManager.settingsPanel
                    Matrix.rotateM(modelMat, 0, panel.currentFlipDeg - 180f, 0f, 1f, 0f)
                } else {
                    Matrix.rotateM(modelMat, 0, panel.currentFlipDeg, 0f, 1f, 0f)
                }
            }

            if (abs(panel.currentRollDeg) > 0.1f) {
                Matrix.rotateM(modelMat, 0, panel.currentRollDeg, 0f, 0f, 1f)
            }

            val s = baseScale * panel.currentScale
            Matrix.scaleM(modelMat, 0, panelW * s, panelH * s, s)

            val showCursor = isFocused && !overlayActive && !panelManager.gamepadHandoverActive &&
                renderPanel.type == PanelType.THIRD_PARTY_APP &&
                (renderPanel.appInfo == null || prefs.getAppLaunchConfig(renderPanel.appInfo.packageName).showCursor)

            drawSinglePanelMesh(
                panel = renderPanel,
                mesh = unitMesh,
                physWidth = panelW,
                physHeight = panelH,
                viewMat = viewMat,
                projMat = projMat,
                isFocused = isFocused && !overlayActive,
                showCursor = showCursor,
                isPaused = panel.isParked,
                isOpaque = renderPanel.type == PanelType.THIRD_PARTY_APP,
                texRot = if (renderPanel.type == PanelType.THIRD_PARTY_APP) renderPanel.displayRotation else 0,
                accentRgb = accentRgb
            )
        }

        for (p in nonFocused) {
            drawOne(p, isFocused = false)
        }

        if (focusedPanel != null) {
            if (!panelManager.overviewMode) {
                // Guarantee the focused main card is never occluded by adjacent cards at close viewing distance
                GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
            }
            drawOne(focusedPanel, isFocused = true)
        }
    }

    private fun drawPersistentHudAndOverlays(
        viewMat: FloatArray,
        projMat: FloatArray,
        accentRgb: FloatArray
    ) {
        val baseDist = prefs.panelDistance * 0.90f
        val baseScale = prefs.panelScale

        // 1. Flying Top Status Bar
        if (panelManager.topStatusBarPanel.glTextureId != 0) {
            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(modelMat, 0, 0f, currentHudTopY, -baseDist)
            Matrix.rotateM(modelMat, 0, 8f, 1f, 0f, 0f)
            Matrix.scaleM(modelMat, 0, baseScale, baseScale, baseScale)
            val m = cachedTopBarMesh!!
            drawSinglePanelMesh(
                panel = panelManager.topStatusBarPanel,
                mesh = m,
                physWidth = m.width,
                physHeight = m.height,
                viewMat = viewMat,
                projMat = projMat,
                isFocused = false,
                showCursor = false,
                isPaused = false,
                isOpaque = false,
                texRot = 0,
                accentRgb = accentRgb
            )
        }

        // 2. Flying Bottom Gamepad Hint Bar
        if (panelManager.bottomHintBarPanel.glTextureId != 0) {
            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(modelMat, 0, 0f, currentHudBottomY, -baseDist)
            Matrix.rotateM(modelMat, 0, -10f, 1f, 0f, 0f)
            Matrix.scaleM(modelMat, 0, baseScale, baseScale, baseScale)
            val m = cachedBottomBarMesh!!
            drawSinglePanelMesh(
                panel = panelManager.bottomHintBarPanel,
                mesh = m,
                physWidth = m.width,
                physHeight = m.height,
                viewMat = viewMat,
                projMat = projMat,
                isFocused = false,
                showCursor = false,
                isPaused = false,
                isOpaque = false,
                texRot = 0,
                accentRgb = accentRgb
            )
        }

        // 3. Floating VR Soft Keyboard
        if (panelManager.showSoftKeyboard && panelManager.softKeyboardPanel.glTextureId != 0) {
            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(modelMat, 0, 0f, -0.44f * baseScale, -(baseDist * 0.80f))
            Matrix.rotateM(modelMat, 0, -18f, 1f, 0f, 0f)
            Matrix.scaleM(modelMat, 0, baseScale, baseScale, baseScale)
            val m = cachedKeyboardMesh!!
            drawSinglePanelMesh(
                panel = panelManager.softKeyboardPanel,
                mesh = m,
                physWidth = m.width,
                physHeight = m.height,
                viewMat = viewMat,
                projMat = projMat,
                isFocused = true,
                showCursor = false,
                isPaused = false,
                isOpaque = false,
                texRot = 0,
                accentRgb = accentRgb
            )
        }

        // 3B. Floating 3D VR Toast Banner
        if (panelManager.toastBannerAlpha > 0.01f && panelManager.toastBannerPanel.glTextureId != 0) {
            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(
                modelMat,
                0,
                0f,
                currentHudBottomY + 0.275f * baseScale,
                -(baseDist * 0.80f)
            )
            Matrix.rotateM(modelMat, 0, -4f, 1f, 0f, 0f)
            Matrix.scaleM(modelMat, 0, baseScale, baseScale, baseScale)
            val m = cachedToastBannerMesh!!
            drawSinglePanelMesh(
                panel = panelManager.toastBannerPanel,
                mesh = m,
                physWidth = m.width,
                physHeight = m.height,
                viewMat = viewMat,
                projMat = projMat,
                isFocused = false,
                showCursor = false,
                isPaused = false,
                isOpaque = false,
                texRot = 0,
                accentRgb = accentRgb
            )
        }

        // 3C. Real-Time Volume / Brightness HUD Progress Bar
        if (panelManager.hudMeterAlpha > 0.01f && panelManager.hudMeterPanel.glTextureId != 0) {
            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(
                modelMat,
                0,
                0f,
                currentHudTopY - 0.155f * baseScale,
                -(baseDist * 0.74f)
            )
            Matrix.rotateM(modelMat, 0, 5f, 1f, 0f, 0f)
            Matrix.scaleM(modelMat, 0, baseScale, baseScale, baseScale)
            val m = cachedHudMeterMesh!!
            drawSinglePanelMesh(
                panel = panelManager.hudMeterPanel,
                mesh = m,
                physWidth = m.width,
                physHeight = m.height,
                viewMat = viewMat,
                projMat = projMat,
                isFocused = false,
                showCursor = false,
                isPaused = false,
                isOpaque = false,
                texRot = 0,
                accentRgb = accentRgb
            )
        }

        // 4. Floating LT Radial Wheel
        if (panelManager.showRadialWheel && panelManager.radialWheelPanel.glTextureId != 0) {
            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(modelMat, 0, 0f, 0f, -(baseDist * 0.78f))
            Matrix.scaleM(modelMat, 0, baseScale, baseScale, baseScale)
            val m = cachedRadialMesh!!
            drawSinglePanelMesh(
                panel = panelManager.radialWheelPanel,
                mesh = m,
                physWidth = m.width,
                physHeight = m.height,
                viewMat = viewMat,
                projMat = projMat,
                isFocused = false,
                showCursor = false,
                isPaused = false,
                isOpaque = false,
                texRot = 0,
                accentRgb = accentRgb
            )
        }
    }

    private fun drawSinglePanelMesh(
        panel: VrPanel,
        mesh: CurvedPanelMesh,
        physWidth: Float,
        physHeight: Float,
        viewMat: FloatArray,
        projMat: FloatArray,
        isFocused: Boolean,
        showCursor: Boolean,
        isPaused: Boolean,
        isOpaque: Boolean,
        texRot: Int,
        accentRgb: FloatArray
    ) {
        GLES30.glUseProgram(panelProgram)

        Matrix.multiplyMM(mvMat, 0, viewMat, 0, modelMat, 0)
        Matrix.multiplyMM(mvpMat, 0, projMat, 0, mvMat, 0)

        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(panelProgram, "uMvp"), 1, false, mvpMat, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(panelProgram, "uTexMat"), 1, false, panel.texMatrix, 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(panelProgram, "uTexRot"), texRot)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(panelProgram, "uFocused"), if (isFocused) 1.0f else 0.0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(panelProgram, "uShowCursor"), if (showCursor) 1.0f else 0.0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(panelProgram, "uPaused"), if (isPaused) 1.0f else 0.0f)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(panelProgram, "uOpaque"), if (isOpaque) 1.0f else 0.0f)
        GLES30.glUniform3f(
            GLES30.glGetUniformLocation(panelProgram, "uAccent"),
            accentRgb[0], accentRgb[1], accentRgb[2]
        )
        GLES30.glUniform2f(
            GLES30.glGetUniformLocation(panelProgram, "uPanelSize"),
            physWidth,
            physHeight
        )
        GLES30.glUniform2f(
            GLES30.glGetUniformLocation(panelProgram, "uCursor"),
            panel.cursorU,
            1.0f - panel.cursorV
        )
        GLES30.glUniform1f(
            GLES30.glGetUniformLocation(panelProgram, "uCursorPressed"),
            if (showCursor && inputController.isRtPressed) 1.0f else 0.0f
        )

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, panel.glTextureId)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(panelProgram, "uTex"), 0)

        val aPos = GLES30.glGetAttribLocation(panelProgram, "aPos")
        val aUv = GLES30.glGetAttribLocation(panelProgram, "aUv")

        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, 0, mesh.vertexBuffer)
        GLES30.glEnableVertexAttribArray(aUv)
        GLES30.glVertexAttribPointer(aUv, 2, GLES30.GL_FLOAT, false, 0, mesh.uvBuffer)

        GLES30.glDrawElements(
            GLES30.GL_TRIANGLES,
            mesh.indexCount,
            GLES30.GL_UNSIGNED_SHORT,
            mesh.indexBuffer
        )

        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glDisableVertexAttribArray(aUv)
    }

    private fun setupEyeFbos(width: Int, height: Int) {
        if (eyeFbos[0] != 0) {
            GLES30.glDeleteFramebuffers(2, eyeFbos, 0)
            GLES30.glDeleteTextures(2, eyeTextures, 0)
            GLES30.glDeleteRenderbuffers(2, eyeDepthRbs, 0)
        }
        GLES30.glGenFramebuffers(2, eyeFbos, 0)
        GLES30.glGenTextures(2, eyeTextures, 0)
        GLES30.glGenRenderbuffers(2, eyeDepthRbs, 0)

        for (i in 0..1) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, eyeTextures[i])
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA,
                width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, eyeDepthRbs[i])
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT16, width, height)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, eyeFbos[i])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, eyeTextures[i], 0
            )
            GLES30.glFramebufferRenderbuffer(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT,
                GLES30.GL_RENDERBUFFER, eyeDepthRbs[i]
            )
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
    }

    private fun buildCalibrationGrid() {
        val verts = ArrayList<Float>()
        val z = -1.55f
        val halfSpan = 1.60f
        val steps = 12
        for (i in -steps..steps) {
            val v = (i.toFloat() / steps) * halfSpan
            verts.add(v); verts.add(-halfSpan); verts.add(z)
            verts.add(v); verts.add(halfSpan); verts.add(z)
            verts.add(-halfSpan); verts.add(v); verts.add(z)
            verts.add(halfSpan); verts.add(v); verts.add(z)
        }
        gridVertexCount = verts.size / 3
        val arr = FloatArray(verts.size) { verts[it] }
        gridVertexBuffer = ByteBuffer.allocateDirect(arr.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(arr)
                position(0)
            }
    }

    private fun drawCalibrationGrid(eyeFromHead: FloatArray, projMat: FloatArray) {
        val buf = gridVertexBuffer ?: return
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glUseProgram(gridProgram)
        Matrix.multiplyMM(mvpMat, 0, projMat, 0, eyeFromHead, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(gridProgram, "uMvp"), 1, false, mvpMat, 0)
        GLES30.glUniform4f(GLES30.glGetUniformLocation(gridProgram, "uColor"), 0.15f, 0.95f, 0.72f, 0.78f)
        val aPos = GLES30.glGetAttribLocation(gridProgram, "aPos")
        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aPos, 3, GLES30.GL_FLOAT, false, 0, buf)
        GLES30.glLineWidth(2.5f)
        GLES30.glDrawArrays(GLES30.GL_LINES, 0, gridVertexCount)
        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    companion object {
        const val LANDSCAPE_W = 1.72f
        const val LANDSCAPE_H = 0.97f
        const val PORTRAIT_W = 0.84f
        const val PORTRAIT_H = 1.49f

        private const val GRID_VERTEX_SHADER = """#version 300 es
            uniform mat4 uMvp;
            in vec3 aPos;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
            }
        """

        private const val GRID_FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            uniform vec4 uColor;
            out vec4 fragColor;
            void main() {
                fragColor = uColor;
            }
        """

        private const val STAR_VERTEX_SHADER = """#version 300 es
            uniform mat4 uMvp;
            in vec3 aPos;
            in vec4 aColor;
            in float aSize;
            out vec4 vColor;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                gl_PointSize = aSize;
                vColor = aColor;
            }
        """

        private const val STAR_FRAGMENT_SHADER = """#version 300 es
            precision mediump float;
            in vec4 vColor;
            out vec4 fragColor;
            void main() {
                vec2 d = gl_PointCoord - vec2(0.5);
                float dist = length(d);
                if (dist > 0.5) discard;
                float alpha = smoothstep(0.5, 0.08, dist);
                fragColor = vec4(vColor.rgb, vColor.a * alpha);
            }
        """

        private const val PANEL_VERTEX_SHADER = """#version 300 es
            uniform mat4 uMvp;
            uniform mat4 uTexMat;
            uniform int uTexRot;
            in vec3 aPos;
            in vec2 aUv;
            out vec2 vTexUv;
            out vec2 vRawUv;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vRawUv = aUv;
                vec2 uv = aUv;
                if (uTexRot == 1) {
                    uv = vec2(aUv.y, 1.0 - aUv.x);
                } else if (uTexRot == 2) {
                    uv = vec2(1.0 - aUv.x, 1.0 - aUv.y);
                } else if (uTexRot == 3) {
                    uv = vec2(1.0 - aUv.y, aUv.x);
                }
                vTexUv = (uTexMat * vec4(uv, 0.0, 1.0)).xy;
            }
        """

        private const val PANEL_FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform float uFocused;
            uniform float uShowCursor;
            uniform float uPaused;
            uniform float uOpaque;
            uniform vec3 uAccent;
            uniform vec2 uPanelSize;
            uniform vec2 uCursor;
            uniform float uCursorPressed;
            in vec2 vTexUv;
            in vec2 vRawUv;
            out vec4 fragColor;
            void main() {
                vec4 col = texture(uTex, vTexUv);
                if (uOpaque > 0.5) {
                    col.a = 1.0;
                } else {
                    if (col.a < 0.02) discard;
                }

                if (uPaused > 0.5) {
                    float luma = dot(col.rgb, vec3(0.299, 0.587, 0.114));
                    col.rgb = mix(vec3(luma), col.rgb, 0.18) * 0.65;
                } else {
                    col.rgb *= mix(0.84, 1.0, uFocused);
                }

                if (uFocused > 0.5) {
                    float edgeX = min(vRawUv.x, 1.0 - vRawUv.x) * uPanelSize.x;
                    float edgeY = min(vRawUv.y, 1.0 - vRawUv.y) * uPanelSize.y;
                    if (min(edgeX, edgeY) < 0.011) {
                        col.rgb = mix(col.rgb, uAccent, 0.92);
                        col.a = max(col.a, 0.95);
                    }
                }

                if (uShowCursor > 0.5) {
                    vec2 diffMeters = (vRawUv - uCursor) * uPanelSize;
                    float d = length(diffMeters);
                    if (d < 0.022) {
                        vec3 cursorCol = mix(vec3(1.0, 1.0, 1.0), uAccent, uCursorPressed);
                        col.rgb = (d > 0.014) ? uAccent : cursorCol;
                        col.a = 1.0;
                    }
                }
                fragColor = col;
            }
        """
    }
}

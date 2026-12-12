package com.tqhyg.vrlauncher.vr

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.input.XboxInputController
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * OpenGL ES 3.0 stereo VR renderer powered by Google Cardboard OSS SDK.
 * Renders a 3D starfield and all curved zero-copy SurfaceTexture panels into left/right eye FBOs,
 * then hands them to CardboardDistortionRenderer for lens distortion output.
 */
class VrSceneRenderer(
    private val cardboard: CardboardNative,
    private val prefs: VrPreferences,
    private val panelManager: PanelManager,
    private val inputController: XboxInputController
) : GLSurfaceView.Renderer {

    private var screenWidth = 1920
    private var screenHeight = 1080
    private var eyeWidth = 960
    private var eyeHeight = 1080

    // Left & Right eye FBOs (GL_TEXTURE_2D) for Cardboard distortion renderer
    private val eyeFbos = IntArray(2)
    private val eyeTextures = IntArray(2)
    private val eyeDepthRbs = IntArray(2)

    // Shaders
    private var starProgram = 0
    private var panelProgram = 0

    // Meshes
    private lateinit var starfield: StarfieldMesh
    private var lastCurvature = -1f
    private var cachedLandscapeMesh: CurvedPanelMesh? = null
    private var cachedPortraitMesh: CurvedPanelMesh? = null

    // Reusable matrices
    private val headPos = FloatArray(3)
    private val headQuat = FloatArray(4)
    private val headRotMat = FloatArray(16)
    private val headViewMat = FloatArray(16)
    private val eyeFromHeadMat = FloatArray(16)
    private val eyeViewMat = FloatArray(16)
    private val projMat = FloatArray(16)
    private val modelMat = FloatArray(16)
    private val mvMat = FloatArray(16)
    private val mvpMat = FloatArray(16)

    private var lastFrameNs = System.nanoTime()

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0.01f, 0.02f, 0.05f, 1.0f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)

        starfield = StarfieldMesh(starCount = 950, radius = 35f)
        starProgram = GlUtils.linkProgram(STAR_VERTEX_SHADER, STAR_FRAGMENT_SHADER)
        panelProgram = GlUtils.linkProgram(PANEL_VERTEX_SHADER, PANEL_FRAGMENT_SHADER)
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

        // 1. Update input, panel GL surfaces, Canvas redraws, and smooth animations
        inputController.tick(dtSec)
        panelManager.processGlInitializations()
        panelManager.redrawDirtyBuiltinPanels()
        panelManager.stepAnimations(dtSec)

        val visiblePanels = panelManager.getVisiblePanels()
        for (panel in visiblePanels) {
            panel.updateTextureIfReady()
        }

        // Rebuild curved meshes if user adjusted curvature in Settings
        val curvature = prefs.panelCurvature
        if (curvature != lastCurvature || cachedLandscapeMesh == null) {
            lastCurvature = curvature
            cachedLandscapeMesh = CurvedPanelMesh(width = 1.76f, height = 0.99f, curvature = curvature)
            cachedPortraitMesh = CurvedPanelMesh(width = 0.92f, height = 1.64f, curvature = curvature * 0.6f)
        }

        // 2. Get 3DoF head pose from Google Cardboard HeadTracker
        if (cardboard.getHeadPose(headPos, headQuat)) {
            GlUtils.quaternionToRotationMatrix(headQuat, headRotMat)
            Matrix.setIdentityM(headViewMat, 0)
            System.arraycopy(headRotMat, 0, headViewMat, 0, 16)
        } else {
            Matrix.setIdentityM(headViewMat, 0)
        }

        // 3. Render Left Eye (0) and Right Eye (1) into their respective FBOs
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
            drawPanels(visiblePanels, eyeViewMat, projMat)
        }

        // 4. Submit both eye textures to Cardboard OSS DistortionRenderer
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        cardboard.renderEyeToDisplay(eyeTextures[0], eyeTextures[1])
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private fun drawStarfield(viewMat: FloatArray, projMat: FloatArray) {
        GLES30.glUseProgram(starProgram)
        GLES30.glDepthMask(false)

        Matrix.multiplyMM(mvpMat, 0, projMat, 0, viewMat, 0)
        val uMvp = GLES30.glGetUniformLocation(starProgram, "uMvp")
        GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0)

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

    private fun drawPanels(panels: List<VrPanel>, viewMat: FloatArray, projMat: FloatArray) {
        GLES30.glUseProgram(panelProgram)

        val uMvp = GLES30.glGetUniformLocation(panelProgram, "uMvp")
        val uTexMat = GLES30.glGetUniformLocation(panelProgram, "uTexMat")
        val uFocused = GLES30.glGetUniformLocation(panelProgram, "uFocused")
        val uCursor = GLES30.glGetUniformLocation(panelProgram, "uCursor")
        val uCursorPressed = GLES30.glGetUniformLocation(panelProgram, "uCursorPressed")
        val uTex = GLES30.glGetUniformLocation(panelProgram, "uTex")

        val aPos = GLES30.glGetAttribLocation(panelProgram, "aPos")
        val aUv = GLES30.glGetAttribLocation(panelProgram, "aUv")

        val baseDist = if (panelManager.overviewMode) prefs.panelDistance * 1.35f else prefs.panelDistance
        val baseScale = prefs.panelScale
        val focusedId = panelManager.focusedPanelId
        val rtPressed = if (inputController.isRtPressed) 1f else 0f

        for (panel in panels) {
            if (panel.glTextureId == 0) continue
            val isFocused = panel.id == focusedId
            val mesh = if (panel.aspectRatio >= 1.0f) cachedLandscapeMesh!! else cachedPortraitMesh!!

            val yawRad = panel.currentAngleDeg * (PI / 180.0)
            val elevRad = panel.currentElevDeg * (PI / 180.0)
            val dist = if (isFocused && !panelManager.overviewMode) baseDist * 0.94f else baseDist

            val px = (dist * sin(yawRad) * cos(elevRad)).toFloat()
            val py = (dist * sin(elevRad)).toFloat()
            val pz = (-dist * cos(yawRad) * cos(elevRad)).toFloat()

            Matrix.setIdentityM(modelMat, 0)
            Matrix.translateM(modelMat, 0, px, py, pz)
            Matrix.rotateM(modelMat, 0, -panel.currentAngleDeg, 0f, 1f, 0f)
            Matrix.rotateM(modelMat, 0, panel.currentElevDeg, 1f, 0f, 0f)
            val s = baseScale * panel.currentScale
            Matrix.scaleM(modelMat, 0, s, s, s)

            Matrix.multiplyMM(mvMat, 0, viewMat, 0, modelMat, 0)
            Matrix.multiplyMM(mvpMat, 0, projMat, 0, mvMat, 0)

            GLES30.glUniformMatrix4fv(uMvp, 1, false, mvpMat, 0)
            GLES30.glUniformMatrix4fv(uTexMat, 1, false, panel.texMatrix, 0)
            GLES30.glUniform1f(uFocused, if (isFocused) 1.0f else 0.0f)
            // Note: panel.cursorV is top-down [0..1]; shader UV v is bottom-up [0..1]
            GLES30.glUniform2f(uCursor, panel.cursorU, 1.0f - panel.cursorV)
            GLES30.glUniform1f(uCursorPressed, if (isFocused) rtPressed else 0f)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, panel.glTextureId)
            GLES30.glUniform1i(uTex, 0)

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

    companion object {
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
            in vec3 aPos;
            in vec2 aUv;
            out vec2 vTexUv;
            out vec2 vRawUv;
            void main() {
                gl_Position = uMvp * vec4(aPos, 1.0);
                vRawUv = aUv;
                vTexUv = (uTexMat * vec4(aUv, 0.0, 1.0)).xy;
            }
        """

        private const val PANEL_FRAGMENT_SHADER = """#version 300 es
            #extension GL_OES_EGL_image_external_essl3 : require
            precision mediump float;
            uniform samplerExternalOES uTex;
            uniform float uFocused;
            uniform vec2 uCursor;
            uniform float uCursorPressed;
            in vec2 vTexUv;
            in vec2 vRawUv;
            out vec4 fragColor;
            void main() {
                vec4 col = texture(uTex, vTexUv);
                // Slightly dim unfocused panels for depth hierarchy
                col.rgb *= mix(0.76, 1.0, uFocused);

                // Focused cyan border glow
                if (uFocused > 0.5) {
                    float edge = min(min(vRawUv.x, 1.0 - vRawUv.x), min(vRawUv.y, 1.0 - vRawUv.y));
                    if (edge < 0.008) {
                        col.rgb = mix(col.rgb, vec3(0.39, 0.71, 0.96), 0.85);
                    }
                    // Virtual mouse cursor dot on focused panel
                    vec2 diff = (vRawUv - uCursor) * vec2(1.777, 1.0);
                    float d = length(diff);
                    if (d < 0.022) {
                        vec3 cursorCol = mix(vec3(1.0, 1.0, 1.0), vec3(0.25, 0.95, 0.85), uCursorPressed);
                        if (d > 0.015) {
                            col.rgb = vec3(0.05, 0.1, 0.18);
                        } else {
                            col.rgb = cursorCol;
                        }
                    }
                }
                fragColor = vec4(col.rgb, 1.0);
            }
        """
    }
}

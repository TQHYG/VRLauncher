package com.tqhyg.vrlauncher.vr

import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

object GlUtils {
    private const val TAG = "GlUtils"

    fun createExternalTexture(): Int {
        val textures = IntArray(1)
        GLES30.glGenTextures(1, textures, 0)
        val texId = textures[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MIN_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_MAG_FILTER,
            GLES30.GL_LINEAR
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_S,
            GLES30.GL_CLAMP_TO_EDGE
        )
        GLES30.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES30.GL_TEXTURE_WRAP_T,
            GLES30.GL_CLAMP_TO_EDGE
        )
        return texId
    }

    fun compileShader(type: Int, source: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, source)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Shader compile error: ${GLES30.glGetShaderInfoLog(shader)}")
            GLES30.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    fun linkProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        if (status[0] == 0) {
            Log.e(TAG, "Program link error: ${GLES30.glGetProgramInfoLog(prog)}")
            GLES30.glDeleteProgram(prog)
            return 0
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    fun floatBuffer(data: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(data)
                position(0)
            }

    fun shortBuffer(data: ShortArray): ShortBuffer =
        ByteBuffer.allocateDirect(data.size * 2)
            .order(ByteOrder.nativeOrder())
            .asShortBuffer()
            .apply {
                put(data)
                position(0)
            }

    fun quaternionToRotationMatrix(q: FloatArray, outMat: FloatArray) {
        val x = q[0]
        val y = q[1]
        val z = q[2]
        val w = q[3]
        val xx = x * x
        val yy = y * y
        val zz = z * z
        val xy = x * y
        val xz = x * z
        val yz = y * z
        val wx = w * x
        val wy = w * y
        val wz = w * z

        outMat[0] = 1f - 2f * (yy + zz)
        outMat[1] = 2f * (xy + wz)
        outMat[2] = 2f * (xz - wy)
        outMat[3] = 0f

        outMat[4] = 2f * (xy - wz)
        outMat[5] = 1f - 2f * (xx + zz)
        outMat[6] = 2f * (yz + wx)
        outMat[7] = 0f

        outMat[8] = 2f * (xz + wy)
        outMat[9] = 2f * (yz - wx)
        outMat[10] = 1f - 2f * (xx + yy)
        outMat[11] = 0f

        outMat[12] = 0f
        outMat[13] = 0f
        outMat[14] = 0f
        outMat[15] = 1f
    }
}

/**
 * Generates a curved 3D cinema screen mesh centered at local origin facing +Z (towards camera at origin).
 */
class CurvedPanelMesh(
    val width: Float = 1.6f,
    val height: Float = 0.9f,
    val curvature: Float = 0.35f,
    private val segments: Int = 24
) {
    val vertexBuffer: FloatBuffer
    val uvBuffer: FloatBuffer
    val indexBuffer: ShortBuffer
    val indexCount: Int

    init {
        val verts = FloatArray((segments + 1) * 2 * 3)
        val uvs = FloatArray((segments + 1) * 2 * 2)
        val indices = ShortArray(segments * 6)

        var vIdx = 0
        var tIdx = 0
        for (i in 0..segments) {
            val u = i.toFloat() / segments.toFloat() // 0..1 left to right
            val normX = u - 0.5f // -0.5..+0.5
            val x = normX * width
            // Parabolic/cylindrical curve bending toward the user (+Z) at edges
            val z = curvature * (normX * normX) * width

            // Top vertex (v = 1.0 in GL texture space; SurfaceTexture transform flips appropriately)
            verts[vIdx++] = x
            verts[vIdx++] = height * 0.5f
            verts[vIdx++] = z
            uvs[tIdx++] = u
            uvs[tIdx++] = 1.0f

            // Bottom vertex
            verts[vIdx++] = x
            verts[vIdx++] = -height * 0.5f
            verts[vIdx++] = z
            uvs[tIdx++] = u
            uvs[tIdx++] = 0.0f
        }

        var iIdx = 0
        for (i in 0 until segments) {
            val topLeft = (i * 2).toShort()
            val bottomLeft = (i * 2 + 1).toShort()
            val topRight = ((i + 1) * 2).toShort()
            val bottomRight = ((i + 1) * 2 + 1).toShort()

            indices[iIdx++] = topLeft
            indices[iIdx++] = bottomLeft
            indices[iIdx++] = topRight

            indices[iIdx++] = topRight
            indices[iIdx++] = bottomLeft
            indices[iIdx++] = bottomRight
        }

        vertexBuffer = GlUtils.floatBuffer(verts)
        uvBuffer = GlUtils.floatBuffer(uvs)
        indexBuffer = GlUtils.shortBuffer(indices)
        indexCount = indices.size
    }
}

/**
 * 3D celestial starfield background rendered as point sprites on a large sphere.
 */
class StarfieldMesh(starCount: Int = 950, radius: Float = 35f) {
    val vertexBuffer: FloatBuffer
    val colorBuffer: FloatBuffer
    val sizeBuffer: FloatBuffer
    val count: Int = starCount

    init {
        val rng = Random(42)
        val verts = FloatArray(starCount * 3)
        val colors = FloatArray(starCount * 4)
        val sizes = FloatArray(starCount)

        for (i in 0 until starCount) {
            val u = rng.nextFloat() * 2f - 1f
            val theta = rng.nextFloat() * (2.0 * Math.PI).toFloat()
            val sinPhi = kotlin.math.sqrt((1f - u * u).coerceAtLeast(0f))
            val r = radius * (0.85f + rng.nextFloat() * 0.3f)

            verts[i * 3] = r * sinPhi * cos(theta)
            verts[i * 3 + 1] = r * u
            verts[i * 3 + 2] = r * sinPhi * sin(theta)

            val tint = rng.nextFloat()
            val brightness = 0.55f + rng.nextFloat() * 0.45f
            when {
                tint < 0.25f -> { // Cool blue star
                    colors[i * 4] = 0.72f * brightness
                    colors[i * 4 + 1] = 0.86f * brightness
                    colors[i * 4 + 2] = 1.0f * brightness
                }
                tint < 0.40f -> { // Warm golden star
                    colors[i * 4] = 1.0f * brightness
                    colors[i * 4 + 1] = 0.90f * brightness
                    colors[i * 4 + 2] = 0.72f * brightness
                }
                else -> { // Pure white star
                    colors[i * 4] = brightness
                    colors[i * 4 + 1] = brightness
                    colors[i * 4 + 2] = brightness
                }
            }
            colors[i * 4 + 3] = 1.0f
            sizes[i] = 2.0f + rng.nextFloat() * 4.5f
        }

        vertexBuffer = GlUtils.floatBuffer(verts)
        colorBuffer = GlUtils.floatBuffer(colors)
        sizeBuffer = GlUtils.floatBuffer(sizes)
    }
}

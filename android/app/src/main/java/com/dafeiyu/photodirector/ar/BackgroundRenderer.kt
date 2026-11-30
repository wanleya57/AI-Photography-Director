package com.dafeiyu.photodirector.ar

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * A02 最小相机背景渲染：把 ARCore 的外部纹理画成全屏 quad。
 * 只做显示，不做任何场景渲染；A02 的目标是验证 SharedCamera + JPEG，而不是画面效果。
 */
class BackgroundRenderer {

    var textureId = -1
        private set

    /** 调试：true 时输出 v_TexCoord 渐变色，用来区分 GL 管线不通与纹理/坐标问题。 */
    var debugGradient = false

    private var program = 0
    private var aPosition = 0
    private var aTexCoord = 0
    private var uTexture = 0
    private var uDebug = 0

    private val quadCoords = floatArrayOf(
        -1f, -1f,
         1f, -1f,
        -1f,  1f,
         1f,  1f
    )
    private val quadTexCoords = FloatArray(8)

    private var uvLogged = false

    /** 最近一次 transform 得到的 UV，供诊断落盘。 */
    var lastUv = ""

    /** 最近一次 transform 是否有效（非 NaN）；用于自动探测正确的 display rotation。 */
    var lastUvValid = false
    private var drawSubmitted = false

    /** Strict evidence check, independent of the preview's fallback behavior. */
    fun evidenceUv(): FloatArray? {
        if (!drawSubmitted || !lastUvValid || debugGradient ||
            quadTexCoords.any { !it.isFinite() || it < -0.001f || it > 1.001f }) return null
        val ax = quadTexCoords[2] - quadTexCoords[0]
        val ay = quadTexCoords[3] - quadTexCoords[1]
        val bx = quadTexCoords[4] - quadTexCoords[0]
        val by = quadTexCoords[5] - quadTexCoords[1]
        val cx = quadTexCoords[6] - quadTexCoords[4]
        val cy = quadTexCoords[7] - quadTexCoords[5]
        val dx = quadTexCoords[6] - quadTexCoords[2]
        val dy = quadTexCoords[7] - quadTexCoords[3]
        val first = ax * by - ay * bx
        val second = cx * dy - cy * dx
        if (kotlin.math.abs(first) < 1e-6f || kotlin.math.abs(second) < 1e-6f ||
            first * second <= 0f) return null
        return quadTexCoords.copyOf()
    }

    private lateinit var vertexBuffer: FloatBuffer
    private lateinit var texBuffer: FloatBuffer
    private lateinit var displayUvIn: FloatBuffer
    private lateinit var displayUvOut: FloatBuffer
    private lateinit var quadNdcBuf: FloatBuffer
    private lateinit var uvOutBuf: FloatBuffer

    fun createOnGlThread() {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR
        )

        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        aPosition = GLES20.glGetAttribLocation(program, "a_Position")
        aTexCoord = GLES20.glGetAttribLocation(program, "a_TexCoord")
        uTexture = GLES20.glGetUniformLocation(program, "u_Texture")
        uDebug = GLES20.glGetUniformLocation(program, "u_Debug")

        vertexBuffer = ByteBuffer.allocateDirect(quadCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quadCoords)
                position(0)
            }
        texBuffer = ByteBuffer.allocateDirect(quadTexCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quadTexCoords)
                position(0)
            }
        val uv = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        displayUvIn = ByteBuffer.allocateDirect(uv.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(uv)
                position(0)
            }
        displayUvOut = ByteBuffer.allocateDirect(uv.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

        quadNdcBuf = ByteBuffer.allocateDirect(quadCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(quadCoords)
                position(0)
            }
        uvOutBuf = ByteBuffer.allocateDirect(quadTexCoords.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
    }

    fun draw(frame: Frame) {
        drawSubmitted = false
        lastUvValid = false
        if (program == 0) return
        if (debugGradient) {
            // 调试路径：不经过 ARCore transform，直接给一组固定 UV
            quadTexCoords[0] = 0f; quadTexCoords[1] = 0f
            quadTexCoords[2] = 1f; quadTexCoords[3] = 0f
            quadTexCoords[4] = 0f; quadTexCoords[5] = 1f
            quadTexCoords[6] = 1f; quadTexCoords[7] = 1f
        } else {
            // 优先用 ARCore 的 FloatBuffer 重载做 NDC→texture 变换；若仍 NaN 则退回固定 UV
            quadNdcBuf.position(0)
            uvOutBuf.clear()
            repeat(quadTexCoords.size) { uvOutBuf.put(Float.NaN) }
            uvOutBuf.rewind()
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,
                quadNdcBuf,
                Coordinates2d.TEXTURE_NORMALIZED,
                uvOutBuf
            )
            uvOutBuf.position(0)
            uvOutBuf.get(quadTexCoords)
            if (quadTexCoords.any { !it.isFinite() }) {
                quadTexCoords[0] = 0f; quadTexCoords[1] = 1f
                quadTexCoords[2] = 1f; quadTexCoords[3] = 1f
                quadTexCoords[4] = 0f; quadTexCoords[5] = 0f
                quadTexCoords[6] = 1f; quadTexCoords[7] = 0f
                lastUv = "fixed-flip"
                lastUvValid = false
            } else {
                lastUv = "tf"
                lastUvValid = true
            }
        }
        texBuffer.position(0)
        texBuffer.put(quadTexCoords)
        texBuffer.position(0)
        vertexBuffer.position(0)

        GLES20.glUseProgram(program)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, vertexBuffer)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, texBuffer)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glUniform1i(uDebug, if (debugGradient) 1 else 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        drawSubmitted = true
    }

    private fun createProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = loadShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = loadShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val status = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw RuntimeException("Program link failed: $log")
        }
        return p
    }

    private fun loadShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                gl_Position = a_Position;
                v_TexCoord = a_TexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES u_Texture;
            uniform int u_Debug;
            void main() {
                if (u_Debug == 1) {
                    gl_FragColor = vec4(v_TexCoord, 0.0, 1.0);
                } else {
                    gl_FragColor = texture2D(u_Texture, v_TexCoord);
                }
            }
        """
    }
}

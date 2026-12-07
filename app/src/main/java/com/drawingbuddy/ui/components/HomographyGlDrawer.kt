package com.drawingbuddy.ui.components

import android.opengl.GLES11Ext
import android.opengl.GLES20
import java.nio.FloatBuffer
import org.webrtc.GlShader
import org.webrtc.GlUtil
import org.webrtc.RendererCommon

/**
 * WebRTC [RendererCommon.GlDrawer] that applies an optional 3x3 inverse perspective homography
 * per fragment in OES, RGB, and YUV shaders without intermediate CPU copies.
 */
class HomographyGlDrawer : RendererCommon.GlDrawer {

    private enum class ShaderType {
        OES,
        RGB,
        YUV,
    }

    private val matrixLock = Any()
    private val pendingInvHColMajor = floatArrayOf(
        1f, 0f, 0f,
        0f, 1f, 0f,
        0f, 0f, 1f,
    )
    private val activeInvHColMajor = FloatArray(9)

    private var currentShaderType: ShaderType? = null
    private var currentShader: GlShader? = null
    private var texMatrixLocation: Int = -1
    private var invHomographyLocation: Int = -1

    fun setInverseHomographyRowMajor(rowMajor: FloatArray?) {
        synchronized(matrixLock) {
            if (rowMajor == null || rowMajor.size != 9) {
                pendingInvHColMajor[0] = 1f
                pendingInvHColMajor[1] = 0f
                pendingInvHColMajor[2] = 0f
                pendingInvHColMajor[3] = 0f
                pendingInvHColMajor[4] = 1f
                pendingInvHColMajor[5] = 0f
                pendingInvHColMajor[6] = 0f
                pendingInvHColMajor[7] = 0f
                pendingInvHColMajor[8] = 1f
            } else {
                // Convert row-major 3x3 homography into column-major mat3 for glUniformMatrix3fv.
                pendingInvHColMajor[0] = rowMajor[0]
                pendingInvHColMajor[1] = rowMajor[3]
                pendingInvHColMajor[2] = rowMajor[6]
                pendingInvHColMajor[3] = rowMajor[1]
                pendingInvHColMajor[4] = rowMajor[4]
                pendingInvHColMajor[5] = rowMajor[7]
                pendingInvHColMajor[6] = rowMajor[2]
                pendingInvHColMajor[7] = rowMajor[5]
                pendingInvHColMajor[8] = rowMajor[8]
            }
        }
    }

    override fun drawOes(
        oesTextureId: Int,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int,
    ) {
        prepareShader(ShaderType.OES, texMatrix)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTextureId)
        GLES20.glViewport(viewportX, viewportY, viewportWidth, viewportHeight)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    override fun drawRgb(
        textureId: Int,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int,
    ) {
        prepareShader(ShaderType.RGB, texMatrix)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glViewport(viewportX, viewportY, viewportWidth, viewportHeight)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
    }

    override fun drawYuv(
        yuvTextures: IntArray,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int,
    ) {
        prepareShader(ShaderType.YUV, texMatrix)
        for (i in 0 until 3) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, yuvTextures[i])
        }
        GLES20.glViewport(viewportX, viewportY, viewportWidth, viewportHeight)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        for (i in 0 until 3) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
    }

    override fun release() {
        currentShader?.release()
        currentShader = null
        currentShaderType = null
    }

    private fun prepareShader(shaderType: ShaderType, texMatrix: FloatArray) {
        val shader = if (shaderType == currentShaderType && currentShader != null) {
            currentShader!!
        } else {
            currentShader?.release()
            val created = GlShader(VERTEX_SHADER, buildFragmentShader(shaderType))
            created.useProgram()
            if (shaderType == ShaderType.YUV) {
                GLES20.glUniform1i(created.getUniformLocation("y_tex"), 0)
                GLES20.glUniform1i(created.getUniformLocation("u_tex"), 1)
                GLES20.glUniform1i(created.getUniformLocation("v_tex"), 2)
            } else {
                GLES20.glUniform1i(created.getUniformLocation("tex"), 0)
            }
            GlUtil.checkNoGLES2Error("Initialize HomographyGlDrawer uniforms")
            texMatrixLocation = created.getUniformLocation("tex_mat")
            invHomographyLocation = created.getUniformLocation("inv_h")
            created.setVertexAttribArray("in_pos", 2, FULL_RECTANGLE_BUFFER)
            created.setVertexAttribArray("in_tc", 2, FULL_RECTANGLE_TEXTURE_BUFFER)
            currentShaderType = shaderType
            currentShader = created
            created
        }

        shader.useProgram()
        shader.setVertexAttribArray("in_pos", 2, FULL_RECTANGLE_BUFFER)
        shader.setVertexAttribArray("in_tc", 2, FULL_RECTANGLE_TEXTURE_BUFFER)
        GLES20.glUniformMatrix4fv(texMatrixLocation, 1, false, texMatrix, 0)

        synchronized(matrixLock) {
            pendingInvHColMajor.copyInto(activeInvHColMajor)
        }
        GLES20.glUniformMatrix3fv(invHomographyLocation, 1, false, activeInvHColMajor, 0)
    }

    private fun buildFragmentShader(type: ShaderType): String = buildString {
        if (type == ShaderType.OES) {
            append("#extension GL_OES_EGL_image_external : require\n")
        }
        append(
            """
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vOutUv;
            uniform mat4 tex_mat;
            uniform mat3 inv_h;
            """.trimIndent(),
        )
        append('\n')
        when (type) {
            ShaderType.YUV -> {
                append(
                    """
                    uniform sampler2D y_tex;
                    uniform sampler2D u_tex;
                    uniform sampler2D v_tex;
                    vec4 sampleSource(vec2 p) {
                      float y = texture2D(y_tex, p).r * 1.16438;
                      float u = texture2D(u_tex, p).r;
                      float v = texture2D(v_tex, p).r;
                      return vec4(
                        y + 1.59603 * v - 0.874202,
                        y - 0.391762 * u - 0.812968 * v + 0.531668,
                        y + 2.01723 * u - 1.08563,
                        1.0
                      );
                    }
                    """.trimIndent(),
                )
            }
            ShaderType.OES -> {
                append(
                    """
                    uniform samplerExternalOES tex;
                    vec4 sampleSource(vec2 p) {
                      return texture2D(tex, p);
                    }
                    """.trimIndent(),
                )
            }
            ShaderType.RGB -> {
                append(
                    """
                    uniform sampler2D tex;
                    vec4 sampleSource(vec2 p) {
                      return texture2D(tex, p);
                    }
                    """.trimIndent(),
                )
            }
        }
        append('\n')
        append(
            """
            void main() {
              vec3 mapped = inv_h * vec3(vOutUv.x, vOutUv.y, 1.0);
              if (mapped.z <= 0.0001) {
                gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
              }
              vec2 srcUv = mapped.xy / mapped.z;
              if (srcUv.x < 0.0 || srcUv.x > 1.0 || srcUv.y < 0.0 || srcUv.y > 1.0) {
                gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                return;
              }
              vec2 tc = (tex_mat * vec4(srcUv.x, 1.0 - srcUv.y, 0.0, 1.0)).xy;
              gl_FragColor = sampleSource(tc);
            }
            """.trimIndent(),
        )
        append('\n')
    }

    companion object {
        private const val VERTEX_SHADER =
            "varying vec2 vOutUv;\n" +
                "attribute vec4 in_pos;\n" +
                "attribute vec2 in_tc;\n" +
                "void main() {\n" +
                "  gl_Position = in_pos;\n" +
                "  vOutUv = vec2(in_tc.x, 1.0 - in_tc.y);\n" +
                "}\n"

        private val FULL_RECTANGLE_BUFFER: FloatBuffer = GlUtil.createFloatBuffer(
            floatArrayOf(
                -1f, -1f,
                1f, -1f,
                -1f, 1f,
                1f, 1f,
            ),
        )

        private val FULL_RECTANGLE_TEXTURE_BUFFER: FloatBuffer = GlUtil.createFloatBuffer(
            floatArrayOf(
                0f, 0f,
                1f, 0f,
                0f, 1f,
                1f, 1f,
            ),
        )
    }
}

package com.remotion.gpubridge.encode

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Manages an EGL14 recordable window surface connected to a MediaCodec input Surface,
 * along with GLES20 shaders for both OES external textures (zero-copy VirtualDisplay)
 * and 2D Bitmap uploads (PixelCopy fallback with Y-flip).
 */
class EglEncoderCore(inputSurface: Surface) {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var programsInitialized = false
    private var released = false

    // OES external texture shader handles
    private var oesProgram = 0
    private var oesPosLoc = -1
    private var oesTexLoc = -1
    private var oesTexMatrixLoc = -1
    private var oesSamplerLoc = -1

    // 2D bitmap shader handles (Y-flipped for top-left Android Bitmaps)
    private var bmpProgram = 0
    private var bmpPosLoc = -1
    private var bmpTexLoc = -1
    private var bmpSamplerLoc = -1
    private var bmpTextureId = 0

    // Fullscreen triangle-strip quad: X, Y, U, V
    private val quadBuffer: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_VERTICES.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(QUAD_VERTICES)
            position(0)
        }

    init {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "Unable to get EGL14 default display" }

        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            "Unable to initialize EGL14"
        }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE
        )

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val ok = EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, configs.size, numConfigs, 0)
        check(ok && numConfigs[0] > 0 && configs[0] != null) {
            "Unable to find RGB8888 recordable EGLConfig"
        }

        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        checkEglError("eglCreateContext")
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "Failed to create EGLContext" }

        val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], inputSurface, surfaceAttribs, 0)
        checkEglError("eglCreateWindowSurface")
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "Failed to create EGLWindowSurface" }
    }

    /**
     * Makes this EGL context & MediaCodec input surface current on the calling thread.
     * Safe to invoke repeatedly on the encoder GL thread; lazily compiles GLES20 shaders.
     */
    fun makeCurrent() {
        check(!released) { "EglEncoderCore has already been released" }
        if (EGL14.eglGetCurrentContext() != eglContext ||
            EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) != eglSurface
        ) {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                checkEglError("eglMakeCurrent")
                throw RuntimeException("eglMakeCurrent failed")
            }
        }
        if (!programsInitialized) {
            initPrograms()
            programsInitialized = true
        }
    }

    /**
     * Detaches the EGL context from the current thread so another thread may bind it cleanly.
     */
    fun detachCurrent() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
        }
    }

    /**
     * Creates an OpenGL ES external OES texture bound to GL_TEXTURE_EXTERNAL_OES.
     * Must be called while this EGL context is current.
     */
    fun createExternalOesTexture(): Int {
        makeCurrent()
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val texId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        checkGlError("createExternalOesTexture")
        return texId
    }

    fun deleteTexture(texId: Int) {
        if (texId == 0 || released) return
        try {
            makeCurrent()
            GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
        } catch (_: Throwable) {
            // Ignore cleanup failure
        }
    }

    /**
     * Draws an OES external texture (e.g. from SurfaceTexture) onto the MediaCodec input surface.
     */
    fun drawOesTexture(
        texId: Int,
        texMatrix: FloatArray,
        viewportWidth: Int,
        viewportHeight: Int
    ) {
        makeCurrent()
        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(oesProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(oesSamplerLoc, 0)
        GLES20.glUniformMatrix4fv(oesTexMatrixLoc, 1, false, texMatrix, 0)

        bindQuadAttributes(oesPosLoc, oesTexLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(oesPosLoc)
        GLES20.glDisableVertexAttribArray(oesTexLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glUseProgram(0)
        checkGlError("drawOesTexture")
    }

    /**
     * Uploads an Android Bitmap (top-left origin) to a GL_TEXTURE_2D and draws it right-side-up
     * using the Y-flip shader onto the MediaCodec input surface.
     */
    fun drawBitmap(
        bitmap: Bitmap,
        viewportWidth: Int,
        viewportHeight: Int
    ) {
        makeCurrent()
        if (bmpTextureId == 0) {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            bmpTextureId = textures[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bmpTextureId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        } else {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bmpTextureId)
        }

        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)

        GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(bmpProgram)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bmpTextureId)
        GLES20.glUniform1i(bmpSamplerLoc, 0)

        bindQuadAttributes(bmpPosLoc, bmpTexLoc)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(bmpPosLoc)
        GLES20.glDisableVertexAttribArray(bmpTexLoc)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glUseProgram(0)
        checkGlError("drawBitmap")
    }

    fun setPresentationTime(ptsNs: Long) {
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsNs)
    }

    fun swapBuffers(): Boolean {
        val swapped = EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        if (!swapped) {
            Log.w(TAG, "eglSwapBuffers returned false: 0x${Integer.toHexString(EGL14.eglGetError())}")
        }
        return swapped
    }

    fun release() {
        if (released) return
        released = true

        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            try {
                if (EGL14.eglGetCurrentContext() == eglContext) {
                    if (oesProgram != 0) {
                        GLES20.glDeleteProgram(oesProgram)
                        oesProgram = 0
                    }
                    if (bmpProgram != 0) {
                        GLES20.glDeleteProgram(bmpProgram)
                        bmpProgram = 0
                    }
                    if (bmpTextureId != 0) {
                        GLES20.glDeleteTextures(1, intArrayOf(bmpTextureId), 0)
                        bmpTextureId = 0
                    }
                }
            } catch (_: Throwable) {
                // Ignore GL deletion error on shutdown
            }

            EGL14.eglMakeCurrent(
                eglDisplay,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_SURFACE,
                EGL14.EGL_NO_CONTEXT
            )
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
    }

    private fun initPrograms() {
        oesProgram = createProgram(OES_VERTEX_SHADER, OES_FRAGMENT_SHADER)
        oesPosLoc = GLES20.glGetAttribLocation(oesProgram, "aPosition")
        oesTexLoc = GLES20.glGetAttribLocation(oesProgram, "aTexCoord")
        oesTexMatrixLoc = GLES20.glGetUniformLocation(oesProgram, "uTexMatrix")
        oesSamplerLoc = GLES20.glGetUniformLocation(oesProgram, "sTexture")

        bmpProgram = createProgram(BITMAP_VERTEX_SHADER, BITMAP_FRAGMENT_SHADER)
        bmpPosLoc = GLES20.glGetAttribLocation(bmpProgram, "aPosition")
        bmpTexLoc = GLES20.glGetAttribLocation(bmpProgram, "aTexCoord")
        bmpSamplerLoc = GLES20.glGetUniformLocation(bmpProgram, "sTexture")
    }

    private fun bindQuadAttributes(posLoc: Int, texLoc: Int) {
        val strideBytes = 4 * 4
        quadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, strideBytes, quadBuffer)

        quadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, strideBytes, quadBuffer)
    }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)

        val program = GLES20.glCreateProgram()
        check(program != 0) { "glCreateProgram returned 0" }
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)

        val linkStatus = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linkStatus, 0)
        if (linkStatus[0] != GLES20.GL_TRUE) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            GLES20.glDeleteShader(vertexShader)
            GLES20.glDeleteShader(fragmentShader)
            throw RuntimeException("Could not link GLES program: $log")
        }

        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        check(shader != 0) { "glCreateShader failed for type $type" }
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)

        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw RuntimeException("Could not compile shader type=$type: $log")
        }
        return shader
    }

    private fun checkEglError(op: String) {
        val error = EGL14.eglGetError()
        if (error != EGL14.EGL_SUCCESS) {
            throw RuntimeException("$op: EGL error 0x${Integer.toHexString(error)}")
        }
    }

    private fun checkGlError(op: String) {
        val error = GLES20.glGetError()
        if (error != GLES20.GL_NO_ERROR) {
            throw RuntimeException("$op: GLES error 0x${Integer.toHexString(error)}")
        }
    }

    companion object {
        private const val TAG = "EglEncoderCore"
        const val EGL_RECORDABLE_ANDROID = 0x3142

        // Interleaved: x, y, u, v
        private val QUAD_VERTICES = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )

        private const val OES_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """

        private const val OES_FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """

        private const val BITMAP_VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = vec2(aTexCoord.x, 1.0 - aTexCoord.y);
            }
        """

        private const val BITMAP_FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """
    }
}

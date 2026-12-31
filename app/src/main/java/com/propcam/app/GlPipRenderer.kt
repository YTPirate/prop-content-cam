package com.propcam.app

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch

/**
 * Minimal OpenGL ES 2.0 compositor: draws primary camera full-screen and optional
 * secondary camera as a video-call PiP overlay onto both preview and MediaRecorder surfaces.
 */
class GlPipRenderer {

    private val thread = HandlerThread("PropCamGL").apply { start() }
    val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null

    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewW = 720
    private var previewH = 1280
    private var encoderW = 720
    private var encoderH = 1280

    private var program = 0
    private var aPosLoc = 0
    private var aTexLoc = 0
    private var uTexMatrixLoc = 0
    private var uMvpMatrixLoc = 0

    private var backTexId = 0
    private var frontTexId = 0
    var backSurfaceTexture: SurfaceTexture? = null
        private set
    var frontSurfaceTexture: SurfaceTexture? = null
        private set

    private var backOrientation = 90
    private var frontOrientation = 270
    @Volatile var dualEnabled = false
    @Volatile var swapped = false

    private val backStMatrix = FloatArray(16)
    private val frontStMatrix = FloatArray(16)
    private val workMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private val quadVerts: FloatBuffer = ByteBuffer.allocateDirect(16 * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            // x, y, u, v
            put(floatArrayOf(
                -1f, -1f, 0f, 0f,
                 1f, -1f, 1f, 0f,
                -1f,  1f, 0f, 1f,
                 1f,  1f, 1f, 1f
            ))
            position(0)
        }

    fun init(backSensorDeg: Int, frontSensorDeg: Int, onReady: (SurfaceTexture, SurfaceTexture) -> Unit) {
        handler.post {
            backOrientation = backSensorDeg
            frontOrientation = frontSensorDeg
            initEgl()
            // Temporary 1x1 pbuffer so we can compile shaders & textures before preview surface attaches
            val pbuf = EGL14.eglCreatePbufferSurface(
                eglDisplay, eglConfig,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(eglDisplay, pbuf, pbuf, eglContext)
            initGl()

            backTexId = createExternalTexture()
            frontTexId = createExternalTexture()

            backSurfaceTexture = SurfaceTexture(backTexId).apply {
                setDefaultBufferSize(1280, 720)
                setOnFrameAvailableListener({ renderFrame() }, handler)
            }
            frontSurfaceTexture = SurfaceTexture(frontTexId).apply {
                setDefaultBufferSize(1280, 720)
                setOnFrameAvailableListener({
                    if (!dualEnabled && swapped) renderFrame()
                }, handler)
            }

            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(eglDisplay, pbuf)

            onReady(backSurfaceTexture!!, frontSurfaceTexture!!)
        }
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        handler.post {
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
                previewEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && surface.isValid) {
                previewW = width
                previewH = height
                previewEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
                )
            }
            latch.countDown()
        }
        latch.await()
    }

    fun setEncoderSurface(surface: Surface?, width: Int, height: Int) {
        val latch = CountDownLatch(1)
        handler.post {
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
                encoderEglSurface = EGL14.EGL_NO_SURFACE
            }
            if (surface != null && surface.isValid) {
                encoderW = width
                encoderH = height
                encoderEglSurface = EGL14.eglCreateWindowSurface(
                    eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0
                )
            }
            latch.countDown()
        }
        latch.await()
    }

    private fun renderFrame() {
        val targetSurface = if (previewEglSurface != EGL14.EGL_NO_SURFACE) previewEglSurface else encoderEglSurface
        if (targetSurface == EGL14.EGL_NO_SURFACE) return

        EGL14.eglMakeCurrent(eglDisplay, targetSurface, targetSurface, eglContext)
        runCatching { backSurfaceTexture?.updateTexImage() }
        runCatching { frontSurfaceTexture?.updateTexImage() }
        backSurfaceTexture?.getTransformMatrix(backStMatrix)
        frontSurfaceTexture?.getTransformMatrix(frontStMatrix)

        val tsNs = backSurfaceTexture?.timestamp ?: System.nanoTime()

        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            if (targetSurface != previewEglSurface) {
                EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)
            }
            drawComposite(previewW, previewH)
            EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
        }

        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)
            drawComposite(encoderW, encoderH)
            EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, tsNs)
            EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
        }
    }

    private fun drawComposite(viewW: Int, viewH: Int) {
        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        val mainTex = if (swapped) frontTexId else backTexId
        val mainSt = if (swapped) frontStMatrix else backStMatrix
        val mainDeg = if (swapped) frontOrientation else backOrientation

        // Full-screen primary camera
        Matrix.setIdentityM(mvpMatrix, 0)
        drawQuad(mainTex, mainSt, mainDeg, mvpMatrix)

        // Video-call PiP overlay in top-right corner when dual camera is active
        if (dualEnabled) {
            val pipTex = if (swapped) backTexId else frontTexId
            val pipSt = if (swapped) backStMatrix else frontStMatrix
            val pipDeg = if (swapped) backOrientation else frontOrientation

            Matrix.setIdentityM(mvpMatrix, 0)
            // Top-right corner: center at (0.62, 0.56), scale 0.30 x 0.30
            Matrix.translateM(mvpMatrix, 0, 0.62f, 0.56f, 0f)
            Matrix.scaleM(mvpMatrix, 0, 0.30f, 0.30f, 1f)
            drawQuad(pipTex, pipSt, pipDeg, mvpMatrix)
        }
    }

    private fun drawQuad(texId: Int, stMatrix: FloatArray, sensorDeg: Int, mvp: FloatArray) {
        // Rotate UV around (0.5, 0.5) by sensor orientation so portrait output is upright
        val rot = FloatArray(16)
        Matrix.setIdentityM(rot, 0)
        Matrix.translateM(rot, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(rot, 0, sensorDeg.toFloat(), 0f, 0f, 1f)
        Matrix.translateM(rot, 0, -0.5f, -0.5f, 0f)
        Matrix.multiplyMM(workMatrix, 0, stMatrix, 0, rot, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, workMatrix, 0)
        GLES20.glUniformMatrix4fv(uMvpMatrixLoc, 1, false, mvp, 0)

        quadVerts.position(0)
        GLES20.glEnableVertexAttribArray(aPosLoc)
        GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 16, quadVerts)

        quadVerts.position(2)
        GLES20.glEnableVertexAttribArray(aTexLoc)
        GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 16, quadVerts)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, numConfigs, 0)
        eglConfig = configs[0]
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
    }

    private fun initGl() {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uMvpMatrix;
            uniform mat4 uTexMatrix;
            varying vec2 vTex;
            void main() {
                gl_Position = uMvpMatrix * aPos;
                vTex = (uTexMatrix * aTex).xy;
            }
        """.trimIndent())
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTex;
            uniform samplerExternalOES uTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTex);
            }
        """.trimIndent())
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        aPosLoc = GLES20.glGetAttribLocation(program, "aPos")
        aTexLoc = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uMvpMatrixLoc = GLES20.glGetUniformLocation(program, "uMvpMatrix")
    }

    private fun compileShader(type: Int, src: String): Int {
        val id = GLES20.glCreateShader(type)
        GLES20.glShaderSource(id, src)
        GLES20.glCompileShader(id)
        return id
    }

    private fun createExternalTexture(): Int {
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return tex[0]
    }

    fun release() {
        handler.post {
            backSurfaceTexture?.release()
            frontSurfaceTexture?.release()
            if (previewEglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            if (encoderEglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) EGL14.eglTerminate(eglDisplay)
            thread.quitSafely()
        }
    }
}

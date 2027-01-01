package com.cutbypham.tinycam

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight standalone OpenGL ES 3.0 processor for Camera2.
 * Loads the 33^3 .cube LUT asynchronously on the GL thread, renders preview with
 * hardware trilinear LUT + derivative focus peaking, and renders video recording
 * with exact tetrahedral LUT via texelFetch (no peaking).
 */
class LutSurfaceProcessor(
    context: Context,
    private val lutAssetPath: String?
) {
    private val appContext = context.applicationContext
    private val glThread = HandlerThread("TinyCam-GL", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val glHandler = Handler(glThread.looper)

    private val released = AtomicBoolean(false)
    @Volatile
    var lutEnabled: Boolean = false

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var currentEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewProgram = 0
    private var recordProgram = 0
    private var activeProgram = 0
    private var pTexMatrixLoc = -1
    private var rTexMatrixLoc = -1
    private var pBoundedLogLoc = -1
    private var rBoundedLogLoc = -1
    private var rFrameIdxLoc = -1
    @Volatile
    private var boundedLogInput: Boolean = false
    private var loggedDataSpace = false
    private var recordFrameIdx = 0L

    private var cameraTexId = 0
    private var lutTexId = 0
    private var quadVao = 0
    private var quadVbo = 0

    private val rawTexMatrix = FloatArray(16)
    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWidth = 0
    private var previewHeight = 0

    private var recordingEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordingWidth = 0
    private var recordingHeight = 0

    init {
        // Non-blocking: glHandler is a single FIFO thread, so subsequent calls
        // execute strictly after initGl().
        glHandler.post { initGl() }
    }

    fun setBoundedLogInput(enabled: Boolean) {
        boundedLogInput = enabled
    }

    /** Creates or reconfigures the camera input Surface at the given resolution. */
    fun createCameraInputSurface(width: Int, height: Int): Surface {
        var created: Surface? = null
        val latch = CountDownLatch(1)
        glHandler.post {
            inputSurfaceTexture?.setOnFrameAvailableListener(null)
            inputSurface?.release()
            inputSurfaceTexture?.release()

            val st = SurfaceTexture(cameraTexId).apply {
                setDefaultBufferSize(width, height)
                setOnFrameAvailableListener({ renderFrame() }, glHandler)
            }
            val surf = Surface(st)
            inputSurfaceTexture = st
            inputSurface = surf
            created = surf
            latch.countDown()
        }
        latch.await(2, TimeUnit.SECONDS)
        return created ?: error("Failed to create camera GL input surface")
    }

    fun setPreviewSurface(surface: Surface?, width: Int, height: Int) {
        if (surface != null) {
            // Non-blocking on surfaceCreated/surfaceChanged so cold start never stalls UI.
            glHandler.post {
                if (released.get()) return@post
                destroyPreviewSurfaceLocked()
                if (surface.isValid && width > 0 && height > 0) {
                    previewEglSurface = createWindowSurface(surface)
                    previewWidth = width
                    previewHeight = height
                }
            }
            return
        }

        // Only block when destroying the SurfaceView's surface so EGL releases it before Android does.
        val latch = CountDownLatch(1)
        glHandler.post {
            destroyPreviewSurfaceLocked()
            latch.countDown()
        }
        runCatching { latch.await(500, TimeUnit.MILLISECONDS) }
    }

    fun attachRecordingSurface(surface: Surface, width: Int, height: Int) {
        glHandler.post {
            if (released.get()) return@post
            detachRecordingSurfaceLocked()
            val eglSurf = createWindowSurface(surface)
            if (eglSurf !== EGL14.EGL_NO_SURFACE) {
                recordingEglSurface = eglSurf
                recordingWidth = width
                recordingHeight = height
            }
        }
    }

    fun detachRecordingSurface() {
        val latch = CountDownLatch(1)
        glHandler.post {
            detachRecordingSurfaceLocked()
            latch.countDown()
        }
        runCatching { latch.await(1, TimeUnit.SECONDS) }
    }

    private fun destroyPreviewSurfaceLocked() {
        if (previewEglSurface !== EGL14.EGL_NO_SURFACE && eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            if (currentEglSurface === previewEglSurface) {
                EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
                currentEglSurface = dummySurface
            }
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
        }
        previewEglSurface = EGL14.EGL_NO_SURFACE
        previewWidth = 0
        previewHeight = 0
    }

    private fun detachRecordingSurfaceLocked() {
        if (recordingEglSurface !== EGL14.EGL_NO_SURFACE && eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            if (currentEglSurface === recordingEglSurface) {
                EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
                currentEglSurface = dummySurface
            }
            EGL14.eglDestroySurface(eglDisplay, recordingEglSurface)
        }
        recordingEglSurface = EGL14.EGL_NO_SURFACE
        recordingWidth = 0
        recordingHeight = 0
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        glHandler.post {
            detachRecordingSurfaceLocked()
            destroyPreviewSurfaceLocked()
            inputSurfaceTexture?.setOnFrameAvailableListener(null)
            inputSurface?.release()
            inputSurfaceTexture?.release()
            inputSurface = null
            inputSurfaceTexture = null

            if (previewProgram != 0) GLES30.glDeleteProgram(previewProgram)
            if (recordProgram != 0) GLES30.glDeleteProgram(recordProgram)
            if (quadVao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(quadVao), 0)
            if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
            if (cameraTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(cameraTexId), 0)
            if (lutTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTexId), 0)

            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
                currentEglSurface = EGL14.EGL_NO_SURFACE
                if (dummySurface !== EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, dummySurface)
                }
                if (eglContext !== EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglTerminate(eglDisplay)
            }
            glThread.quitSafely()
        }
    }

    private fun initGl() {
        val loadedLut = lutAssetPath?.let { path ->
            runCatching {
                CubeLut.fromAsset(appContext, path)
            }.onFailure {
                Log.e(TAG, "Failed to load LUT asset", it)
            }.getOrNull()
        }
        lutEnabled = loadedLut != null

        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) { "EGL init failed" }

        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0))
        eglConfig = configs[0] ?: error("No EGL ES 3.0 config")

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        dummySurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, dummySurface, dummySurface, eglContext)
        currentEglSurface = dummySurface

        // Compile preview & record programs
        previewProgram = linkProgram(LutShaders.VERTEX_SHADER, LutShaders.FRAGMENT_SHADER_PREVIEW)
        recordProgram = linkProgram(LutShaders.VERTEX_SHADER, LutShaders.FRAGMENT_SHADER_RECORD)
        pTexMatrixLoc = GLES30.glGetUniformLocation(previewProgram, "uTexMatrix")
        rTexMatrixLoc = GLES30.glGetUniformLocation(recordProgram, "uTexMatrix")
        pBoundedLogLoc = GLES30.glGetUniformLocation(previewProgram, "uBoundedLogInput")
        rBoundedLogLoc = GLES30.glGetUniformLocation(recordProgram, "uBoundedLogInput")
        rFrameIdxLoc = GLES30.glGetUniformLocation(recordProgram, "uFrameIdx")

        val lutSize = (loadedLut?.size ?: 2).toFloat()
        val lutEnabledF = if (lutEnabled) 1f else 0f

        GLES30.glUseProgram(previewProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(previewProgram, "uCameraTex"), 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(previewProgram, "uLutTex"), 1)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(previewProgram, "uLutSize"), lutSize)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(previewProgram, "uLutEnabled"), lutEnabledF)

        GLES30.glUseProgram(recordProgram)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(recordProgram, "uCameraTex"), 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(recordProgram, "uLutTex"), 1)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(recordProgram, "uLutSize"), lutSize)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(recordProgram, "uLutEnabled"), lutEnabledF)
        activeProgram = recordProgram

        // Create textures
        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        cameraTexId = texIds[0]
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        lutTexId = texIds[1]
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        // GL_NEAREST + GL_RGBA16F paired with highp FP32 4-fetch texelFetch tetrahedral shader (v5.1)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        if (loadedLut != null) {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            loadedLut.rgba16fBuffer.position(0)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                GLES30.GL_RGBA16F,
                loadedLut.size,
                loadedLut.size,
                loadedLut.size,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_HALF_FLOAT,
                loadedLut.rgba16fBuffer
            )
            Log.i(TAG, "Uploaded ${loadedLut.size}^3 RGBA16F LUT (corner canary passed)")
        } else {
            val zeroH = android.util.Half.toHalf(0f)
            val oneH = android.util.Half.toHalf(1f)
            val id = ByteBuffer.allocateDirect(8 * 8).order(ByteOrder.nativeOrder()).apply {
                for (b in 0..1) for (g in 0..1) for (r in 0..1) {
                    putShort(if (r == 1) oneH else zeroH)
                    putShort(if (g == 1) oneH else zeroH)
                    putShort(if (b == 1) oneH else zeroH)
                    putShort(oneH)
                }
                flip()
            }
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F, 2, 2, 2, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, id)
        }

        // Setup interleaved VAO + VBO once
        val quadBuf = ByteBuffer.allocateDirect(QUAD_INTERLEAVED.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(QUAD_INTERLEAVED).position(0) }

        val vaos = IntArray(1)
        val vbos = IntArray(1)
        GLES30.glGenVertexArrays(1, vaos, 0)
        GLES30.glGenBuffers(1, vbos, 0)
        quadVao = vaos[0]
        quadVbo = vbos[0]
        GLES30.glBindVertexArray(quadVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, QUAD_INTERLEAVED.size * 4, quadBuf, GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    private fun renderFrame() {
        if (released.get()) return
        val st = inputSurfaceTexture ?: return
        // Ensure texture unit 0 is active so updateTexImage() never clobbers unit 1 (3D LUT)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        st.updateTexImage()
        if (!loggedDataSpace && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            loggedDataSpace = true
            runCatching {
                Log.i(TAG, "SurfaceTexture DataSpace = 0x${Integer.toHexString(st.dataSpace)}")
            }
        }
        st.getTransformMatrix(rawTexMatrix)
        val ts = st.timestamp
        val logFlag = if (boundedLogInput) 1f else 0f

        drawTo(previewEglSurface, previewWidth, previewHeight, ts, previewProgram, pTexMatrixLoc, pBoundedLogLoc, logFlag, -1, 0f)
        val fIdx = (recordFrameIdx++ % 1024L).toFloat()
        drawTo(recordingEglSurface, recordingWidth, recordingHeight, ts, recordProgram, rTexMatrixLoc, rBoundedLogLoc, logFlag, rFrameIdxLoc, fIdx)
    }

    private fun drawTo(
        eglSurf: EGLSurface,
        w: Int,
        h: Int,
        timestampNs: Long,
        prog: Int,
        texMatrixLoc: Int,
        boundedLogLoc: Int,
        boundedLogVal: Float,
        frameIdxLoc: Int,
        frameIdxVal: Float
    ) {
        if (eglSurf === EGL14.EGL_NO_SURFACE || w <= 0 || h <= 0) return
        if (currentEglSurface !== eglSurf) {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)) {
                Log.w(TAG, "eglMakeCurrent failed")
                return
            }
            currentEglSurface = eglSurf
        }
        GLES30.glViewport(0, 0, w, h)
        if (activeProgram != prog) {
            GLES30.glUseProgram(prog)
            activeProgram = prog
        }
        GLES30.glUniformMatrix4fv(texMatrixLoc, 1, false, rawTexMatrix, 0)
        if (boundedLogLoc >= 0) GLES30.glUniform1f(boundedLogLoc, boundedLogVal)
        if (frameIdxLoc >= 0) GLES30.glUniform1f(frameIdxLoc, frameIdxVal)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurf, timestampNs)
        EGL14.eglSwapBuffers(eglDisplay, eglSurf)
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        return try {
            EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
        } catch (t: Throwable) {
            Log.e(TAG, "createWindowSurface failed", t)
            EGL14.EGL_NO_SURFACE
        }
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        check(status[0] == GLES30.GL_TRUE) {
            "Shader compile failed: ${GLES30.glGetShaderInfoLog(shader)}"
        }
        return shader
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        val status = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, status, 0)
        check(status[0] == GLES30.GL_TRUE) {
            "Program link failed: ${GLES30.glGetProgramInfoLog(prog)}"
        }
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        return prog
    }

    companion object {
        private const val TAG = "LutSurfaceProcessor"
        // Interleaved (x, y, u, v) triangle strip
        private val QUAD_INTERLEAVED = floatArrayOf(
            -1f, -1f, 0f, 0f,
             1f, -1f, 1f, 0f,
            -1f,  1f, 0f, 1f,
             1f,  1f, 1f, 1f
        )
    }
}

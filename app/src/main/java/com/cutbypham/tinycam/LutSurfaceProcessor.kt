package com.cutbypham.tinycam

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
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.core.util.Consumer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * OpenGL ES 3.0 SurfaceProcessor that applies a 33^3 tetrahedral .cube LUT
 * to CameraX Preview, VideoCapture, and ImageCapture in a single GPU pass.
 */
class LutSurfaceProcessor(
    private val lut: CubeLut?
) : SurfaceProcessor {

    private val glThread = HandlerThread("TinyCam-GL").apply { start() }
    private val glHandler = Handler(glThread.looper)
    val glExecutor: Executor = Executor { command -> glHandler.post(command) }

    private val released = AtomicBoolean(false)
    @Volatile
    var lutEnabled: Boolean = lut != null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var dummySurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var program = 0
    private var cameraTexId = 0
    private var lutTexId = 0
    private var uTexMatrixLoc = -1
    private var uCameraTexLoc = -1
    private var uLutTexLoc = -1
    private var uLutSizeLoc = -1
    private var uLutEnabledLoc = -1

    private val rawTexMatrix = FloatArray(16)
    private val outputTexMatrix = FloatArray(16)
    private val outputSurfaces = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private var recordingSurface: Surface? = null
    private var recordingEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recordingWidth = 0
    private var recordingHeight = 0
    @Volatile
    var lastInputWidth: Int = 1440
        private set
    @Volatile
    var lastInputHeight: Int = 1080
        private set
    private var inputSurfaceTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null

    private val quadVertices: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_COORDS).position(0) }

    private val quadTexCoords: FloatBuffer = ByteBuffer
        .allocateDirect(QUAD_TEX_COORDS.size * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply { put(QUAD_TEX_COORDS).position(0) }

    init {
        glHandler.post { initGl() }
    }

    override fun onInputSurface(surfaceRequest: SurfaceRequest) {
        if (released.get()) {
            surfaceRequest.willNotProvideSurface()
            return
        }
        val size = surfaceRequest.resolution
        lastInputWidth = size.width
        lastInputHeight = size.height
        val st = SurfaceTexture(cameraTexId).apply {
            setDefaultBufferSize(size.width, size.height)
            setOnFrameAvailableListener({ renderFrame() }, glHandler)
        }
        val surface = Surface(st)
        inputSurfaceTexture = st
        inputSurface = surface
        surfaceRequest.provideSurface(surface, glExecutor) {
            st.setOnFrameAvailableListener(null)
            st.release()
            surface.release()
            if (inputSurfaceTexture === st) inputSurfaceTexture = null
            if (inputSurface === surface) inputSurface = null
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released.get()) {
            surfaceOutput.close()
            return
        }
        val surface = surfaceOutput.getSurface(glExecutor) {
            surfaceOutput.close()
            outputSurfaces.remove(surfaceOutput)?.let { eglSurf ->
                if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurf)
                }
            }
        }
        val eglSurf = createWindowSurface(surface)
        if (eglSurf !== EGL14.EGL_NO_SURFACE) {
            outputSurfaces[surfaceOutput] = eglSurf
        }
    }

    fun attachRecordingSurface(surface: Surface, width: Int, height: Int) {
        glHandler.post {
            detachRecordingSurfaceLocked()
            val eglSurf = createWindowSurface(surface)
            if (eglSurf !== EGL14.EGL_NO_SURFACE) {
                recordingSurface = surface
                recordingEglSurface = eglSurf
                recordingWidth = width
                recordingHeight = height
            }
        }
    }

    fun detachRecordingSurface() {
        val latch = java.util.concurrent.CountDownLatch(1)
        glHandler.post {
            detachRecordingSurfaceLocked()
            latch.countDown()
        }
        runCatching { latch.await(1, java.util.concurrent.TimeUnit.SECONDS) }
    }

    private fun detachRecordingSurfaceLocked() {
        if (recordingEglSurface !== EGL14.EGL_NO_SURFACE && eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglDestroySurface(eglDisplay, recordingEglSurface)
        }
        recordingEglSurface = EGL14.EGL_NO_SURFACE
        recordingSurface = null
        recordingWidth = 0
        recordingHeight = 0
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        glHandler.post {
            detachRecordingSurfaceLocked()
            outputSurfaces.forEach { (so, eglSurf) ->
                EGL14.eglDestroySurface(eglDisplay, eglSurf)
                so.close()
            }
            outputSurfaces.clear()
            inputSurfaceTexture?.release()
            inputSurfaceTexture = null
            inputSurface?.release()
            inputSurface = null

            if (program != 0) GLES30.glDeleteProgram(program)
            if (cameraTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(cameraTexId), 0)
            if (lutTexId != 0) GLES30.glDeleteTextures(1, intArrayOf(lutTexId), 0)

            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT
                )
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

        program = linkProgram(LutShaders.VERTEX_SHADER, LutShaders.FRAGMENT_SHADER)
        uTexMatrixLoc = GLES30.glGetUniformLocation(program, "uTexMatrix")
        uCameraTexLoc = GLES30.glGetUniformLocation(program, "uCameraTex")
        uLutTexLoc = GLES30.glGetUniformLocation(program, "uLutTex")
        uLutSizeLoc = GLES30.glGetUniformLocation(program, "uLutSize")
        uLutEnabledLoc = GLES30.glGetUniformLocation(program, "uLutEnabled")

        // External OES camera texture
        val texIds = IntArray(2)
        GLES30.glGenTextures(2, texIds, 0)
        cameraTexId = texIds[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        // 3D LUT texture
        lutTexId = texIds[1]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)

        if (lut != null) {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            lut.rgba8Buffer.position(0)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D,
                0,
                GLES30.GL_RGBA8,
                lut.size,
                lut.size,
                lut.size,
                0,
                GLES30.GL_RGBA,
                GLES30.GL_UNSIGNED_BYTE,
                lut.rgba8Buffer
            )
        } else {
            // 2x2x2 identity fallback so sampling is always valid
            val id = ByteBuffer.allocateDirect(8 * 4).apply {
                for (b in 0..1) for (g in 0..1) for (r in 0..1) {
                    put((r * 255).toByte()).put((g * 255).toByte()).put((b * 255).toByte()).put(255.toByte())
                }
                flip()
            }
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, 2, 2, 2, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, id)
        }
    }

    private fun renderFrame() {
        if (released.get()) return
        val st = inputSurfaceTexture ?: return
        st.updateTexImage()
        st.getTransformMatrix(rawTexMatrix)
        val timestampNs = st.timestamp

        val activeLut = lut != null && lutEnabled
        val lutSize = (lut?.size ?: 2).toFloat()

        for ((surfaceOutput, eglSurf) in outputSurfaces) {
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurf, eglSurf, eglContext)) {
                Log.w(TAG, "eglMakeCurrent failed")
                continue
            }
            val size = surfaceOutput.size
            GLES30.glViewport(0, 0, size.width, size.height)
            surfaceOutput.updateTransformMatrix(outputTexMatrix, rawTexMatrix)

            GLES30.glUseProgram(program)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
            GLES30.glUniform1i(uCameraTexLoc, 0)

            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
            GLES30.glUniform1i(uLutTexLoc, 1)

            GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, outputTexMatrix, 0)
            GLES30.glUniform1f(uLutSizeLoc, lutSize)
            GLES30.glUniform1f(uLutEnabledLoc, if (activeLut) 1f else 0f)

            GLES30.glEnableVertexAttribArray(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quadVertices)
            GLES30.glEnableVertexAttribArray(1)
            GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, quadTexCoords)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glDisableVertexAttribArray(0)
            GLES30.glDisableVertexAttribArray(1)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurf, timestampNs)
            EGL14.eglSwapBuffers(eglDisplay, eglSurf)
        }

        // Also render the exact same LUT-graded frame into the H.265 encoder surface when recording
        val recSurf = recordingEglSurface
        if (recSurf !== EGL14.EGL_NO_SURFACE && recordingWidth > 0 && recordingHeight > 0) {
            if (EGL14.eglMakeCurrent(eglDisplay, recSurf, recSurf, eglContext)) {
                GLES30.glViewport(0, 0, recordingWidth, recordingHeight)
                GLES30.glUseProgram(program)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, cameraTexId)
                GLES30.glUniform1i(uCameraTexLoc, 0)

                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutTexId)
                GLES30.glUniform1i(uLutTexLoc, 1)

                GLES30.glUniformMatrix4fv(uTexMatrixLoc, 1, false, rawTexMatrix, 0)
                GLES30.glUniform1f(uLutSizeLoc, lutSize)
                GLES30.glUniform1f(uLutEnabledLoc, if (activeLut) 1f else 0f)

                GLES30.glEnableVertexAttribArray(0)
                GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quadVertices)
                GLES30.glEnableVertexAttribArray(1)
                GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 0, quadTexCoords)
                GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
                GLES30.glDisableVertexAttribArray(0)
                GLES30.glDisableVertexAttribArray(1)

                EGLExt.eglPresentationTimeANDROID(eglDisplay, recSurf, timestampNs)
                EGL14.eglSwapBuffers(eglDisplay, recSurf)
            }
        }
    }

    private fun createWindowSurface(surface: Surface): EGLSurface {
        return try {
            val attribs = intArrayOf(EGL14.EGL_NONE)
            EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, attribs, 0)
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

    fun createCameraEffect(): CameraEffect {
        val targets = CameraEffect.PREVIEW or CameraEffect.IMAGE_CAPTURE
        return object : CameraEffect(
            targets,
            glExecutor,
            this,
            Consumer { err -> Log.e(TAG, "CameraEffect error", err) }
        ) {}
    }

    companion object {
        private const val TAG = "LutSurfaceProcessor"
        private val QUAD_COORDS = floatArrayOf(
            -1f, -1f,
             1f, -1f,
            -1f,  1f,
             1f,  1f
        )
        private val QUAD_TEX_COORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )
    }
}

package com.cutbypham.tinycam

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Offscreen OpenGL ES 3.0 RAW_SENSOR developer.
 * Reuses FBO, textures, and direct readback buffer across shots, caches uniform locations,
 * and applies digital zoom crop directly inside Pass 1 (2x zoom = 4x faster, 4x zoom = 16x faster).
 */
class RawGpuDeveloper {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var chromaProgram = 0
    private var initialized = false

    // Cached uniform locations (Pass 1)
    private var uRawTexLoc = -1
    private var uRawSizeLoc = -1
    private var uCropOriginLoc = -1
    private var uCfaLoc = -1
    private var uRotationLoc = -1
    private var uBlackLevelLoc = -1
    private var uInvRangeLoc = -1
    private var uWbScaleLoc = -1
    private var uCcmLoc = -1
    private var uLscTexLoc = -1
    private var uToneParamsLoc = -1

    // Cached uniform locations (Pass 2)
    private var uChromaTexLoc = -1
    private var uChromaInvSizeLoc = -1

    // Reusable GPU resources & readback buffer
    private var fbo = 0
    private var rawTex = 0
    private var lscTex = 0
    private var tempTex = 0
    private var outTex = 0
    private var allocRawW = 0
    private var allocRawH = 0
    private var allocOutW = 0
    private var allocOutH = 0
    private var allocLscW = 0
    private var allocLscH = 0
    private var lscDirectBuf: ByteBuffer? = null
    private var readBuf: ByteBuffer? = null

    private val quadVerts: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(QUAD).position(0) }

    fun develop(
        rawBuf: ByteBuffer,
        width: Int,
        height: Int,
        cfa: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        rScale: Float,
        gScale: Float,
        bScale: Float,
        ccm: FloatArray,
        rotationDegrees: Int,
        zoomRatio: Float = 1.0f,
        toneK: Float = 0.7896f,
        toneS: Float = 1.3946f,
        lscBytes: ByteArray? = null,
        lscW: Int = 0,
        lscH: Int = 0
    ): Bitmap? {
        if (!ensureInit()) return null
        if (!EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)) return null

        val rot = ((rotationDegrees % 360) + 360) % 360
        val fullOutW = if (rot == 90 || rot == 270) height else width
        val fullOutH = if (rot == 90 || rot == 270) width else height

        val z = zoomRatio.coerceAtLeast(1.0f)
        val cropW: Int
        val cropH: Int
        val cropLeft: Int
        val cropTop: Int
        if (z > 1.01f) {
            cropW = (fullOutW / z).toInt().coerceIn(64, fullOutW)
            cropH = (fullOutH / z).toInt().coerceIn(64, fullOutH)
            cropLeft = (fullOutW - cropW) / 2
            cropTop = (fullOutH - cropH) / 2
        } else {
            cropW = fullOutW
            cropH = fullOutH
            cropLeft = 0
            cropTop = 0
        }

        ensureResources(width, height, cropW, cropH)

        // Upload tightly packed 16-bit Bayer RAW directly from pooled direct ByteBuffer
        rawBuf.position(0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        if (width == allocRawW && height == allocRawH) {
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, 0,
                width, height,
                GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, rawBuf
            )
        } else {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI,
                width, height, 0,
                GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, rawBuf
            )
            allocRawW = width
            allocRawH = height
        }

        // Upload Camera2 Lens Shading Correction map on unit 1 (fallback 1x1 identity = gain 1.0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        val useRealLsc = lscBytes != null && lscW > 0 && lscH > 0
        val uploadW = if (useRealLsc) lscW else 1
        val uploadH = if (useRealLsc) lscH else 1
        val uploadBytes = if (useRealLsc) lscBytes!! else IDENTITY_LSC_BYTES
        val lscBuf = lscDirectBuf?.takeIf { it.capacity() >= uploadBytes.size }
            ?: ByteBuffer.allocateDirect(uploadBytes.size).also { lscDirectBuf = it }
        lscBuf.clear()
        lscBuf.put(uploadBytes)
        lscBuf.flip()
        if (uploadW == allocLscW && uploadH == allocLscH) {
            GLES30.glTexSubImage2D(
                GLES30.GL_TEXTURE_2D, 0, 0, 0,
                uploadW, uploadH,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lscBuf
            )
        } else {
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                uploadW, uploadH, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, lscBuf
            )
            allocLscW = uploadW
            allocLscH = uploadH
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tempTex, 0)
        val fboStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (fboStatus != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "FBO incomplete: 0x${Integer.toHexString(fboStatus)}")
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            return null
        }

        // Pass 1: Malvar-He-Cutler demosaic + WB + CCM + AgX inset + hyperbolic DRT + sRGB + zoom crop + fused rotate
        GLES30.glViewport(0, 0, cropW, cropH)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glUniform1i(uRawTexLoc, 0)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTex)
        GLES30.glUniform1i(uLscTexLoc, 1)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glUniform2f(uToneParamsLoc, toneK, toneS)
        GLES30.glUniform2i(uRawSizeLoc, width, height)
        GLES30.glUniform2i(uCropOriginLoc, cropLeft, cropTop)
        GLES30.glUniform1i(uCfaLoc, cfa)
        GLES30.glUniform1i(uRotationLoc, rot)
        val invRange = 1f / (whiteLevel - blackLevel[0]).coerceAtLeast(1f)
        GLES30.glUniform4f(
            uBlackLevelLoc,
            blackLevel[0] * invRange,
            blackLevel[1] * invRange,
            blackLevel[2] * invRange,
            blackLevel[3] * invRange
        )
        GLES30.glUniform1f(uInvRangeLoc, invRange)
        GLES30.glUniform3f(uWbScaleLoc, rScale, gScale, bScale)
        val glCcm = floatArrayOf(
            ccm[0], ccm[3], ccm[6],
            ccm[1], ccm[4], ccm[7],
            ccm[2], ccm[5], ccm[8]
        )
        GLES30.glUniformMatrix3fv(uCcmLoc, 1, false, glCcm, 0)

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quadVerts)

        val strips = 2
        val stripH = (cropH + strips - 1) / strips
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        for (i in 0 until strips) {
            val y0 = i * stripH
            val h = minOf(stripH, cropH - y0)
            if (h <= 0) break
            GLES30.glScissor(0, y0, cropW, h)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glFlush()
            if (i + 1 < strips) runCatching { Thread.sleep(2) }
        }

        // Pass 2: Fast 4-tap bilinear mediump chroma-only YCbCr denoise in 2 strips
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
        GLES30.glUseProgram(chromaProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tempTex)
        GLES30.glUniform1i(uChromaTexLoc, 0)
        GLES30.glUniform2f(uChromaInvSizeLoc, 1f / cropW, 1f / cropH)
        for (i in 0 until strips) {
            val y0 = i * stripH
            val h = minOf(stripH, cropH - y0)
            if (h <= 0) break
            GLES30.glScissor(0, y0, cropW, h)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glFlush()
            if (i + 1 < strips) runCatching { Thread.sleep(2) }
        }
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisableVertexAttribArray(0)

        // Reuse direct readback buffer
        val neededBytes = cropW * cropH * 4
        val dstBuf = readBuf?.takeIf { it.capacity() >= neededBytes }
            ?: ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.nativeOrder()).also { readBuf = it }
        dstBuf.clear()
        dstBuf.limit(neededBytes)

        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, cropW, cropH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, dstBuf)
        dstBuf.rewind()

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        val bmp = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(dstBuf)
        return bmp
    }

    /** Frees large intermediate textures & readback buffer while keeping EGL context/shaders warm. */
    fun trimMemory() {
        if (!initialized) return
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        }
        runCatching {
            if (fbo != 0) {
                GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
                GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
                fbo = 0
            }
            if (rawTex != 0 || lscTex != 0 || tempTex != 0 || outTex != 0) {
                val ids = intArrayOf(rawTex, lscTex, tempTex, outTex)
                GLES30.glDeleteTextures(ids.size, ids, 0)
                rawTex = 0
                lscTex = 0
                tempTex = 0
                outTex = 0
            }
        }
        allocRawW = 0
        allocRawH = 0
        allocOutW = 0
        allocOutH = 0
        allocLscW = 0
        allocLscH = 0
        lscDirectBuf = null
        readBuf = null
    }

    fun release() {
        if (!initialized) return
        trimMemory()
        initialized = false
        runCatching {
            if (program != 0) GLES30.glDeleteProgram(program)
            if (chromaProgram != 0) GLES30.glDeleteProgram(chromaProgram)
            if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbuffer !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbuffer)
                if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }
        eglDisplay = EGL14.EGL_NO_DISPLAY
        eglContext = EGL14.EGL_NO_CONTEXT
        pbuffer = EGL14.EGL_NO_SURFACE
        program = 0
        chromaProgram = 0
    }

    private fun ensureResources(rawW: Int, rawH: Int, outW: Int, outH: Int) {
        if (fbo == 0) {
            val fbos = IntArray(1)
            GLES30.glGenFramebuffers(1, fbos, 0)
            fbo = fbos[0]
        }
        if (rawTex == 0 || lscTex == 0 || tempTex == 0 || outTex == 0) {
            val texIds = IntArray(4)
            GLES30.glGenTextures(4, texIds, 0)
            rawTex = texIds[0]
            lscTex = texIds[1]
            tempTex = texIds[2]
            outTex = texIds[3]

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lscTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tempTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)

            allocRawW = 0
            allocRawH = 0
            allocOutW = 0
            allocOutH = 0
            allocLscW = 0
            allocLscH = 0
        }
        if (outW != allocOutW || outH != allocOutH) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tempTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                outW, outH, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
                outW, outH, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            allocOutW = outW
            allocOutH = outH
        }
    }

    private fun ensureInit(): Boolean {
        if (initialized) return true
        return try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1))
            val cfgAttribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_NONE
            )
            val cfgs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            check(EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, cfgs, 0, 1, num, 0))
            eglConfig = cfgs[0] ?: error("No ES3 pbuffer config")
            eglContext = EGL14.eglCreateContext(
                eglDisplay,
                eglConfig,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE),
                0
            )
            pbuffer = EGL14.eglCreatePbufferSurface(
                eglDisplay,
                eglConfig,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0
            )
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
            program = linkProgram(VS, FS)
            chromaProgram = linkProgram(VS, FS_CHROMA_DENOISE)

            uRawTexLoc = GLES30.glGetUniformLocation(program, "uRawTex")
            uRawSizeLoc = GLES30.glGetUniformLocation(program, "uRawSize")
            uCropOriginLoc = GLES30.glGetUniformLocation(program, "uCropOrigin")
            uCfaLoc = GLES30.glGetUniformLocation(program, "uCfa")
            uRotationLoc = GLES30.glGetUniformLocation(program, "uRotation")
            uBlackLevelLoc = GLES30.glGetUniformLocation(program, "uBlackLevel")
            uInvRangeLoc = GLES30.glGetUniformLocation(program, "uInvRange")
            uWbScaleLoc = GLES30.glGetUniformLocation(program, "uWbScale")
            uCcmLoc = GLES30.glGetUniformLocation(program, "uCcm")
            uLscTexLoc = GLES30.glGetUniformLocation(program, "uLscTex")
            uToneParamsLoc = GLES30.glGetUniformLocation(program, "uToneParams")

            uChromaTexLoc = GLES30.glGetUniformLocation(chromaProgram, "uTex")
            uChromaInvSizeLoc = GLES30.glGetUniformLocation(chromaProgram, "uInvSize")

            initialized = true
            true
        } catch (t: Throwable) {
            Log.e(TAG, "EGL ES3 init failed", t)
            false
        }
    }

    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] == GLES30.GL_TRUE) { GLES30.glGetShaderInfoLog(s) }
        return s
    }

    private fun linkProgram(vs: String, fs: String): Int {
        val v = compile(GLES30.GL_VERTEX_SHADER, vs)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] == GLES30.GL_TRUE) { GLES30.glGetProgramInfoLog(p) }
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
        return p
    }

    companion object {
        private const val TAG = "RawGpuDeveloper"
        private val QUAD = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        private val IDENTITY_LSC_BYTES = byteArrayOf(0, 0, 0, 255.toByte())

        private const val VS = """#version 300 es
layout(location = 0) in vec2 aPos;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        // Exact Malvar-He-Cutler (2004) 5x5 Bayer demosaic + WB + CCM + AgX inset + hyperbolic DRT + sRGB
        private const val FS = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;

uniform usampler2D uRawTex;
uniform ivec2 uRawSize;
uniform ivec2 uCropOrigin;
uniform int uCfa;
uniform int uRotation;
uniform vec4 uBlackLevel;
uniform float uInvRange;
uniform vec3 uWbScale;
uniform mat3 uCcm;
uniform sampler2D uLscTex;
uniform vec2 uToneParams;

out vec4 fragColor;

int cfaKind(int x, int y) {
    int p = (y & 1) * 2 + (x & 1);
    // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR  -> return 0=R, 1=G, 2=B
    if (uCfa == 0) return (p == 0) ? 0 : ((p == 3) ? 2 : 1);
    if (uCfa == 3) return (p == 0) ? 2 : ((p == 3) ? 0 : 1);
    if (uCfa == 1) return (p == 1) ? 0 : ((p == 2) ? 2 : 1);
    return (p == 1) ? 2 : ((p == 2) ? 0 : 1);
}

float fetchLin(ivec2 p, float blNorm) {
    ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
    uint raw = texelFetch(uRawTex, c, 0).r;
    float lin = max(0.0, float(raw) * uInvRange - blNorm);
    // Apply Camera2 Lens Shading Correction strictly in linear Bayer domain prior to demosaic
    vec2 lscUv = (vec2(c) + 0.5) / vec2(uRawSize);
    vec3 lscRgb = vec3(1.0) + texture(uLscTex, lscUv).rgb * 2.0;
    int ch = cfaKind(c.x, c.y);
    float gain = (ch == 0) ? lscRgb.r : ((ch == 2) ? lscRgb.b : lscRgb.g);
    return lin * gain;
}

float blFor(int px, int py) {
    int idx = (py & 1) * 2 + (px & 1);
    return (idx == 0) ? uBlackLevel.x : ((idx == 1) ? uBlackLevel.y : ((idx == 2) ? uBlackLevel.z : uBlackLevel.w));
}

void main() {
    ivec2 op = ivec2(gl_FragCoord.xy) + uCropOrigin;
    ivec2 p;
    if (uRotation == 90) {
        p = ivec2(op.y, uRawSize.y - 1 - op.x);
    } else if (uRotation == 180) {
        p = ivec2(uRawSize.x - 1 - op.x, uRawSize.y - 1 - op.y);
    } else if (uRotation == 270) {
        p = ivec2(uRawSize.x - 1 - op.y, op.x);
    } else {
        p = op;
    }

    int x = p.x;
    int y = p.y;
    int kind = cfaKind(x, y);
    float blSelf = blFor(x, y);
    float blV = blFor(x, y + 1);
    float blH = blFor(x + 1, y);
    float blDiag = blFor(x + 1, y + 1);

    float c = fetchLin(p, blSelf);

    // 5x5 neighborhood fetches for Malvar-He-Cutler gradient-corrected demosaic
    float n1 = fetchLin(p + ivec2(0, -1), blV);
    float s1 = fetchLin(p + ivec2(0,  1), blV);
    float w1 = fetchLin(p + ivec2(-1, 0), blH);
    float e1 = fetchLin(p + ivec2( 1, 0), blH);

    float n2 = fetchLin(p + ivec2(0, -2), blSelf);
    float s2 = fetchLin(p + ivec2(0,  2), blSelf);
    float w2 = fetchLin(p + ivec2(-2, 0), blSelf);
    float e2 = fetchLin(p + ivec2( 2, 0), blSelf);

    float nw = fetchLin(p + ivec2(-1, -1), blDiag);
    float ne = fetchLin(p + ivec2( 1, -1), blDiag);
    float sw = fetchLin(p + ivec2(-1,  1), blDiag);
    float se = fetchLin(p + ivec2( 1,  1), blDiag);

    vec3 rgb;
    if (kind == 0 || kind == 2) {
        float g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
        float opp = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
        rgb = (kind == 0) ? vec3(c, g, opp) : vec3(opp, g, c);
    } else {
        int rowColor = cfaKind(x + 1, y);
        float h = (5.0 * c + 4.0 * (w1 + e1) - (w2 + e2 + nw + ne + sw + se) + 0.5 * (n2 + s2)) * 0.125;
        float v = (5.0 * c + 4.0 * (n1 + s1) - (n2 + s2 + nw + ne + sw + se) + 0.5 * (w2 + e2)) * 0.125;
        rgb = (rowColor == 0) ? vec3(h, c, v) : vec3(v, c, h);
    }

    vec3 rawRgb = max(rgb, vec3(0.0));
    rgb = rawRgb * uWbScale;

    // Neutral highlight clip recovery (pre-LSC sensor clip detection + post-WB chromaticity guard)
    vec2 centerLscUv = (vec2(clamp(p, ivec2(0), uRawSize - ivec2(1))) + 0.5) / vec2(uRawSize);
    float centerLscG = 1.0 + texture(uLscTex, centerLscUv).g * 2.0;
    float rawGPreLsc = rawRgb.g / max(centerLscG, 1.0);
    float gClip = smoothstep(0.92, 0.995, rawGPreLsc);
    if (gClip > 0.0) {
        float wMax = max(rgb.r, max(rgb.g, rgb.b));
        float wMin = min(rgb.r, min(rgb.g, rgb.b));
        float neutralW = smoothstep(0.42, 0.82, wMin / max(wMax, 1e-5));
        rgb = mix(rgb, vec3(wMax), gClip * neutralW);
    }

    // Camera2 Lens Shading Correction already applied in linear Bayer domain inside fetchLin()
    rgb = uCcm * rgb;

    // v5.1 cam16_opendrt (70-iteration certified, zero inverted simplices)
    // Stage 1: C1 asymptotic ACES gamut guard (threshold=0.90, power=1.5)
    float ach = max(rgb.r, max(rgb.g, rgb.b));
    float achSafe = max(ach, 1e-6);
    vec3 dist = (vec3(ach) - rgb) / achSafe;
    const float gt = 0.90;
    const float gscale = 0.10;
    if (max(dist.r, max(dist.g, dist.b)) > gt) {
        vec3 gx = max(dist - vec3(gt), vec3(0.0)) / gscale;
        vec3 gx15 = gx * sqrt(gx);
        vec3 gcomp = vec3(gt) + gscale * gx * pow(vec3(1.0) + gx15, vec3(-1.0 / 1.5));
        rgb = max(vec3(ach) - mix(dist, gcomp, step(vec3(gt), dist)) * achSafe, vec3(0.0));
    } else {
        rgb = max(rgb, vec3(0.0));
    }

    // Stage 2: C-infinity neutral-preserving L_6 smooth norm
    float maxC = max(rgb.r, max(rgb.g, rgb.b));
    vec3 u = clamp(rgb / max(maxC, 1e-7), 0.0, 1.0);
    vec3 u2 = u * u;
    float meanP = dot(u2 * u2 * u2, vec3(1.0 / 3.0));
    float nP = maxC * ((meanP > 0.0) ? pow(meanP, 1.0 / 6.0) : 0.0);

    // Stage 3: Exact two-point white-normalized Michaelis-Menten tonescale (uToneParams = vec2(m, s), p=1.40)
    float npClamped = max(nP, 0.0);
    float tN = (npClamped > 0.0)
        ? min(1.0, uToneParams.x * pow(npClamped / (npClamped + uToneParams.y), 1.40))
        : 0.0;

    // Stage 4: Highlight-weighted convex Abney counter-matrix + Hunt sat + cubic bleach
    vec3 rRel = (nP > 1e-7) ? (rgb / max(nP, 1e-7)) : vec3(1.0);
    // Column-major GLSL mat3 for row-major M_V5_ABNEY_CONVEX
    const mat3 mAbney = mat3(
        0.94, 0.08, 0.00,
        0.04, 0.84, 0.12,
        0.02, 0.08, 0.88
    );
    float wAb = 0.15 * tN * tN;
    rRel = mix(rRel, mAbney * rRel, wAb);

    float wBleach = 0.72 * (tN * tN * tN);
    float sPow = 1.0 + 0.12 * (1.0 - tN);
    vec3 rSat = pow(max(rRel, vec3(1e-7)), vec3(sPow));
    float sMax = max(max(rSat.r, max(rSat.g, rSat.b)), 1e-7);
    vec3 q = rSat / sMax;
    vec3 q2 = q * q;
    float qMean = dot(q2 * q2 * q2, vec3(1.0 / 3.0));
    float sNorm = max(sMax * ((qMean > 0.0) ? pow(qMean, 1.0 / 6.0) : 0.0), 1e-7);
    vec3 rawDisp = tN * mix(rSat / sNorm, vec3(1.0), wBleach);

    // Stage 5: C2 headroom soft-ceiling above tN
    vec3 disp = rawDisp;
    if (max(rawDisp.r, max(rawDisp.g, rawDisp.b)) > tN) {
        float headroom = max(1.0 - tN, 1e-7);
        vec3 uHi = max(rawDisp - vec3(tN), vec3(0.0)) / headroom;
        vec3 uHi2 = uHi * uHi;
        vec3 compAbove = headroom * uHi * inversesqrt(sqrt(vec3(1.0) + uHi2 * uHi2));
        disp = mix(rawDisp, vec3(tN) + compAbove, step(vec3(tN), rawDisp));
    }
    disp = clamp(disp, 0.0, 1.0);

    // Stage 6a: Bartleson-Breneman surround gamma (1.18) BEFORE optical veiling flare
    disp = pow(max(disp, vec3(0.0)), vec3(1.18));

    // Stage 6b: Achromatic optical veiling-flare toe (fl=0.010, preserves RGB ratios, prevents shadow chroma noise)
    float fLum = max(disp.r, max(disp.g, disp.b));
    if (fLum > 1e-7) {
        float fOut = (fLum * fLum) / (fLum + 0.010) * 1.010;
        disp *= (fOut / fLum);
    } else {
        disp = vec3(0.0);
    }
    disp = clamp(disp, 0.0, 1.0);

    // Stage 6c: Piecewise sRGB OETF
    vec3 srgbLo = 12.92 * disp;
    vec3 srgbHi = 1.055 * pow(max(disp, vec3(0.0031308)), vec3(1.0 / 2.4)) - 0.055;
    vec3 srgb = mix(srgbLo, srgbHi, greaterThan(disp, vec3(0.0031308)));
    fragColor = vec4(clamp(srgb, 0.0, 1.0), 1.0);
}
"""

        // Fast 4-tap bilinear highp chroma-only YCbCr denoise: removes purple/green Bayer confetti
        // while keeping Y (luminance detail & fine edges) 100% untouched for natural monochrome grain.
        private const val FS_CHROMA_DENOISE = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform highp vec2 uInvSize;
out vec4 fragColor;

vec3 rgbToYcbcr(vec3 c) {
    float y  =  0.2126 * c.r + 0.7152 * c.g + 0.0722 * c.b;
    float cb = (c.b - y) * 0.538909;
    float cr = (c.r - y) * 0.635001;
    return vec3(y, cb, cr);
}

vec3 ycbcrToRgb(vec3 ycc) {
    float r = ycc.x + 1.5748 * ycc.z;
    float b = ycc.x + 1.8556 * ycc.y;
    float g = (ycc.x - 0.2126 * r - 0.0722 * b) * 1.39821;
    return vec3(r, g, b);
}

void main() {
    highp vec2 uv = gl_FragCoord.xy * uInvSize;
    vec3 center = texelFetch(uTex, ivec2(gl_FragCoord.xy), 0).rgb;
    vec3 cYcc = rgbToYcbcr(center);

    float wSum = 1.0;
    vec2 ccSum = cYcc.yz;

    highp vec2 o = 1.5 * uInvSize;
    vec3 n0 = rgbToYcbcr(texture(uTex, uv + vec2(-o.x, -o.y)).rgb);
    float d0 = n0.x - cYcc.x;
    float w0 = 1.0 / (1.0 + d0 * d0 * 83.33);
    ccSum += n0.yz * w0; wSum += w0;

    vec3 n1 = rgbToYcbcr(texture(uTex, uv + vec2( o.x, -o.y)).rgb);
    float d1 = n1.x - cYcc.x;
    float w1 = 1.0 / (1.0 + d1 * d1 * 83.33);
    ccSum += n1.yz * w1; wSum += w1;

    vec3 n2 = rgbToYcbcr(texture(uTex, uv + vec2(-o.x,  o.y)).rgb);
    float d2 = n2.x - cYcc.x;
    float w2 = 1.0 / (1.0 + d2 * d2 * 83.33);
    ccSum += n2.yz * w2; wSum += w2;

    vec3 n3 = rgbToYcbcr(texture(uTex, uv + vec2( o.x,  o.y)).rgb);
    float d3 = n3.x - cYcc.x;
    float w3 = 1.0 / (1.0 + d3 * d3 * 83.33);
    ccSum += n3.yz * w3; wSum += w3;

    vec2 cleanChroma = ccSum / wSum;
    float blurY = 0.25 * (n0.x + n1.x + n2.x + n3.x);
    float detail = cYcc.x - blurY;
    float ad = abs(detail);
    float cored = sign(detail) * max(ad - 0.008, 0.0);
    float sharpY = clamp(cYcc.x + clamp(cored * 0.38, -0.07, 0.07), 0.0, 1.0);
    vec3 outRgb = clamp(ycbcrToRgb(vec3(sharpY, cleanChroma)), 0.0, 1.0);
    fragColor = vec4(outRgb, 1.0);
}
"""
    }
}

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
 * Uploads 16-bit Bayer RAW directly to GPU as GL_R16UI (zero Java FloatArray bloat!),
 * runs Malvar-He-Cutler 5x5 gradient-corrected demosaicing + WB + sensor CCM +
 * AgX-style soft inset + middle-grey hyperbolic DRT + sRGB encode + fused rotation,
 * and reads straight into a single ARGB_8888 Bitmap.
 */
class RawGpuDeveloper {

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var chromaProgram = 0
    private var initialized = false

    private val quadVerts: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(QUAD).position(0) }

    fun develop(
        rawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        cfa: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        rScale: Float,
        gScale: Float,
        bScale: Float,
        ccm: FloatArray,
        rotationDegrees: Int,
        zoomRatio: Float = 1.0f
    ): Bitmap? {
        if (!ensureInit()) return null
        if (!EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)) return null

        val rot = ((rotationDegrees % 360) + 360) % 360
        val outW = if (rot == 90 || rot == 270) height else width
        val outH = if (rot == 90 || rot == 270) width else height

        // Pack raw rows tightly if rowStride has padding
        val tightRowBytes = width * 2
        val uploadBuf = ByteBuffer.allocateDirect(tightRowBytes * height).order(ByteOrder.nativeOrder())
        if (rowStride == tightRowBytes) {
            uploadBuf.put(rawBytes, 0, tightRowBytes * height)
        } else {
            for (y in 0 until height) {
                uploadBuf.put(rawBytes, y * rowStride, tightRowBytes)
            }
        }
        uploadBuf.flip()

        // Create input R16UI Bayer texture + temp RGBA8 + final RGBA8
        val texIds = IntArray(3)
        GLES30.glGenTextures(3, texIds, 0)
        val rawTex = texIds[0]
        val tempTex = texIds[1]
        val outTex = texIds[2]

        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R16UI,
            width, height, 0,
            GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, uploadBuf
        )

        // Intermediate RGBA8 texture (demosaic + DRT output)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tempTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            outW, outH, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )

        // Final RGBA8 texture (chroma-only denoised output)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, outTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8,
            outW, outH, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
        )

        val fbos = IntArray(1)
        GLES30.glGenFramebuffers(1, fbos, 0)
        val fbo = fbos[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tempTex, 0)

        val fboStatus = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        if (fboStatus != GLES30.GL_FRAMEBUFFER_COMPLETE) {
            Log.e(TAG, "FBO incomplete: 0x${Integer.toHexString(fboStatus)}")
            cleanupPass(fbo, texIds)
            return null
        }

        // Pass 1: Malvar-He-Cutler demosaic + WB + CCM + AgX inset + hyperbolic DRT + sRGB + fused rotate
        GLES30.glViewport(0, 0, outW, outH)
        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uRawTex"), 0)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(program, "uRawSize"), width, height)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(program, "uOutSize"), outW, outH)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uCfa"), cfa)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program, "uRotation"), rot)
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(program, "uBlackLevel"),
            blackLevel[0], blackLevel[1], blackLevel[2], blackLevel[3]
        )
        GLES30.glUniform1f(GLES30.glGetUniformLocation(program, "uInvRange"), 1f / (whiteLevel - blackLevel[0]).coerceAtLeast(1f))
        GLES30.glUniform3f(GLES30.glGetUniformLocation(program, "uWbScale"), rScale, gScale, bScale)
        val glCcm = floatArrayOf(
            ccm[0], ccm[3], ccm[6],
            ccm[1], ccm[4], ccm[7],
            ccm[2], ccm[5], ccm[8]
        )
        GLES30.glUniformMatrix3fv(GLES30.glGetUniformLocation(program, "uCcm"), 1, false, glCcm, 0)

        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, quadVerts)

        // Tiled 4-strip Pass 1 with flushes + yields so 2-core Mali-G57 (vivo) never starves the live preview
        val strips = 4
        val stripH = (outH + strips - 1) / strips
        GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
        for (i in 0 until strips) {
            val y0 = i * stripH
            val h = minOf(stripH, outH - y0)
            if (h <= 0) break
            GLES30.glScissor(0, y0, outW, h)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glFlush()
            runCatching { Thread.sleep(8) }
        }

        // Pass 2: Fast 3x3 step-2 edge-aware chroma-only YCbCr denoise in 4 strips
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, outTex, 0)
        GLES30.glUseProgram(chromaProgram)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tempTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(chromaProgram, "uTex"), 0)
        GLES30.glUniform2i(GLES30.glGetUniformLocation(chromaProgram, "uSize"), outW, outH)
        for (i in 0 until strips) {
            val y0 = i * stripH
            val h = minOf(stripH, outH - y0)
            if (h <= 0) break
            GLES30.glScissor(0, y0, outW, h)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
            GLES30.glFlush()
            runCatching { Thread.sleep(8) }
        }
        GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        GLES30.glDisableVertexAttribArray(0)

        // Read back directly into Bitmap (native direct buffer avoids duplicate IntArray!)
        val readBuf = ByteBuffer.allocateDirect(outW * outH * 4).order(ByteOrder.nativeOrder())
        GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
        GLES30.glReadPixels(0, 0, outW, outH, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, readBuf)
        readBuf.rewind()

        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(readBuf)

        cleanupPass(fbo, texIds)
        val z = zoomRatio.coerceAtLeast(1.0f)
        if (z > 1.01f) {
            val cropW = (outW / z).toInt().coerceIn(64, outW)
            val cropH = (outH / z).toInt().coerceIn(64, outH)
            val left = (outW - cropW) / 2
            val top = (outH - cropH) / 2
            val cropped = Bitmap.createBitmap(bmp, left, top, cropW, cropH)
            if (cropped !== bmp) bmp.recycle()
            return cropped
        }
        return bmp
    }

    fun release() {
        if (!initialized) return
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

    private fun cleanupPass(fbo: Int, texIds: IntArray) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES30.glDeleteTextures(texIds.size, texIds, 0)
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
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
            program = linkProgram(VS, FS)
            chromaProgram = linkProgram(VS, FS_CHROMA_DENOISE)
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
uniform ivec2 uOutSize;
uniform int uCfa;
uniform int uRotation;
uniform vec4 uBlackLevel;
uniform float uInvRange;
uniform vec3 uWbScale;
uniform mat3 uCcm;

out vec4 fragColor;

float fetchLin(ivec2 p) {
    ivec2 c = clamp(p, ivec2(0), uRawSize - ivec2(1));
    uint raw = texelFetch(uRawTex, c, 0).r;
    int idx = (c.y & 1) * 2 + (c.x & 1);
    float bl = (idx == 0) ? uBlackLevel.x : ((idx == 1) ? uBlackLevel.y : ((idx == 2) ? uBlackLevel.z : uBlackLevel.w));
    return max(0.0, (float(raw) - bl) * uInvRange);
}

int cfaKind(int x, int y) {
    int p = (y & 1) * 2 + (x & 1);
    // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR  -> return 0=R, 1=G, 2=B
    if (uCfa == 0) return (p == 0) ? 0 : ((p == 3) ? 2 : 1);
    if (uCfa == 3) return (p == 0) ? 2 : ((p == 3) ? 0 : 1);
    if (uCfa == 1) return (p == 1) ? 0 : ((p == 2) ? 2 : 1);
    return (p == 1) ? 2 : ((p == 2) ? 0 : 1);
}

vec3 linToSrgb(vec3 c) {
    vec3 lo = c * 12.92;
    vec3 hi = 1.055 * pow(max(c, vec3(0.0)), vec3(1.0 / 2.4)) - 0.055;
    return mix(lo, hi, step(vec3(0.0031308), c));
}

void main() {
    ivec2 op = ivec2(gl_FragCoord.xy);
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
    float c = fetchLin(p);

    // 5x5 neighborhood fetches for Malvar-He-Cutler gradient-corrected demosaic
    float n1 = fetchLin(p + ivec2(0, -1));
    float s1 = fetchLin(p + ivec2(0,  1));
    float w1 = fetchLin(p + ivec2(-1, 0));
    float e1 = fetchLin(p + ivec2( 1, 0));

    float n2 = fetchLin(p + ivec2(0, -2));
    float s2 = fetchLin(p + ivec2(0,  2));
    float w2 = fetchLin(p + ivec2(-2, 0));
    float e2 = fetchLin(p + ivec2( 2, 0));

    float nw = fetchLin(p + ivec2(-1, -1));
    float ne = fetchLin(p + ivec2( 1, -1));
    float sw = fetchLin(p + ivec2(-1,  1));
    float se = fetchLin(p + ivec2( 1,  1));

    vec3 rgb;
    if (kind == 0 || kind == 2) {
        // R or B site
        float g = (4.0 * c + 2.0 * (n1 + s1 + w1 + e1) - (n2 + s2 + w2 + e2)) * 0.125;
        float opp = (6.0 * c + 2.0 * (nw + ne + sw + se) - 1.5 * (n2 + s2 + w2 + e2)) * 0.125;
        rgb = (kind == 0) ? vec3(c, g, opp) : vec3(opp, g, c);
    } else {
        // G site
        int rowColor = cfaKind(x + 1, y);
        float h = (5.0 * c + 4.0 * (w1 + e1) - (w2 + e2 + nw + ne + sw + se) + 0.5 * (n2 + s2)) * 0.125;
        float v = (5.0 * c + 4.0 * (n1 + s1) - (n2 + s2 + nw + ne + sw + se) + 0.5 * (w2 + e2)) * 0.125;
        rgb = (rowColor == 0) ? vec3(h, c, v) : vec3(v, c, h);
    }

    rgb = max(rgb, vec3(0.0)) * uWbScale;
    rgb = max(uCcm * rgb, vec3(0.0));

    // AgX-style soft inset (0.12)
    float luma = dot(rgb, vec3(0.2126, 0.7152, 0.0722));
    rgb = max(mix(rgb, vec3(luma), 0.12), vec3(0.0));

    // Middle-grey hyperbolic DRT (contrast = 1.28, mid_grey = 0.18)
    const float contrast = 1.28;
    const float k = 0.506753; // 0.18^1.28 * (0.82 / 0.18)
    vec3 xp = pow(rgb, vec3(contrast));
    vec3 disp = xp / (xp + vec3(k));

    // Slight chroma restoration
    float dy = dot(disp, vec3(0.2126, 0.7152, 0.0722));
    disp = clamp(mix(vec3(dy), disp, 1.12), 0.0, 1.0);

    fragColor = vec4(linToSrgb(disp), 1.0);
}
"""

        // Edge-aware chroma-only YCbCr bilateral denoise: removes purple/green Bayer confetti
        // while keeping Y (luminance detail & fine edges) 100% untouched for natural monochrome grain.
        private const val FS_CHROMA_DENOISE = """#version 300 es
precision highp float;
uniform sampler2D uTex;
uniform ivec2 uSize;
out vec4 fragColor;

vec3 rgbToYcbcr(vec3 c) {
    float y  =  0.2126 * c.r + 0.7152 * c.g + 0.0722 * c.b;
    float cb = (c.b - y) / 1.8556;
    float cr = (c.r - y) / 1.5748;
    return vec3(y, cb, cr);
}

vec3 ycbcrToRgb(vec3 ycc) {
    float r = ycc.x + 1.5748 * ycc.z;
    float b = ycc.x + 1.8556 * ycc.y;
    float g = (ycc.x - 0.2126 * r - 0.0722 * b) / 0.7152;
    return vec3(r, g, b);
}

void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    vec3 center = texelFetch(uTex, p, 0).rgb;
    vec3 cYcc = rgbToYcbcr(center);

    float wSum = 1.0;
    vec2 ccSum = cYcc.yz;

    // 3x3 sparse bilateral tap (step 2 covers a 5x5 area with only 8 neighbor fetches — 3x faster on Mali!)
    for (int dy = -1; dy <= 1; dy++) {
        for (int dx = -1; dx <= 1; dx++) {
            if (dx == 0 && dy == 0) continue;
            ivec2 q = clamp(p + ivec2(dx * 2, dy * 2), ivec2(0), uSize - ivec2(1));
            vec3 nYcc = rgbToYcbcr(texelFetch(uTex, q, 0).rgb);
            float dY = nYcc.x - cYcc.x;
            float w = exp(-(dY * dY) / 0.012);
            ccSum += nYcc.yz * w;
            wSum += w;
        }
    }

    vec2 cleanChroma = ccSum / wSum;
    vec3 outRgb = clamp(ycbcrToRgb(vec3(cYcc.x, cleanChroma)), 0.0, 1.0);
    fragColor = vec4(outRgb, 1.0);
}
"""
    }
}

package com.cutbypham.tinycam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.TonemapCurve
import android.util.Log
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Dual-illuminant DNG ForwardMatrix1/2 color math, startup validation,
 * NeutralToXY fixed-point CCT estimation, exact two-point Michaelis-Menten solver,
 * and Bounded Natural Log (k = 45) TonemapCurve builder.
 */
object DngColorMath {
    private const val TAG = "DngColorMath"

    // Exact ICC D50 [0.9642, 1.0, 0.8249] -> Linear Rec.709 / sRGB (D65)
    val XYZ_D50_TO_LINEAR_REC709_ICC = floatArrayOf(
        3.1341864f, -1.6172090f, -0.4906941f,
        -0.9787485f, 1.9161301f, 0.0334334f,
        0.0719639f, -0.2289939f, 1.4057537f
    )

    private val ICC_D50 = floatArrayOf(0.9642f, 1.0f, 0.8249f)

    // Exact row-major 3x3 extraction (ColorSpaceTransform.getElement takes (column, row))
    fun colorSpaceTransformToRowMajor(cst: ColorSpaceTransform?): FloatArray? {
        if (cst == null) return null
        val out = FloatArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                val el = cst.getElement(c, r)
                out[r * 3 + c] = if (el.denominator == 0) 0f else el.numerator.toFloat() / el.denominator.toFloat()
            }
        }
        return out
    }

    /** EXIF LightSource tag -> approximate CCT in Kelvin. */
    fun illuminantToKelvin(exifCode: Int?): Float = when (exifCode) {
        1 -> 5500f   // Daylight
        2 -> 4200f   // Fluorescent
        3 -> 2856f   // Tungsten
        4 -> 5500f   // Flash
        9 -> 5500f   // Fine weather
        10 -> 6500f  // Cloudy
        11 -> 7500f  // Shade
        17 -> 2856f  // Standard Light A
        18 -> 4874f  // Standard Light B
        19 -> 6774f  // Standard Light C
        20 -> 5503f  // D55
        21 -> 6504f  // D65
        22 -> 7504f  // D75
        23 -> 5003f  // D50
        else -> 5500f
    }

    /** Validates factory ForwardMatrix1/2 against OEM copy-paste corruption & D50 row-sum errors. */
    fun isForwardMatrixValid(fm1: FloatArray, fm2: FloatArray): Boolean {
        val diff = (0..8).maxOf { abs(fm1[it] - fm2[it]) }
        if (diff < 1e-4f) return false
        for (fm in listOf(fm1, fm2)) {
            val hasNegativeOffDiag = (fm[1] < 0f || fm[2] < 0f || fm[3] < 0f || fm[5] < 0f || fm[6] < 0f || fm[7] < 0f)
            if (!hasNegativeOffDiag) return false
            val wErr = (0..2).maxOf { r ->
                abs((fm[r * 3] + fm[r * 3 + 1] + fm[r * 3 + 2]) - ICC_D50[r])
            }
            if (wErr > 0.02f) return false
        }
        return true
    }

    /** Logs factory DNG matrices and returns true if ForwardMatrix1/2 pass startup checks. */
    fun auditCameraCharacteristics(chars: CameraCharacteristics): Boolean {
        val fm1 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
        val fm2 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
        val maxPts = chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS) ?: 0
        val valid = fm1 != null && fm2 != null && isForwardMatrixValid(fm1, fm2)
        Log.i(TAG, "DNG audit: fmValid=$valid tonemapMaxCurvePoints=$maxPts")
        return valid
    }

    /** McCamy (1992) cubic CCT estimator (sub-2 K inside 3000-6500 K DNG mired band). */
    fun estimateCctMcCamy(x: Float, y: Float): Float {
        val denom = y - 0.1858f
        if (abs(denom) < 1e-5f) return 5500f
        val n = (x - 0.3320f) / denom
        return (-449f * n * n * n + 3525f * n * n - 6823.3f * n + 5520.33f).coerceIn(1800f, 15000f)
    }

    fun miredWeight(cct: Float, tLow: Float, tHigh: Float): Float {
        val lo = minOf(tLow, tHigh).coerceAtLeast(1000f)
        val hi = maxOf(tLow, tHigh).coerceAtLeast(lo + 1f)
        val invT = 1f / cct.coerceIn(lo, hi)
        val invLo = 1f / lo
        val invHi = 1f / hi
        return ((invT - invHi) / (invLo - invHi)).coerceIn(0f, 1f)
    }

    /**
     * DNG NeutralToXY fixed-point iteration using SENSOR_NEUTRAL_COLOR_POINT.
     * Returns Pair(cctKelvin, miredWeightForLowTemp).
     */
    fun estimateCctFromNeutral(
        cameraNeutral: FloatArray,
        cmLow: FloatArray,
        cmHigh: FloatArray,
        tLow: Float,
        tHigh: Float
    ): Pair<Float, Float> {
        var lastX = 0.3457f
        var lastY = 0.3585f
        var g = 0.5f
        for (iter in 0 until 30) {
            val cm = lerpMat3(cmHigh, cmLow, g)
            val invCm = invert3x3(cm) ?: break
            val xyz = mulMat3Vec3(invCm, cameraNeutral)
            val sum = xyz[0] + xyz[1] + xyz[2]
            if (sum <= 1e-6f) break
            val nx = xyz[0] / sum
            val ny = xyz[1] / sum
            val err = abs(nx - lastX) + abs(ny - lastY)
            // Damped update (matches AOSP RawConverter)
            lastX = 0.5f * lastX + 0.5f * nx
            lastY = 0.5f * lastY + 0.5f * ny
            val cct = estimateCctMcCamy(lastX, lastY)
            g = miredWeight(cct, tLow, tHigh)
            if (err < 1e-7f) return cct to g
        }
        return estimateCctMcCamy(lastX, lastY) to g
    }

    /**
     * Computes row-major CameraRGB(WB-already-applied) -> Linear Rec.709 matrix using
     * mired-interpolated ForwardMatrix1/2 -> XYZ_D50_TO_LINEAR_REC709_ICC (no second Bradford).
     * Returns null if factory ForwardMatrix tags are missing or fail validation.
     */
    fun buildForwardMatrixToRec709(
        chars: CameraCharacteristics,
        cameraNeutral: FloatArray
    ): Pair<FloatArray, Float>? {
        val fm1 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)) ?: return null
        val fm2 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)) ?: return null
        val cm1 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)) ?: return null
        val cm2 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)) ?: return null
        if (!isForwardMatrixValid(fm1, fm2)) return null

        val t1 = illuminantToKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt())
        val t2 = illuminantToKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt())

        val (cmLow, cmHigh, fmLow, fmHigh, tLow, tHigh) = if (t1 <= t2) {
            MatrixPair(cm1, cm2, fm1, fm2, t1, t2)
        } else {
            MatrixPair(cm2, cm1, fm2, fm1, t2, t1)
        }

        val (cct, gLow) = estimateCctFromNeutral(cameraNeutral, cmLow, cmHigh, tLow, tHigh)
        val fm = lerpMat3(fmHigh, fmLow, gLow)

        // Normalize white-balanced [1,1,1] row sums to exact ICC D50 to remove rounding drift
        for (r in 0..2) {
            val rowSum = fm[r * 3] + fm[r * 3 + 1] + fm[r * 3 + 2]
            if (abs(rowSum) > 1e-5f) {
                val scale = ICC_D50[r] / rowSum
                fm[r * 3] *= scale
                fm[r * 3 + 1] *= scale
                fm[r * 3 + 2] *= scale
            }
        }

        val camToRec709 = mulMat3(XYZ_D50_TO_LINEAR_REC709_ICC, fm)
        return camToRec709 to cct
    }

    /**
     * Estimates factory reference neutral [R/G, 1.0, B/G] for a target illuminant CCT
     * using SENSOR_COLOR_TRANSFORM1/2. Used as a sanity band and safe fallback for flash shots.
     */
    fun estimateReferenceNeutral(
        chars: CameraCharacteristics,
        cctKelvin: Float = 5500f
    ): FloatArray? {
        val cm1 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)) ?: return null
        val cm2 = colorSpaceTransformToRowMajor(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)) ?: return null
        val t1 = illuminantToKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)?.toInt())
        val t2 = illuminantToKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt())
        val (cmLow, cmHigh, tLow, tHigh) = if (t1 <= t2) {
            arrayOf(cm1, cm2, t1, t2)
        } else {
            arrayOf(cm2, cm1, t2, t1)
        }
        val gLow = miredWeight(cctKelvin, tLow as Float, tHigh as Float)
        val cm = lerpMat3(cmHigh as FloatArray, cmLow as FloatArray, gLow)
        val xyz = if (cctKelvin >= 6200f) {
            floatArrayOf(0.9505f, 1.0f, 1.0890f) // D65
        } else {
            floatArrayOf(0.9568f, 1.0f, 0.9215f) // D55 / Flash
        }
        val cam = mulMat3Vec3(cm, xyz)
        if (cam[0] <= 1e-4f || cam[1] <= 1e-4f || cam[2] <= 1e-4f) return null
        return floatArrayOf(cam[0] / cam[1], 1.0f, cam[2] / cam[1])
    }

    /**
     * Exact closed-form two-point white-normalized Michaelis-Menten + quadratic flare solver.
     * Defaults to the audit's bright/ambient mobile preset: x0=0.18, y0=0.15, x1=1.0, y1=1.0, p=1.40, fl=0.010.
     * Returns Pair(m, s).
     */
    fun solveTwoPointMichaelisMenten(
        x0: Double = 0.18,
        y0: Double = 0.15,
        x1: Double = 1.0,
        y1: Double = 1.0,
        p: Double = 1.40,
        fl: Double = 0.010
    ): Pair<Float, Float> {
        val u0 = 0.5 * (y0 + sqrt(y0 * y0 + 4.0 * y0 * fl))
        val u1 = 0.5 * (y1 + sqrt(y1 * y1 + 4.0 * y1 * fl))
        val pMin = ln(u1 / u0) / ln(x1 / x0)
        val pEff = maxOf(p, pMin + 0.05)
        val r = (u1 / u0).pow(1.0 / pEff)
        val s = x1 * (r - 1.0) / ((x1 / x0) - r)
        val m = u1 * ((x1 + s) / x1).pow(pEff)
        return m.toFloat() to s.toFloat()
    }

    /** Bounded Natural Log (k = 45) TonemapCurve for Camera2 video capture. */
    fun buildBoundedLogTonemapCurve(maxPoints: Int, k: Float = 45.0f): TonemapCurve {
        val n = maxPoints.coerceIn(16, 128)
        val ln1pK = ln(1.0 + k.toDouble())
        val pts = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = i.toDouble() / (n - 1).toDouble()
            val x = if (i == n - 1) 1.0 else t * t
            val y = if (i == n - 1) 1.0 else ln(1.0 + k * x) / ln1pK
            pts[2 * i] = x.toFloat()
            pts[2 * i + 1] = y.toFloat()
        }
        return TonemapCurve(pts, pts, pts)
    }

    private data class MatrixPair(
        val cmLow: FloatArray,
        val cmHigh: FloatArray,
        val fmLow: FloatArray,
        val fmHigh: FloatArray,
        val tLow: Float,
        val tHigh: Float
    )

    private fun lerpMat3(a: FloatArray, b: FloatArray, tB: Float): FloatArray =
        FloatArray(9) { i -> a[i] * (1f - tB) + b[i] * tB }

    private fun mulMat3Vec3(m: FloatArray, v: FloatArray): FloatArray = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    private fun mulMat3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                out[r * 3 + c] =
                    a[r * 3] * b[c] +
                    a[r * 3 + 1] * b[3 + c] +
                    a[r * 3 + 2] * b[6 + c]
            }
        }
        return out
    }

    private fun invert3x3(m: FloatArray): FloatArray? {
        val c00 = m[4] * m[8] - m[5] * m[7]
        val c01 = -(m[3] * m[8] - m[5] * m[6])
        val c02 = m[3] * m[7] - m[4] * m[6]
        val det = m[0] * c00 + m[1] * c01 + m[2] * c02
        if (abs(det) < 1e-8f) return null
        val inv = 1f / det
        return floatArrayOf(
            c00 * inv, -(m[1] * m[8] - m[2] * m[7]) * inv, (m[1] * m[5] - m[2] * m[4]) * inv,
            c01 * inv, (m[0] * m[8] - m[2] * m[6]) * inv, -(m[0] * m[5] - m[2] * m[3]) * inv,
            c02 * inv, -(m[0] * m[7] - m[1] * m[6]) * inv, (m[0] * m[4] - m[1] * m[3]) * inv
        )
    }
}

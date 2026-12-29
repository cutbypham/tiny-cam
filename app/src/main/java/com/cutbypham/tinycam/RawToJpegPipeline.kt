package com.cutbypham.tinycam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.os.Build
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.pow

/**
 * Crash-safe background RAW_SENSOR -> full-res 16 MP Natural JPEG (q95) developer queue.
 * Spills raw Bayer + tiny metadata to `cacheDir/raw_queue/` before closing the Image,
 * auto-resumes on launch if the OS killed the process, and deletes temp files once saved.
 */
class RawToJpegPipeline(
    private val context: Context,
    private val onQueueChanged: (pending: Int) -> Unit,
    private val onSaved: (displayName: String) -> Unit
) {
    private val pendingCount = AtomicInteger(0)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
            r.run()
        }, "TinyCam-RAW")
    }

    private val queueDir: File by lazy {
        File(context.cacheDir, "raw_queue").apply { mkdirs() }
    }

    fun resumePending() {
        val metaFiles = queueDir.listFiles { f -> f.extension == "meta" } ?: return
        for (meta in metaFiles.sortedBy { it.name }) {
            val rawFile = File(queueDir, "${meta.nameWithoutExtension}.raw")
            if (!rawFile.exists()) {
                meta.delete()
                continue
            }
            enqueueJob(meta, rawFile)
        }
    }

    fun submit(
        image: Image,
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        rotationDegrees: Int
    ) {
        val width = image.width
        val height = image.height
        val plane = image.planes[0]
        val rowStride = plane.rowStride
        val rawBytes = ByteArray(plane.buffer.remaining())
        plane.buffer.rewind()
        plane.buffer.get(rawBytes)
        image.close()

        val cfa = characteristics.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB
        val blackPattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val whiteLevel = (characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val bl = FloatArray(4) { i -> (blackPattern?.getOffsetForIndex(i % 2, i / 2) ?: 0).toFloat() }
        val wb = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val wbR = wb?.red ?: 1.8f
        val wbG = ((wb?.greenEven ?: 1.0f) + (wb?.greenOdd ?: 1.0f)) * 0.5f
        val wbB = wb?.blue ?: 1.6f

        val ccm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        val ccmVals = FloatArray(9) { 0f }
        if (ccm != null) {
            for (row in 0..2) for (col in 0..2) {
                ccmVals[row * 3 + col] = ccm.getElement(col, row).toFloat()
            }
        } else {
            ccmVals[0] = 1f; ccmVals[4] = 1f; ccmVals[8] = 1f
        }

        val stamp = "${System.currentTimeMillis()}"
        val rawFile = File(queueDir, "$stamp.raw")
        val metaFile = File(queueDir, "$stamp.meta")
        rawFile.writeBytes(rawBytes)
        metaFile.writeText(
            (listOf(width, height, rowStride, cfa, bl[0], bl[1], bl[2], bl[3], whiteLevel, wbR, wbG, wbB, rotationDegrees) + ccmVals.toList())
                .joinToString(",")
        )
        enqueueJob(metaFile, rawFile)
    }

    private fun enqueueJob(metaFile: File, rawFile: File) {
        val count = pendingCount.incrementAndGet()
        onQueueChanged(count)

        worker.execute {
            try {
                val p = metaFile.readText().trim().split(",")
                if (p.size >= 13 && rawFile.exists()) {
                    val rawBytes = rawFile.readBytes()
                    val bl = floatArrayOf(p[4].toFloat(), p[5].toFloat(), p[6].toFloat(), p[7].toFloat())
                    val ccmVals = if (p.size >= 22) {
                        FloatArray(9) { i -> p[13 + i].toFloat() }
                    } else {
                        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
                    }
                    val name = developAndSave(
                        rawBytes,
                        p[0].toInt(),
                        p[1].toInt(),
                        p[2].toInt(),
                        p[3].toInt(),
                        bl,
                        p[8].toFloat(),
                        p[9].toFloat(),
                        p[10].toFloat(),
                        p[11].toFloat(),
                        p[12].toInt(),
                        ccmVals
                    )
                    if (name != null) onSaved(name)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "RAW develop failed", t)
            } finally {
                runCatching { rawFile.delete() }
                runCatching { metaFile.delete() }
                onQueueChanged(pendingCount.decrementAndGet())
            }
        }
    }

    fun shutdown() {
        worker.shutdown()
    }

    private fun developAndSave(
        rawBytes: ByteArray,
        width: Int,
        height: Int,
        rowStride: Int,
        cfa: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        wbR: Float,
        wbG: Float,
        wbB: Float,
        rotationDegrees: Int,
        ccm: FloatArray
    ): String? {
        val invRange = 1f / max(1f, whiteLevel - blackLevel[0])

        // Fast direct byte read (avoids 16M ByteBuffer.short bounds-checked calls)
        val lin = FloatArray(width * height)
        for (y in 0 until height) {
            val bRow = y * rowStride
            val blRow = (y and 1) * 2
            val rowOff = y * width
            for (x in 0 until width) {
                val bi = bRow + (x shl 1)
                val raw = ((rawBytes[bi].toInt() and 0xFF) or ((rawBytes[bi + 1].toInt() and 0xFF) shl 8)).toFloat()
                val v = (raw - blackLevel[blRow + (x and 1)]) * invRange
                lin[rowOff + x] = if (v > 0f) v else 0f
            }
        }

        // Auto-exposure pass targeting 18% middle grey
        val samples = FloatArray((width / 16) * (height / 16) + 1)
        var sCount = 0
        for (y in 0 until height - 1 step 16) {
            val r0 = y * width
            for (x in 0 until width - 1 step 16) {
                if (sCount >= samples.size) break
                samples[sCount++] = lin[r0 + x + 1]
            }
        }
        val evGain = if (sCount > 16) {
            samples.sort(0, sCount)
            val median = max(samples[sCount / 2], 0.015f)
            (0.18f / median).coerceIn(1.5f, 10.0f)
        } else {
            3.2f
        }

        // Precompute linear -> hyperbolic DRT -> sRGB LUT (4096 entries) for fast 16 MP encode
        val contrast = 1.28
        val k = 0.18.pow(contrast) * ((1.0 - 0.18) / 0.18)
        val lutMax = 4.0f
        val lutSize = 4096
        val drtSrgbLut = FloatArray(lutSize) { i ->
            val x = (i.toFloat() / (lutSize - 1)) * lutMax
            val xp = x.toDouble().pow(contrast)
            val d = (xp / (xp + k)).toFloat().coerceIn(0f, 1f)
            linToSrgb(d)
        }
        val lutScale = (lutSize - 1) / lutMax

        // CFA pattern color mapping: 0=R, 1=G, 2=B
        val p00: Int; val p01: Int; val p10: Int; val p11: Int
        when (cfa) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> { p00 = 0; p01 = 1; p10 = 1; p11 = 2 }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> { p00 = 2; p01 = 1; p10 = 1; p11 = 0 }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> { p00 = 1; p01 = 0; p10 = 2; p11 = 1 }
            else -> { p00 = 1; p01 = 2; p10 = 0; p11 = 1 }
        }

        val c00 = ccm[0]; val c01 = ccm[1]; val c02 = ccm[2]
        val c10 = ccm[3]; val c11 = ccm[4]; val c12 = ccm[5]
        val c20 = ccm[6]; val c21 = ccm[7]; val c22 = ccm[8]

        // Detect bogus/uninitialized WB gains (common on MediaTek HAL during flash -> Matrix green!)
        val rawRatioR = wbR / wbG
        val rawRatioB = wbB / wbG
        val finalRatioR: Float
        val finalRatioB: Float
        if (rawRatioR < 1.15f || rawRatioB < 1.15f) {
            // Compute clean Grey-World WB directly from the Bayer plane
            var sumR = 0.0; var sumG = 0.0; var sumB = 0.0; var cnt = 0
            for (y in 0 until height - 1 step 16) {
                val r0 = y * width; val r1 = (y + 1) * width
                for (x in 0 until width - 1 step 16) {
                    val v = floatArrayOf(lin[r0 + x], lin[r0 + x + 1], lin[r1 + x], lin[r1 + x + 1])
                    val p = intArrayOf(p00, p01, p10, p11)
                    for (kIdx in 0..3) {
                        when (p[kIdx]) {
                            0 -> sumR += v[kIdx]
                            1 -> sumG += v[kIdx] * 0.5
                            2 -> sumB += v[kIdx]
                        }
                    }
                    cnt++
                }
            }
            val avgR = (sumR / max(1, cnt)).toFloat().coerceAtLeast(1e-4f)
            val avgG = (sumG / max(1, cnt)).toFloat().coerceAtLeast(1e-4f)
            val avgB = (sumB / max(1, cnt)).toFloat().coerceAtLeast(1e-4f)
            finalRatioR = (avgG / avgR).coerceIn(1.2f, 2.8f)
            finalRatioB = (avgG / avgB).coerceIn(1.2f, 2.8f)
            Log.w(TAG, "Flash/bogus WB detected ($rawRatioR, $rawRatioB); using Grey-World ($finalRatioR, $finalRatioB)")
        } else {
            finalRatioR = rawRatioR.coerceIn(0.8f, 3.0f)
            finalRatioB = rawRatioB.coerceIn(0.8f, 3.0f)
        }
        val rScale = finalRatioR * evGain
        val gScale = evGain
        val bScale = finalRatioB * evGain
        val inset = 0.12f
        val oneMinusInset = 1f - inset
        val sat = 1.12f

        // Rotate directly into the destination pixel array (avoids a second 64 MB Bitmap copy)
        val rot = ((rotationDegrees % 360) + 360) % 360
        val outW = if (rot == 90 || rot == 270) height else width
        val outH = if (rot == 90 || rot == 270) width else height
        val pixels = IntArray(outW * outH)
        for (y in 0 until height) {
            val yUp = if (y > 0) y - 1 else y + 1
            val yDn = if (y < height - 1) y + 1 else y - 1
            val row = y * width
            val rowUp = yUp * width
            val rowDn = yDn * width
            val isOddY = (y and 1) == 1

            for (x in 0 until width) {
                val xL = if (x > 0) x - 1 else x + 1
                val xR = if (x < width - 1) x + 1 else x - 1
                val isOddX = (x and 1) == 1
                val kind = if (!isOddY) (if (!isOddX) p00 else p01) else (if (!isOddX) p10 else p11)
                val idx = row + x
                val cVal = lin[idx]

                var r: Float
                var g: Float
                var b: Float
                if (kind == 0) {
                    r = cVal
                    g = (lin[row + xL] + lin[row + xR] + lin[rowUp + x] + lin[rowDn + x]) * 0.25f
                    b = (lin[rowUp + xL] + lin[rowUp + xR] + lin[rowDn + xL] + lin[rowDn + xR]) * 0.25f
                } else if (kind == 2) {
                    b = cVal
                    g = (lin[row + xL] + lin[row + xR] + lin[rowUp + x] + lin[rowDn + x]) * 0.25f
                    r = (lin[rowUp + xL] + lin[rowUp + xR] + lin[rowDn + xL] + lin[rowDn + xR]) * 0.25f
                } else {
                    g = cVal
                    val rowNeighbor = if (!isOddY) (if (!isOddX) p01 else p00) else (if (!isOddX) p11 else p10)
                    val hAvg = (lin[row + xL] + lin[row + xR]) * 0.5f
                    val vAvg = (lin[rowUp + x] + lin[rowDn + x]) * 0.5f
                    if (rowNeighbor == 0) {
                        r = hAvg; b = vAvg
                    } else {
                        b = hAvg; r = vAvg
                    }
                }

                val lr = r * rScale
                val lg = g * gScale
                val lb = b * bScale

                r = c00 * lr + c01 * lg + c02 * lb
                g = c10 * lr + c11 * lg + c12 * lb
                b = c20 * lr + c21 * lg + c22 * lb
                if (r < 0f) r = 0f
                if (g < 0f) g = 0f
                if (b < 0f) b = 0f

                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                r = r * oneMinusInset + luma * inset
                g = g * oneMinusInset + luma * inset
                b = b * oneMinusInset + luma * inset

                var dr = drtSrgbLut[(r * lutScale).toInt().coerceIn(0, lutSize - 1)]
                var dg = drtSrgbLut[(g * lutScale).toInt().coerceIn(0, lutSize - 1)]
                var db = drtSrgbLut[(b * lutScale).toInt().coerceIn(0, lutSize - 1)]

                val dy = 0.2126f * dr + 0.7152f * dg + 0.0722f * db
                dr = dy + (dr - dy) * sat
                dg = dy + (dg - dy) * sat
                db = dy + (db - dy) * sat

                val ir = (dr * 255f + 0.5f).toInt().coerceIn(0, 255)
                val ig = (dg * 255f + 0.5f).toInt().coerceIn(0, 255)
                val ib = (db * 255f + 0.5f).toInt().coerceIn(0, 255)
                val argb = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib

                val dstIdx = when (rot) {
                    90 -> x * outW + (height - 1 - y)
                    180 -> (height - 1 - y) * outW + (width - 1 - x)
                    270 -> (width - 1 - x) * outW + y
                    else -> idx
                }
                pixels[dstIdx] = argb
            }
        }

        val finalBmp = Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)

        val name = "TC_RAW_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TinyCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                runCatching { context.contentResolver.update(uri, done, null, null) }
            }
        }
        finalBmp.recycle()
        return name
    }

    private fun linToSrgb(c: Float): Float {
        return if (c <= 0.0031308f) c * 12.92f else (1.055f * c.toDouble().pow(1.0 / 2.4).toFloat() - 0.055f)
    }

    companion object {
        private const val TAG = "RawToJpegPipeline"
    }
}

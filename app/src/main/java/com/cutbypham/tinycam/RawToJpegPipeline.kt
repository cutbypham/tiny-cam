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
 * Crash-safe background RAW_SENSOR -> Natural JPEG (q95) developer queue.
 * Spills the raw Bayer buffer + tiny metadata file to `cacheDir/raw_queue/`
 * before closing the Image, so if Android kills the app mid-develop it resumes
 * cleanly on the next launch and deletes the temp files once saved.
 */
class RawToJpegPipeline(
    private val context: Context,
    private val onQueueChanged: (pending: Int) -> Unit,
    private val onSaved: (displayName: String) -> Unit
) {
    private val pendingCount = AtomicInteger(0)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "TinyCam-RAW")
    }

    private val queueDir: File by lazy {
        File(context.cacheDir, "raw_queue").apply { mkdirs() }
    }

    /** Resume any unfinished RAW jobs spilled to cacheDir before a process kill. */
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

        // Read the sensor's camera->sRGB Color Correction Matrix when available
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
        val shorts = ShortArray(width * height)
        val bb = java.nio.ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until height) {
            bb.position(y * rowStride)
            val rowOff = y * width
            for (x in 0 until width) {
                shorts[rowOff + x] = bb.short
            }
        }

        // Half-res 2x2 Bayer binning -> instant, clean, noise-free RGB (2304x1728 on 16MP)
        val outW = width / 2
        val outH = height / 2
        val pixels = IntArray(outW * outH)

        val rGain = wbR / wbG
        val bGain = wbB / wbG
        val invRange = 1f / max(1f, whiteLevel - blackLevel[0])
        // Auto-exposure pass: sample every 16th pixel to place scene median near 18% middle grey
        val samples = FloatArray((outW / 8) * (outH / 8) + 1)
        var sCount = 0
        for (oy in 0 until outH step 8) {
            val y = oy * 2
            val r0 = y * width
            val r1 = (y + 1) * width
            for (ox in 0 until outW step 8) {
                if (sCount >= samples.size) break
                val x = ox * 2
                val gAvg = (((shorts[r0 + x + 1].toInt() and 0xFFFF) - blackLevel[1]) +
                    ((shorts[r1 + x].toInt() and 0xFFFF) - blackLevel[2])) * 0.5f * invRange
                samples[sCount++] = max(0f, gAvg)
            }
        }
        val evGain = if (sCount > 16) {
            samples.sort(0, sCount)
            val median = max(samples[sCount / 2], 0.015f)
            (0.18f / median).coerceIn(1.5f, 10.0f)
        } else {
            3.2f
        }

        // Middle-grey hyperbolic DRT constants (contrast = 1.28, mid_grey = 0.18)
        val contrast = 1.28
        val k = 0.18.pow(contrast) * ((1.0 - 0.18) / 0.18)

        for (oy in 0 until outH) {
            val y = oy * 2
            val r0 = y * width
            val r1 = (y + 1) * width
            val pRow = oy * outW
            for (ox in 0 until outW) {
                val x = ox * 2
                val v00 = ((shorts[r0 + x].toInt() and 0xFFFF) - blackLevel[0]) * invRange
                val v01 = ((shorts[r0 + x + 1].toInt() and 0xFFFF) - blackLevel[1]) * invRange
                val v10 = ((shorts[r1 + x].toInt() and 0xFFFF) - blackLevel[2]) * invRange
                val v11 = ((shorts[r1 + x + 1].toInt() and 0xFFFF) - blackLevel[3]) * invRange

                var r: Float
                var g: Float
                var b: Float
                when (cfa) {
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> {
                        r = v00; g = (v01 + v10) * 0.5f; b = v11
                    }
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> {
                        b = v00; g = (v01 + v10) * 0.5f; r = v11
                    }
                    CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> {
                        g = (v00 + v11) * 0.5f; r = v01; b = v10
                    }
                    else -> { // GBRG
                        g = (v00 + v11) * 0.5f; b = v01; r = v10
                    }
                }

                // White balance + auto-calibrated linear exposure gain
                val lr = max(0f, r * rGain * evGain)
                val lg = max(0f, g * evGain)
                val lb = max(0f, b * bGain * evGain)

                // Sensor -> sRGB Color Correction Matrix
                r = max(0f, ccm[0] * lr + ccm[1] * lg + ccm[2] * lb)
                g = max(0f, ccm[3] * lr + ccm[4] * lg + ccm[5] * lb)
                b = max(0f, ccm[6] * lr + ccm[7] * lg + ccm[8] * lb)

                // AgX-style soft inset (0.12) before hyperbolic tone scale
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val inset = 0.12f
                r = max(0f, r * (1f - inset) + luma * inset)
                g = max(0f, g * (1f - inset) + luma * inset)
                b = max(0f, b * (1f - inset) + luma * inset)

                // Hyperbolic tone scale
                val rp = r.toDouble().pow(contrast)
                val gp = g.toDouble().pow(contrast)
                val bp = b.toDouble().pow(contrast)
                var dr = (rp / (rp + k)).toFloat()
                var dg = (gp / (gp + k)).toFloat()
                var db = (bp / (bp + k)).toFloat()

                // Slight chroma restoration after inset
                val dy = 0.2126f * dr + 0.7152f * dg + 0.0722f * db
                val sat = 1.12f
                dr = dy + (dr - dy) * sat
                dg = dy + (dg - dy) * sat
                db = dy + (db - dy) * sat

                // sRGB encode
                dr = linToSrgb(dr.coerceIn(0f, 1f))
                dg = linToSrgb(dg.coerceIn(0f, 1f))
                db = linToSrgb(db.coerceIn(0f, 1f))

                val ir = (dr * 255f + 0.5f).toInt().coerceIn(0, 255)
                val ig = (dg * 255f + 0.5f).toInt().coerceIn(0, 255)
                val ib = (db * 255f + 0.5f).toInt().coerceIn(0, 255)
                pixels[pRow + ox] = (0xFF shl 24) or (ir shl 16) or (ig shl 8) or ib
            }
        }

        val rawBmp = Bitmap.createBitmap(pixels, outW, outH, Bitmap.Config.ARGB_8888)
        val finalBmp = if (rotationDegrees != 0) {
            val m = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            Bitmap.createBitmap(rawBmp, 0, 0, outW, outH, m, true).also { rawBmp.recycle() }
        } else {
            rawBmp
        }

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

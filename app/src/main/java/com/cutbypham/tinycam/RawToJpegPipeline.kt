package com.cutbypham.tinycam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Crash-safe GPU RAW_SENSOR -> full-res 16 MP Natural JPEG (q95) developer queue.
 * Uses RawGpuDeveloper (GLES 3.0 Malvar-He-Cutler 5x5 demosaic + AgX-style hyperbolic DRT)
 * with zero Java 16M FloatArray/IntArray allocations, avoiding OOM and running ~10x faster.
 */
class RawToJpegPipeline(
    private val context: Context,
    private val onQueueChanged: (pending: Int) -> Unit,
    private val onSaved: (displayName: String) -> Unit
) {
    private val pendingCount = AtomicInteger(0)
    private val gpuDev = RawGpuDeveloper()
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }.apply { name = "TinyCam-RAW-GPU" }
    }

    private val queueDir: File by lazy {
        File(context.cacheDir, "raw_queue").apply { mkdirs() }
    }

    fun resumePending() {
        worker.execute {
            val metaFiles = queueDir.listFiles { f -> f.extension == "meta" } ?: return@execute
            for (meta in metaFiles.sortedBy { it.name }) {
                val rawFile = File(queueDir, "${meta.nameWithoutExtension}.raw")
                if (!rawFile.exists()) {
                    meta.delete()
                    continue
                }
                enqueueJob(meta, rawFile)
            }
        }
    }

    fun submit(
        image: Image,
        characteristics: CameraCharacteristics,
        result: CaptureResult,
        rotationDegrees: Int,
        zoomRatio: Float = 1.0f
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
        val dynBl = result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val blackPattern = characteristics.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val whiteLevel = (characteristics.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()
        val bl = FloatArray(4) { i ->
            when {
                dynBl != null && dynBl.size >= 4 && dynBl[i] > 0f -> dynBl[i]
                else -> (blackPattern?.getOffsetForIndex(i % 2, i / 2) ?: 0).toFloat()
            }
        }
        Log.i(TAG, "RAW meta: ${width}x$height cfa=$cfa wl=$whiteLevel bl=${bl.joinToString("/")} dynBl=${dynBl?.joinToString("/")}")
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

        Log.i(TAG, "RAW meta: ${width}x$height cfa=$cfa wl=$whiteLevel bl=${bl.joinToString("/")} dynBl=${dynBl?.joinToString("/")}")

        val stamp = "${System.currentTimeMillis()}"
        val metaText = (listOf(width, height, rowStride, cfa, bl[0], bl[1], bl[2], bl[3], whiteLevel, wbR, wbG, wbB, rotationDegrees) + ccmVals.toList() + listOf(zoomRatio))
            .joinToString(",")
        val count = pendingCount.incrementAndGet()
        onQueueChanged(count)

        // Develop directly from in-memory rawBytes (skips writing+rereading 32MB on flash!)
        // while keeping meta/raw files only for crash-resume if the app dies mid-shot.
        worker.execute {
            val rawFile = File(queueDir, "$stamp.raw")
            val metaFile = File(queueDir, "$stamp.meta")
            try {
                rawFile.writeBytes(rawBytes)
                metaFile.writeText(metaText)
                val t0 = System.currentTimeMillis()
                val name = developAndSaveGpu(
                    rawBytes,
                    width,
                    height,
                    rowStride,
                    cfa,
                    bl,
                    whiteLevel,
                    wbR,
                    wbG,
                    wbB,
                    rotationDegrees,
                    ccmVals,
                    zoomRatio
                )
                Log.i(TAG, "RAW GPU developed $name in ${System.currentTimeMillis() - t0}ms")
                if (name != null) onSaved(name)
            } catch (t: Throwable) {
                Log.e(TAG, "RAW GPU develop failed", t)
            } finally {
                runCatching { rawFile.delete() }
                runCatching { metaFile.delete() }
                onQueueChanged(pendingCount.decrementAndGet())
            }
        }
    }

    private fun enqueueJob(metaFile: File, rawFile: File) {
        val count = pendingCount.incrementAndGet()
        onQueueChanged(count)

        worker.execute {
            try {
                processJob(metaFile, rawFile)
            } catch (t: Throwable) {
                Log.e(TAG, "RAW GPU develop failed", t)
            } finally {
                runCatching { rawFile.delete() }
                runCatching { metaFile.delete() }
                onQueueChanged(pendingCount.decrementAndGet())
            }
        }
    }

    private fun processJob(metaFile: File, rawFile: File) {
        val p = metaFile.readText().trim().split(",")
        if (p.size >= 13 && rawFile.exists()) {
            val t0 = System.currentTimeMillis()
            val rawBytes = rawFile.readBytes()
            val bl = floatArrayOf(p[4].toFloat(), p[5].toFloat(), p[6].toFloat(), p[7].toFloat())
            val ccmVals = if (p.size >= 22) {
                FloatArray(9) { i -> p[13 + i].toFloat() }
            } else {
                floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
            }
            val zoom = if (p.size >= 23) p[22].toFloat().coerceAtLeast(1.0f) else 1.0f
            val name = developAndSaveGpu(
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
                ccmVals,
                zoom
            )
            Log.i(TAG, "RAW GPU developed $name in ${System.currentTimeMillis() - t0}ms")
            if (name != null) onSaved(name)
        }
    }

    fun shutdown() {
        worker.execute { gpuDev.release() }
        worker.shutdown()
    }

    private fun developAndSaveGpu(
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
        ccm: FloatArray,
        zoomRatio: Float = 1.0f
    ): String? {
        val invRange = 1f / max(1f, whiteLevel - blackLevel[0])

        // Fast sparse sampling directly from rawBytes (no full-frame float array!)
        val p00: Int; val p01: Int; val p10: Int; val p11: Int
        when (cfa) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> { p00 = 0; p01 = 1; p10 = 1; p11 = 2 }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> { p00 = 2; p01 = 1; p10 = 1; p11 = 0 }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> { p00 = 1; p01 = 0; p10 = 2; p11 = 1 }
            else -> { p00 = 1; p01 = 2; p10 = 0; p11 = 1 }
        }
        val kinds = intArrayOf(p00, p01, p10, p11)

        val maxSamples = (width / 16) * (height / 16) + 1
        val rSamples = FloatArray(maxSamples)
        val gSamples = FloatArray(maxSamples)
        val bSamples = FloatArray(maxSamples)
        var sCount = 0
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0; var colorCount = 0
        val blIsZero = blackLevel.all { it <= 0f }

        for (y in 0 until height - 1 step 16) {
            val r0 = y * rowStride
            val r1 = (y + 1) * rowStride
            for (x in 0 until width - 1 step 16) {
                val b0 = r0 + (x shl 1)
                val b1 = r1 + (x shl 1)
                val v0 = max(0f, (((rawBytes[b0].toInt() and 0xFF) or ((rawBytes[b0 + 1].toInt() and 0xFF) shl 8)) - blackLevel[0]) * invRange)
                val v1 = max(0f, (((rawBytes[b0 + 2].toInt() and 0xFF) or ((rawBytes[b0 + 3].toInt() and 0xFF) shl 8)) - blackLevel[1]) * invRange)
                val v2 = max(0f, (((rawBytes[b1].toInt() and 0xFF) or ((rawBytes[b1 + 1].toInt() and 0xFF) shl 8)) - blackLevel[2]) * invRange)
                val v3 = max(0f, (((rawBytes[b1 + 2].toInt() and 0xFF) or ((rawBytes[b1 + 3].toInt() and 0xFF) shl 8)) - blackLevel[3]) * invRange)
                val vals = floatArrayOf(v0, v1, v2, v3)
                var rVal = 0f; var gAvg = 0f; var bVal = 0f
                for (i in 0..3) {
                    when (kinds[i]) {
                        0 -> { sumR += vals[i]; rVal = vals[i] }
                        1 -> { sumG += vals[i] * 0.5; gAvg += vals[i] * 0.5f }
                        2 -> { sumB += vals[i]; bVal = vals[i] }
                    }
                }
                if (sCount < maxSamples) {
                    rSamples[sCount] = rVal
                    gSamples[sCount] = gAvg
                    bSamples[sCount] = bVal
                    sCount++
                }
                colorCount++
            }
        }

        // If HAL reports both static & dynamic black level as 0 (e.g. Samsung S8 SCV36),
        // estimate the hidden black pedestal PER CHANNEL (R/G/B) from the darkest 0.5% so
        // R/B never clip to 0 and turn green.
        val effectiveBl = blackLevel.clone()
        var estBlackG = 0f
        val evGain = if (sCount > 16) {
            rSamples.sort(0, sCount)
            gSamples.sort(0, sCount)
            bSamples.sort(0, sCount)
            val idx005 = (sCount / 200).coerceAtLeast(0)
            if (blIsZero) {
                val blR = rSamples[idx005].coerceIn(0f, 0.06f)
                val blG = gSamples[idx005].coerceIn(0f, 0.06f)
                val blB = bSamples[idx005].coerceIn(0f, 0.06f)
                // Use the COMMON minimum floor across R/G/B so we never kill one channel
                // relative to the others (kills green/magenta shadow casts completely).
                val commonBl = minOf(blR, blG, blB)
                estBlackG = commonBl
                for (i in 0..3) effectiveBl[i] = commonBl * whiteLevel
                sumR = max(0.0, sumR - commonBl * colorCount)
                sumG = max(0.0, sumG - commonBl * colorCount)
                sumB = max(0.0, sumB - commonBl * colorCount)
            }
            val median = max(gSamples[sCount / 2] - estBlackG, 0.015f)
            val gain = (0.18f / median).coerceIn(1.0f, 10.0f)
            Log.i(TAG, "RAW stats: p50=$median estBl=${effectiveBl.joinToString("/")} evGain=$gain")
            gain
        } else {
            3.2f
        }

        // Guard against bogus MediaTek flash WB gains (Matrix green fix)
        val rawRatioR = wbR / wbG
        val rawRatioB = wbB / wbG
        val ratioR: Float
        val ratioB: Float
        if (rawRatioR < 1.15f || rawRatioB < 1.15f) {
            val avgR = (sumR / max(1, colorCount)).toFloat().coerceAtLeast(1e-4f)
            val avgG = (sumG / max(1, colorCount)).toFloat().coerceAtLeast(1e-4f)
            val avgB = (sumB / max(1, colorCount)).toFloat().coerceAtLeast(1e-4f)
            ratioR = (avgG / avgR).coerceIn(1.2f, 2.8f)
            ratioB = (avgG / avgB).coerceIn(1.2f, 2.8f)
            Log.w(TAG, "Bogus flash WB ($rawRatioR, $rawRatioB) -> Grey-World ($ratioR, $ratioB)")
        } else {
            ratioR = rawRatioR.coerceIn(0.8f, 3.0f)
            ratioB = rawRatioB.coerceIn(0.8f, 3.0f)
        }

        // Samsung S8 (bl==0) HAL sends slightly green-biased quantized WB/CCM on Android 9;
        // nudge R (+4%) and B (+8%) to match true-to-eye neutral balance with the vivo.
        val s8CalR = if (blIsZero && ccm[4] > 1.2f) 1.04f else 1.0f
        val s8CalB = if (blIsZero && ccm[4] > 1.2f) 1.08f else 1.0f

        val finalBmp = gpuDev.develop(
            rawBytes = rawBytes,
            width = width,
            height = height,
            rowStride = rowStride,
            cfa = cfa,
            blackLevel = effectiveBl,
            whiteLevel = whiteLevel,
            rScale = ratioR * s8CalR * evGain,
            gScale = evGain,
            bScale = ratioB * s8CalB * evGain,
            ccm = ccm,
            rotationDegrees = rotationDegrees,
            zoomRatio = zoomRatio
        ) ?: return null

        val name = "TC_RAW_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(System.currentTimeMillis())}.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TinyCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                val done = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                runCatching { context.contentResolver.update(uri, done, null, null) }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                "TinyCam"
            ).apply { mkdirs() }
            val outFile = File(dir, name)
            outFile.outputStream().use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(outFile.absolutePath),
                arrayOf("image/jpeg"),
                null
            )
        }
        finalBmp.recycle()
        return name
    }

    companion object {
        private const val TAG = "RawToJpegPipeline"
    }
}

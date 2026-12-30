package com.cutbypham.tinycam

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.RggbChannelVector
import android.media.ExifInterface
import android.media.Image
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Two-stage GPU RAW_SENSOR -> JPEG (q95) developer queue.
 * Stage 1 (gpuWorker): copies directly into pooled direct ByteBuffers, computes sparse WB/EV stats,
 * and runs RawGpuDeveloper with zoom crop in Pass 1.
 * Stage 2 (encodeWorker): compresses JPEG and writes to MediaStore so rapid shots never stall the GPU.
 */
class RawToJpegPipeline(
    private val context: Context,
    private val onQueueChanged: (pending: Int) -> Unit,
    private val onSaved: (displayName: String) -> Unit
) {
    private val pendingCount = AtomicInteger(0)
    private val inFlightBitmaps = Semaphore(2)
    private val rawBufPool = ConcurrentLinkedQueue<ByteBuffer>()
    private val gpuDev = RawGpuDeveloper()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val gpuWorker = Executors.newSingleThreadExecutor { r ->
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            r.run()
        }.apply { name = "TinyCam-RAW-GPU" }
    }
    private val encodeWorker = Executors.newSingleThreadExecutor { r ->
        Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE)
            r.run()
        }.apply { name = "TinyCam-JPEG-IO" }
    }

    private val queueDir: File by lazy {
        File(context.cacheDir, "raw_queue").apply { mkdirs() }
    }

    private val trimRunnable = Runnable {
        if (pendingCount.get() == 0) {
            rawBufPool.clear()
            gpuWorker.execute {
                if (pendingCount.get() == 0) {
                    gpuDev.trimMemory()
                }
            }
        }
    }

    private fun acquireRawBuf(neededBytes: Int): ByteBuffer {
        var buf = rawBufPool.poll()
        if (buf == null || buf.capacity() < neededBytes) {
            buf = ByteBuffer.allocateDirect(neededBytes).order(ByteOrder.LITTLE_ENDIAN)
        }
        buf.clear()
        buf.limit(neededBytes)
        return buf
    }

    private fun releaseRawBuf(buf: ByteBuffer) {
        if (rawBufPool.size < 2) {
            rawBufPool.offer(buf)
        }
    }

    fun trimIdleResources() {
        if (pendingCount.get() == 0) {
            mainHandler.removeCallbacks(trimRunnable)
            rawBufPool.clear()
            gpuWorker.execute {
                if (pendingCount.get() == 0) {
                    gpuDev.trimMemory()
                }
            }
        }
    }

    fun resumePending() {
        gpuWorker.execute {
            val metaFiles = queueDir.listFiles { f -> f.extension == "meta" } ?: return@execute
            for (meta in metaFiles.sortedBy { it.name }) {
                val rawFile = File(queueDir, "${meta.nameWithoutExtension}.raw")
                if (!rawFile.exists()) {
                    meta.delete()
                    continue
                }
                enqueueLegacyJob(meta, rawFile)
            }
        }
    }

    fun saveJpegBytes(bytes: ByteArray) {
        encodeWorker.execute {
            val name = "TC_${SimpleDateFormat(NAME_FMT, Locale.US).format(System.currentTimeMillis())}.jpg"
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TinyCam")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@execute
                    context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    context.contentResolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                        null,
                        null
                    )
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                        "TinyCam"
                    ).apply { mkdirs() }
                    val outFile = File(dir, name)
                    outFile.writeBytes(bytes)
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(outFile.absolutePath),
                        arrayOf("image/jpeg"),
                        null
                    )
                }
                onSaved(name)
            }.onFailure {
                Log.e(TAG, "JPEG save failed", it)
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
        val tightRowBytes = width * 2
        val tightTotal = tightRowBytes * height
        val rawBuf = acquireRawBuf(tightTotal)

        val src = plane.buffer
        src.rewind()
        if (rowStride == tightRowBytes) {
            val savedLimit = src.limit()
            if (savedLimit > tightTotal) src.limit(tightTotal)
            rawBuf.put(src)
            src.limit(savedLimit)
        } else {
            val rowBuf = src.duplicate()
            for (y in 0 until height) {
                val start = y * rowStride
                rowBuf.limit(start + tightRowBytes)
                rowBuf.position(start)
                rawBuf.put(rowBuf)
            }
        }
        rawBuf.flip()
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

        val neutralPt = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val cameraNeutral = if (neutralPt != null && neutralPt.size >= 3) {
            FloatArray(3) { i ->
                val el = neutralPt[i]
                if (el.denominator == 0) 1f else (el.numerator.toFloat() / el.denominator.toFloat()).coerceAtLeast(1e-4f)
            }
        } else {
            null
        }

        val fmResult = if (cameraNeutral != null) {
            DngColorMath.buildForwardMatrixToRec709(characteristics, cameraNeutral)
        } else {
            null
        }

        val wb = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val wbR: Float
        val wbG: Float
        val wbB: Float
        if (cameraNeutral != null) {
            // Canonical AsShotNeutral -> gains = 1 / neutral normalized to G=1
            wbR = cameraNeutral[1] / cameraNeutral[0]
            wbG = 1.0f
            wbB = cameraNeutral[1] / cameraNeutral[2]
        } else {
            wbR = wb?.red ?: 1.8f
            wbG = ((wb?.greenEven ?: 1.0f) + (wb?.greenOdd ?: 1.0f)) * 0.5f
            wbB = wb?.blue ?: 1.6f
        }

        val ccmVals: FloatArray
        if (fmResult != null) {
            ccmVals = fmResult.first
            Log.i(TAG, "Color matrix: DNG ForwardMatrix1/2 -> ICC Rec.709 (CCT=${fmResult.second.toInt()}K)")
        } else {
            val ccm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
            ccmVals = FloatArray(9) { 0f }
            if (ccm != null) {
                for (row in 0..2) for (col in 0..2) {
                    ccmVals[row * 3 + col] = ccm.getElement(col, row).toFloat()
                }
            } else {
                ccmVals[0] = 1f; ccmVals[4] = 1f; ccmVals[8] = 1f
            }
            Log.i(TAG, "Color matrix: HAL COLOR_CORRECTION_TRANSFORM fallback")
        }

        val postRawBoost = ((result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100) / 100f)
            .coerceIn(1.0f, 8.0f)

        val lscMap = result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        var lscBytes: ByteArray? = null
        var lscW = 0
        var lscH = 0
        if (lscMap != null && lscMap.rowCount > 0 && lscMap.columnCount > 0) {
            lscW = lscMap.columnCount
            lscH = lscMap.rowCount
            val bytes = ByteArray(lscW * lscH * 4)
            var idx = 0
            for (row in 0 until lscH) {
                for (col in 0 until lscW) {
                    val rRaw = lscMap.getGainFactor(RggbChannelVector.RED, col, row)
                    val geRaw = lscMap.getGainFactor(RggbChannelVector.GREEN_EVEN, col, row)
                    val goRaw = lscMap.getGainFactor(RggbChannelVector.GREEN_ODD, col, row)
                    val bRaw = lscMap.getGainFactor(RggbChannelVector.BLUE, col, row)
                    val gRaw = (geRaw + goRaw) * 0.5f

                    val rG = (1f + (rRaw - 1f) * 0.75f).coerceIn(1f, 2.5f)
                    val gG = (1f + (gRaw - 1f) * 0.75f).coerceIn(1f, 2.5f)
                    val bG = (1f + (bRaw - 1f) * 0.75f).coerceIn(1f, 2.5f)

                    bytes[idx++] = (((rG - 1f) * 0.5f).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[idx++] = (((gG - 1f) * 0.5f).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[idx++] = (((bG - 1f) * 0.5f).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    bytes[idx++] = 255.toByte()
                }
            }
            lscBytes = bytes
        }

        mainHandler.removeCallbacks(trimRunnable)
        val count = pendingCount.incrementAndGet()
        onQueueChanged(count)

        gpuWorker.execute {
            val t0 = System.currentTimeMillis()
            var tGpuEnd = t0
            var acquired = false
            var bmp: Bitmap? = null
            try {
                inFlightBitmaps.acquire()
                acquired = true
                bmp = developToBitmap(
                    rawBuf = rawBuf,
                    width = width,
                    height = height,
                    cfa = cfa,
                    blackLevel = bl,
                    whiteLevel = whiteLevel,
                    wbR = wbR,
                    wbG = wbG,
                    wbB = wbB,
                    rotationDegrees = rotationDegrees,
                    ccm = ccmVals,
                    zoomRatio = zoomRatio,
                    postRawBoost = postRawBoost,
                    lscBytes = lscBytes,
                    lscW = lscW,
                    lscH = lscH
                )
                tGpuEnd = System.currentTimeMillis()
            } catch (t: Throwable) {
                Log.e(TAG, "RAW GPU develop failed", t)
            } finally {
                releaseRawBuf(rawBuf)
            }

            val developed = bmp
            if (developed == null) {
                if (acquired) inFlightBitmaps.release()
                val left = pendingCount.decrementAndGet()
                onQueueChanged(left)
                if (left == 0) mainHandler.postDelayed(trimRunnable, IDLE_TRIM_MS)
                return@execute
            }

            encodeWorker.execute {
                val tJpeg0 = System.currentTimeMillis()
                try {
                    val name = saveBitmapJpeg(developed)
                    val tDone = System.currentTimeMillis()
                    Log.i(TAG, "RAW GPU+JPEG $name total=${tDone - t0}ms (gpu=${tGpuEnd - t0}ms jpeg=${tDone - tJpeg0}ms)")
                    onSaved(name)
                } catch (t: Throwable) {
                    Log.e(TAG, "RAW JPEG save failed", t)
                } finally {
                    developed.recycle()
                    inFlightBitmaps.release()
                    val left = pendingCount.decrementAndGet()
                    onQueueChanged(left)
                    if (left == 0) mainHandler.postDelayed(trimRunnable, IDLE_TRIM_MS)
                }
            }
        }
    }

    private fun enqueueLegacyJob(metaFile: File, rawFile: File) {
        val count = pendingCount.incrementAndGet()
        onQueueChanged(count)

        gpuWorker.execute {
            try {
                val p = metaFile.readText().trim().split(",")
                if (p.size >= 13 && rawFile.exists()) {
                    val w = p[0].toInt()
                    val h = p[1].toInt()
                    val rowStride = p[2].toInt()
                    val bytes = rawFile.readBytes()
                    val tightRow = w * 2
                    val rawBuf = acquireRawBuf(tightRow * h)
                    if (rowStride == tightRow) {
                        rawBuf.put(bytes, 0, tightRow * h)
                    } else {
                        for (y in 0 until h) {
                            rawBuf.put(bytes, y * rowStride, tightRow)
                        }
                    }
                    rawBuf.flip()
                    val bl = floatArrayOf(p[4].toFloat(), p[5].toFloat(), p[6].toFloat(), p[7].toFloat())
                    val ccmVals = if (p.size >= 22) {
                        FloatArray(9) { i -> p[13 + i].toFloat() }
                    } else {
                        floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
                    }
                    val zoom = if (p.size >= 23) p[22].toFloat().coerceAtLeast(1.0f) else 1.0f
                    val bmp = developToBitmap(
                        rawBuf, w, h, p[3].toInt(), bl, p[8].toFloat(),
                        p[9].toFloat(), p[10].toFloat(), p[11].toFloat(),
                        p[12].toInt(), ccmVals, zoom
                    )
                    releaseRawBuf(rawBuf)
                    if (bmp != null) {
                        val name = saveBitmapJpeg(bmp)
                        bmp.recycle()
                        onSaved(name)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Legacy RAW resume failed", t)
            } finally {
                runCatching { rawFile.delete() }
                runCatching { metaFile.delete() }
                onQueueChanged(pendingCount.decrementAndGet())
            }
        }
    }

    fun shutdown() {
        mainHandler.removeCallbacks(trimRunnable)
        gpuWorker.execute {
            rawBufPool.clear()
            gpuDev.release()
        }
        gpuWorker.shutdown()
        encodeWorker.shutdown()
    }

    private fun developToBitmap(
        rawBuf: ByteBuffer,
        width: Int,
        height: Int,
        cfa: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        wbR: Float,
        wbG: Float,
        wbB: Float,
        rotationDegrees: Int,
        ccm: FloatArray,
        zoomRatio: Float,
        postRawBoost: Float = 1.0f,
        lscBytes: ByteArray? = null,
        lscW: Int = 0,
        lscH: Int = 0
    ): Bitmap? {
        val invRange = 1f / max(1f, whiteLevel - blackLevel[0])
        val rowBytes = width * 2

        val p00: Int; val p01: Int; val p10: Int; val p11: Int
        when (cfa) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> { p00 = 0; p01 = 1; p10 = 1; p11 = 2 }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> { p00 = 2; p01 = 1; p10 = 1; p11 = 0 }
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> { p00 = 1; p01 = 0; p10 = 2; p11 = 1 }
            else -> { p00 = 1; p01 = 2; p10 = 0; p11 = 1 }
        }

        val blIsZero = blackLevel.all { it <= 0f }
        val maxSamples = (width / 48) * (height / 48) + 1
        val rSamples = if (blIsZero) FloatArray(maxSamples) else null
        val gSamples = FloatArray(maxSamples)
        val bSamples = if (blIsZero) FloatArray(maxSamples) else null
        var sCount = 0
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0; var colorCount = 0
        val bl0 = blackLevel[0]; val bl1 = blackLevel[1]; val bl2 = blackLevel[2]; val bl3 = blackLevel[3]

        for (y in 0 until height - 1 step 48) {
            val r0 = y * rowBytes
            val r1 = (y + 1) * rowBytes
            for (x in 0 until width - 1 step 48) {
                val b0 = r0 + (x shl 1)
                val b1 = r1 + (x shl 1)
                val v0 = max(0f, ((rawBuf.getShort(b0).toInt() and 0xFFFF) - bl0) * invRange)
                val v1 = max(0f, ((rawBuf.getShort(b0 + 2).toInt() and 0xFFFF) - bl1) * invRange)
                val v2 = max(0f, ((rawBuf.getShort(b1).toInt() and 0xFFFF) - bl2) * invRange)
                val v3 = max(0f, ((rawBuf.getShort(b1 + 2).toInt() and 0xFFFF) - bl3) * invRange)

                var rVal = 0f; var gAvg = 0f; var bVal = 0f
                when (p00) {
                    0 -> { sumR += v0; rVal = v0 }
                    1 -> { sumG += v0 * 0.5; gAvg += v0 * 0.5f }
                    else -> { sumB += v0; bVal = v0 }
                }
                when (p01) {
                    0 -> { sumR += v1; rVal = v1 }
                    1 -> { sumG += v1 * 0.5; gAvg += v1 * 0.5f }
                    else -> { sumB += v1; bVal = v1 }
                }
                when (p10) {
                    0 -> { sumR += v2; rVal = v2 }
                    1 -> { sumG += v2 * 0.5; gAvg += v2 * 0.5f }
                    else -> { sumB += v2; bVal = v2 }
                }
                when (p11) {
                    0 -> { sumR += v3; rVal = v3 }
                    1 -> { sumG += v3 * 0.5; gAvg += v3 * 0.5f }
                    else -> { sumB += v3; bVal = v3 }
                }

                if (sCount < maxSamples) {
                    if (rSamples != null) rSamples[sCount] = rVal
                    gSamples[sCount] = gAvg
                    if (bSamples != null) bSamples[sCount] = bVal
                    sCount++
                }
                colorCount++
            }
        }

        val effectiveBl = blackLevel.clone()
        var estBlackG = 0f
        val evGain = if (sCount > 16) {
            gSamples.sort(0, sCount)
            if (blIsZero && rSamples != null && bSamples != null) {
                rSamples.sort(0, sCount)
                bSamples.sort(0, sCount)
                val idx005 = (sCount / 200).coerceAtLeast(0)
                val blR = rSamples[idx005].coerceIn(0f, 0.06f)
                val blG = gSamples[idx005].coerceIn(0f, 0.06f)
                val blB = bSamples[idx005].coerceIn(0f, 0.06f)
                val commonBl = minOf(blR, blG, blB)
                estBlackG = commonBl
                for (i in 0..3) effectiveBl[i] = commonBl * whiteLevel
                sumR = max(0.0, sumR - commonBl * colorCount)
                sumG = max(0.0, sumG - commonBl * colorCount)
                sumB = max(0.0, sumB - commonBl * colorCount)
            }
            val p50 = max(gSamples[sCount / 2] - estBlackG, 0.008f)
            val p98 = max(gSamples[(sCount * 98) / 100] - estBlackG, 0.05f)
            val gainMid = 0.145f / p50
            val gainHi = 1.30f / p98
            val blended = if (gainHi < gainMid) {
                minOf(gainMid, gainHi * 1.15f)
            } else {
                minOf(gainMid * 1.35f, gainHi * 0.85f)
            }
            val gain = max(blended, postRawBoost * 0.90f).coerceIn(1.0f, 8.0f)
            Log.i(TAG, "RAW stats: p50=$p50 p98=$p98 estBl=${effectiveBl.joinToString("/")} evGain=$gain postRaw=$postRawBoost")
            gain
        } else {
            3.2f
        }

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

        val s8CalR = if (blIsZero && ccm[4] > 1.2f) 1.04f else 1.0f
        val s8CalB = if (blIsZero && ccm[4] > 1.2f) 1.08f else 1.0f

        val (toneM, toneS) = DngColorMath.solveTwoPointMichaelisMenten(
            x0 = 0.18,
            y0 = 0.15,
            x1 = 1.0,
            y1 = 1.0,
            p = 1.40,
            fl = 0.010
        )

        return gpuDev.develop(
            rawBuf = rawBuf,
            width = width,
            height = height,
            cfa = cfa,
            blackLevel = effectiveBl,
            whiteLevel = whiteLevel,
            rScale = ratioR * s8CalR * evGain,
            gScale = evGain,
            bScale = ratioB * s8CalB * evGain,
            ccm = ccm,
            rotationDegrees = rotationDegrees,
            zoomRatio = zoomRatio,
            toneK = toneM,
            toneS = toneS,
            lscBytes = lscBytes,
            lscW = lscW,
            lscH = lscH
        )
    }

    private fun saveBitmapJpeg(finalBmp: Bitmap): String {
        val nowMs = System.currentTimeMillis()
        val name = "TC_RAW_${SimpleDateFormat(NAME_FMT, Locale.US).format(nowMs)}.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TinyCam")
                put(MediaStore.Images.Media.DATE_TAKEN, nowMs)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.let { rawOut ->
                    BufferedOutputStream(rawOut, 256 * 1024).use { out ->
                        finalBmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    runCatching {
                        context.contentResolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                            ExifInterface(pfd.fileDescriptor).apply {
                                setAttribute(ExifInterface.TAG_COLOR_SPACE, "1")
                                saveAttributes()
                            }
                        }
                    }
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
            BufferedOutputStream(outFile.outputStream(), 256 * 1024).use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            runCatching {
                ExifInterface(outFile.absolutePath).apply {
                    setAttribute(ExifInterface.TAG_COLOR_SPACE, "1")
                    saveAttributes()
                }
            }
            MediaScannerConnection.scanFile(
                context,
                arrayOf(outFile.absolutePath),
                arrayOf("image/jpeg"),
                null
            )
        }
        return name
    }

    companion object {
        private const val TAG = "RawToJpegPipeline"
        private const val NAME_FMT = "yyyyMMdd_HHmmss_SSS"
        private const val IDLE_TRIM_MS = 10_000L
    }
}

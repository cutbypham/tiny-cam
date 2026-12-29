package com.cutbypham.tinycam

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.PixelCopy
import android.view.SurfaceView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

/**
 * Zero-GC, low-stall QR scanner for Photo mode.
 * Uses reusable 480x640 buffers and alternates full-frame vs center 50% crop PixelCopy
 * so long-range QR codes stay crisp while cutting GPU-to-CPU bandwidth by 4x.
 */
class QrScannerHelper(
    private val surfaceView: SurfaceView,
    private val shouldScan: () -> Boolean,
    private val onResult: (String?) -> Unit
) {
    private var thread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var copyBitmap: Bitmap? = null
    private var pixels: IntArray? = null
    private var lumaBytes: ByteArray? = null
    private var running = false
    private var tickIndex = 0
    private var missCount = 0
    private var lastText: String? = null
    @Volatile
    private var pausedUntilMs = 0L

    private val fastReader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }
    private val harderReader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true
            )
        )
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val h = bgHandler ?: return
            val now = SystemClock.uptimeMillis()
            val interval = if (lastText != null) SCAN_INTERVAL_LOCKED_MS else SCAN_INTERVAL_MS
            val vw = surfaceView.width
            val vh = surfaceView.height
            if (now >= pausedUntilMs && shouldScan() && surfaceView.holder.surface.isValid && vw > 4 && vh > 4) {
                val bmp = copyBitmap ?: Bitmap.createBitmap(SCAN_W, SCAN_H, Bitmap.Config.ARGB_8888).also {
                    copyBitmap = it
                    pixels = IntArray(SCAN_W * SCAN_H)
                    lumaBytes = ByteArray(SCAN_W * SCAN_H)
                }
                val isCenterCrop = (tickIndex and 1) == 1
                tickIndex++
                val srcRect = if (isCenterCrop) {
                    val left = (vw / 4).coerceIn(0, vw - 2)
                    val top = (vh / 4).coerceIn(0, vh - 2)
                    val right = (vw * 3 / 4).coerceIn(left + 1, vw)
                    val bottom = (vh * 3 / 4).coerceIn(top + 1, vh)
                    Rect(left, top, right, bottom)
                } else {
                    Rect(0, 0, vw, vh)
                }
                runCatching {
                    PixelCopy.request(surfaceView, srcRect, bmp, { status ->
                        if (running && status == PixelCopy.SUCCESS) {
                            decodeFrame(bmp, isCenterCrop)
                        }
                        if (running) {
                            val nextDelay = if (lastText != null) SCAN_INTERVAL_LOCKED_MS else SCAN_INTERVAL_MS
                            h.postDelayed(this, nextDelay)
                        }
                    }, h)
                    return
                }
            }
            h.postDelayed(this, interval)
        }
    }

    fun pauseFor(durationMs: Long) {
        val target = SystemClock.uptimeMillis() + durationMs
        if (target > pausedUntilMs) {
            pausedUntilMs = target
        }
    }

    fun start() {
        if (running) return
        running = true
        missCount = 0
        tickIndex = 0
        val ht = HandlerThread("TinyCam-QR", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val h = Handler(ht.looper)
        thread = ht
        bgHandler = h
        h.postDelayed(tickRunnable, 450L)
    }

    fun stop() {
        running = false
        bgHandler?.removeCallbacks(tickRunnable)
        thread?.quitSafely()
        runCatching { thread?.join(200) }
        thread = null
        bgHandler = null
        lastText = null
    }

    fun release() {
        stop()
        copyBitmap?.recycle()
        copyBitmap = null
        pixels = null
        lumaBytes = null
    }

    private fun tryDecode(reader: MultiFormatReader, source: PlanarYUVLuminanceSource, useHybrid: Boolean): String? {
        val binarizer = if (useHybrid) HybridBinarizer(source) else GlobalHistogramBinarizer(source)
        return try {
            reader.decodeWithState(BinaryBitmap(binarizer))
                ?.text?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        } finally {
            reader.reset()
        }
    }

    private fun decodeFrame(bmp: Bitmap, isCenterCrop: Boolean) {
        val argb = pixels ?: return
        val yBuf = lumaBytes ?: return
        bmp.getPixels(argb, 0, SCAN_W, 0, 0, SCAN_W, SCAN_H)
        val count = SCAN_W * SCAN_H
        for (i in 0 until count) {
            val c = argb[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            yBuf[i] = ((r + (g shl 1) + b) ushr 2).toByte()
        }
        val source = PlanarYUVLuminanceSource(yBuf, SCAN_W, SCAN_H, 0, 0, SCAN_W, SCAN_H, false)

        var decoded = tryDecode(fastReader, source, useHybrid = false)
        if (decoded == null && isCenterCrop) {
            decoded = tryDecode(harderReader, source, useHybrid = true)
        }

        if (decoded != null) {
            missCount = 0
            if (decoded != lastText) {
                lastText = decoded
                onResult(decoded)
            }
        } else {
            missCount++
            if (missCount >= 6 && lastText != null) {
                lastText = null
                onResult(null)
            }
        }
    }

    companion object {
        private const val SCAN_W = 480
        private const val SCAN_H = 640
        private const val SCAN_INTERVAL_MS = 380L
        private const val SCAN_INTERVAL_LOCKED_MS = 650L
    }
}

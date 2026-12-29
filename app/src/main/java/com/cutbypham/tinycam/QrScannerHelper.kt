package com.cutbypham.tinycam

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.PixelCopy
import android.view.SurfaceView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer

/**
 * Zero-overhead, always-on QR scanner for Photo mode.
 * Uses PixelCopy on the live SurfaceView at 480x640 every ~750ms on a background thread —
 * never touches the Camera2 session, RAW quality, or startup time.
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
    private var running = false
    private var missCount = 0
    private var lastText: String? = null

    private val reader = MultiFormatReader().apply {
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
            if (shouldScan() && surfaceView.holder.surface.isValid && surfaceView.width > 0 && surfaceView.height > 0) {
                val bmp = copyBitmap ?: Bitmap.createBitmap(SCAN_W, SCAN_H, Bitmap.Config.ARGB_8888).also {
                    copyBitmap = it
                    pixels = IntArray(SCAN_W * SCAN_H)
                }
                runCatching {
                    PixelCopy.request(surfaceView, bmp, { status ->
                        if (running && status == PixelCopy.SUCCESS) {
                            decodeFrame(bmp)
                        }
                        if (running) h.postDelayed(this, SCAN_INTERVAL_MS)
                    }, h)
                    return
                }
            }
            h.postDelayed(this, SCAN_INTERVAL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        missCount = 0
        val ht = HandlerThread("TinyCam-QR", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        val h = Handler(ht.looper)
        thread = ht
        bgHandler = h
        // Short initial delay so cold-start stays instant, then scan aggressively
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
    }

    private fun tryDecode(source: RGBLuminanceSource, fast: Boolean): String? {
        val binarizer = if (fast) GlobalHistogramBinarizer(source) else HybridBinarizer(source)
        return try {
            reader.decodeWithState(BinaryBitmap(binarizer))
                ?.text?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        } finally {
            reader.reset()
        }
    }

    private fun decodeFrame(bmp: Bitmap) {
        val buf = pixels ?: return
        bmp.getPixels(buf, 0, SCAN_W, 0, 0, SCAN_W, SCAN_H)
        val fullSource = RGBLuminanceSource(SCAN_W, SCAN_H, buf)
        // Pass 1: fast GlobalHistogramBinarizer on full 960x1280 (~3x faster than HybridBinarizer).
        // Pass 2: HybridBinarizer on center 50% crop for distant/angled/shadowed QR codes.
        var decoded = tryDecode(fullSource, fast = true)
        if (decoded == null) {
            decoded = tryDecode(
                fullSource.crop(SCAN_W / 4, SCAN_H / 4, SCAN_W / 2, SCAN_H / 2) as RGBLuminanceSource,
                fast = false
            )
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
        private const val SCAN_W = 960
        private const val SCAN_H = 1280
        private const val SCAN_INTERVAL_MS = 220L
    }
}

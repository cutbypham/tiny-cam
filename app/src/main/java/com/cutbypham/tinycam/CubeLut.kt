package com.cutbypham.tinycam

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal Adobe Cube LUT Spec v1.0 3D parser with instant binary caching.
 * Caches the packed RGBA8 buffer (143 KB for 33^3) in cacheDir so cold starts
 * load in <1ms instead of re-parsing 35,937 text rows on every launch.
 */
class CubeLut(
    val size: Int,
    val rgba8Buffer: ByteBuffer
) {
    companion object {
        fun fromAsset(context: Context, assetPath: String): CubeLut {
            val cacheFile = File(context.cacheDir, "lut_${assetPath.hashCode()}_v1.bin")
            if (cacheFile.exists() && cacheFile.length() > 4) {
                val raw = cacheFile.readBytes()
                val size = ((raw[0].toInt() and 0xFF) shl 24) or
                    ((raw[1].toInt() and 0xFF) shl 16) or
                    ((raw[2].toInt() and 0xFF) shl 8) or
                    (raw[3].toInt() and 0xFF)
                val expectedBytes = size * size * size * 4
                if (size in 2..65 && raw.size == 4 + expectedBytes) {
                    val buf = ByteBuffer.allocateDirect(expectedBytes).order(ByteOrder.nativeOrder())
                    buf.put(raw, 4, expectedBytes)
                    buf.flip()
                    return CubeLut(size, buf)
                }
            }

            var size = 0
            val values = FloatArray(33 * 33 * 33 * 3)
            var count = 0

            context.assets.open(assetPath).bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty() || line[0] == '#') continue
                    if (line.startsWith("TITLE") || line.startsWith("DOMAIN_")) continue
                    if (line.startsWith("LUT_3D_SIZE")) {
                        size = line.substringAfter("LUT_3D_SIZE").trim().toInt()
                        continue
                    }
                    // Zero-regex fast 3-float parse
                    var i = 0
                    val len = line.length
                    var parsed = 0
                    while (i < len && parsed < 3 && count < values.size) {
                        while (i < len && line[i] <= ' ') i++
                        val start = i
                        while (i < len && line[i] > ' ') i++
                        if (i > start) {
                            values[count++] = line.substring(start, i).toFloat()
                            parsed++
                        }
                    }
                }
            }

            require(size in 2..65) { "Unsupported LUT_3D_SIZE: $size" }
            val totalTexels = size * size * size
            require(count == totalTexels * 3) {
                "Expected ${totalTexels * 3} floats, got $count"
            }

            val totalBytes = totalTexels * 4
            val buf = ByteBuffer.allocateDirect(totalBytes).order(ByteOrder.nativeOrder())
            val outArr = ByteArray(4 + totalBytes)
            outArr[0] = ((size ushr 24) and 0xFF).toByte()
            outArr[1] = ((size ushr 16) and 0xFF).toByte()
            outArr[2] = ((size ushr 8) and 0xFF).toByte()
            outArr[3] = (size and 0xFF).toByte()
            var p = 4
            for (i in 0 until totalTexels) {
                val r = (values[i * 3].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                val g = (values[i * 3 + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                val b = (values[i * 3 + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                buf.put(r).put(g).put(b).put(255.toByte())
                outArr[p++] = r; outArr[p++] = g; outArr[p++] = b; outArr[p++] = 255.toByte()
            }
            buf.flip()
            runCatching { cacheFile.writeBytes(outArr) }
            return CubeLut(size, buf)
        }
    }
}

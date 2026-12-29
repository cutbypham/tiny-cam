package com.cutbypham.tinycam

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal Adobe Cube LUT Spec v1.0 3D parser.
 * Loads a Red-fastest 3D `.cube` file into a tightly packed RGBA8 buffer
 * ready for `GLES30.glTexImage3D` (`GL_TEXTURE_3D`).
 */
class CubeLut(
    val size: Int,
    val rgba8Buffer: ByteBuffer
) {
    companion object {
        fun fromAsset(context: Context, assetPath: String): CubeLut {
            var size = 0
            val values = FloatArray(33 * 33 * 33 * 3)
            var count = 0

            context.assets.open(assetPath).bufferedReader().useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#")) continue
                    if (line.startsWith("TITLE") || line.startsWith("DOMAIN_")) continue
                    if (line.startsWith("LUT_3D_SIZE")) {
                        size = line.substringAfter("LUT_3D_SIZE").trim().toInt()
                        continue
                    }
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 3) {
                        val needed = count + 3
                        if (needed <= values.size) {
                            values[count] = parts[0].toFloat()
                            values[count + 1] = parts[1].toFloat()
                            values[count + 2] = parts[2].toFloat()
                            count = needed
                        }
                    }
                }
            }

            require(size in 2..65) { "Unsupported LUT_3D_SIZE: $size" }
            val totalTexels = size * size * size
            require(count == totalTexels * 3) {
                "Expected ${totalTexels * 3} floats, got $count"
            }

            val buf = ByteBuffer.allocateDirect(totalTexels * 4).order(ByteOrder.nativeOrder())
            for (i in 0 until totalTexels) {
                val r = (values[i * 3].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                val g = (values[i * 3 + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                val b = (values[i * 3 + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                buf.put(r).put(g).put(b).put(255.toByte())
            }
            buf.flip()
            return CubeLut(size, buf)
        }
    }
}

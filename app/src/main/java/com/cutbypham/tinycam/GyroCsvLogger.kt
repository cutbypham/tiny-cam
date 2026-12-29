package com.cutbypham.tinycam

import android.content.ContentValues
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight Gyroflow (.gcsv v1.3) gyroscope logger synced to video recording.
 * Samples Sensor.TYPE_GYROSCOPE at 200 Hz (5000 us) on a dedicated background thread
 * — zero extra permissions required on Android 12+, zero GPU/camera overhead.
 */
class GyroCsvLogger(
    private val context: Context,
    private val videoDisplayName: String
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyroSensor: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val running = AtomicBoolean(false)

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var outStream: OutputStream? = null
    private var writer: BufferedWriter? = null
    private var outputUri: Uri? = null
    private var legacyFile: File? = null

    private var firstTimestampNs = -1L
    private var sampleCount = 0

    fun start(): Boolean {
        val sensor = gyroSensor ?: run {
            Log.w(TAG, "No gyroscope sensor available")
            return false
        }
        val baseName = videoDisplayName.substringBeforeLast('.')
        val csvName = "$baseName.gcsv"

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Scoped Storage (Android 10+) forbids non-media files like .gcsv inside DCIM/;
                // save matching TC_*.gcsv into Documents/TinyCam/ (already synced via Syncthing).
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, csvName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOCUMENTS}/TinyCam")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Files.getContentUri("external"), values)
                if (uri != null) {
                    outputUri = uri
                    outStream = context.contentResolver.openOutputStream(uri)
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "TinyCam"
                ).apply { mkdirs() }
                val file = File(dir, csvName)
                legacyFile = file
                outStream = file.outputStream()
            }

            val stream = outStream ?: run {
                Log.w(TAG, "Failed to open output stream for $csvName")
                return false
            }

            val bw = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8), 8192)
            bw.write("GYROFLOW IMU LOG\n")
            bw.write("version,1.3\n")
            bw.write("id,tinycam_android\n")
            bw.write("orientation,YxZ\n")
            bw.write("note,TinyCam Camera2 gyroscope log\n")
            bw.write("fwversion,${BuildConfig.VERSION_NAME}\n")
            bw.write("timestamp,${System.currentTimeMillis() / 1000L}\n")
            bw.write("vendor,cutbypham\n")
            bw.write("videofilename,$videoDisplayName\n")
            bw.write("lensprofile,\n")
            bw.write("lens_info,\n")
            bw.write("frame_readout_time,0.0\n")
            bw.write("frame_readout_direction,0\n")
            bw.write("tscale,0.000001\n")
            bw.write("gscale,1.0\n")
            bw.write("ascale,1.0\n")
            bw.write("t,gx,gy,gz\n")
            writer = bw

            firstTimestampNs = -1L
            sampleCount = 0
            running.set(true)

            val ht = HandlerThread("TinyCam-Gyro").apply { start() }
            val h = Handler(ht.looper)
            thread = ht
            handler = h

            // 5000 us = 200 Hz (avoids Android 12+ HIGH_SAMPLING_RATE_SENSORS permission)
            sensorManager.registerListener(this, sensor, 5000, h)
            Log.i(TAG, "Started gyro log $csvName")
            return true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start GyroCsvLogger", t)
            stop()
            return false
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running.get() || event.sensor.type != Sensor.TYPE_GYROSCOPE) return
        val bw = writer ?: return
        if (firstTimestampNs < 0L) firstTimestampNs = event.timestamp
        val tUs = (event.timestamp - firstTimestampNs) / 1000L
        val line = String.format(
            Locale.US,
            "%d,%.6f,%.6f,%.6f\n",
            tUs,
            event.values[0],
            event.values[1],
            event.values[2]
        )
        runCatching {
            bw.write(line)
            sampleCount++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    fun stop() {
        if (!running.compareAndSet(true, false) && writer == null && outStream == null) return
        runCatching { sensorManager.unregisterListener(this) }
        thread?.quitSafely()
        runCatching { thread?.join(300) }
        thread = null
        handler = null

        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        runCatching { outStream?.close() }
        writer = null
        outStream = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outputUri?.let { uri ->
                val done = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                runCatching { context.contentResolver.update(uri, done, null, null) }
            }
        } else {
            legacyFile?.let { file ->
                if (file.exists()) {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(file.absolutePath),
                        arrayOf("text/csv"),
                        null
                    )
                }
            }
        }
        Log.i(TAG, "Stopped gyro log ($sampleCount samples)")
        outputUri = null
        legacyFile = null
    }

    companion object {
        private const val TAG = "GyroCsvLogger"
    }
}

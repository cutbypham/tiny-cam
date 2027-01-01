package com.cutbypham.tinycam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import java.io.File
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Tiny custom H.265 (HEVC) + UNPROCESSED mic AAC MediaCodec/MediaMuxer recorder.
 * Writes explicit BT.709 (1-1-1) color metadata so exports match DaVinci Resolve and YouTube.
 */
class HevcSdrRecorder(
    private val context: Context,
    private val outputSizeCandidates: List<Size>,
    private val fps: Int = 30,
    private val fallbackBitrate: Int = 35_000_000,
    private val orientationHint: Int = 90
) {
    private val running = AtomicBoolean(false)
    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null
    private var pfd: ParcelFileDescriptor? = null
    private var outputUri: android.net.Uri? = null
    private var legacyOutputFile: File? = null

    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var firstAudioPtsUs = -1L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L
    @Volatile
    private var muxerStarted = false
    private val muxerLock = Any()

    // TinyMemo-matched fixed makeup gain + soft limiter + per-device auto-calibration
    private var fixedGain = DEFAULT_GAIN
    private var speechChunksSeen = 0
    private var speechRmsSum = 0.0

    private var videoThread: Thread? = null
    private var audioThread: Thread? = null

    var inputSurface: Surface? = null
        private set
    var outputWidth: Int = 0
        private set
    var outputHeight: Int = 0
        private set
    var outputDisplayName: String = ""
        private set

    fun start(onError: (Throwable) -> Unit): Surface {
        val nowMs = System.currentTimeMillis()
        val name = "TC_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(nowMs)}.mp4"
        outputDisplayName = name
        firstAudioPtsUs = -1L
        lastVideoPtsUs = -1L
        lastAudioPtsUs = -1L
        videoTrackIndex = -1
        audioTrackIndex = -1

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/TinyCam")
                    put(MediaStore.Video.Media.DATE_TAKEN, nowMs)
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Failed to create MediaStore video entry")
                outputUri = uri
                pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                    ?: error("Failed to open video file descriptor")
                muxer = MediaMuxer(pfd!!.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                    setOrientationHint(((orientationHint % 360) + 360) % 360)
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                    "TinyCam"
                ).apply { mkdirs() }
                val outFile = File(dir, name)
                legacyOutputFile = outFile
                muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).apply {
                    setOrientationHint(((orientationHint % 360) + 360) % 360)
                }
            }

            val codecMime = MediaFormat.MIMETYPE_VIDEO_HEVC
            val codecLabel = "HEVC"
            val sizes = outputSizeCandidates.distinctBy { "${it.width}x${it.height}" }
                .ifEmpty { listOf(Size(1440, 1920)) }
            logEncoderSizeAudit(sizes, fps)

            var configuredCodec: MediaCodec? = null
            var configuredSurface: Surface? = null
            var lastVideoConfigureError: Throwable? = null
            for (size in sizes) {
                val candidateCodec = MediaCodec.createEncoderByType(codecMime)
                var candidateSurface: Surface? = null
                val videoCapabilities = runCatching {
                    candidateCodec.codecInfo.getCapabilitiesForType(codecMime).videoCapabilities
                }.getOrNull()
                val maximumBitrate = videoCapabilities?.bitrateRange?.upper ?: fallbackBitrate
                val sizeRateSupported = runCatching {
                    videoCapabilities?.areSizeAndRateSupported(size.width, size.height, fps.toDouble())
                }.getOrNull()
                Log.i(
                    TAG,
                    "$codecLabel encoder=${candidateCodec.codecInfo.name} maxBitrate=$maximumBitrate candidate=${size.width}x${size.height} fps=$fps sizeRateSupported=$sizeRateSupported"
                )
                try {
                    val vFormat = MediaFormat.createVideoFormat(codecMime, size.width, size.height).apply {
                        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                        setInteger(MediaFormat.KEY_BIT_RATE, maximumBitrate)
                        setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    }
                    candidateCodec.configure(vFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                    candidateSurface = candidateCodec.createInputSurface()
                    candidateCodec.start()
                    configuredCodec = candidateCodec
                    configuredSurface = candidateSurface
                    outputWidth = size.width
                    outputHeight = size.height
                    Log.i(TAG, "$codecLabel selected output=${size.width}x${size.height} fps=$fps bitrate=$maximumBitrate")
                    break
                } catch (t: Throwable) {
                    Log.w(TAG, "$codecLabel candidate rejected size=${size.width}x${size.height} fps=$fps", t)
                    lastVideoConfigureError = t
                    runCatching { candidateSurface?.release() }
                    runCatching { candidateCodec.stop() }
                    runCatching { candidateCodec.release() }
                }
            }
            val vCodec = configuredCodec ?: throw (lastVideoConfigureError ?: IllegalStateException("No $codecLabel output size configured"))
            val surface = configuredSurface ?: error("HEVC encoder did not return an input surface")
            videoCodec = vCodec
            inputSurface = surface

            // Audio encoder: AAC 48kHz mono 192kbps from UNPROCESSED mic (fallback: CAMCORDER)
            val aFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            aCodec.start()
            audioCodec = aCodec

            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            fixedGain = clampGain(prefs.getFloat(PREF_CALIBRATED_GAIN, DEFAULT_GAIN))
            speechChunksSeen = 0
            speechRmsSum = 0.0

            audioRecord = createAudioRecord()
            audioRecord?.startRecording()

            running.set(true)
            videoThread = Thread({ drainVideo(vCodec, onError) }, "TinyCam-HEVC").apply { start() }
            audioThread = Thread({ pumpAudio(aCodec, onError) }, "TinyCam-Audio").apply { start() }

            return surface
        } catch (t: Throwable) {
            cleanupPartialStart()
            throw t
        }
    }

    private fun logEncoderSizeAudit(sizes: List<Size>, fps: Int) {
        val mimeTypes = listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC)
        for (mime in mimeTypes) {
            val label = if (mime == MediaFormat.MIMETYPE_VIDEO_AVC) "H264" else "HEVC"
            val codec = runCatching { MediaCodec.createEncoderByType(mime) }.getOrNull()
            if (codec == null) {
                Log.w(TAG, "$label encoder unavailable")
                continue
            }
            try {
                val caps = runCatching { codec.codecInfo.getCapabilitiesForType(mime).videoCapabilities }.getOrNull()
                val maximumBitrate = caps?.bitrateRange?.upper ?: -1
                val checks = sizes.joinToString { size ->
                    val portraitSupported = runCatching {
                        caps?.areSizeAndRateSupported(size.width, size.height, fps.toDouble())
                    }.getOrNull()
                    val landscapeSupported = runCatching {
                        caps?.areSizeAndRateSupported(size.height, size.width, fps.toDouble())
                    }.getOrNull()
                    "${size.width}x${size.height}:$portraitSupported,${size.height}x${size.width}:$landscapeSupported"
                }
                Log.i(TAG, "$label encoder audit codec=${codec.codecInfo.name} maxBitrate=$maximumBitrate fps=$fps sizes=[$checks]")
            } finally {
                runCatching { codec.release() }
            }
        }
    }

    private fun cleanupPartialStart() {
        running.set(false)
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        runCatching { videoCodec?.stop() }
        runCatching { videoCodec?.release() }
        runCatching { inputSurface?.release() }
        synchronized(muxerLock) {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            muxerStarted = false
        }
        runCatching { pfd?.close() }
        outputUri?.let { uri -> runCatching { context.contentResolver.delete(uri, null, null) } }
        legacyOutputFile?.let { file -> runCatching { file.delete() } }
        outputUri = null
        legacyOutputFile = null
        audioRecord = null
        audioCodec = null
        videoCodec = null
        inputSurface = null
        muxer = null
        pfd = null
    }

    fun stop(): String {
        if (!running.compareAndSet(true, false)) return outputDisplayName
        runCatching { videoCodec?.signalEndOfInputStream() }
        runCatching { audioRecord?.stop() }
        runCatching { videoThread?.join(2500) }
        runCatching { audioThread?.join(2500) }

        runCatching { audioRecord?.release() }
        runCatching { videoCodec?.stop(); videoCodec?.release() }
        runCatching { audioCodec?.stop(); audioCodec?.release() }
        runCatching { inputSurface?.release() }

        synchronized(muxerLock) {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            muxerStarted = false
        }
        runCatching { pfd?.close() }
        val wroteVideo = lastVideoPtsUs >= 0L
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            outputUri?.let { uri ->
                if (wroteVideo) {
                    val done = ContentValues().apply {
                        put(MediaStore.Video.Media.IS_PENDING, 0)
                    }
                    runCatching { context.contentResolver.update(uri, done, null, null) }
                } else {
                    runCatching { context.contentResolver.delete(uri, null, null) }
                }
            }
        } else {
            legacyOutputFile?.let { file ->
                if (wroteVideo && file.exists()) {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(file.absolutePath),
                        arrayOf("video/mp4"),
                        null
                    )
                } else if (!wroteVideo && file.exists()) {
                    runCatching { file.delete() }
                }
            }
        }
        outputUri = null
        legacyOutputFile = null
        saveCalibratedGain()

        videoCodec = null
        audioCodec = null
        audioRecord = null
        inputSurface = null
        muxer = null
        pfd = null
        return outputDisplayName
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)
        val bufSize = minBuf * 2

        val sources = intArrayOf(
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.CAMCORDER
        )
        for (src in sources) {
            try {
                val rec = AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize
                )
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioRecord initialized with source=$src")
                    return rec
                }
                rec.release()
            } catch (t: Throwable) {
                Log.w(TAG, "AudioRecord source=$src failed", t)
            }
        }
        return null
    }

    private fun tryStartMuxerLocked() {
        if (muxerStarted) return
        val needAudio = audioRecord != null
        if (videoTrackIndex >= 0 && (!needAudio || audioTrackIndex >= 0)) {
            muxer?.start()
            muxerStarted = true
            Log.i(TAG, "Muxer started (video=$videoTrackIndex, audio=$audioTrackIndex)")
        }
    }

    private fun drainVideo(codec: MediaCodec, onError: (Throwable) -> Unit) {
        val info = MediaCodec.BufferInfo()
        var firstPtsUs = -1L
        var emptyDrainsAfterStop = 0
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    emptyDrainsAfterStop = 0
                    synchronized(muxerLock) {
                        if (videoTrackIndex < 0) {
                            val outFmt = backfillColrFormat(codec.outputFormat)
                            Log.i(TAG, "Video encoder output format=$outFmt")
                            videoTrackIndex = muxer?.addTrack(outFmt) ?: -1
                            tryStartMuxerLocked()
                        }
                    }
                } else if (idx >= 0) {
                    emptyDrainsAfterStop = 0
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        synchronized(muxerLock) {
                            if (muxerStarted) {
                                if (firstPtsUs < 0) firstPtsUs = info.presentationTimeUs
                                var pts = (info.presentationTimeUs - firstPtsUs).coerceAtLeast(0L)
                                if (pts <= lastVideoPtsUs) pts = lastVideoPtsUs + 1L
                                lastVideoPtsUs = pts
                                info.presentationTimeUs = pts
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                muxer?.writeSampleData(videoTrackIndex, buf, info)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                } else if (!running.get()) {
                    emptyDrainsAfterStop++
                    if (emptyDrainsAfterStop >= 25) break
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Video drain error", t)
            onError(t)
        }
    }

    private fun pumpAudio(codec: MediaCodec, onError: (Throwable) -> Unit) {
        val rec = audioRecord ?: return
        val pcm = ShortArray(1024)
        val info = MediaCodec.BufferInfo()
        var totalSamples = 0L
        try {
            while (running.get()) {
                val read = rec.read(pcm, 0, pcm.size)
                if (read > 0) {
                    // Measure speech RMS for NEXT recording calibration (never jumps mid-clip)
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val s = pcm[i] / 32768f
                        sumSq += s * s
                    }
                    val rawRms = kotlin.math.sqrt(sumSq / read).toFloat()
                    if (rawRms > SPEECH_RMS_GATE) {
                        speechRmsSum += rawRms
                        speechChunksSeen++
                    }

                    // Fixed makeup gain + smooth soft limiter (exact TinyMemo formula)
                    for (i in 0 until read) {
                        val s = (pcm[i] / 32768f) * fixedGain
                        val limited = softLimit(s)
                        var out = Math.round(limited * 32767f)
                        if (out > 32767) out = 32767
                        if (out < -32768) out = -32768
                        pcm[i] = out.toShort()
                    }

                    var offset = 0
                    while (offset < read && running.get()) {
                        val inIdx = codec.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                inBuf.order(ByteOrder.LITTLE_ENDIAN)
                                inBuf.clear()
                                val shortsToCopy = minOf(inBuf.remaining() / 2, read - offset)
                                inBuf.asShortBuffer().put(pcm, offset, shortsToCopy)
                                val ptsUs = (totalSamples * 1_000_000L) / SAMPLE_RATE
                                totalSamples += shortsToCopy
                                offset += shortsToCopy
                                codec.queueInputBuffer(inIdx, 0, shortsToCopy * 2, ptsUs, 0)
                            } else {
                                break
                            }
                        }
                        drainAudioOutput(codec, info)
                    }
                } else {
                    drainAudioOutput(codec, info)
                }
            }
            val inIdx = codec.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val ptsUs = (totalSamples * 1_000_000L) / SAMPLE_RATE
                codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx >= 0) {
                    writeAudioSample(codec, outIdx, info)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    break
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Audio pump error", t)
            onError(t)
        }
    }

    private fun saveCalibratedGain() {
        if (speechChunksSeen < 25) return
        val avgRms = (speechRmsSum / speechChunksSeen).toFloat()
        val measured = clampGain(TARGET_RMS / maxOf(avgRms, 0.0005f))
        val blended = clampGain(fixedGain * 0.4f + measured * 0.6f)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(PREF_CALIBRATED_GAIN, blended)
            .apply()
    }

    private fun backfillColrFormat(fmt: MediaFormat): MediaFormat {
        // c2.mtk.hevc.encoder can return 0/missing color keys, causing MPEG4Writer to omit colr (nclx).
        if (!fmt.containsKey(MediaFormat.KEY_COLOR_STANDARD) ||
            fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD) == 0
        ) {
            fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        }
        if (!fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER) ||
            fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER) == 0
        ) {
            fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        if (!fmt.containsKey(MediaFormat.KEY_COLOR_RANGE) ||
            fmt.getInteger(MediaFormat.KEY_COLOR_RANGE) == 0
        ) {
            fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        }
        Log.i(
            TAG,
            "Muxer colr keys: std=${fmt.getInteger(MediaFormat.KEY_COLOR_STANDARD)} " +
                "tr=${fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)} " +
                "rng=${fmt.getInteger(MediaFormat.KEY_COLOR_RANGE)}"
        )
        return fmt
    }

    private fun clampGain(g: Float): Float = g.coerceIn(MIN_GAIN, MAX_GAIN)

    private fun softLimit(x: Float): Float {
        val threshold = 0.80f
        val abs = kotlin.math.abs(x)
        if (abs <= threshold) return x
        val excess = abs - threshold
        val headroom = 1.0f - threshold
        val compressed = threshold + headroom * (excess / (excess + headroom))
        return if (x >= 0f) compressed else -compressed
    }

    private fun drainAudioOutput(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, 0)
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (audioTrackIndex < 0) {
                        audioTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                        tryStartMuxerLocked()
                    }
                }
            } else if (outIdx >= 0) {
                writeAudioSample(codec, outIdx, info)
            } else {
                break
            }
        }
    }

    private fun writeAudioSample(codec: MediaCodec, outIdx: Int, info: MediaCodec.BufferInfo) {
        val buf = codec.getOutputBuffer(outIdx)
        if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
            synchronized(muxerLock) {
                if (muxerStarted) {
                    if (firstAudioPtsUs < 0) firstAudioPtsUs = info.presentationTimeUs
                    var pts = (info.presentationTimeUs - firstAudioPtsUs).coerceAtLeast(0L)
                    if (pts <= lastAudioPtsUs) pts = lastAudioPtsUs + 1L
                    lastAudioPtsUs = pts
                    info.presentationTimeUs = pts
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    muxer?.writeSampleData(audioTrackIndex, buf, info)
                }
            }
        }
        codec.releaseOutputBuffer(outIdx, false)
    }

    companion object {
        private const val TAG = "HevcSdrRecorder"
        private const val SAMPLE_RATE = 48_000
        private const val PREFS_NAME = "tinycam_prefs"
        private const val PREF_CALIBRATED_GAIN = "calibrated_gain"
        private const val MIN_GAIN = 1.0f
        private const val MAX_GAIN = 40.0f
        private const val DEFAULT_GAIN = 24.0f
        private const val TARGET_RMS = 0.16f
        private const val SPEECH_RMS_GATE = 0.0008f
    }
}

package com.cutbypham.tinycam

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var wbToggle: TextView
    private lateinit var modeToggle: TextView
    private lateinit var flipButton: TextView
    private lateinit var shutterButton: View
    private lateinit var statusText: TextView

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var isVideoMode = false
    private var lockDaylightWb = false
    private var boundCamera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRecording: Recording? = null
    private var loadedLut: CubeLut? = null
    private var lutProcessor: LutSurfaceProcessor? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.CAMERA] == true) {
            startCamera()
        } else {
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewView = findViewById(R.id.previewView)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
        wbToggle = findViewById(R.id.wbToggle)
        modeToggle = findViewById(R.id.modeToggle)

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        lockDaylightWb = prefs.getBoolean(KEY_LOCK_DAYLIGHT_WB, false)
        wbToggle.setText(if (lockDaylightWb) R.string.wb_daylight else R.string.wb_auto)
        flipButton = findViewById(R.id.flipButton)
        shutterButton = findViewById(R.id.shutterButton)
        statusText = findViewById(R.id.statusText)

        loadedLut = runCatching {
            CubeLut.fromAsset(this, "luts/cbp_natural_android_srgb_33.cube")
        }.onFailure {
            Log.e(TAG, "Failed to load LUT asset", it)
        }.getOrNull()
        lutProcessor = LutSurfaceProcessor(loadedLut).also {
            it.lutEnabled = loadedLut != null
        }

        wbToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            lockDaylightWb = !lockDaylightWb
            prefs.edit().putBoolean(KEY_LOCK_DAYLIGHT_WB, lockDaylightWb).apply()
            wbToggle.setText(if (lockDaylightWb) R.string.wb_daylight else R.string.wb_auto)
            applyWbSetting()
        }

        modeToggle.setOnClickListener {
            if (activeRecording != null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isVideoMode = !isVideoMode
            modeToggle.setText(if (isVideoMode) R.string.mode_video else R.string.mode_photo)
            updateShutterStyle()
        }

        flipButton.setOnClickListener {
            if (activeRecording != null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            lensFacing = if (lensFacing == CameraSelector.LENS_FACING_BACK) {
                CameraSelector.LENS_FACING_FRONT
            } else {
                CameraSelector.LENS_FACING_BACK
            }
            startCamera()
        }

        shutterButton.setOnClickListener {
            val feedback = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                HapticFeedbackConstants.CONFIRM
            } else {
                HapticFeedbackConstants.VIRTUAL_KEY
            }
            it.performHapticFeedback(feedback)
            if (isVideoMode) toggleVideo() else takePhoto()
        }

        requestPermissionsAndStart()
    }

    private fun requestPermissionsAndStart() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startCamera() else permissionLauncher.launch(missing.toTypedArray())
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyGentleDefaults(ext: Camera2Interop.Extender<*>) {
        // Reduce OEM over-sharpening and heavy noise smoothing where supported.
        ext.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        ext.setCaptureRequestOption(
            CaptureRequest.NOISE_REDUCTION_MODE,
            CaptureRequest.NOISE_REDUCTION_MODE_FAST
        )
        ext.setCaptureRequestOption(
            CaptureRequest.CONTROL_AWB_MODE,
            if (lockDaylightWb) CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
            else CaptureRequest.CONTROL_AWB_MODE_AUTO
        )
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyWbSetting() {
        val cam = boundCamera ?: return
        val mode = if (lockDaylightWb) {
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
        } else {
            CaptureRequest.CONTROL_AWB_MODE_AUTO
        }
        val opts = CaptureRequestOptions.Builder()
            .setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, mode)
            .build()
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(opts)
    }

    private fun startCamera() {
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            val provider = providerFuture.get()
            val openGateSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .build()

            val previewBuilder = Preview.Builder()
                .setResolutionSelector(openGateSelector)
            applyGentleDefaults(Camera2Interop.Extender(previewBuilder))
            val preview = previewBuilder.build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val imageBuilder = ImageCapture.Builder()
                .setResolutionSelector(openGateSelector)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            applyGentleDefaults(Camera2Interop.Extender(imageBuilder))
            imageCapture = imageBuilder.build()

            val qualitySelector = QualitySelector.fromOrderedList(
                listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD),
                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
            )
            val recorder = Recorder.Builder()
                .setAspectRatio(AspectRatio.RATIO_4_3)
                .setQualitySelector(qualitySelector)
                .build()
            videoCapture = VideoCapture.withOutput(recorder)

            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            val useCaseGroupBuilder = UseCaseGroup.Builder()
                .addUseCase(preview)
                .addUseCase(imageCapture!!)
                .addUseCase(videoCapture!!)
            lutProcessor?.let { useCaseGroupBuilder.addEffect(it.createCameraEffect()) }

            provider.unbindAll()
            val camera = provider.bindToLifecycle(
                this,
                selector,
                useCaseGroupBuilder.build()
            )
            boundCamera = camera

            // Apply subtle -0.3 EV highlight protection when supported.
            val evState = camera.cameraInfo.exposureState
            if (evState.isExposureCompensationSupported) {
                val step = evState.exposureCompensationStep.toFloat()
                if (step > 0f) {
                    val target = (-0.3f / step).toInt()
                        .coerceIn(evState.exposureCompensationRange.lower, evState.exposureCompensationRange.upper)
                    camera.cameraControl.setExposureCompensationIndex(target)
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        val name = "TC_${SimpleDateFormat(NAME_FMT, Locale.US).format(System.currentTimeMillis())}.jpg"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TinyCam")
            }
        }
        val output = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values
        ).build()

        capture.takePicture(
            output,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    Toast.makeText(this@MainActivity, "Saved $name", Toast.LENGTH_SHORT).show()
                }

                override fun onError(exception: ImageCaptureException) {
                    Toast.makeText(this@MainActivity, "Capture failed", Toast.LENGTH_SHORT).show()
                    Log.e(TAG, "Photo capture error", exception)
                }
            }
        )
    }

    private fun toggleVideo() {
        val vc = videoCapture ?: return
        val existing = activeRecording
        if (existing != null) {
            existing.stop()
            activeRecording = null
            return
        }

        val name = "TC_${SimpleDateFormat(NAME_FMT, Locale.US).format(System.currentTimeMillis())}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/TinyCam")
            }
        }
        val output = MediaStoreOutputOptions.Builder(
            contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()

        var pending = vc.output.prepareRecording(this, output)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            pending = pending.withAudioEnabled()
        }

        activeRecording = pending.start(ContextCompat.getMainExecutor(this)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> {
                    statusText.text = "REC"
                    statusText.visibility = View.VISIBLE
                    updateShutterStyle(recording = true)
                }
                is VideoRecordEvent.Finalize -> {
                    statusText.visibility = View.GONE
                    activeRecording = null
                    updateShutterStyle(recording = false)
                    if (!event.hasError()) {
                        Toast.makeText(this, "Saved $name", Toast.LENGTH_SHORT).show()
                    } else {
                        Log.e(TAG, "Video error: ${event.cause}")
                    }
                }
            }
        }
    }

    private fun updateShutterStyle(recording: Boolean = activeRecording != null) {
        val resId = when {
            recording -> R.drawable.shutter_video_recording
            isVideoMode -> R.drawable.shutter_video_idle
            else -> R.drawable.shutter_photo
        }
        shutterButton.setBackgroundResource(resId)
    }

    override fun onDestroy() {
        lutProcessor?.release()
        lutProcessor = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TinyCam"
        private const val NAME_FMT = "yyyyMMdd_HHmmss"
        private const val PREFS_NAME = "tinycam_prefs"
        private const val KEY_LOCK_DAYLIGHT_WB = "lock_daylight_wb"
    }
}

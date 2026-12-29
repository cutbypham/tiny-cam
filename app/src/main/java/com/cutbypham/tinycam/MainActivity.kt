package com.cutbypham.tinycam

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Outline
import android.hardware.camera2.CaptureRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.OrientationEventListener
import android.view.Surface
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.ImageView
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
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var wbToggle: TextView
    private lateinit var galleryButton: ImageView
    private lateinit var modeToggle: TextView
    private lateinit var flipButton: TextView
    private lateinit var shutterButton: View
    private lateinit var statusText: TextView

    private var lensFacing = CameraSelector.LENS_FACING_BACK
    private var isVideoMode = false
    private var lockDaylightWb = false
    private var boundCamera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var activeRecorder: HevcUnprocessedRecorder? = null
    private var rawPipeline: RawToJpegPipeline? = null
    private var loadedLut: CubeLut? = null
    private var lutProcessor: LutSurfaceProcessor? = null
    private var lastCapturedUri: Uri? = null
    private var lastCapturedMime: String = "image/jpeg"
    private var deviceOrientationDeg = 0
    private var orientationListener: OrientationEventListener? = null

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
        galleryButton = findViewById(R.id.galleryButton)
        modeToggle = findViewById(R.id.modeToggle)

        galleryButton.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setOval(0, 0, view.width, view.height)
            }
        }
        galleryButton.clipToOutline = true
        galleryButton.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            openInTinyPhotos()
        }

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
        rawPipeline = RawToJpegPipeline(
            context = this,
            onQueueChanged = { pending ->
                runOnUiThread {
                    if (activeRecorder == null) {
                        statusText.text = if (pending > 0) "DEV $pending" else ""
                        statusText.visibility = if (pending > 0) View.VISIBLE else View.GONE
                    }
                }
            },
            onSaved = { name ->
                runOnUiThread {
                    Toast.makeText(this, "Saved $name", Toast.LENGTH_SHORT).show()
                }
            }
        ).also { it.resumePending() }

        wbToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            lockDaylightWb = !lockDaylightWb
            prefs.edit().putBoolean(KEY_LOCK_DAYLIGHT_WB, lockDaylightWb).apply()
            wbToggle.setText(if (lockDaylightWb) R.string.wb_daylight else R.string.wb_auto)
            applyWbSetting()
        }

        modeToggle.setOnClickListener {
            if (activeRecorder != null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isVideoMode = !isVideoMode
            modeToggle.setText(if (isVideoMode) R.string.mode_video else R.string.mode_photo)
            updateShutterStyle()
        }

        flipButton.setOnClickListener {
            if (activeRecorder != null) return@setOnClickListener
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

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = when {
                    orientation in 45..134 -> 90   // landscape right (top pointing right)
                    orientation in 135..224 -> 180 // upside down
                    orientation in 225..314 -> 270 // landscape left (top pointing left)
                    else -> 0                      // portrait
                }
                if (snapped != deviceOrientationDeg) {
                    deviceOrientationDeg = snapped
                    val targetRot = when (snapped) {
                        90 -> Surface.ROTATION_270
                        180 -> Surface.ROTATION_180
                        270 -> Surface.ROTATION_90
                        else -> Surface.ROTATION_0
                    }
                    imageCapture?.targetRotation = targetRot
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
    }

    override fun onPause() {
        orientationListener?.disable()
        super.onPause()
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
            val openGatePreviewSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(2560, 1920),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()
            val openGatePhotoSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()

            val previewBuilder = Preview.Builder()
                .setResolutionSelector(openGatePreviewSelector)
            applyGentleDefaults(Camera2Interop.Extender(previewBuilder))
            val preview = previewBuilder.build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val imageBuilder = ImageCapture.Builder()
                .setResolutionSelector(openGatePhotoSelector)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            applyGentleDefaults(Camera2Interop.Extender(imageBuilder))
            imageCapture = imageBuilder.build()

            val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
            val useCaseGroupBuilder = UseCaseGroup.Builder()
                .addUseCase(preview)
                .addUseCase(imageCapture!!)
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
                    outputFileResults.savedUri?.let { uri ->
                        lastCapturedUri = uri
                        lastCapturedMime = "image/jpeg"
                        galleryButton.setImageURI(uri)
                    }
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
        val processor = lutProcessor ?: return
        val existing = activeRecorder
        if (existing != null) {
            processor.detachRecordingSurface()
            val savedName = existing.stop()
            activeRecorder = null
            statusText.visibility = View.GONE
            updateShutterStyle(recording = false)
            Toast.makeText(this, "Saved $savedName", Toast.LENGTH_SHORT).show()
            return
        }

        // rawTexMatrix already delivers the image upright in portrait (3:4), so swap
        // sensor landscape dims (1600x1200) -> portrait (1200x1600) with rotation=0
        val rawW = (processor.lastInputWidth / 2) * 2
        val rawH = (processor.lastInputHeight / 2) * 2
        val sensorRot = boundCamera?.cameraInfo?.sensorRotationDegrees ?: 90
        val isPortraitSensor = (sensorRot == 90 || sensorRot == 270)
        val w = if (isPortraitSensor) minOf(rawW, rawH) else maxOf(rawW, rawH)
        val h = if (isPortraitSensor) maxOf(rawW, rawH) else minOf(rawW, rawH)
        val videoOrientationHint = when (deviceOrientationDeg) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }
        val recorder = HevcUnprocessedRecorder(
            this,
            w,
            h,
            fps = 30,
            bitrate = 45_000_000,
            orientationHint = videoOrientationHint
        )
        try {
            val encSurface = recorder.start { err ->
                runOnUiThread {
                    Log.e(TAG, "HEVC recorder error", err)
                    Toast.makeText(this, "Recording error", Toast.LENGTH_SHORT).show()
                }
            }
            processor.attachRecordingSurface(encSurface, w, h)
            activeRecorder = recorder
            statusText.text = "REC · HEVC"
            statusText.visibility = View.VISIBLE
            updateShutterStyle(recording = true)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start HEVC recorder", t)
            recorder.stop()
            Toast.makeText(this, "Failed to start video", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openInTinyPhotos() {
        val uri = lastCapturedUri
        if (uri != null) {
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, lastCapturedMime)
                setPackage(TINY_PHOTOS_PKG)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (viewIntent.resolveActivity(packageManager) != null) {
                startActivity(viewIntent)
                return
            }
            val fallback = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, lastCapturedMime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (fallback.resolveActivity(packageManager) != null) {
                startActivity(fallback)
                return
            }
        }
        val launch = packageManager.getLaunchIntentForPackage(TINY_PHOTOS_PKG)
        if (launch != null) {
            startActivity(launch)
        } else {
            Toast.makeText(this, "tiny-photos not installed", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateShutterStyle(recording: Boolean = activeRecorder != null) {
        val resId = when {
            recording -> R.drawable.shutter_video_recording
            isVideoMode -> R.drawable.shutter_video_idle
            else -> R.drawable.shutter_photo
        }
        shutterButton.setBackgroundResource(resId)
    }

    override fun onDestroy() {
        activeRecorder?.let {
            lutProcessor?.detachRecordingSurface()
            it.stop()
        }
        activeRecorder = null
        rawPipeline?.shutdown()
        rawPipeline = null
        lutProcessor?.release()
        lutProcessor = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "TinyCam"
        private const val NAME_FMT = "yyyyMMdd_HHmmss"
        private const val PREFS_NAME = "tinycam_prefs"
        private const val KEY_LOCK_DAYLIGHT_WB = "lock_daylight_wb"
        private const val TINY_PHOTOS_PKG = "com.cutbypham.tinyphotos"
    }
}

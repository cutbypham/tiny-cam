package com.cutbypham.tinycam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var viewfinderFrame: View
    private lateinit var previewSurface: SurfaceView
    private lateinit var gridOverlay: GridAndLevelView
    private lateinit var shutterFlash: View
    private lateinit var recBorder: View
    private lateinit var focusRing: View
    private lateinit var zoomSeek: SeekBar
    private lateinit var zoomBadge: TextView
    private lateinit var flashToggle: ImageView
    private lateinit var focusToggle: TextView
    private lateinit var focusBar: View
    private lateinit var focusSeek: SeekBar
    private lateinit var wbToggle: TextView
    private lateinit var modeToggle: View
    private lateinit var modePhotoIcon: ImageView
    private lateinit var modeVideoIcon: ImageView
    private lateinit var flipButton: ImageView
    private lateinit var shutterRipple: View
    private lateinit var shutterButton: View
    private lateinit var qrPill: TextView
    private lateinit var statusText: TextView

    private lateinit var cameraManager: CameraManager
    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    @Volatile
    private var isOpeningCamera = false
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var cameraCharacteristics: CameraCharacteristics? = null
    private var cameraInputSurface: Surface? = null
    private var photoReader: ImageReader? = null
    private var usingRawCapture = false
    private var activeLensFacing = CameraCharacteristics.LENS_FACING_BACK
    private var streamSize = Size(2560, 1920)
    private var sensorOrientation = 90

    private var isVideoMode = false
    private var isHoldRecording = false
    private var holdTriggered = false
    private var lockDaylightWb = false
    private var flashMode = FLASH_OFF
    private var hasFlash = false
    private var isManualFocus = false
    private var minFocusDistance = 0f
    private var manualFocusDistance = 0f
    private var zoomRatio = 1.0f
    private var maxZoomRatio = 4.0f
    private var lastZoomHalfTick = 2
    private lateinit var scaleDetector: ScaleGestureDetector
    private val hideFocusRingRunnable = Runnable {
        focusRing.animate().cancel()
        focusRing.animate().alpha(0f).setDuration(220).start()
    }
    private val resumeContinuousAfRunnable = Runnable {
        if (!isManualFocus) {
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            previewRequestBuilder?.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            updateRepeatingRequest()
        }
    }
    private var deviceOrientationDeg = 0
    private var lastUiRotationDeg = 0f
    private var orientationListener: OrientationEventListener? = null
    private var activeRecorder: HevcUnprocessedRecorder? = null
    private var rawPipeline: RawToJpegPipeline? = null
    private var qrScanner: QrScannerHelper? = null
    private var activeQrText: String? = null
    private val uiHandler = Handler(android.os.Looper.getMainLooper())
    private val holdRecordRunnable = Runnable {
        if (!isVideoMode && activeRecorder == null) {
            holdTriggered = true
            isHoldRecording = true
            shutterButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            toggleVideo()
            if (activeRecorder == null) {
                isHoldRecording = false
                holdTriggered = false
            }
        }
    }
    private var recordingStartMs = 0L
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (activeRecorder == null) return
            val elapsedSec = ((System.currentTimeMillis() - recordingStartMs) / 1000L).toInt()
            val mm = elapsedSec / 60
            val ss = elapsedSec % 60
            statusText.text = String.format(Locale.US, "● %02d:%02d", mm, ss)
            uiHandler.postDelayed(this, 1000L)
        }
    }
    private var loadedLut: CubeLut? = null
    private var lutProcessor: LutSurfaceProcessor? = null
    private var lastCapturedUri: Uri? = null
    private var lastCapturedMime: String = "image/jpeg"
    private var pendingCaptureCount = 0

    // Match RAW Image timestamps with TotalCaptureResult metadata
    private val pendingRawResults = ConcurrentHashMap<Long, TotalCaptureResult>()
    private val pendingRawImages = ConcurrentHashMap<Long, Image>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        if (granted[Manifest.permission.CAMERA] == true) {
            openCameraIfReady()
        } else {
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        viewfinderFrame = findViewById(R.id.viewfinderFrame)
        previewSurface = findViewById(R.id.previewSurface)
        gridOverlay = findViewById(R.id.gridOverlay)
        shutterFlash = findViewById(R.id.shutterFlash)
        recBorder = findViewById(R.id.recBorder)
        focusRing = findViewById(R.id.focusRing)
        zoomSeek = findViewById(R.id.zoomSeek)
        zoomBadge = findViewById(R.id.zoomBadge)
        flashToggle = findViewById(R.id.flashToggle)
        focusToggle = findViewById(R.id.focusToggle)
        focusBar = findViewById(R.id.focusBar)
        focusSeek = findViewById(R.id.focusSeek)

        focusToggle.setOnClickListener {
            if (minFocusDistance <= 0f) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isManualFocus = !isManualFocus
            updateFocusUi()
            updateRepeatingRequest()
        }

        focusSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || !isManualFocus) return
                // 0 = infinity (0.0 diopters), 100 = closest macro (minFocusDistance diopters)
                manualFocusDistance = minFocusDistance * (progress / 100f)
                updateRepeatingRequest()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })

        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val next = 1.0f + (maxZoomRatio - 1.0f) * (progress / 100f)
                zoomRatio = next
                zoomBadge.text = String.format(Locale.US, "%.1fx", next)
                val halfStep = (next * 2f).toInt()
                if (halfStep != lastZoomHalfTick) {
                    lastZoomHalfTick = halfStep
                    seekBar.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                updateRepeatingRequest()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })

        // Tap the 1.0x badge to snap right back to 1.0x
        zoomBadge.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            zoomRatio = 1.0f
            lastZoomHalfTick = 2
            zoomSeek.progress = 0
            zoomBadge.text = "1.0x"
            updateRepeatingRequest()
        }
        wbToggle = findViewById(R.id.wbToggle)

        flashToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            flashMode = (flashMode + 1) % 3
            updateFlashLabel()
            updateRepeatingRequest()
        }
        modeToggle = findViewById(R.id.modeToggle)
        modePhotoIcon = findViewById(R.id.modePhotoIcon)
        modeVideoIcon = findViewById(R.id.modeVideoIcon)
        flipButton = findViewById(R.id.flipButton)
        shutterRipple = findViewById(R.id.shutterRipple)
        shutterButton = findViewById(R.id.shutterButton)
        qrPill = findViewById(R.id.qrPill)
        statusText = findViewById(R.id.statusText)

        qrPill.setOnClickListener {
            val text = activeQrText ?: return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            if (text.startsWith("http://", ignoreCase = true) || text.startsWith("https://", ignoreCase = true)) {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(text))) }
            } else {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("QR", text))
                qrPill.text = "Copied"
                uiHandler.postDelayed({
                    if (activeQrText == text) qrPill.text = text
                }, 1000L)
            }
        }

        qrScanner = QrScannerHelper(
            surfaceView = previewSurface,
            shouldScan = { !isVideoMode && activeRecorder == null },
            onResult = { text ->
                runOnUiThread {
                    activeQrText = text
                    if (text != null && !isVideoMode && activeRecorder == null) {
                        val isUrl = text.startsWith("http://", ignoreCase = true) ||
                            text.startsWith("https://", ignoreCase = true)
                        qrPill.text = if (isUrl) "↗ $text" else "⧉ $text"
                        if (qrPill.visibility != View.VISIBLE) {
                            qrPill.visibility = View.VISIBLE
                            val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                HapticFeedbackConstants.CONFIRM
                            } else {
                                HapticFeedbackConstants.VIRTUAL_KEY
                            }
                            qrPill.performHapticFeedback(haptic)
                        }
                    } else {
                        qrPill.visibility = View.GONE
                    }
                }
            }
        )

        // Exact 3:4 portrait open-gate viewfinder frame
        viewfinderFrame.post {
            val w = (viewfinderFrame.parent as View).width
            if (w > 0) {
                val lp = viewfinderFrame.layoutParams
                lp.width = w
                lp.height = (w * 4) / 3
                viewfinderFrame.layoutParams = lp
            }
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        lockDaylightWb = prefs.getBoolean(KEY_LOCK_DAYLIGHT_WB, false)
        wbToggle.setText(if (lockDaylightWb) R.string.wb_daylight else R.string.wb_auto)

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
                pendingCaptureCount = pending
            },
            onSaved = { _ ->
                // Silent background save for instant UI feel.
            }
        ).also { it.resumePending() }

        wbToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            lockDaylightWb = !lockDaylightWb
            prefs.edit().putBoolean(KEY_LOCK_DAYLIGHT_WB, lockDaylightWb).apply()
            wbToggle.setText(if (lockDaylightWb) R.string.wb_daylight else R.string.wb_auto)
            updateRepeatingRequest()
        }

        modePhotoIcon.setOnClickListener {
            if (activeRecorder != null || !isVideoMode) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isVideoMode = false
            updateModePill()
            updateShutterStyle()
            updateRepeatingRequest()
        }
        modeVideoIcon.setOnClickListener {
            if (activeRecorder != null || isVideoMode) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isVideoMode = true
            qrPill.visibility = View.GONE
            updateModePill()
            updateShutterStyle()
            updateRepeatingRequest()
        }
        updateModePill()

        flipButton.setOnClickListener {
            if (activeRecorder != null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            activeLensFacing = if (activeLensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            closeCamera()
            openCameraIfReady()
        }

        shutterButton.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    holdTriggered = false
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.82f)
                        .scaleY(0.82f)
                        .alpha(0.85f)
                        .setDuration(45)
                        .start()
                    if (!isVideoMode && activeRecorder == null) {
                        uiHandler.removeCallbacks(holdRecordRunnable)
                        uiHandler.postDelayed(holdRecordRunnable, HOLD_RECORD_DELAY_MS)
                    }
                    false
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(holdRecordRunnable)
                    if (isHoldRecording) {
                        isHoldRecording = false
                        holdTriggered = false
                        stopActiveRecording()
                    }
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(110)
                        .start()
                    false
                }
                android.view.MotionEvent.ACTION_UP -> {
                    uiHandler.removeCallbacks(holdRecordRunnable)
                    v.animate().cancel()
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(140)
                        .setInterpolator(OvershootInterpolator(2.2f))
                        .start()
                    if (isHoldRecording || holdTriggered) {
                        isHoldRecording = false
                        holdTriggered = false
                        stopActiveRecording()
                        true // consume so onClick doesn't snap a photo on release
                    } else {
                        false
                    }
                }
                else -> false
            }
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

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val next = (zoomRatio * detector.scaleFactor).coerceIn(1.0f, maxZoomRatio)
                if (abs(next - zoomRatio) > 0.005f) {
                    zoomRatio = next
                    showZoomBadge(next)
                    val pct = (((next - 1.0f) / (maxZoomRatio - 1.0f).coerceAtLeast(0.01f)) * 100f).toInt().coerceIn(0, 100)
                    zoomSeek.progress = pct
                    updateRepeatingRequest()
                }
                return true
            }
        })

        previewSurface.setOnTouchListener { v, event ->
            val wasScaling = scaleDetector.isInProgress
            scaleDetector.onTouchEvent(event)
            if (!wasScaling && !scaleDetector.isInProgress && event.actionMasked == android.view.MotionEvent.ACTION_UP && event.pointerCount == 1) {
                if (!isManualFocus) {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    showFocusRing(event.x, event.y)
                    triggerTapToFocus(event.x / v.width.coerceAtLeast(1), event.y / v.height.coerceAtLeast(1))
                }
            }
            true
        }

        previewSurface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                val frame = holder.surfaceFrame
                lutProcessor?.setPreviewSurface(holder.surface, frame.width(), frame.height())
                openCameraIfReady()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                lutProcessor?.setPreviewSurface(holder.surface, width, height)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                lutProcessor?.setPreviewSurface(null, 0, 0)
            }
        })

        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val newDeg = when {
                    orientation in 45..134 -> 90
                    orientation in 135..224 -> 180
                    orientation in 225..314 -> 270
                    else -> 0
                }
                if (newDeg != deviceOrientationDeg) {
                    deviceOrientationDeg = newDeg
                    animateUiRotation(newDeg)
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.repeatCount == 0) {
                shutterButton.performClick()
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onResume() {
        super.onResume()
        startCameraThread()
        orientationListener?.enable()
        requestPermissionsAndOpen()
        qrScanner?.start()
    }

    override fun onPause() {
        qrScanner?.stop()
        orientationListener?.disable()
        stopActiveRecording()
        closeCamera()
        stopCameraThread()
        super.onPause()
    }

    override fun onDestroy() {
        qrScanner?.release()
        qrScanner = null
        stopActiveRecording()
        closeCamera()
        rawPipeline?.shutdown()
        rawPipeline = null
        lutProcessor?.release()
        lutProcessor = null
        super.onDestroy()
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("TinyCam-Cam2").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun stopCameraThread() {
        cameraThread?.quitSafely()
        runCatching { cameraThread?.join(500) }
        cameraThread = null
        cameraHandler = null
    }

    private fun requestPermissionsAndOpen() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) openCameraIfReady() else permissionLauncher.launch(missing.toTypedArray())
    }

    @SuppressLint("MissingPermission")
    private fun openCameraIfReady() {
        if (cameraDevice != null || isOpeningCamera) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val handler = cameraHandler ?: return
        isOpeningCamera = true

        val cameraId = findCameraId(activeLensFacing) ?: return
        val chars = cameraManager.getCameraCharacteristics(cameraId)
        cameraCharacteristics = chars
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        isManualFocus = false
        manualFocusDistance = 0f
        maxZoomRatio = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f)
            .coerceIn(1.0f, 6.0f)
        zoomRatio = 1.0f
        lastZoomHalfTick = 2
        runOnUiThread {
            focusToggle.visibility = if (minFocusDistance > 0f) View.VISIBLE else View.GONE
            focusSeek.progress = 0
            updateFocusUi()
            zoomSeek.progress = 0
            zoomBadge.text = "1.0x"
        }
        hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        runOnUiThread {
            flashToggle.visibility = if (hasFlash) View.VISIBLE else View.GONE
            if (!hasFlash) flashMode = FLASH_OFF
            updateFlashLabel()
        }

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return
        val stSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: return
        streamSize = chooseOpenGateVideoSize(stSizes)

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val supportsRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val rawSizes = if (supportsRaw) map.getOutputSizes(ImageFormat.RAW_SENSOR) else null
        usingRawCapture = !rawSizes.isNullOrEmpty()

        photoReader?.close()
        photoReader = if (usingRawCapture) {
            val rawSize = rawSizes!!.maxByOrNull { it.width * it.height }!!
            ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 4).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    onRawImageReady(img)
                }, handler)
            }
        } else {
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(1920, 1440))
            val bestJpeg = chooseBest4x3Size(jpegSizes)
            ImageReader.newInstance(bestJpeg.width, bestJpeg.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    val img = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                    saveJpegImage(img)
                }, handler)
            }
        }

        cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                isOpeningCamera = false
                cameraDevice = device
                createCaptureSession(device)
            }

            override fun onDisconnected(device: CameraDevice) {
                isOpeningCamera = false
                device.close()
                if (cameraDevice === device) cameraDevice = null
            }

            override fun onError(device: CameraDevice, error: Int) {
                isOpeningCamera = false
                Log.e(TAG, "CameraDevice error: $error")
                device.close()
                if (cameraDevice === device) cameraDevice = null
            }
        }, handler)
    }

    private fun createCaptureSession(device: CameraDevice) {
        val processor = lutProcessor ?: return
        val reader = photoReader ?: return
        val handler = cameraHandler ?: return

        val inSurface = processor.createCameraInputSurface(streamSize.width, streamSize.height)
        cameraInputSurface = inSurface

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(inSurface)
            applyCommonParams(this)
        }
        previewRequestBuilder = builder

        @Suppress("DEPRECATION")
        device.createCaptureSession(
            listOf(inSurface, reader.surface),
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) return
                    captureSession = session
                    updateRepeatingRequest()
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.e(TAG, "CaptureSession configure failed for ${streamSize.width}x${streamSize.height}")
                }
            },
            handler
        )
    }

    private fun applyCommonParams(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        if (isManualFocus && minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDistance.coerceIn(0f, minFocusDistance))
        } else {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (isVideoMode) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
        }
        builder.set(
            CaptureRequest.CONTROL_AWB_MODE,
            if (lockDaylightWb) CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
            else CaptureRequest.CONTROL_AWB_MODE_AUTO
        )
        builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
        builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)

        if (hasFlash && flashMode == FLASH_TORCH) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        }

        val chars = cameraCharacteristics ?: return
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (activeArray != null && zoomRatio > 1.01f) {
            val cropW = (activeArray.width() / zoomRatio).toInt().coerceAtLeast(1)
            val cropH = (activeArray.height() / zoomRatio).toInt().coerceAtLeast(1)
            val left = activeArray.left + (activeArray.width() - cropW) / 2
            val top = activeArray.top + (activeArray.height() - cropH) / 2
            builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + cropW, top + cropH))
        } else if (activeArray != null) {
            builder.set(CaptureRequest.SCALER_CROP_REGION, activeArray)
        }
        val step = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        val range = chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
        if (step > 0f && range != null) {
            val target = (-0.3f / step).toInt().coerceIn(range.lower, range.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, target)
        }
    }

    private fun updateRepeatingRequest() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val handler = cameraHandler ?: return
        applyCommonParams(builder)
        runCatching { session.setRepeatingRequest(builder.build(), null, handler) }
    }

    private fun triggerTapToFocus(normX: Float, normY: Float) {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val chars = cameraCharacteristics ?: return
        val handler = cameraHandler ?: return
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        // Map portrait view coords (0..1) to landscape sensor coords
        val sx: Float
        val sy: Float
        if (sensorOrientation == 90) {
            sx = normY
            sy = 1f - normX
        } else if (sensorOrientation == 270) {
            sx = 1f - normY
            sy = normX
        } else {
            sx = normX
            sy = normY
        }

        if (isManualFocus) return
        val crop = builder.get(CaptureRequest.SCALER_CROP_REGION) ?: activeArray
        val cx = crop.left + (sx * crop.width()).toInt()
        val cy = crop.top + (sy * crop.height()).toInt()
        // Slightly wider metering box (12% vs 8%) gives PDAF ~2.2x more texture to lock fast
        val half = (minOf(crop.width(), crop.height()) * 0.12f).toInt()
        val left = (cx - half).coerceIn(crop.left, crop.right - 2)
        val top = (cy - half).coerceIn(crop.top, crop.bottom - 2)
        val right = (left + half * 2).coerceAtMost(crop.right)
        val bottom = (top + half * 2).coerceAtMost(crop.bottom)
        val rect = MeteringRectangle(left, top, right - left, bottom - top, MeteringRectangle.METERING_WEIGHT_MAX)

        uiHandler.removeCallbacks(resumeContinuousAfRunnable)
        runCatching {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            // Cancel any stale sweep cleanly, then fire a crisp single AF sweep
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), null, handler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    s: CameraCaptureSession,
                    r: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val state = result.get(CaptureResult.CONTROL_AF_STATE)
                    if (state == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                        state == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                    ) {
                        uiHandler.postDelayed(resumeContinuousAfRunnable, 3000L)
                    }
                }
            }, handler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), null, handler)
        }
    }

    private fun playShutterFeedback() {
        // Spring rebound (handles volume-key triggers too, not just touch)
        shutterButton.animate().cancel()
        shutterButton.scaleX = 0.80f
        shutterButton.scaleY = 0.80f
        shutterButton.alpha = 0.85f
        shutterButton.animate()
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(150)
            .setInterpolator(OvershootInterpolator(2.4f))
            .start()

        // Expanding ring pulse behind the shutter
        shutterRipple.animate().cancel()
        shutterRipple.scaleX = 1f
        shutterRipple.scaleY = 1f
        shutterRipple.alpha = 0.75f
        shutterRipple.animate()
            .scaleX(1.38f)
            .scaleY(1.38f)
            .alpha(0f)
            .setDuration(190)
            .setInterpolator(DecelerateInterpolator())
            .start()

        // Unmistakable mirrorless shutter blink inside the 3:4 viewfinder
        // (no SurfaceView scale animation, which forces compositor stalls on mid-range GPUs)
        shutterFlash.animate().cancel()
        shutterFlash.alpha = 0f
        shutterFlash.animate()
            .alpha(0.92f)
            .setDuration(28)
            .withEndAction {
                shutterFlash.animate()
                    .alpha(0f)
                    .setDuration(120)
                    .setInterpolator(DecelerateInterpolator())
                    .start()
            }
            .start()
    }

    private fun takePhoto() {
        val device = cameraDevice ?: return
        val session = captureSession ?: return
        val reader = photoReader ?: return
        val handler = cameraHandler ?: return
        playShutterFeedback()

        if (hasFlash && flashMode == FLASH_ON) {
            // Run AE/AWB precapture so the camera meters the real flash before snapping (fixes pink/magenta tint).
            val preBuilder = previewRequestBuilder ?: return
            preBuilder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
            preBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            preBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            session.capture(preBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                private var fired = false
                private fun fireOnce() {
                    if (fired) return
                    fired = true
                    preBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                    executeStillCapture(device, session, reader, handler, withFlash = true)
                    updateRepeatingRequest()
                }
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                    if (aeState == null ||
                        aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                        aeState == CaptureResult.CONTROL_AE_STATE_LOCKED
                    ) {
                        fireOnce()
                    }
                }
                override fun onCaptureSequenceCompleted(s: CameraCaptureSession, id: Int, fn: Long) {
                    fireOnce()
                }
            }, handler)
            return
        }

        executeStillCapture(device, session, reader, handler, withFlash = false)
    }

    private fun executeStillCapture(
        device: CameraDevice,
        session: CameraCaptureSession,
        reader: ImageReader,
        handler: Handler,
        withFlash: Boolean
    ) {
        val captureBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(reader.surface)
            applyCommonParams(this)
            if (withFlash) {
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH)
                set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
            }
            if (!usingRawCapture) {
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, computeJpegRotation())
            }
        }

        if (usingRawCapture) {
            session.capture(captureBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    val img = pendingRawImages.remove(ts)
                    if (img != null) {
                        submitRaw(img, result)
                    } else {
                        pendingRawResults[ts] = result
                    }
                }
            }, handler)
        } else {
            session.capture(captureBuilder.build(), null, handler)
        }
    }

    private fun onRawImageReady(image: Image) {
        val ts = image.timestamp
        val result = pendingRawResults.remove(ts)
        if (result != null) {
            submitRaw(image, result)
        } else {
            pendingRawImages[ts] = image
        }
    }

    private fun submitRaw(image: Image, result: TotalCaptureResult) {
        val chars = cameraCharacteristics ?: run { image.close(); return }
        val rot = computeJpegRotation()
        rawPipeline?.submit(image, chars, result, rot, zoomRatio)
    }

    private fun saveJpegImage(image: Image) {
        val buf = image.planes[0].buffer
        val bytes = ByteArray(buf.remaining())
        buf.get(bytes)
        image.close()

        val name = "TC_${SimpleDateFormat(NAME_FMT, Locale.US).format(System.currentTimeMillis())}.jpg"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TinyCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                "TinyCam"
            ).apply { mkdirs() }
            val outFile = File(dir, name)
            outFile.writeBytes(bytes)
            MediaScannerConnection.scanFile(
                this,
                arrayOf(outFile.absolutePath),
                arrayOf("image/jpeg"),
                null
            )
        }
    }

    private fun toggleVideo() {
        val processor = lutProcessor ?: return
        if (activeRecorder != null) {
            stopActiveRecording()
            return
        }

        // Pick an HEVC dimension guaranteed supported by the device encoder (mt6781 caps height <= 2160)
        val isPortraitSensor = (sensorOrientation == 90 || sensorOrientation == 270)
        val w = if (isPortraitSensor) 1440 else 1920
        val h = if (isPortraitSensor) 1920 else 1440
        val videoHint = when (deviceOrientationDeg) {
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
            bitrate = 60_000_000,
            orientationHint = videoHint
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
            recordingStartMs = System.currentTimeMillis()
            statusText.text = "● 00:00"
            statusText.visibility = View.VISIBLE
            uiHandler.removeCallbacks(timerRunnable)
            uiHandler.postDelayed(timerRunnable, 1000L)
            updateShutterStyle(recording = true)
            recBorder.animate().cancel()
            recBorder.animate().alpha(1f).setDuration(140).setInterpolator(DecelerateInterpolator()).start()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start HEVC recorder", t)
            recorder.stop()
            Toast.makeText(this, "Failed to start video", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopActiveRecording() {
        val existing = activeRecorder ?: return
        uiHandler.removeCallbacks(timerRunnable)
        lutProcessor?.detachRecordingSurface()
        existing.stop()
        activeRecorder = null
        runOnUiThread {
            statusText.visibility = View.GONE
            updateShutterStyle(recording = false)
            recBorder.animate().cancel()
            recBorder.animate().alpha(0f).setDuration(120).setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun closeCamera() {
        isOpeningCamera = false
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { photoReader?.close() }
        photoReader = null
        cameraInputSurface = null
        pendingRawImages.values.forEach { runCatching { it.close() } }
        pendingRawImages.clear()
        pendingRawResults.clear()
    }

    private fun findCameraId(facing: Int): String? {
        return cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing
        }
    }

    private fun chooseOpenGateVideoSize(sizes: Array<Size>): Size {
        val fourByThree = sizes.filter { s ->
            val ratio = s.width.toDouble() / s.height.toDouble()
            abs(ratio - (4.0 / 3.0)) < 0.03
        }
        val exact = fourByThree.firstOrNull { it.width == 2560 && it.height == 1920 }
        if (exact != null) return exact
        return fourByThree.filter { it.width <= 2560 }.maxByOrNull { it.width * it.height }
            ?: fourByThree.maxByOrNull { it.width * it.height }
            ?: Size(1600, 1200)
    }

    private fun chooseBest4x3Size(sizes: Array<Size>): Size {
        return sizes.filter { s ->
            abs(s.width.toDouble() / s.height.toDouble() - (4.0 / 3.0)) < 0.03
        }.maxByOrNull { it.width * it.height } ?: sizes.maxBy { it.width * it.height }
    }

    private fun animateUiRotation(deviceDeg: Int) {
        val desired = when (deviceDeg) {
            90 -> -90f
            180 -> 180f
            270 -> 90f
            else -> 0f
        }
        if (desired == lastUiRotationDeg) return
        lastUiRotationDeg = desired
        val views = listOf(flipButton, modePhotoIcon, modeVideoIcon, wbToggle, focusToggle, flashToggle, statusText)
        for (v in views) {
            val cur = v.rotation
            val delta = ((desired - cur) % 360f + 540f) % 360f - 180f
            v.animate().cancel()
            v.animate()
                .rotation(cur + delta)
                .setDuration(200)
                .setInterpolator(DecelerateInterpolator())
                .start()
        }
    }

    private fun computeJpegRotation(): Int {
        val sign = if (activeLensFacing == CameraCharacteristics.LENS_FACING_FRONT) -1 else 1
        return (sensorOrientation + deviceOrientationDeg * sign + 360) % 360
    }

    private fun updateModePill() {
        val activeColor = 0xFF141414.toInt()
        val inactiveColor = 0xFFFFFFFF.toInt()
        if (isVideoMode) {
            modePhotoIcon.background = null
            modePhotoIcon.setColorFilter(inactiveColor)
            modeVideoIcon.setBackgroundResource(R.drawable.bg_mode_selected)
            modeVideoIcon.setColorFilter(activeColor)
        } else {
            modePhotoIcon.setBackgroundResource(R.drawable.bg_mode_selected)
            modePhotoIcon.setColorFilter(activeColor)
            modeVideoIcon.background = null
            modeVideoIcon.setColorFilter(inactiveColor)
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        val half = (focusRing.width.takeIf { it > 0 } ?: 64) / 2f
        focusRing.translationX = x - half
        focusRing.translationY = y - half
        focusRing.animate().cancel()
        uiHandler.removeCallbacks(hideFocusRingRunnable)
        focusRing.scaleX = 1.28f
        focusRing.scaleY = 1.28f
        focusRing.alpha = 1f
        focusRing.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(130)
            .setInterpolator(DecelerateInterpolator())
            .start()
        uiHandler.postDelayed(hideFocusRingRunnable, 750L)
    }

    private fun showZoomBadge(ratio: Float) {
        zoomBadge.text = String.format(Locale.US, "%.1fx", ratio)
    }

    private fun updateFocusUi() {
        if (isManualFocus) {
            focusToggle.text = "MF"
            focusToggle.setTextColor(0xFF00FF66.toInt())
            focusBar.visibility = View.VISIBLE
        } else {
            focusToggle.text = "AF"
            focusToggle.setTextColor(0xFFFFFFFF.toInt())
            focusBar.visibility = View.GONE
        }
    }

    private fun updateFlashLabel() {
        val resId = when (flashMode) {
            FLASH_ON -> R.drawable.ic_flash_on
            FLASH_TORCH -> R.drawable.ic_flash_torch
            else -> R.drawable.ic_flash_off
        }
        flashToggle.setImageResource(resId)
    }

    private fun updateShutterStyle(recording: Boolean = activeRecorder != null) {
        val resId = when {
            recording -> R.drawable.shutter_video_recording
            isVideoMode -> R.drawable.shutter_video_idle
            else -> R.drawable.shutter_photo
        }
        shutterButton.setBackgroundResource(resId)
    }

    companion object {
        private const val TAG = "TinyCam"
        private const val NAME_FMT = "yyyyMMdd_HHmmss"
        private const val PREFS_NAME = "tinycam_prefs"
        private const val KEY_LOCK_DAYLIGHT_WB = "lock_daylight_wb"
        private const val FLASH_OFF = 0
        private const val FLASH_ON = 1
        private const val FLASH_TORCH = 2
        private const val HOLD_RECORD_DELAY_MS = 280L
    }
}

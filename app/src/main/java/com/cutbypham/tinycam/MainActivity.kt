package com.cutbypham.tinycam

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private enum class RecState { IDLE, STARTING, RECORDING, STOPPING }
    private enum class FlashState { IDLE, WAITING_PRECAPTURE_START, WAITING_PRECAPTURE_DONE, WAITING_STILL_COMPLETE }

    private lateinit var rootContainer: View
    private lateinit var viewfinderFrame: View
    private lateinit var topStartControls: View
    private lateinit var topControls: View
    private lateinit var controlsStack: View
    private lateinit var bottomBar: View
    private lateinit var previewSurface: SurfaceView
    private lateinit var gridOverlay: GridAndLevelView
    private lateinit var shutterFlash: View
    private lateinit var recBorder: View
    private lateinit var focusRing: View
    private lateinit var zoomSeek: SeekBar
    private lateinit var zoomBadge: TextView
    private lateinit var lensToggle: TextView
    private lateinit var flashToggle: ImageView
    private lateinit var focusToggle: TextView
    private lateinit var focusBar: View
    private lateinit var focusBadge: TextView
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
    private val recorderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TinyCam-RecCtrl")
    }
    private val photoSaveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TinyCam-JPEG-IO")
    }

    // Camera2 thread-owned state
    private var cameraDevice: CameraDevice? = null
    private var isOpeningCamera = false
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var cameraCharacteristics: CameraCharacteristics? = null
    private var cameraInputSurface: Surface? = null
    private var photoReader: ImageReader? = null
    private var streamSize = Size(1920, 1440)
    private var sensorOrientation = 90
    private var fixedVideoFpsRange: Range<Int>? = null
    private var videoCameraSizeCandidates: List<Size> = emptyList()
    private var activeVideoCameraSizeCandidates: List<Size> = emptyList()
    private var defaultPhotoFpsRange: Range<Int>? = null
    private var tapFocusActive = false
    private var tapFocusWaitingLock = false
    private var tapFocusRect: MeteringRectangle? = null
    private var flashState = FlashState.IDLE
    private var flashTriggerFrameNumber: Long = -1L
    private var edgeOffSupported = false
    private var noiseReductionOffSupported = false
    private var lastLoggedProcessingVideoMode: Boolean? = null
    @Volatile private var flashCaptureUsesHardware = false
    @Volatile private var screenFlashCapturePending = false
    private var screenFlashView: View? = null
    private var previousScreenBrightness: Float? = null

    // Shared UI/Camera volatile state
    @Volatile private var isActivityResumed = false
    @Volatile private var activeLensFacing = CameraCharacteristics.LENS_FACING_BACK
    @Volatile private var useUltraWide = false
    private var mainBackCameraId: String? = null
    private var ultraWideCameraId: String? = null
    private var ultraWideLogicalId: String? = null
    private var ultraWideLabel = "0.6x"
    private var activePhysicalCameraId: String? = null
    @Volatile private var isVideoMode = false
    @Volatile private var selectedVideoFps = 30
    @Volatile private var lockDaylightWb = false
    @Volatile private var flashMode = FLASH_OFF
    @Volatile private var hasFlash = false
    @Volatile private var isManualFocus = false
    @Volatile private var minFocusDistance = 0f
    @Volatile private var manualFocusDistance = 0f
    @Volatile private var lastAfFocusDistance = 0f
    @Volatile private var zoomRatio = 1.0f
    @Volatile private var maxZoomRatio = 4.0f
    @Volatile private var deviceOrientationDeg = 0

    // UI state
    private var isHoldRecording = false
    private var holdTriggered = false
    private var lastZoomHalfTick = 2
    private var lastUiRotationDeg = 0f
    private lateinit var scaleDetector: ScaleGestureDetector
    private var orientationListener: OrientationEventListener? = null
    private var recState = RecState.IDLE
    private var stopAfterStart = false
    private var activeRecorder: HevcSdrRecorder? = null
    private var qrScanner: QrScannerHelper? = null
    private var activeQrText: String? = null
    private var lutProcessor: LutSurfaceProcessor? = null
    private var recordingStartMs = 0L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideFocusRingRunnable = Runnable {
        focusRing.animate().cancel()
        focusRing.animate().alpha(0f).setDuration(220).start()
    }
    private val repeatingUpdateRunnable = Runnable {
        updateRepeatingRequestOnCameraThread()
    }
    private val resumeContinuousAfRunnable = Runnable {
        tapFocusActive = false
        tapFocusWaitingLock = false
        tapFocusRect = null
        if (!isManualFocus) {
            updateRepeatingRequestOnCameraThread()
        }
    }
    private val flashPrecaptureTimeoutRunnable = Runnable {
        if (flashState == FlashState.WAITING_PRECAPTURE_START || flashState == FlashState.WAITING_PRECAPTURE_DONE) {
            Log.w(TAG, "FlashPrecapture: timeout in state=$flashState, firing still capture")
            fireFlashStillCaptureOnCameraThread()
        }
    }
    private val flashStillWatchdogRunnable = Runnable {
        if (flashState == FlashState.WAITING_STILL_COMPLETE) {
            Log.w(TAG, "FlashStillWatchdog: timed out waiting for still callback, resetting")
            finishFlashCaptureOnCameraThread()
        }
    }
    private val holdRecordRunnable = Runnable {
        if (!isVideoMode && recState == RecState.IDLE) {
            holdTriggered = true
            isHoldRecording = true
            shutterButton.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            startVideoRecording()
            if (recState == RecState.IDLE) {
                isHoldRecording = false
                holdTriggered = false
            }
        }
    }
    private val timerRunnable = object : Runnable {
        override fun run() {
            if (recState != RecState.STARTING && recState != RecState.RECORDING) return
            val elapsedSec = ((System.currentTimeMillis() - recordingStartMs) / 1000L).toInt()
            val mm = elapsedSec / 60
            val ss = elapsedSec % 60
            statusText.text = String.format(Locale.US, "● %02d:%02d", mm, ss)
            uiHandler.postDelayed(this, 1000L)
        }
    }

    // Single repeating CaptureCallback for live AF distance, PDAF lock confirm & flash precapture
    private val repeatingCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            if (lastLoggedProcessingVideoMode != isVideoMode) {
                lastLoggedProcessingVideoMode = isVideoMode
                Log.i(
                    TAG,
                    "Camera2 ISP modes actual mode=${if (isVideoMode) "video" else "photo"} edge=${result.get(CaptureResult.EDGE_MODE)} noiseReduction=${result.get(CaptureResult.NOISE_REDUCTION_MODE)}"
                )
            }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { d ->
                if (d >= 0f) lastAfFocusDistance = d
            }

            if (tapFocusWaitingLock) {
                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                ) {
                    tapFocusWaitingLock = false
                    val locked = (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED)
                    runOnUiThread { onFocusLockResult(locked) }
                    cameraHandler?.let { h ->
                        h.removeCallbacks(resumeContinuousAfRunnable)
                        h.postDelayed(resumeContinuousAfRunnable, 3000L)
                    }
                }
            }

            if (flashState == FlashState.WAITING_PRECAPTURE_START || flashState == FlashState.WAITING_PRECAPTURE_DONE) {
                if (flashTriggerFrameNumber < 0L || result.frameNumber >= flashTriggerFrameNumber) {
                    val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
                    if (flashState == FlashState.WAITING_PRECAPTURE_START) {
                        if (aeState == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                            flashState = FlashState.WAITING_PRECAPTURE_DONE
                            Log.i(TAG, "FlashPrecapture: entered PRECAPTURE frame=${result.frameNumber}")
                        } else if (flashTriggerFrameNumber >= 0L &&
                            result.frameNumber >= flashTriggerFrameNumber + 8 &&
                            (aeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                aeState == CaptureResult.CONTROL_AE_STATE_LOCKED)
                        ) {
                            Log.i(TAG, "FlashPrecapture: converged without PRECAPTURE state frame=${result.frameNumber} ae=$aeState")
                            cameraHandler?.removeCallbacks(flashPrecaptureTimeoutRunnable)
                            fireFlashStillCaptureOnCameraThread()
                        }
                    } else if (flashState == FlashState.WAITING_PRECAPTURE_DONE) {
                        if (aeState == null || aeState != CaptureResult.CONTROL_AE_STATE_PRECAPTURE) {
                            Log.i(TAG, "FlashPrecapture: done frame=${result.frameNumber} ae=$aeState")
                            cameraHandler?.removeCallbacks(flashPrecaptureTimeoutRunnable)
                            fireFlashStillCaptureOnCameraThread()
                        }
                    }
                }
            }
        }
    }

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
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        rootContainer = findViewById(R.id.rootContainer)
        viewfinderFrame = findViewById(R.id.viewfinderFrame)
        topStartControls = findViewById(R.id.topStartControls)
        topControls = findViewById(R.id.topControls)
        controlsStack = findViewById(R.id.controlsStack)
        bottomBar = findViewById(R.id.bottomBar)
        previewSurface = findViewById(R.id.previewSurface)
        gridOverlay = findViewById(R.id.gridOverlay)
        shutterFlash = findViewById(R.id.shutterFlash)
        recBorder = findViewById(R.id.recBorder)
        focusRing = findViewById(R.id.focusRing)
        zoomSeek = findViewById(R.id.zoomSeek)
        zoomBadge = findViewById(R.id.zoomBadge)
        lensToggle = findViewById(R.id.lensToggle)
        flashToggle = findViewById(R.id.flashToggle)
        focusToggle = findViewById(R.id.focusToggle)
        focusBar = findViewById(R.id.focusBar)
        focusBadge = findViewById(R.id.focusBadge)
        focusSeek = findViewById(R.id.focusSeek)
        wbToggle = findViewById(R.id.wbToggle)
        modeToggle = findViewById(R.id.modeToggle)
        modePhotoIcon = findViewById(R.id.modePhotoIcon)
        modeVideoIcon = findViewById(R.id.modeVideoIcon)
        flipButton = findViewById(R.id.flipButton)
        shutterRipple = findViewById(R.id.shutterRipple)
        shutterButton = findViewById(R.id.shutterButton)
        qrPill = findViewById(R.id.qrPill)
        statusText = findViewById(R.id.statusText)

        applyWindowInsets()

        focusToggle.setOnClickListener {
            val minD = minFocusDistance
            if (minD <= 0f) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            val nextManual = !isManualFocus
            isManualFocus = nextManual
            if (nextManual) {
                // Seamless AF -> MF handoff: seed slider from live lens focus distance
                val seed = lastAfFocusDistance.coerceIn(0f, minD)
                manualFocusDistance = seed
                focusSeek.progress = ((seed / minD) * SEEK_MAX).toInt().coerceIn(0, SEEK_MAX_INT)
                updateFocusBadge(seed)
                cameraHandler?.post {
                    tapFocusActive = false
                    tapFocusWaitingLock = false
                    tapFocusRect = null
                }
            }
            updateFocusUi()
            scheduleRepeatingUpdate()
        }

        focusSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser || !isManualFocus) return
                qrScanner?.pauseFor(1200L)
                val dist = minFocusDistance * (progress / SEEK_MAX)
                manualFocusDistance = dist
                updateFocusBadge(dist)
                scheduleRepeatingUpdate()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {
                qrScanner?.pauseFor(1200L)
            }
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })

        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                qrScanner?.pauseFor(1200L)
                val next = 1.0f + (maxZoomRatio - 1.0f) * (progress / SEEK_MAX)
                zoomRatio = next
                showZoomBadge(next)
                val halfStep = (next * 2f).toInt()
                if (halfStep != lastZoomHalfTick) {
                    lastZoomHalfTick = halfStep
                    seekBar.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                }
                scheduleRepeatingUpdate()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) {
                qrScanner?.pauseFor(1200L)
            }
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })

        zoomBadge.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            zoomRatio = 1.0f
            lastZoomHalfTick = 2
            zoomSeek.progress = 0
            zoomBadge.text = if (useUltraWide) ultraWideLabel else "1.0x"
            scheduleRepeatingUpdate()
        }

        lensToggle.setOnClickListener {
            if (recState != RecState.IDLE || ultraWideCameraId == null) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            activeLensFacing = CameraCharacteristics.LENS_FACING_BACK
            useUltraWide = !useUltraWide
            zoomRatio = 1.0f
            lastZoomHalfTick = 2
            zoomSeek.progress = 0
            updateLensToggleUi()
            val h = cameraHandler ?: return@setOnClickListener
            h.post {
                closeCameraOnCameraThread()
                openCameraOnCameraThread()
            }
        }
        discoverBackLenses()

        flashToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            flashMode = if (isVideoMode) {
                if (!hasFlash) FLASH_OFF else if (flashMode == FLASH_TORCH) FLASH_OFF else FLASH_TORCH
            } else if (!hasFlash && activeLensFacing == CameraCharacteristics.LENS_FACING_FRONT) {
                if (flashMode == FLASH_ON) FLASH_OFF else FLASH_ON
            } else {
                (flashMode + 1) % 3
            }
            updateFlashLabel()
            scheduleRepeatingUpdate()
        }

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
            shouldScan = { !isVideoMode && recState == RecState.IDLE },
            onResult = { text ->
                runOnUiThread {
                    activeQrText = text
                    if (text != null && !isVideoMode && recState == RecState.IDLE) {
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

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        lockDaylightWb = prefs.getBoolean(KEY_LOCK_DAYLIGHT_WB, false)
        wbToggle.setText(if (lockDaylightWb) R.string.wb_daylight else R.string.wb_auto)

        // Use the camera's neutral ISP output; no uncalibrated creative LUT is applied.
        lutProcessor = LutSurfaceProcessor(this, null)

        wbToggle.setOnClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            lockDaylightWb = !lockDaylightWb
            prefs.edit().putBoolean(KEY_LOCK_DAYLIGHT_WB, lockDaylightWb).apply()
            wbToggle.setText(if (lockDaylightWb) R.string.wb_daylight else R.string.wb_auto)
            scheduleRepeatingUpdate()
        }

        modePhotoIcon.setOnClickListener {
            if (recState != RecState.IDLE || !isVideoMode) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isVideoMode = false
            updateFlashControlVisibility()
            updateModePill()
            updateShutterStyle(recording = false)
            cameraHandler?.post {
                tapFocusActive = false
                tapFocusWaitingLock = false
                tapFocusRect = null
                updateRepeatingRequestOnCameraThread()
            }
        }
        modeVideoIcon.setOnClickListener {
            if (recState != RecState.IDLE || isVideoMode) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            isVideoMode = true
            updateFlashControlVisibility()
            if (flashMode == FLASH_ON) {
                flashMode = FLASH_OFF
                updateFlashLabel()
            }
            qrPill.visibility = View.GONE
            updateModePill()
            updateShutterStyle(recording = false)
            cameraHandler?.post {
                tapFocusActive = false
                tapFocusWaitingLock = false
                tapFocusRect = null
                updateRepeatingRequestOnCameraThread()
            }
        }
        updateModePill()

        flipButton.setOnClickListener {
            if (recState != RecState.IDLE) return@setOnClickListener
            it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            activeLensFacing = if (activeLensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                useUltraWide = false
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            flashMode = FLASH_OFF
            updateFlashControlVisibility()
            updateFlashLabel()
            updateLensToggleUi()
            val h = cameraHandler ?: return@setOnClickListener
            h.post {
                closeCameraOnCameraThread()
                openCameraOnCameraThread()
            }
        }

        shutterButton.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holdTriggered = false
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    v.animate().cancel()
                    v.animate()
                        .scaleX(0.82f)
                        .scaleY(0.82f)
                        .alpha(0.85f)
                        .setDuration(45)
                        .start()
                    if (!isVideoMode && recState == RecState.IDLE) {
                        uiHandler.removeCallbacks(holdRecordRunnable)
                        uiHandler.postDelayed(holdRecordRunnable, HOLD_RECORD_DELAY_MS)
                    }
                    false
                }
                MotionEvent.ACTION_CANCEL -> {
                    uiHandler.removeCallbacks(holdRecordRunnable)
                    if (isHoldRecording) {
                        isHoldRecording = false
                        holdTriggered = false
                        stopVideoRecording()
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
                MotionEvent.ACTION_UP -> {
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
                        stopVideoRecording()
                        true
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
                    qrScanner?.pauseFor(1200L)
                    zoomRatio = next
                    showZoomBadge(next)
                    val pct = (((next - 1.0f) / (maxZoomRatio - 1.0f).coerceAtLeast(0.01f)) * SEEK_MAX)
                        .toInt().coerceIn(0, SEEK_MAX_INT)
                    zoomSeek.progress = pct
                    scheduleRepeatingUpdate()
                }
                return true
            }
        })

        previewSurface.setOnTouchListener { v, event ->
            val wasScaling = scaleDetector.isInProgress
            scaleDetector.onTouchEvent(event)
            if (!wasScaling && !scaleDetector.isInProgress &&
                event.actionMasked == MotionEvent.ACTION_UP && event.pointerCount == 1
            ) {
                if (!isManualFocus) {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    showFocusRing(event.x, event.y)
                    val nx = event.x / v.width.coerceAtLeast(1)
                    val ny = event.y / v.height.coerceAtLeast(1)
                    cameraHandler?.post { triggerTapToFocusOnCameraThread(nx, ny) }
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

        // Hysteresis (+/-15 deg dead-zone around 45/135/225/315) so icons never jitter
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val diff = abs(((orientation - deviceOrientationDeg) % 360 + 540) % 360 - 180)
                if (diff <= 52) return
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

    private fun applyWindowInsets() {
        val baseTopStartMargin = (topStartControls.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        val baseTopControlsMargin = (topControls.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        val baseViewfinderMargin = (viewfinderFrame.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        val baseControlsBottomMargin = (controlsStack.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        val baseBottomBarPaddingBottom = bottomBar.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            (topStartControls.layoutParams as ViewGroup.MarginLayoutParams).let { lp ->
                lp.topMargin = baseTopStartMargin + bars.top
                topStartControls.layoutParams = lp
            }
            (topControls.layoutParams as ViewGroup.MarginLayoutParams).let { lp ->
                lp.topMargin = baseTopControlsMargin + bars.top
                topControls.layoutParams = lp
            }
            (viewfinderFrame.layoutParams as ViewGroup.MarginLayoutParams).let { lp ->
                lp.topMargin = baseViewfinderMargin + bars.top
                viewfinderFrame.layoutParams = lp
            }
            (controlsStack.layoutParams as ViewGroup.MarginLayoutParams).let { lp ->
                lp.bottomMargin = baseControlsBottomMargin + bars.bottom
                controlsStack.layoutParams = lp
            }
            bottomBar.setPadding(
                bottomBar.paddingLeft,
                bottomBar.paddingTop,
                bottomBar.paddingRight,
                baseBottomBarPaddingBottom + bars.bottom
            )
            insets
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
        isActivityResumed = true
        startCameraThread()
        orientationListener?.enable()
        requestPermissionsAndOpen()
        qrScanner?.start()
    }

    override fun onPause() {
        isActivityResumed = false
        restoreScreenFlash()
        if (flashMode == FLASH_TORCH) {
            flashMode = FLASH_OFF
            updateFlashLabel()
        }
        uiHandler.removeCallbacksAndMessages(null)
        qrScanner?.stop()
        orientationListener?.disable()
        stopVideoRecording()
        closeCameraAndStopThread()
        super.onPause()
    }

    override fun onDestroy() {
        restoreScreenFlash()
        qrScanner?.release()
        qrScanner = null
        stopVideoRecording()
        recorderExecutor.shutdown()
        runCatching { recorderExecutor.awaitTermination(3, TimeUnit.SECONDS) }
        photoSaveExecutor.shutdown()
        runCatching { photoSaveExecutor.awaitTermination(5, TimeUnit.SECONDS) }
        lutProcessor?.release()
        lutProcessor = null
        super.onDestroy()
    }

    private fun startCameraThread() {
        if (cameraThread != null) return
        cameraThread = HandlerThread("TinyCam-Cam2").apply { start() }
        cameraHandler = Handler(cameraThread!!.looper)
    }

    private fun closeCameraAndStopThread() {
        val ht = cameraThread ?: return
        val h = cameraHandler
        if (h != null) {
            h.removeCallbacksAndMessages(null)
            val latch = CountDownLatch(1)
            val posted = h.post {
                try {
                    closeCameraOnCameraThread()
                } finally {
                    latch.countDown()
                }
            }
            if (posted) {
                runCatching { latch.await(1000, TimeUnit.MILLISECONDS) }
            }
        }
        ht.quitSafely()
        runCatching { ht.join(500) }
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

    private fun openCameraIfReady() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        cameraHandler?.post { openCameraOnCameraThread() }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraOnCameraThread() {
        if (!isActivityResumed || cameraDevice != null || isOpeningCamera) return
        val handler = cameraHandler ?: return
        isOpeningCamera = true

        val (cameraId, physId) = resolveTargetCamera() ?: run {
            isOpeningCamera = false
            return
        }
        activePhysicalCameraId = physId
        val chars = cameraManager.getCameraCharacteristics(physId ?: cameraId)
        Log.i(TAG, "Opening cameraId=$cameraId physicalId=${physId ?: "none"} ultraWide=$useUltraWide")
        cameraCharacteristics = chars
        val availableEdgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
        val availableNoiseModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
        edgeOffSupported = availableEdgeModes?.contains(CaptureRequest.EDGE_MODE_OFF) == true
        noiseReductionOffSupported = availableNoiseModes?.contains(CaptureRequest.NOISE_REDUCTION_MODE_OFF) == true
        lastLoggedProcessingVideoMode = null
        Log.i(
            TAG,
            "Camera2 ISP modes available edge=${availableEdgeModes?.contentToString() ?: "unknown"} noiseReduction=${availableNoiseModes?.contentToString() ?: "unknown"} requestedOff edge=$edgeOffSupported noiseReduction=$noiseReductionOffSupported"
        )
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        minFocusDistance = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        isManualFocus = false
        manualFocusDistance = 0f
        tapFocusActive = false
        tapFocusWaitingLock = false
        tapFocusRect = null
        flashState = FlashState.IDLE
        flashTriggerFrameNumber = -1L

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.filter { it.lower == it.upper }
            ?.distinctBy { it.upper }
            ?.sortedBy { it.upper }
            .orEmpty()
        selectedVideoFps = fpsRanges.firstOrNull { it.upper == 30 }?.upper
            ?: fpsRanges.maxOfOrNull { it.upper }
            ?: 30
        fixedVideoFpsRange = fpsRanges.firstOrNull { it.upper == selectedVideoFps }
        Log.i(TAG, "Camera2 fixed video fps options=${fpsRanges.joinToString { it.upper.toString() }} selected=$selectedVideoFps")

        maxZoomRatio = (chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f)
            .coerceIn(1.0f, 6.0f)
        zoomRatio = 1.0f
        lastZoomHalfTick = 2
        hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        runOnUiThread {
            focusToggle.visibility = if (minFocusDistance > 0f) View.VISIBLE else View.GONE
            focusSeek.progress = 0
            updateFocusBadge(0f)
            updateFocusUi()
            zoomSeek.progress = 0
            zoomBadge.text = if (useUltraWide) ultraWideLabel else "1.0x"
            updateLensToggleUi()
            updateFlashControlVisibility()
            if (!hasFlash && activeLensFacing != CameraCharacteristics.LENS_FACING_FRONT) flashMode = FLASH_OFF
            updateFlashLabel()
        }

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: run {
            isOpeningCamera = false
            return
        }
        val stSizes = map.getOutputSizes(SurfaceTexture::class.java) ?: run {
            isOpeningCamera = false
            return
        }
        videoCameraSizeCandidates = chooseOpenGateVideoSizes(stSizes, map, selectedVideoFps)
        if (videoCameraSizeCandidates.isEmpty()) {
            videoCameraSizeCandidates = listOf(chooseOpenGateVideoSize(stSizes))
        }
        activeVideoCameraSizeCandidates = videoCameraSizeCandidates
        streamSize = videoCameraSizeCandidates.first()
        Log.i(
            TAG,
            "Camera2 4:3 video input candidates at ${selectedVideoFps}fps=${videoCameraSizeCandidates.joinToString { "${it.width}x${it.height}" }}"
        )

        photoReader?.close()
        val jpegSizes = map.getOutputSizes(ImageFormat.JPEG) ?: arrayOf(Size(1920, 1440))
        val bestJpeg = chooseBest4x3Size(jpegSizes)
        Log.i(TAG, "Using HAL JPEG still stream ${bestJpeg.width}x${bestJpeg.height} camera=$cameraId")
        photoReader = ImageReader.newInstance(bestJpeg.width, bestJpeg.height, ImageFormat.JPEG, 3).apply {
            setOnImageAvailableListener({ reader ->
                val image = reader.acquireNextImage() ?: return@setOnImageAvailableListener
                val bytes = try {
                    val buffer = image.planes[0].buffer
                    ByteArray(buffer.remaining()).also { buffer.get(it) }
                } finally {
                    image.close()
                }
                saveCameraJpeg(bytes)
            }, handler)
        }

        runCatching {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    isOpeningCamera = false
                    if (!isActivityResumed) {
                        device.close()
                        return
                    }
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
        }.onFailure {
            isOpeningCamera = false
            Log.e(TAG, "openCamera failed", it)
        }
    }

    private fun createCaptureSession(device: CameraDevice) {
        val processor = lutProcessor ?: return
        val reader = photoReader ?: return
        val handler = cameraHandler ?: return

        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!isActivityResumed || cameraDevice == null) {
                    runCatching { session.close() }
                    return
                }
                captureSession = session
                updateRepeatingRequestOnCameraThread()
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                Log.e(TAG, "CaptureSession configure failed for ${streamSize.width}x${streamSize.height} phys=$activePhysicalCameraId")
            }
        }

        val physId = activePhysicalCameraId
        val candidates = videoCameraSizeCandidates.ifEmpty { listOf(streamSize) }
        var selectedSurface: Surface? = null
        var selectedSessionConfig: SessionConfiguration? = null
        var selectedIndex = 0

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            for ((index, candidate) in candidates.withIndex()) {
                val candidateSurface = processor.createCameraInputSurface(candidate.width, candidate.height)
                val outConfigs = if (physId != null) {
                    listOf(
                        OutputConfiguration(candidateSurface).apply { setPhysicalCameraId(physId) },
                        OutputConfiguration(reader.surface).apply { setPhysicalCameraId(physId) }
                    )
                } else {
                    listOf(OutputConfiguration(candidateSurface), OutputConfiguration(reader.surface))
                }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    outConfigs,
                    { r -> handler.post(r) },
                    sessionCallback
                )
                val supported = runCatching { device.isSessionConfigurationSupported(sessionConfig) }
                    .getOrDefault(false)
                Log.i(TAG, "Camera2 4:3 session candidate=${candidate.width}x${candidate.height} supported=$supported")
                if (supported || index == candidates.lastIndex) {
                    selectedSurface = candidateSurface
                    selectedSessionConfig = sessionConfig
                    selectedIndex = index
                    streamSize = candidate
                    break
                }
            }
        } else {
            val legacySize = candidates.firstOrNull { it.width == 1920 && it.height == 1440 }
                ?: candidates.first()
            selectedIndex = candidates.indexOf(legacySize).coerceAtLeast(0)
            streamSize = legacySize
            selectedSurface = processor.createCameraInputSurface(legacySize.width, legacySize.height)
        }

        val inSurface = selectedSurface ?: run {
            Log.e(TAG, "No Camera2 input surface selected for 4:3 video")
            return
        }
        activeVideoCameraSizeCandidates = candidates.drop(selectedIndex).ifEmpty { listOf(streamSize) }
        cameraInputSurface = inSurface
        Log.i(
            TAG,
            "Camera2 4:3 session selected=${streamSize.width}x${streamSize.height} fps=$selectedVideoFps"
        )

        val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(inSurface)
            defaultPhotoFpsRange = get(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)
            applyCommonParams(this)
        }
        previewRequestBuilder = builder

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && selectedSessionConfig != null) {
            device.createCaptureSession(selectedSessionConfig)
        } else if (physId != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val outConfigs = listOf(
                OutputConfiguration(inSurface).apply { setPhysicalCameraId(physId) },
                OutputConfiguration(reader.surface).apply { setPhysicalCameraId(physId) }
            )
            val sessionConfig = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outConfigs,
                { r -> handler.post(r) },
                sessionCallback
            )
            device.createCaptureSession(sessionConfig)
        } else {
            @Suppress("DEPRECATION")
            device.createCaptureSession(listOf(inSurface, reader.surface), sessionCallback, handler)
        }
    }

    private fun applyCommonParams(builder: CaptureRequest.Builder) {
        builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
        builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
        if (isManualFocus && minFocusDistance > 0f) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, manualFocusDistance.coerceIn(0f, minFocusDistance))
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
        } else {
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                if (tapFocusActive) CaptureRequest.CONTROL_AF_MODE_AUTO
                else if (isVideoMode) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            if (tapFocusActive && tapFocusRect != null) {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(tapFocusRect))
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(tapFocusRect))
            } else {
                builder.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                builder.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            }
        }
        builder.set(
            CaptureRequest.CONTROL_AWB_MODE,
            if (lockDaylightWb) CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT
            else CaptureRequest.CONTROL_AWB_MODE_AUTO
        )
        if (edgeOffSupported) builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        if (noiseReductionOffSupported) {
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        }

        // Note: Custom TONEMAP_MODE_CONTRAST_CURVE crashes MediaTek libcam.isptuning.so
        // (stack overflow in GgmMgr::array_to_GMA) on mt6781/vivo V2116, so keep default ISP curve.
        lutProcessor?.setBoundedLogInput(false)

        // Lock the selected fixed frame rate in Video mode for clean edit timelines.
        if (isVideoMode && fixedVideoFpsRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fixedVideoFpsRange)
        } else if (defaultPhotoFpsRange != null) {
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, defaultPhotoFpsRange)
        }

        if (hasFlash && flashMode == FLASH_TORCH) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        }

        val chars = cameraCharacteristics ?: return
        val lscModes = chars.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
        if (lscModes != null && lscModes.contains(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
            builder.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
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

    private fun scheduleRepeatingUpdate() {
        val h = cameraHandler ?: return
        h.removeCallbacks(repeatingUpdateRunnable)
        h.post(repeatingUpdateRunnable)
    }

    private fun updateRepeatingRequestOnCameraThread() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val handler = cameraHandler ?: return
        applyCommonParams(builder)
        runCatching { session.setRepeatingRequest(builder.build(), repeatingCaptureCallback, handler) }
    }

    private fun triggerTapToFocusOnCameraThread(rawNormX: Float, rawNormY: Float) {
        if (isManualFocus) return
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val chars = cameraCharacteristics ?: return
        val handler = cameraHandler ?: return
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        val normX = if (activeLensFacing == CameraCharacteristics.LENS_FACING_FRONT) 1f - rawNormX else rawNormX
        val normY = rawNormY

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

        val crop = builder.get(CaptureRequest.SCALER_CROP_REGION) ?: activeArray
        val cx = crop.left + (sx * crop.width()).toInt()
        val cy = crop.top + (sy * crop.height()).toInt()
        val half = (minOf(crop.width(), crop.height()) * 0.12f).toInt()
        val left = (cx - half).coerceIn(crop.left, crop.right - 2)
        val top = (cy - half).coerceIn(crop.top, crop.bottom - 2)
        val right = (left + half * 2).coerceAtMost(crop.right)
        val bottom = (top + half * 2).coerceAtMost(crop.bottom)
        val rect = MeteringRectangle(left, top, right - left, bottom - top, MeteringRectangle.METERING_WEIGHT_MAX)

        tapFocusActive = true
        tapFocusWaitingLock = true
        tapFocusRect = rect
        handler.removeCallbacks(resumeContinuousAfRunnable)
        // Safety fallback so CAF always resumes even if sensor never reports LOCKED
        handler.postDelayed(resumeContinuousAfRunnable, 2500L)

        runCatching {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(rect))
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(rect))
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(builder.build(), null, handler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(builder.build(), null, handler)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(builder.build(), repeatingCaptureCallback, handler)
        }
    }

    private fun playShutterFeedback() {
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
        val screenFlashShot = activeLensFacing == CameraCharacteristics.LENS_FACING_FRONT &&
            !hasFlash && flashMode == FLASH_ON && !isVideoMode
        val isFlashOnShot = flashMode == FLASH_ON && (hasFlash || screenFlashShot)
        qrScanner?.pauseFor(if (isFlashOnShot) 2500L else 1200L)
        if (!isFlashOnShot) {
            playShutterFeedback()
        }
        cameraHandler?.post {
            val device = cameraDevice ?: return@post
            val session = captureSession ?: return@post
            val reader = photoReader ?: return@post
            val handler = cameraHandler ?: return@post

            if (isFlashOnShot) {
                if (flashState != FlashState.IDLE) return@post
                flashState = FlashState.WAITING_PRECAPTURE_START
                flashCaptureUsesHardware = hasFlash
                screenFlashCapturePending = screenFlashShot
                flashTriggerFrameNumber = -1L
                if (screenFlashShot) {
                    runOnUiThread {
                        showScreenFlash()
                        uiHandler.postDelayed({
                            cameraHandler?.post { beginFlashPrecaptureOnCameraThread(useHardwareFlash = false) }
                        }, SCREEN_FLASH_SETTLE_MS)
                    }
                } else {
                    beginFlashPrecaptureOnCameraThread(useHardwareFlash = true)
                }
                return@post
            }

            executeStillCapture(device, session, reader, handler, withFlash = false)
        }
    }

    private fun beginFlashPrecaptureOnCameraThread(useHardwareFlash: Boolean) {
        if (flashState != FlashState.WAITING_PRECAPTURE_START) return
        val session = captureSession ?: run { finishFlashCaptureOnCameraThread(); return }
        val preBuilder = previewRequestBuilder ?: run { finishFlashCaptureOnCameraThread(); return }
        val handler = cameraHandler ?: run { finishFlashCaptureOnCameraThread(); return }
        handler.removeCallbacks(flashPrecaptureTimeoutRunnable)
        handler.postDelayed(flashPrecaptureTimeoutRunnable, 1800L)
        preBuilder.set(
            CaptureRequest.CONTROL_AE_MODE,
            if (useHardwareFlash) CaptureRequest.CONTROL_AE_MODE_ON_ALWAYS_FLASH else CaptureRequest.CONTROL_AE_MODE_ON
        )
        preBuilder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)
        preBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START)
        runCatching {
            session.capture(preBuilder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureStarted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    timestamp: Long,
                    frameNumber: Long
                ) {
                    flashTriggerFrameNumber = frameNumber
                    Log.i(TAG, "FlashPrecapture: started frame=$frameNumber hardware=$useHardwareFlash screen=$screenFlashCapturePending")
                }
            }, handler)
        }.onFailure {
            Log.w(TAG, "FlashPrecapture: trigger failed; proceeding to still", it)
            fireFlashStillCaptureOnCameraThread()
        }
        preBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
        runCatching { session.setRepeatingRequest(preBuilder.build(), repeatingCaptureCallback, handler) }
    }

    private fun showScreenFlash() {
        if (previousScreenBrightness == null) {
            previousScreenBrightness = window.attributes.screenBrightness
        }
        val attrs = window.attributes
        attrs.screenBrightness = 1f
        window.attributes = attrs

        val decor = window.decorView as? ViewGroup ?: return
        val overlay = screenFlashView ?: View(this).apply {
            setBackgroundColor(Color.WHITE)
            isClickable = true
            isFocusable = true
            elevation = 10_000f
        }.also {
            screenFlashView = it
            decor.addView(it, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        overlay.setBackgroundColor(Color.WHITE)
        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        decor.invalidate()
        Log.i(TAG, "ScreenFlash: display brightness=max white=0xFFFFFFFF")
    }

    private fun restoreScreenFlash() {
        val priorBrightness = previousScreenBrightness
        val overlay = screenFlashView
        if (priorBrightness == null && overlay == null) return
        runOnUiThread {
            previousScreenBrightness?.let { brightness ->
                val attrs = window.attributes
                attrs.screenBrightness = brightness
                window.attributes = attrs
            }
            previousScreenBrightness = null
            (screenFlashView?.parent as? ViewGroup)?.removeView(screenFlashView)
            screenFlashView = null
        }
    }

    private fun fireFlashStillCaptureOnCameraThread() {
        val device = cameraDevice ?: run { finishFlashCaptureOnCameraThread(); return }
        val session = captureSession ?: run { finishFlashCaptureOnCameraThread(); return }
        val reader = photoReader ?: run { finishFlashCaptureOnCameraThread(); return }
        val handler = cameraHandler ?: run { finishFlashCaptureOnCameraThread(); return }
        flashState = FlashState.WAITING_STILL_COMPLETE
        handler.removeCallbacks(flashStillWatchdogRunnable)
        handler.postDelayed(flashStillWatchdogRunnable, 2500L)
        runOnUiThread { playShutterFeedback() }
        executeStillCapture(device, session, reader, handler, withFlash = flashCaptureUsesHardware)
    }

    private fun finishFlashCaptureOnCameraThread() {
        cameraHandler?.removeCallbacks(flashStillWatchdogRunnable)
        cameraHandler?.removeCallbacks(flashPrecaptureTimeoutRunnable)
        flashState = FlashState.IDLE
        flashTriggerFrameNumber = -1L
        val session = captureSession
        val preBuilder = previewRequestBuilder
        val handler = cameraHandler
        if (session != null && preBuilder != null && handler != null) {
            preBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL)
            runCatching { session.capture(preBuilder.build(), null, handler) }
            preBuilder.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
            updateRepeatingRequestOnCameraThread()
        }
        flashCaptureUsesHardware = false
        screenFlashCapturePending = false
        restoreScreenFlash()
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
                set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
            }
            set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, computeJpegRotation())
        }

        val stillCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                val expMs = (result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1e6
                Log.i(
                    TAG,
                    "StillCaptureCompleted: withFlash=$withFlash screenFlash=$screenFlashCapturePending flashState=${result.get(CaptureResult.FLASH_STATE)} ae=${result.get(CaptureResult.CONTROL_AE_STATE)} awb=${result.get(CaptureResult.CONTROL_AWB_STATE)} edge=${result.get(CaptureResult.EDGE_MODE)} noiseReduction=${result.get(CaptureResult.NOISE_REDUCTION_MODE)} expMs=${String.format(Locale.US, "%.2f", expMs)} iso=${result.get(CaptureResult.SENSOR_SENSITIVITY)}"
                )
                if (flashState == FlashState.WAITING_STILL_COMPLETE) {
                    finishFlashCaptureOnCameraThread()
                }
            }

            override fun onCaptureFailed(
                session: CameraCaptureSession,
                request: CaptureRequest,
                failure: CaptureFailure
            ) {
                Log.w(TAG, "StillCaptureFailed: withFlash=$withFlash reason=${failure.reason}")
                if (flashState == FlashState.WAITING_STILL_COMPLETE) {
                    finishFlashCaptureOnCameraThread()
                }
            }
        }

        runCatching { session.capture(captureBuilder.build(), stillCallback, handler) }
            .onFailure {
                Log.e(TAG, "StillCaptureSubmitFailed: withFlash=$withFlash", it)
                if (flashState == FlashState.WAITING_STILL_COMPLETE) finishFlashCaptureOnCameraThread()
            }
    }

    private fun saveCameraJpeg(bytes: ByteArray) {
        photoSaveExecutor.execute {
            val name = "TC_${SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(System.currentTimeMillis())}.jpg"
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/TinyCam")
                        put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                    val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        ?: error("Failed to create Camera JPEG MediaStore entry")
                    try {
                        val output = contentResolver.openOutputStream(uri) ?: error("Failed to open Camera JPEG output")
                        output.use { it.write(bytes) }
                        contentResolver.update(
                            uri,
                            ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
                            null,
                            null
                        )
                    } catch (t: Throwable) {
                        contentResolver.delete(uri, null, null)
                        throw t
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                        "TinyCam"
                    ).apply { mkdirs() }
                    val outputFile = File(dir, name)
                    outputFile.writeBytes(bytes)
                    MediaScannerConnection.scanFile(
                        this,
                        arrayOf(outputFile.absolutePath),
                        arrayOf("image/jpeg"),
                        null
                    )
                }
                Log.i(TAG, "Saved HAL JPEG $name (${bytes.size} bytes)")
            }.onFailure {
                Log.e(TAG, "Camera JPEG save failed", it)
            }
        }
    }

    private fun toggleVideo() {
        if (recState == RecState.IDLE) {
            startVideoRecording()
        } else if (recState == RecState.STARTING || recState == RecState.RECORDING) {
            stopVideoRecording()
        }
    }

    private fun startVideoRecording() {
        val processor = lutProcessor ?: return
        if (recState != RecState.IDLE) return

        recState = RecState.STARTING
        stopAfterStart = false
        recordingStartMs = System.currentTimeMillis()
        statusText.text = "● 00:00"
        statusText.visibility = View.VISIBLE
        uiHandler.removeCallbacks(timerRunnable)
        uiHandler.postDelayed(timerRunnable, 1000L)
        updateShutterStyle(recording = true)
        setControlsLockedForRecording(true)
        recBorder.animate().cancel()
        recBorder.animate().alpha(1f).setDuration(140).setInterpolator(DecelerateInterpolator()).start()

        val isPortraitSensor = (sensorOrientation == 90 || sensorOrientation == 270)
        val videoHint = when (deviceOrientationDeg) {
            90 -> 90
            180 -> 180
            270 -> 270
            else -> 0
        }
        val outputSizeCandidates = (activeVideoCameraSizeCandidates.ifEmpty { listOf(streamSize) })
            .map { size ->
                if (isPortraitSensor) Size(size.height, size.width) else size
            }
            .distinctBy { "${it.width}x${it.height}" }
        val recorder = HevcSdrRecorder(
            context = this,
            outputSizeCandidates = outputSizeCandidates,
            fps = selectedVideoFps,
            fallbackBitrate = 35_000_000,
            orientationHint = videoHint
        )

        recorderExecutor.execute {
            try {
                val encSurface = recorder.start { err ->
                    runOnUiThread {
                        Log.e(TAG, "HEVC recorder error", err)
                        Toast.makeText(this, "Recording error", Toast.LENGTH_SHORT).show()
                    }
                }
                if (stopAfterStart) {
                    recorder.stop()
                    runOnUiThread {
                        stopAfterStart = false
                        recState = RecState.IDLE
                        resetRecordingUi()
                    }
                    return@execute
                }
                processor.attachRecordingSurface(encSurface, recorder.outputWidth, recorder.outputHeight)
                Log.i(
                    TAG,
                    "Video recording started size=${recorder.outputWidth}x${recorder.outputHeight} fps=$selectedVideoFps"
                )
                activeRecorder = recorder
                runOnUiThread {
                    if (stopAfterStart) {
                        recState = RecState.RECORDING
                        stopVideoRecording()
                    } else {
                        recState = RecState.RECORDING
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to start HEVC recorder", t)
                runCatching { recorder.stop() }
                runOnUiThread {
                    recState = RecState.IDLE
                    stopAfterStart = false
                    resetRecordingUi()
                    Toast.makeText(this, "Failed to start video", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun stopVideoRecording() {
        when (recState) {
            RecState.IDLE, RecState.STOPPING -> return
            RecState.STARTING -> {
                stopAfterStart = true
                resetRecordingUi()
                return
            }
            RecState.RECORDING -> Unit
        }
        recState = RecState.STOPPING
        val existing = activeRecorder ?: run {
            recState = RecState.IDLE
            resetRecordingUi()
            return
        }
        activeRecorder = null
        resetRecordingUi()

        recorderExecutor.execute {
            lutProcessor?.detachRecordingSurface()
            runCatching { existing.stop() }
            runOnUiThread {
                recState = RecState.IDLE
                stopAfterStart = false
            }
        }
    }

    private fun resetRecordingUi() {
        uiHandler.removeCallbacks(timerRunnable)
        statusText.visibility = View.GONE
        updateShutterStyle(recording = false)
        setControlsLockedForRecording(false)
        recBorder.animate().cancel()
        recBorder.animate().alpha(0f).setDuration(120).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun setControlsLockedForRecording(locked: Boolean) {
        val alpha = if (locked) 0.35f else 1f
        modeToggle.isEnabled = !locked
        modePhotoIcon.isEnabled = !locked
        modeVideoIcon.isEnabled = !locked
        flipButton.isEnabled = !locked
        modeToggle.animate().alpha(alpha).setDuration(120).start()
        flipButton.animate().alpha(alpha).setDuration(120).start()
    }

    private fun closeCameraOnCameraThread() {
        isOpeningCamera = false
        tapFocusActive = false
        tapFocusWaitingLock = false
        tapFocusRect = null
        flashState = FlashState.IDLE
        flashTriggerFrameNumber = -1L
        flashCaptureUsesHardware = false
        screenFlashCapturePending = false
        runCatching { captureSession?.close() }
        captureSession = null
        runCatching { cameraDevice?.close() }
        cameraDevice = null
        runCatching { photoReader?.close() }
        photoReader = null
        cameraInputSurface = null
    }

    private fun discoverBackLenses() {
        runCatching {
            val ids = cameraManager.cameraIdList
            data class LensInfo(val id: String, val logicalParent: String?, val fovMetric: Float)
            val candidates = ArrayList<LensInfo>()

            fun inspect(id: String, logicalParent: String?) {
                if (candidates.any { it.id == id && it.logicalParent == logicalParent }) return
                val c = cameraManager.getCameraCharacteristics(id)
                val facing = c.get(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) return
                val fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return
                val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return
                if (size.width <= 0f || fl <= 0f) return
                candidates.add(LensInfo(id, logicalParent, fl / size.width))
            }

            // 1. Standard public cameraIdList + logical multi-cam physical IDs
            for (id in ids) {
                runCatching { inspect(id, null) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val c = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
                    val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                    if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                        for (pid in c.physicalCameraIds) {
                            runCatching { inspect(pid, id) }
                        }
                    }
                }
            }

            // 2. Also probe hidden numeric IDs (many vivo/MediaTek HALs omit ultrawide from cameraIdList)
            for (i in 0..5) {
                val hid = i.toString()
                if (candidates.none { it.id == hid }) {
                    runCatching { inspect(hid, null) }
                }
            }

            val main = candidates.firstOrNull { it.id == "0" } ?: candidates.firstOrNull { it.logicalParent == null } ?: return
            mainBackCameraId = main.id
            val widest = candidates
                .filter { it.id != main.id && it.fovMetric < main.fovMetric * 0.80f }
                .minByOrNull { it.fovMetric }
            if (widest != null) {
                ultraWideCameraId = widest.id
                ultraWideLogicalId = widest.logicalParent
                val ratio = (widest.fovMetric / main.fovMetric).coerceIn(0.4f, 0.9f)
                ultraWideLabel = String.format(Locale.US, "%.1fx", ratio)
                Log.i(TAG, "Ultrawide detected: id=${widest.id} parent=${widest.logicalParent ?: "direct"} label=$ultraWideLabel")
            }
            updateLensToggleUi()
        }.onFailure {
            Log.w(TAG, "discoverBackLenses failed", it)
        }
    }

    private fun resolveTargetCamera(): Pair<String, String?>? {
        if (activeLensFacing == CameraCharacteristics.LENS_FACING_BACK && useUltraWide) {
            val uwId = ultraWideCameraId
            if (uwId != null) {
                val parent = ultraWideLogicalId
                return if (parent != null) Pair(parent, uwId) else Pair(uwId, null)
            }
        }
        val fallback = findCameraId(activeLensFacing) ?: return null
        return Pair(fallback, null)
    }

    private fun updateLensToggleUi() {
        val show = activeLensFacing == CameraCharacteristics.LENS_FACING_BACK && ultraWideCameraId != null
        lensToggle.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            lensToggle.text = if (useUltraWide) "1x" else ultraWideLabel
            lensToggle.setTextColor(if (useUltraWide) 0xFFFFD60A.toInt() else 0xFFFFFFFF.toInt())
        }
    }

    private fun findCameraId(facing: Int): String? {
        return cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == facing
        }
    }

    private fun chooseOpenGateVideoSizes(
        sizes: Array<Size>,
        map: android.hardware.camera2.params.StreamConfigurationMap,
        fps: Int
    ): List<Size> {
        val maxFrameDurationNs = 1_000_000_000L / fps.coerceAtLeast(1)
        return sizes.filter { s ->
            val ratio = s.width.toDouble() / s.height.toDouble()
            s.width >= 1920 && s.height >= 1440 && abs(ratio - (4.0 / 3.0)) < 0.03
        }.filter { s ->
            val minDurationNs = runCatching {
                map.getOutputMinFrameDuration(SurfaceTexture::class.java, s)
            }.getOrDefault(0L)
            minDurationNs <= 0L || minDurationNs <= maxFrameDurationNs
        }.distinctBy { "${it.width}x${it.height}" }
            .sortedByDescending { it.width.toLong() * it.height.toLong() }
    }

    private fun chooseOpenGateVideoSize(sizes: Array<Size>): Size {
        val fourByThree = sizes.filter { s ->
            val ratio = s.width.toDouble() / s.height.toDouble()
            abs(ratio - (4.0 / 3.0)) < 0.03
        }
        return fourByThree.firstOrNull { it.width == 1920 && it.height == 1440 }
            ?: fourByThree.maxByOrNull { it.width.toLong() * it.height.toLong() }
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
        focusRing.setBackgroundResource(R.drawable.bg_focus_ring)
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
        uiHandler.postDelayed(hideFocusRingRunnable, 1200L)
    }

    private fun onFocusLockResult(locked: Boolean) {
        if (locked) {
            focusRing.setBackgroundResource(R.drawable.bg_focus_ring_locked)
        }
        focusRing.animate().cancel()
        uiHandler.removeCallbacks(hideFocusRingRunnable)
        focusRing.alpha = 1f
        focusRing.animate()
            .scaleX(if (locked) 0.94f else 1f)
            .scaleY(if (locked) 0.94f else 1f)
            .setDuration(90)
            .start()
        uiHandler.postDelayed(hideFocusRingRunnable, 550L)
    }

    private fun showZoomBadge(ratio: Float) {
        zoomBadge.text = if (useUltraWide && ratio <= 1.02f) ultraWideLabel else String.format(Locale.US, "%.1fx", ratio)
    }

    private fun updateFocusBadge(diopters: Float) {
        focusBadge.text = when {
            diopters < 0.15f -> "MF ∞"
            diopters > 1.0f -> String.format(Locale.US, "%.2fm", 1f / diopters)
            else -> String.format(Locale.US, "%.1fm", 1f / diopters)
        }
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
        val (resId, descResId) = when (flashMode) {
            FLASH_ON -> R.drawable.ic_flash_on to R.string.flash_on
            FLASH_TORCH -> R.drawable.ic_flash_torch to R.string.flash_torch
            else -> R.drawable.ic_flash_off to R.string.flash_off
        }
        flashToggle.setImageResource(resId)
        flashToggle.contentDescription = getString(descResId)
        if (flashMode != FLASH_OFF) {
            flashToggle.setColorFilter(0xFFFFD60A.toInt())
        } else {
            flashToggle.clearColorFilter()
        }
    }

    private fun updateFlashControlVisibility() {
        val hasScreenFlash = activeLensFacing == CameraCharacteristics.LENS_FACING_FRONT && !isVideoMode
        flashToggle.visibility = if (hasFlash || hasScreenFlash) View.VISIBLE else View.GONE
    }

    private fun updateShutterStyle(recording: Boolean = recState == RecState.STARTING || recState == RecState.RECORDING) {
        val resId = when {
            recording -> R.drawable.shutter_video_recording
            isVideoMode -> R.drawable.shutter_video_idle
            else -> R.drawable.shutter_photo
        }
        shutterButton.setBackgroundResource(resId)
    }

    companion object {
        private const val TAG = "TinyCam"
        private const val PREFS_NAME = "tinycam_prefs"
        private const val KEY_LOCK_DAYLIGHT_WB = "lock_daylight_wb"
        private const val FLASH_OFF = 0
        private const val FLASH_ON = 1
        private const val FLASH_TORCH = 2
        private const val HOLD_RECORD_DELAY_MS = 280L
        private const val SCREEN_FLASH_SETTLE_MS = 450L
        private const val SEEK_MAX = 500f
        private const val SEEK_MAX_INT = 500
    }
}

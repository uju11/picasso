package com.drawingbuddy.feature.solo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.TorchState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drawingbuddy.core.data.CalibrationPreferences
import com.drawingbuddy.core.data.DrawingSessionMode
import com.drawingbuddy.core.data.SessionRepository
import com.drawingbuddy.core.image.GridMode
import com.drawingbuddy.core.media.GallerySaver
import com.drawingbuddy.core.media.TimeLapseRecorder
import com.drawingbuddy.core.media.TimeLapseState
import com.drawingbuddy.core.navigation.AppRoute
import com.drawingbuddy.core.overlay.OverlayController
import com.drawingbuddy.core.overlay.OverlayPanelTab
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

@HiltViewModel
class SoloViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    val overlayController: OverlayController,
    private val sessionRepository: SessionRepository,
    private val gallerySaver: GallerySaver,
    private val timeLapseRecorder: TimeLapseRecorder,
) : ViewModel() {

    private val _uiState = MutableStateFlow(SoloUiState())
    val uiState: StateFlow<SoloUiState> = _uiState.asStateFlow()

    private val _surfaceRequest = MutableStateFlow<SurfaceRequest?>(null)
    val surfaceRequest: StateFlow<SurfaceRequest?> = _surfaceRequest.asStateFlow()

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val captureExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var previewWidth = 1280
    @Volatile private var previewHeight = 720
    @Volatile private var currentTargetRotation = Surface.ROTATION_0
    @Volatile private var lastTimeLapseFrameMs = 0L
    @Volatile private var isAppendingTimeLapseFrame = false

    private val previewUseCase = Preview.Builder()
        .setTargetRotation(currentTargetRotation)
        .build()
        .apply {
            setSurfaceProvider { request ->
                previewWidth = request.resolution.width
                previewHeight = request.resolution.height
                _surfaceRequest.value = request
            }
        }

    private var boundCamera: Camera? = null
    private var boundImageCapture: ImageCapture? = null

    init {
        overlayController.attach(
            coroutineScope = viewModelScope,
            interactionBlocked = { _uiState.value.isScreenLocked },
        )
        viewModelScope.launch {
            overlayController.state.collect { overlayState ->
                _uiState.update { it.copy(overlay = overlayState) }
            }
        }
        viewModelScope.launch {
            timeLapseRecorder.state.collect { tlState ->
                _uiState.update { it.copy(timeLapse = tlState) }
            }
        }

        val initialSessionId = savedStateHandle.get<Long>(AppRoute.ARG_SESSION_ID)?.takeIf { it > 0L }
        if (initialSessionId != null) {
            viewModelScope.launch {
                val loaded = sessionRepository.loadSession(initialSessionId) ?: return@launch
                overlayController.restoreFromSession(loaded)
                _uiState.update {
                    it.copy(
                        currentSessionId = loaded.id,
                        currentSessionName = loaded.name,
                        activeTab = if (loaded.grid.mode != GridMode.NONE && loaded.referenceLocalPath == null) {
                            OverlayPanelTab.GRID
                        } else {
                            OverlayPanelTab.OVERLAY
                        },
                    )
                }
            }
        }
    }

    fun onCameraPermissionResult(granted: Boolean) {
        _uiState.update { state ->
            if (state.hasCameraPermission == granted) state
            else state.copy(hasCameraPermission = granted, cameraError = null)
        }
    }

    fun updateTargetRotation(rotation: Int) {
        currentTargetRotation = rotation
        if (previewUseCase.targetRotation != rotation) {
            previewUseCase.targetRotation = rotation
        }
        val capture = boundImageCapture
        if (capture != null && capture.targetRotation != rotation) {
            capture.targetRotation = rotation
        }
    }

    suspend fun bindToCamera(context: Context, lifecycleOwner: LifecycleOwner) {
        try {
            val cameraProvider = ProcessCameraProvider.awaitInstance(context.applicationContext)
            cameraProvider.unbindAll()

            val imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .setTargetRotation(currentTargetRotation)
                .setFlashMode(ImageCapture.FLASH_MODE_OFF)
                .build()

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .apply {
                    setAnalyzer(analysisExecutor) { imageProxy ->
                        processTimeLapseFrame(imageProxy)
                    }
                }

            val camera = try {
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    previewUseCase,
                    imageCapture,
                    imageAnalysis,
                ).also { boundImageCapture = imageCapture }
            } catch (_: Exception) {
                try {
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        previewUseCase,
                        imageCapture,
                    ).also { boundImageCapture = imageCapture }
                } catch (_: Exception) {
                    boundImageCapture = null
                    cameraProvider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        previewUseCase,
                    )
                }
            }

            boundCamera = camera
            _uiState.update {
                it.copy(
                    cameraError = null,
                    hasFlashUnit = camera.cameraInfo.hasFlashUnit(),
                    isFlashlightOn = camera.cameraInfo.torchState.value == TorchState.ON,
                )
            }
            camera.cameraInfo.torchState.observe(lifecycleOwner) { torchState ->
                _uiState.update { it.copy(isFlashlightOn = torchState == TorchState.ON) }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            boundCamera = null
            boundImageCapture = null
            _uiState.update {
                it.copy(
                    cameraError = se.localizedMessage ?: "Camera permission missing",
                    hasFlashUnit = false,
                    isFlashlightOn = false,
                )
            }
        } catch (e: Exception) {
            boundCamera = null
            boundImageCapture = null
            _uiState.update {
                it.copy(
                    cameraError = e.localizedMessage ?: "Unable to start camera",
                    hasFlashUnit = false,
                    isFlashlightOn = false,
                )
            }
        }
    }

    private fun processTimeLapseFrame(imageProxy: ImageProxy) {
        val tlState = timeLapseRecorder.state.value
        val now = System.currentTimeMillis()
        if (!tlState.isRecording ||
            isAppendingTimeLapseFrame ||
            now - lastTimeLapseFrameMs < tlState.intervalMs
        ) {
            imageProxy.close()
            return
        }

        isAppendingTimeLapseFrame = true
        lastTimeLapseFrameMs = now
        val rotation = imageProxy.imageInfo.rotationDegrees
        val bitmap = runCatching {
            val raw = imageProxy.toBitmap()
            val rotated = gallerySaver.rotateAndScaleBitmap(raw, rotation)
            if (rotated !== raw) raw.recycle()
            rotated
        }.getOrNull()
        imageProxy.close()

        if (bitmap == null) {
            isAppendingTimeLapseFrame = false
            return
        }

        viewModelScope.launch {
            try {
                timeLapseRecorder.appendFrame(bitmap)
            } finally {
                bitmap.recycle()
                isAppendingTimeLapseFrame = false
            }
        }
    }

    fun onSaveSnapshot() {
        val state = _uiState.value
        if (state.isScreenLocked || state.isSavingSnapshot) return
        val imageCapture = boundImageCapture ?: run {
            _uiState.update { it.copy(statusMessage = "Unable to capture snapshot") }
            return
        }

        _uiState.update { it.copy(isSavingSnapshot = true) }
        viewModelScope.launch {
            val captured = captureSoloBitmap(imageCapture)
            val uri = if (captured != null) {
                try {
                    gallerySaver.saveSnapshotToGallery(captured, "DrawingBuddy_Solo")
                } finally {
                    captured.recycle()
                }
            } else {
                null
            }
            _uiState.update {
                it.copy(
                    isSavingSnapshot = false,
                    statusMessage = if (uri != null) {
                        "Snapshot saved to Gallery"
                    } else {
                        "Unable to capture snapshot"
                    },
                )
            }
        }
    }

    fun onToggleTimeLapse() {
        val state = _uiState.value
        if (state.isScreenLocked || state.timeLapse.isSaving) return
        viewModelScope.launch {
            if (state.timeLapse.isRecording) {
                val uri = timeLapseRecorder.stopAndSave()
                _uiState.update {
                    it.copy(
                        statusMessage = if (uri != null) {
                            "Time-lapse saved to Gallery"
                        } else {
                            "Unable to record time-lapse"
                        },
                    )
                }
            } else {
                lastTimeLapseFrameMs = 0L
                val started = timeLapseRecorder.start(
                    sampleWidth = previewWidth,
                    sampleHeight = previewHeight,
                    intervalMs = TimeLapseState.DEFAULT_INTERVAL_MS,
                )
                if (!started) {
                    _uiState.update { it.copy(statusMessage = "Unable to record time-lapse") }
                }
            }
        }
    }

    fun onSaveSession(name: String) {
        val state = _uiState.value
        viewModelScope.launch {
            val savedId = sessionRepository.saveSession(
                existingSessionId = state.currentSessionId,
                name = name.ifBlank { defaultSessionName() },
                mode = DrawingSessionMode.SOLO,
                overlay = state.overlay,
                calibration = CalibrationPreferences(),
                thumbnailSource = state.overlay.overviewBitmap,
            )
            _uiState.update {
                it.copy(
                    currentSessionId = savedId,
                    currentSessionName = name.ifBlank { defaultSessionName() },
                    statusMessage = "Session saved",
                )
            }
        }
    }

    fun defaultSessionName(): String =
        _uiState.value.currentSessionName
            ?: "Solo ${SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date())}"

    fun dismissStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    private suspend fun captureSoloBitmap(imageCapture: ImageCapture): Bitmap? {
        val jpegBytesWithRot = suspendCancellableCoroutine<Pair<ByteArray, Int>?> { cont ->
            imageCapture.takePicture(
                captureExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val out = try {
                            val buf = image.planes.firstOrNull()?.buffer
                            if (buf != null) {
                                val bytes = ByteArray(buf.remaining())
                                buf.get(bytes)
                                bytes to image.imageInfo.rotationDegrees
                            } else {
                                null
                            }
                        } finally {
                            image.close()
                        }
                        if (cont.isActive) cont.resume(out)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (cont.isActive) cont.resume(null)
                    }
                },
            )
        } ?: return null

        return withContext(Dispatchers.Default) {
            val (bytes, rot) = jpegBytesWithRot
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val maxDim = max(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
            var sampleSize = 1
            while (maxDim / sampleSize > 2048) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
                ?: return@withContext null
            val rotated = gallerySaver.rotateAndScaleBitmap(decoded, rot)
            if (rotated !== decoded) decoded.recycle()
            val longest = max(rotated.width, rotated.height)
            if (longest > 1920) {
                val scale = 1920f / longest.toFloat()
                Bitmap.createScaledBitmap(
                    rotated,
                    (rotated.width * scale).roundToInt().coerceAtLeast(1),
                    (rotated.height * scale).roundToInt().coerceAtLeast(1),
                    true,
                ).also { scaled ->
                    if (scaled !== rotated) rotated.recycle()
                }
            } else {
                rotated
            }
        }
    }

    fun onToggleFlashlight() {
        val camera = boundCamera ?: return
        if (!camera.cameraInfo.hasFlashUnit() || _uiState.value.isScreenLocked) return
        val nextEnabled = !_uiState.value.isFlashlightOn
        runCatching {
            camera.cameraControl.enableTorch(nextEnabled)
        }
    }

    fun onSetScreenLocked(locked: Boolean) {
        _uiState.update { it.copy(isScreenLocked = locked) }
    }

    fun onSelectTab(tab: OverlayPanelTab) {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            state.copy(activeTab = tab, isPanelExpanded = true)
        }
    }

    fun onTogglePanelExpanded() {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            state.copy(isPanelExpanded = !state.isPanelExpanded)
        }
    }

    fun onImageSelected(uri: Uri) {
        overlayController.onImageSelected(uri) {
            _uiState.update { it.copy(activeTab = OverlayPanelTab.OVERLAY, isPanelExpanded = true) }
        }
    }

    override fun onCleared() {
        if (timeLapseRecorder.state.value.isRecording) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                timeLapseRecorder.cancel()
            }
        }
        overlayController.release()
        boundCamera = null
        boundImageCapture = null
        _surfaceRequest.value = null
        analysisExecutor.shutdown()
        captureExecutor.shutdown()
        super.onCleared()
    }
}

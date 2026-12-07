package com.drawingbuddy.core.webrtc

import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.util.Size
import android.view.Display
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.camera2.interop.applyCamera2InteropAsync
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.lifecycle.LifecycleOwner
import com.drawingbuddy.core.image.NormalizedRect
import com.drawingbuddy.core.image.RegionBitmapLoader
import com.drawingbuddy.core.network.DataChannelMessage.EyeCameraStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.webrtc.SurfaceTextureHelper
import org.webrtc.TextureBufferImpl
import org.webrtc.VideoFrame
import org.webrtc.VideoSource

@Singleton
class CameraXWebRtcCapturer @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val factoryProvider: WebRtcFactoryProvider,
    private val regionBitmapLoader: RegionBitmapLoader,
) {
    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var cameraProvider: ProcessCameraProvider? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var boundCamera: Camera? = null
    private var boundPreview: Preview? = null
    @Volatile private var boundImageCapture: ImageCapture? = null
    private var boundLifecycleOwner: LifecycleOwner? = null
    private var boundVideoSource: VideoSource? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    @Volatile private var currentDisplayRotation: Int = Surface.ROTATION_0
    @Volatile private var previewWidth: Int = 1280
    @Volatile private var previewHeight: Int = 720
    @Volatile private var previewRotationDegrees: Int = 0

    private val _cameraStatus = MutableStateFlow(EyeCameraStatus())
    val cameraStatus: StateFlow<EyeCameraStatus> = _cameraStatus.asStateFlow()

    suspend fun start(
        lifecycleOwner: LifecycleOwner,
        videoSource: VideoSource,
    ) {
        stop()

        val dm = context.getSystemService(DisplayManager::class.java)
        displayManager = dm
        currentDisplayRotation = resolveDisplayRotation(dm)
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != Display.DEFAULT_DISPLAY) return
                val nextRotation = resolveDisplayRotation(displayManager)
                if (nextRotation != currentDisplayRotation) {
                    currentDisplayRotation = nextRotation
                    boundPreview?.targetRotation = nextRotation
                    boundImageCapture?.targetRotation = nextRotation
                }
            }
        }
        displayListener = listener
        runCatching { dm?.registerDisplayListener(listener, mainHandler) }

        val helper = SurfaceTextureHelper.create("EyeCaptureThread", factoryProvider.eglBaseContext)
        surfaceTextureHelper = helper
        boundLifecycleOwner = lifecycleOwner
        boundVideoSource = videoSource

        val initial = EyeCameraStatus()
        _cameraStatus.value = initial
        val (w, h) = resolutionForHeight(initial.resolutionHeight)
        videoSource.adaptOutputFormat(w, h, initial.fps)

        helper.startListening { frame ->
            val rot = frame.rotation
            val buf = frame.buffer
            if (rot != 0 && buf is TextureBufferImpl) {
                val rotMatrix = Matrix().apply {
                    preTranslate(0.5f, 0.5f)
                    preRotate(rot.toFloat())
                    preTranslate(-0.5f, -0.5f)
                }
                val outW = if (rot % 180 != 0) buf.height else buf.width
                val outH = if (rot % 180 != 0) buf.width else buf.height
                val rotatedBuffer = buf.applyTransformMatrix(rotMatrix, outW, outH)
                val uprightFrame = VideoFrame(rotatedBuffer, 0, frame.timestampNs)
                try {
                    videoSource.capturerObserver.onFrameCaptured(uprightFrame)
                } finally {
                    uprightFrame.release()
                }
            } else {
                videoSource.capturerObserver.onFrameCaptured(frame)
            }
        }

        val provider = ProcessCameraProvider.awaitInstance(context.applicationContext)
        cameraProvider = provider

        withContext(Dispatchers.Main) {
            bindPreviewInternal(provider, lifecycleOwner, helper, w, h)
        }
        runCatching { videoSource.capturerObserver.onCapturerStarted(true) }
    }

    suspend fun setZoom(zoomRatio: Float) {
        val camera = boundCamera ?: return
        val status = _cameraStatus.value
        val clamped = zoomRatio.coerceIn(status.minZoomRatio, status.maxZoomRatio)
        withContext(Dispatchers.Main) {
            runCatching { camera.cameraControl.setZoomRatio(clamped) }
        }
        _cameraStatus.update { it.copy(zoomRatio = clamped) }
    }

    suspend fun setTorch(enabled: Boolean) {
        val camera = boundCamera ?: return
        if (!camera.cameraInfo.hasFlashUnit()) return
        withContext(Dispatchers.Main) {
            runCatching { camera.cameraControl.enableTorch(enabled) }
        }
        _cameraStatus.update { it.copy(isTorchOn = enabled) }
    }

    suspend fun setFocusLock(locked: Boolean) {
        val camera = boundCamera ?: return
        withContext(Dispatchers.Main) {
            applyFocusLockToCamera(camera, locked)
        }
        _cameraStatus.update { it.copy(isFocusLocked = locked) }
    }

    suspend fun setExposureLock(locked: Boolean) {
        val camera = boundCamera ?: return
        withContext(Dispatchers.Main) {
            applyExposureLockToCamera(camera, locked)
        }
        _cameraStatus.update { it.copy(isExposureLocked = locked) }
    }

    suspend fun setResolution(height: Int) {
        val normalized = normalizeResolutionHeight(height)
        val current = _cameraStatus.value
        val (w, h) = resolutionForHeight(normalized)
        boundVideoSource?.adaptOutputFormat(w, h, current.fps)

        if (normalized != current.resolutionHeight) {
            _cameraStatus.update { it.copy(resolutionHeight = normalized) }
            val provider = cameraProvider
            val owner = boundLifecycleOwner
            val helper = surfaceTextureHelper
            if (provider != null && owner != null && helper != null) {
                withContext(Dispatchers.Main) {
                    bindPreviewInternal(provider, owner, helper, w, h)
                }
            }
        }
    }

    fun setFps(fps: Int) {
        val clamped = fps.coerceIn(10, 30)
        val current = _cameraStatus.value
        val (w, h) = resolutionForHeight(current.resolutionHeight)
        boundVideoSource?.adaptOutputFormat(w, h, clamped)
        _cameraStatus.update { it.copy(fps = clamped) }
    }

    private fun bindPreviewInternal(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        helper: SurfaceTextureHelper,
        width: Int,
        height: Int,
    ) {
        val targetRotation = resolveDisplayRotation(displayManager).also {
            currentDisplayRotation = it
        }
        val isPortrait = targetRotation == Surface.ROTATION_0 || targetRotation == Surface.ROTATION_180
        val orientedSize = if (isPortrait) {
            Size(minOf(width, height), maxOf(width, height))
        } else {
            Size(maxOf(width, height), minOf(width, height))
        }

        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    orientedSize,
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                ),
            )
            .build()

        val preview = Preview.Builder()
            .setResolutionSelector(resolutionSelector)
            .setTargetRotation(targetRotation)
            .build()
            .apply {
                setSurfaceProvider(captureExecutor) { request ->
                    val res = request.resolution
                    previewWidth = res.width
                    previewHeight = res.height
                    helper.setTextureSize(res.width, res.height)
                    request.setTransformationInfoListener(captureExecutor) { info ->
                        previewRotationDegrees = info.rotationDegrees
                        helper.setFrameRotation(info.rotationDegrees)
                    }
                    val surface = Surface(helper.surfaceTexture)
                    request.provideSurface(surface, captureExecutor) {
                        surface.release()
                    }
                }
            }
        boundPreview = preview

        val captureResolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
            .build()
        val imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(captureResolutionSelector)
            .setTargetRotation(targetRotation)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            .build()

        provider.unbindAll()
        val camera = try {
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                imageCapture,
            ).also {
                boundImageCapture = imageCapture
            }
        } catch (_: Exception) {
            boundImageCapture = null
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
            )
        }
        boundCamera = camera

        val zoomState = camera.cameraInfo.zoomState.value
        _cameraStatus.update {
            it.copy(
                minZoomRatio = zoomState?.minZoomRatio ?: 1f,
                maxZoomRatio = zoomState?.maxZoomRatio ?: 4f,
                zoomRatio = zoomState?.zoomRatio ?: it.zoomRatio,
                hasFlashUnit = camera.cameraInfo.hasFlashUnit(),
                isTorchOn = camera.cameraInfo.torchState.value == TorchState.ON,
            )
        }

        camera.cameraInfo.zoomState.observe(lifecycleOwner) { z ->
            if (z != null) {
                _cameraStatus.update {
                    it.copy(
                        zoomRatio = z.zoomRatio,
                        minZoomRatio = z.minZoomRatio,
                        maxZoomRatio = z.maxZoomRatio,
                    )
                }
            }
        }
        camera.cameraInfo.torchState.observe(lifecycleOwner) { t ->
            _cameraStatus.update { it.copy(isTorchOn = t == TorchState.ON) }
        }

        reapplyControlStates(camera)
    }

    private fun reapplyControlStates(camera: Camera) {
        val s = _cameraStatus.value
        runCatching {
            if (s.zoomRatio != 1f) {
                camera.cameraControl.setZoomRatio(s.zoomRatio.coerceIn(s.minZoomRatio, s.maxZoomRatio))
            }
            if (camera.cameraInfo.hasFlashUnit() && s.isTorchOn) {
                camera.cameraControl.enableTorch(true)
            }
            if (s.isFocusLocked) {
                applyFocusLockToCamera(camera, true)
            }
            if (s.isExposureLocked) {
                applyExposureLockToCamera(camera, true)
            }
        }
    }

    private fun applyFocusLockToCamera(camera: Camera, locked: Boolean) {
        runCatching {
            if (locked) {
                val point = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
                val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                    .disableAutoCancel()
                    .build()
                camera.cameraControl.startFocusAndMetering(action)
            } else {
                camera.cameraControl.cancelFocusAndMetering()
            }
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun applyExposureLockToCamera(camera: Camera, locked: Boolean) {
        runCatching {
            camera.cameraControl.applyCamera2InteropAsync {
                setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, locked)
            }
        }
    }

    suspend fun captureDetailCrop(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        maxDim: Int,
    ): ByteArray? {
        val imageCapture = boundImageCapture ?: return null
        val w = previewWidth.coerceAtLeast(1)
        val h = previewHeight.coerceAtLeast(1)
        val uprightRatio = if (previewRotationDegrees % 180 != 0) {
            Rational(h, w)
        } else {
            Rational(w, h)
        }

        withContext(Dispatchers.Main) {
            runCatching { imageCapture.setCropAspectRatio(uprightRatio) }
        }

        val captured = suspendCancellableCoroutine<CapturedJpegFrame?> { cont ->
            imageCapture.takePicture(
                captureExecutor,
                object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val result = try {
                            val buffer = image.planes.firstOrNull()?.buffer
                            if (buffer != null) {
                                val bytes = ByteArray(buffer.remaining())
                                buffer.get(bytes)
                                CapturedJpegFrame(
                                    jpegBytes = bytes,
                                    cropRect = Rect(image.cropRect),
                                    rotationDegrees = image.imageInfo.rotationDegrees,
                                )
                            } else {
                                null
                            }
                        } catch (_: Exception) {
                            null
                        } finally {
                            image.close()
                        }
                        if (cont.isActive) {
                            cont.resume(result)
                        }
                    }

                    override fun onError(exception: ImageCaptureException) {
                        if (cont.isActive) {
                            cont.resume(null)
                        }
                    }
                },
            )
        } ?: return null

        return regionBitmapLoader.cropJpegBytes(
            jpegBytes = captured.jpegBytes,
            sensorCropRect = captured.cropRect,
            fallbackRotationDegrees = captured.rotationDegrees,
            normalizedCrop = NormalizedRect(
                left = left.coerceIn(0f, 0.98f),
                top = top.coerceIn(0f, 0.98f),
                right = right.coerceIn(0.02f, 1f),
                bottom = bottom.coerceIn(0.02f, 1f),
            ),
            targetMaxPx = maxDim,
        )
    }

    fun stop() {
        displayListener?.let { listener ->
            runCatching { displayManager?.unregisterDisplayListener(listener) }
        }
        displayListener = null
        displayManager = null
        runCatching { boundVideoSource?.capturerObserver?.onCapturerStopped() }
        runCatching { cameraProvider?.unbindAll() }
        cameraProvider = null
        boundCamera = null
        boundPreview = null
        boundImageCapture = null
        boundLifecycleOwner = null
        boundVideoSource = null
        currentDisplayRotation = Surface.ROTATION_0
        previewWidth = 1280
        previewHeight = 720
        previewRotationDegrees = 0
        runCatching { surfaceTextureHelper?.stopListening() }
        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null
        _cameraStatus.value = EyeCameraStatus()
    }

    private fun resolveDisplayRotation(dm: DisplayManager?): Int =
        runCatching { dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation }
            .getOrNull() ?: Surface.ROTATION_0

    private data class CapturedJpegFrame(
        val jpegBytes: ByteArray,
        val cropRect: Rect,
        val rotationDegrees: Int,
    )

    private fun normalizeResolutionHeight(height: Int): Int = when {
        height <= 540 -> 480
        height <= 900 -> 720
        else -> 1080
    }

    private fun resolutionForHeight(height: Int): Pair<Int, Int> = when (height) {
        480 -> 854 to 480
        1080 -> 1920 to 1080
        else -> 1280 to 720
    }
}

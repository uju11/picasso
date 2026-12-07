package com.drawingbuddy.feature.viewer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.drawingbuddy.core.data.AppPreferencesRepository
import com.drawingbuddy.core.data.CalibrationPreferences
import com.drawingbuddy.core.data.DrawingSessionMode
import com.drawingbuddy.core.data.SessionRepository
import com.drawingbuddy.core.image.GridMode
import com.drawingbuddy.core.image.HomographySolver
import com.drawingbuddy.core.image.NormalizedPoint
import com.drawingbuddy.core.image.NormalizedRect
import com.drawingbuddy.core.image.RegionSlice
import com.drawingbuddy.core.image.SurfaceSettings
import com.drawingbuddy.core.media.GallerySaver
import com.drawingbuddy.core.media.TimeLapseRecorder
import com.drawingbuddy.core.media.TimeLapseState
import com.drawingbuddy.core.navigation.AppRoute
import com.drawingbuddy.core.network.DataChannelMessage
import com.drawingbuddy.core.network.DetailCropPacket
import com.drawingbuddy.core.network.KtorSignalingClient
import com.drawingbuddy.core.network.PairingPayload
import com.drawingbuddy.core.network.SignalingMessage
import com.drawingbuddy.core.network.StreamLinkState
import com.drawingbuddy.core.network.WifiSpecifierConnector
import com.drawingbuddy.core.overlay.OverlayController
import com.drawingbuddy.core.overlay.OverlayTransform
import com.drawingbuddy.core.overlay.computeFittedBoxSize
import com.drawingbuddy.core.webrtc.ViewerPeerSession
import com.drawingbuddy.core.webrtc.WebRtcFactoryProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.webrtc.EglBase
import org.webrtc.PeerConnection

@HiltViewModel
class ViewerViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val wifiConnector: WifiSpecifierConnector,
    private val signalingClient: KtorSignalingClient,
    private val peerSession: ViewerPeerSession,
    private val webRtcFactoryProvider: WebRtcFactoryProvider,
    private val homographySolver: HomographySolver,
    private val preferencesRepository: AppPreferencesRepository,
    private val sessionRepository: SessionRepository,
    private val gallerySaver: GallerySaver,
    private val timeLapseRecorder: TimeLapseRecorder,
    val overlayController: OverlayController,
) : ViewModel() {

    private val _uiState = MutableStateFlow(ViewerUiState())
    val uiState: StateFlow<ViewerUiState> = _uiState.asStateFlow()

    private val _scannerSurfaceRequest = MutableStateFlow<SurfaceRequest?>(null)
    val scannerSurfaceRequest: StateFlow<SurfaceRequest?> = _scannerSurfaceRequest.asStateFlow()

    val eglBaseContext: EglBase.Context get() = webRtcFactoryProvider.eglBaseContext

    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val barcodeAnalyzer = BarcodeScannerAnalyzer { payload ->
        onQrScanned(payload)
    }
    private val scannerPreview = Preview.Builder().build().apply {
        setSurfaceProvider { request ->
            _scannerSurfaceRequest.value = request
        }
    }

    fun updateScannerTargetRotation(rotation: Int) {
        if (scannerPreview.targetRotation != rotation) {
            scannerPreview.targetRotation = rotation
        }
    }
    private val imageAnalysis = ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()
        .apply {
            setAnalyzer(analysisExecutor, barcodeAnalyzer)
        }

    private var scannerCameraProvider: ProcessCameraProvider? = null
    private var connectionJob: Job? = null
    private var statsJob: Job? = null
    private var zoomDebounceJob: Job? = null
    private var warpBitmapJob: Job? = null
    private var autoDetailJob: Job? = null
    private var detailTimeoutJob: Job? = null
    private var iceDisconnectedGraceJob: Job? = null
    private var timeLapseLoopJob: Job? = null
    private var lastWsRttHalfMs: Int? = null
    private var wasFrozenBeforeCalibration = false
    private var nextDetailRequestId = 1L
    private var activeDetailRequestId = 0L
    private val pendingDetailRequests = mutableMapOf<Long, PendingDetailMeta>()

    init {
        _uiState.update {
            it.copy(hasLocalNetworkPermission = wifiConnector.hasLocalNetworkPermission())
        }
        overlayController.attach(
            coroutineScope = viewModelScope,
            interactionBlocked = { _uiState.value.isScreenLocked },
        )
        viewModelScope.launch {
            val saved = preferencesRepository.readInitialSettings()
            val corners = saved.calibration.corners
            val computed = if (saved.calibration.isCalibrated) {
                withContext(Dispatchers.Default) { homographySolver.computeHomography(corners) }
            } else {
                null
            }
            _uiState.update { state ->
                if (state.calibration.isEditing || state.currentSessionId != null) return@update state
                state.copy(
                    calibration = state.calibration.copy(
                        isCalibrated = computed != null,
                        corners = corners,
                        editCorners = corners,
                        isEditQuadValid = homographySolver.isValidQuad(corners),
                        inverseHomographyRowMajor = computed?.inverseRowMajor,
                    ),
                )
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
                val corners = loaded.calibration.corners
                val computed = if (loaded.calibration.isCalibrated) {
                    withContext(Dispatchers.Default) { homographySolver.computeHomography(corners) }
                } else {
                    null
                }
                _uiState.update { state ->
                    state.copy(
                        currentSessionId = loaded.id,
                        currentSessionName = loaded.name,
                        activeTab = if (loaded.grid.mode != GridMode.NONE && loaded.referenceLocalPath == null) {
                            ViewerPanelTab.GRID
                        } else {
                            state.activeTab
                        },
                        calibration = state.calibration.copy(
                            isCalibrated = computed != null,
                            corners = corners,
                            editCorners = corners,
                            isEditQuadValid = homographySolver.isValidQuad(corners),
                            inverseHomographyRowMajor = computed?.inverseRowMajor,
                        ),
                    )
                }
                preferencesRepository.saveCalibration(isCalibrated = computed != null, corners = corners)
            }
        }
        viewModelScope.launch {
            overlayController.state.collect { overlayState ->
                val previousSurface = _uiState.value.overlay.surface
                _uiState.update { it.copy(overlay = overlayState) }
                if (previousSurface != overlayState.surface && _uiState.value.calibration.isCalibrated) {
                    refreshWarpedFrozenBitmap()
                }
            }
        }
        viewModelScope.launch {
            peerSession.remoteVideoTrack.collect { track ->
                _uiState.update { it.copy(remoteVideoTrack = track) }
            }
        }
        viewModelScope.launch {
            peerSession.isDataChannelOpen.collect { open ->
                _uiState.update { it.copy(isDataChannelOpen = open) }
            }
        }
        viewModelScope.launch {
            peerSession.eyeCameraStatus.collect { status ->
                _uiState.update { it.copy(eyeCameraStatus = status) }
            }
        }
        viewModelScope.launch {
            peerSession.detailCrops.collect { packet ->
                handleDetailCropReceived(packet)
            }
        }
        viewModelScope.launch {
            peerSession.detailErrors.collect { err ->
                if (err.requestId == activeDetailRequestId) {
                    detailTimeoutJob?.cancel()
                    pendingDetailRequests.remove(err.requestId)
                    _uiState.update {
                        it.copy(
                            isLoadingDetail = false,
                            detailError = err.message,
                        )
                    }
                }
            }
        }
    }

    fun onPermissionsUpdated(hasCamera: Boolean, hasLocalNetwork: Boolean) {
        var shouldResumeConnection: PairingPayload? = null
        _uiState.update { state ->
            val clearedLocalPermIssue = hasLocalNetwork && state.needsLocalNetworkPermission
            if (clearedLocalPermIssue && !state.isScanning && state.pairedPayload != null && connectionJob?.isActive != true) {
                shouldResumeConnection = state.pairedPayload
            }
            if (state.hasCameraPermission == hasCamera &&
                state.hasLocalNetworkPermission == hasLocalNetwork &&
                !clearedLocalPermIssue
            ) {
                state
            } else {
                state.copy(
                    hasCameraPermission = hasCamera,
                    hasLocalNetworkPermission = hasLocalNetwork,
                    needsLocalNetworkPermission = if (hasLocalNetwork) false else state.needsLocalNetworkPermission,
                    errorMessage = if (clearedLocalPermIssue) null else state.errorMessage,
                )
            }
        }
        shouldResumeConnection?.let(::startConnectionLoop)
    }

    suspend fun bindScannerCamera(context: Context, lifecycleOwner: LifecycleOwner) {
        if (!_uiState.value.hasCameraPermission ||
            !_uiState.value.hasLocalNetworkPermission ||
            !_uiState.value.isScanning
        ) {
            return
        }
        try {
            val provider = ProcessCameraProvider.awaitInstance(context.applicationContext)
            scannerCameraProvider = provider
            provider.unbindAll()
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                scannerPreview,
                imageAnalysis,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            _uiState.update {
                it.copy(errorMessage = e.localizedMessage ?: "Unable to start QR scanner")
            }
        }
    }

    fun unbindScannerCamera() {
        runCatching { scannerCameraProvider?.unbindAll() }
        _scannerSurfaceRequest.value = null
    }

    fun onQrScanned(payload: PairingPayload) {
        if (!_uiState.value.isScanning) return
        unbindScannerCamera()
        _uiState.update {
            it.copy(
                isScanning = false,
                needsLocalNetworkPermission = false,
                pairedPayload = payload,
                linkState = StreamLinkState.Connecting,
                statusDetail = "Joining ${payload.ssid}…",
                errorMessage = null,
                latencyMs = null,
            )
        }
        startConnectionLoop(payload)
    }

    fun rescan() {
        stopConnectionResources()
        barcodeAnalyzer.reset()
        _uiState.update {
            it.copy(
                isScanning = true,
                needsLocalNetworkPermission = false,
                linkState = StreamLinkState.Searching,
                statusDetail = null,
                errorMessage = null,
                latencyMs = null,
                pairedPayload = null,
                remoteVideoTrack = null,
                streamTransform = OverlayTransform(),
                isFrozen = false,
                frozenBitmap = null,
                minimapThumbnail = null,
                detailSlice = null,
                isLoadingDetail = false,
                detailError = null,
                isScreenLocked = false,
            )
        }
    }

    // Stream transform, freeze, and minimap controls
    fun onStreamFrameSizeChanged(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        _uiState.update { state ->
            if (state.streamWidth == width && state.streamHeight == height) state
            else state.copy(streamWidth = width, streamHeight = height)
        }
    }

    fun onStreamTransformGesture(
        centroidOffsetFromCenter: Offset,
        pan: Offset,
        zoomChange: Float,
        rotationChangeDegrees: Float,
    ) {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            val current = state.streamTransform
            val newScale = (current.scale * zoomChange).coerceIn(MIN_STREAM_SCALE, MAX_STREAM_SCALE)
            val appliedZoom = if (current.scale > 0f) newScale / current.scale else 1f

            val rad = Math.toRadians(rotationChangeDegrees.toDouble())
            val cosTheta = cos(rad).toFloat()
            val sinTheta = sin(rad).toFloat()

            val dx = current.offsetX - centroidOffsetFromCenter.x
            val dy = current.offsetY - centroidOffsetFromCenter.y
            val rotatedX = (dx * cosTheta - dy * sinTheta) * appliedZoom
            val rotatedY = (dx * sinTheta + dy * cosTheta) * appliedZoom

            val viewport = state.overlay.viewportSize
            val maxPan = max(viewport.width, viewport.height).coerceAtLeast(1080) * newScale
            val newOffsetX = (centroidOffsetFromCenter.x + rotatedX + pan.x).coerceIn(-maxPan, maxPan)
            val newOffsetY = (centroidOffsetFromCenter.y + rotatedY + pan.y).coerceIn(-maxPan, maxPan)
            val newRotation = (current.rotationDegrees + rotationChangeDegrees) % 360f

            state.copy(
                streamTransform = current.copy(
                    offsetX = newOffsetX,
                    offsetY = newOffsetY,
                    scale = newScale,
                    rotationDegrees = newRotation,
                ),
            )
        }
        onStreamViewportChanged()
    }

    fun onResetStreamTransform() {
        autoDetailJob?.cancel()
        detailTimeoutJob?.cancel()
        activeDetailRequestId = 0L
        pendingDetailRequests.clear()
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            state.copy(
                streamTransform = OverlayTransform(),
                detailSlice = null,
                isLoadingDetail = false,
                detailError = null,
            )
        }
    }

    fun onRotateStream90() {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            state.copy(
                streamTransform = state.streamTransform.copy(
                    rotationDegrees = (state.streamTransform.rotationDegrees + 90f) % 360f,
                ),
            )
        }
        onStreamViewportChanged()
    }

    fun onToggleStreamFlip() {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            state.copy(
                streamTransform = state.streamTransform.copy(
                    isFlippedHorizontal = !state.streamTransform.isFlippedHorizontal,
                ),
            )
        }
        onStreamViewportChanged()
    }

    fun onRequestDetailNow() {
        autoDetailJob?.cancel()
        sendDetailRequest(allowFullFrameFallback = true)
    }

    fun onDismissDetail() {
        autoDetailJob?.cancel()
        detailTimeoutJob?.cancel()
        activeDetailRequestId = 0L
        pendingDetailRequests.clear()
        _uiState.update { state ->
            state.copy(
                detailSlice = null,
                isLoadingDetail = false,
                detailError = null,
            )
        }
    }

    private fun onStreamViewportChanged() {
        val state = _uiState.value
        val scale = state.streamTransform.scale
        if (scale < DETAIL_CLEAR_THRESHOLD) {
            autoDetailJob?.cancel()
            detailTimeoutJob?.cancel()
            activeDetailRequestId = 0L
            pendingDetailRequests.clear()
            if (state.detailSlice != null || state.isLoadingDetail || state.detailError != null) {
                _uiState.update {
                    it.copy(detailSlice = null, isLoadingDetail = false, detailError = null)
                }
            }
            return
        }
        if (scale >= DETAIL_ZOOM_THRESHOLD &&
            !state.calibration.isEditing &&
            !state.isScanning &&
            state.isDataChannelOpen
        ) {
            autoDetailJob?.cancel()
            autoDetailJob = viewModelScope.launch {
                delay(AUTO_DETAIL_IDLE_MS)
                sendDetailRequest(allowFullFrameFallback = false)
            }
        }
    }

    private fun sendDetailRequest(allowFullFrameFallback: Boolean) {
        val state = _uiState.value
        if (state.isScreenLocked ||
            state.isScanning ||
            state.calibration.isEditing ||
            !state.isDataChannelOpen
        ) {
            return
        }

        val viewport = state.overlay.viewportSize
        val isCalibrated = state.calibration.isCalibrated
        val targetW = if (isCalibrated && state.overlay.surface.matchSurfaceAspect && state.overlay.surface.isValid) {
            state.overlay.surface.width.roundToInt().coerceAtLeast(10)
        } else {
            state.streamWidth
        }
        val targetH = if (isCalibrated && state.overlay.surface.matchSurfaceAspect && state.overlay.surface.isValid) {
            state.overlay.surface.height.roundToInt().coerceAtLeast(10)
        } else {
            state.streamHeight
        }

        val visibleBoxRect = computeVisibleBoxNormalizedRect(
            contentWidth = targetW,
            contentHeight = targetH,
            viewport = viewport,
            transform = state.streamTransform,
        ) ?: if (allowFullFrameFallback) NormalizedRect.FULL else return

        val invH = state.calibration.inverseHomographyRowMajor
        val targetAspect = resolveTargetAspectRatio(
            surface = state.overlay.surface,
            streamWidth = state.streamWidth,
            streamHeight = state.streamHeight,
        )
        val (eyeRect, meta) = if (isCalibrated && invH != null) {
            val paddedSurface = padNormalizedRect(visibleBoxRect, padFraction = 0.03f)
            val rawEyeRect = homographySolver.mapCalibratedRectToRawStream(
                visibleSurfaceRect = paddedSurface,
                inverseHomographyRowMajor = invH,
                paddingFraction = 0.04f,
            )
            rawEyeRect to PendingDetailMeta(
                surfaceRect = paddedSurface,
                targetAspect = targetAspect,
                invH = invH.copyOf(),
            )
        } else {
            val paddedEye = padNormalizedRect(visibleBoxRect, padFraction = 0.06f)
            paddedEye to PendingDetailMeta(
                surfaceRect = null,
                targetAspect = targetAspect,
                invH = null,
            )
        }

        val requestId = nextDetailRequestId++
        activeDetailRequestId = requestId
        pendingDetailRequests[requestId] = meta
        _uiState.update { it.copy(isLoadingDetail = true, detailError = null) }

        val sent = peerSession.sendControlCommand(
            DataChannelMessage.RequestDetail(
                requestId = requestId,
                left = eyeRect.left,
                top = eyeRect.top,
                right = eyeRect.right,
                bottom = eyeRect.bottom,
                maxDim = DETAIL_MAX_DIM_PX,
            ),
        )
        if (!sent) {
            pendingDetailRequests.remove(requestId)
            activeDetailRequestId = 0L
            _uiState.update { it.copy(isLoadingDetail = false) }
            return
        }

        detailTimeoutJob?.cancel()
        detailTimeoutJob = viewModelScope.launch {
            delay(DETAIL_TIMEOUT_MS)
            if (activeDetailRequestId == requestId) {
                pendingDetailRequests.remove(requestId)
                activeDetailRequestId = 0L
                _uiState.update { it.copy(isLoadingDetail = false) }
            }
        }
    }

    private fun handleDetailCropReceived(packet: DetailCropPacket) {
        val meta = pendingDetailRequests.remove(packet.requestId)
        if (packet.requestId != activeDetailRequestId || meta == null) return
        detailTimeoutJob?.cancel()

        viewModelScope.launch {
            val rawCrop = withContext(Dispatchers.Default) {
                BitmapFactory.decodeByteArray(packet.jpegBytes, 0, packet.jpegBytes.size)
            }
            if (rawCrop == null) {
                if (activeDetailRequestId == packet.requestId) {
                    _uiState.update { it.copy(isLoadingDetail = false) }
                }
                return@launch
            }

            val finalSlice = if (meta.surfaceRect != null && meta.invH != null) {
                val warped = homographySolver.warpDetailCropToCalibratedPatch(
                    cropBitmap = rawCrop,
                    rawCropRect = packet.rect,
                    visibleSurfaceRect = meta.surfaceRect,
                    inverseHomographyRowMajor = meta.invH,
                    targetSurfaceAspect = meta.targetAspect,
                )
                if (warped !== rawCrop) {
                    rawCrop.recycle()
                }
                RegionSlice(warped, meta.surfaceRect)
            } else {
                RegionSlice(rawCrop, packet.rect)
            }

            if (activeDetailRequestId == packet.requestId && !_uiState.value.calibration.isEditing) {
                _uiState.update {
                    it.copy(
                        detailSlice = finalSlice,
                        isLoadingDetail = false,
                        detailError = null,
                    )
                }
            } else if (finalSlice.bitmap != _uiState.value.detailSlice?.bitmap) {
                finalSlice.bitmap.recycle()
            }
        }
    }

    private fun computeVisibleBoxNormalizedRect(
        contentWidth: Int,
        contentHeight: Int,
        viewport: IntSize,
        transform: OverlayTransform,
    ): NormalizedRect? {
        val baseSize = computeFittedBoxSize(
            contentWidth = contentWidth,
            contentHeight = contentHeight,
            viewport = viewport,
            fillFraction = 1f,
        )
        if (baseSize.width <= 0f || baseSize.height <= 0f || transform.scale <= 0f) return null

        val halfVw = viewport.width / 2f
        val halfVh = viewport.height / 2f
        val rad = Math.toRadians(-transform.rotationDegrees.toDouble())
        val cosInv = cos(rad).toFloat()
        val sinInv = sin(rad).toFloat()
        val flipSign = if (transform.isFlippedHorizontal) -1f else 1f

        val corners = arrayOf(
            Offset(0f, 0f),
            Offset(viewport.width.toFloat(), 0f),
            Offset(0f, viewport.height.toFloat()),
            Offset(viewport.width.toFloat(), viewport.height.toFloat()),
        )

        var minU = Float.POSITIVE_INFINITY
        var minV = Float.POSITIVE_INFINITY
        var maxU = Float.NEGATIVE_INFINITY
        var maxV = Float.NEGATIVE_INFINITY

        for (corner in corners) {
            val sx = corner.x - halfVw - transform.offsetX
            val sy = corner.y - halfVh - transform.offsetY
            val rx = sx * cosInv - sy * sinInv
            val ry = sx * sinInv + sy * cosInv
            val localX = (rx / transform.scale) * flipSign
            val localY = ry / transform.scale
            val u = (localX + baseSize.width / 2f) / baseSize.width
            val v = (localY + baseSize.height / 2f) / baseSize.height
            minU = min(minU, u)
            minV = min(minV, v)
            maxU = max(maxU, u)
            maxV = max(maxV, v)
        }

        val left = minU.coerceIn(0f, 1f)
        val top = minV.coerceIn(0f, 1f)
        val right = maxU.coerceIn(0f, 1f)
        val bottom = maxV.coerceIn(0f, 1f)
        if (right - left <= 0.02f || bottom - top <= 0.02f) return null
        return NormalizedRect(left = left, top = top, right = right, bottom = bottom)
    }

    private fun padNormalizedRect(rect: NormalizedRect, padFraction: Float): NormalizedRect {
        val padU = rect.width * padFraction
        val padV = rect.height * padFraction
        val left = (rect.left - padU).coerceIn(0f, 0.96f)
        val top = (rect.top - padV).coerceIn(0f, 0.96f)
        val right = (rect.right + padU).coerceIn((left + 0.04f).coerceAtMost(1f), 1f)
        val bottom = (rect.bottom + padV).coerceIn((top + 0.04f).coerceAtMost(1f), 1f)
        return NormalizedRect(left = left, top = top, right = right, bottom = bottom)
    }

    fun onToggleFreeze() {
        var nextFrozen = false
        _uiState.update { state ->
            if (state.isScreenLocked || state.calibration.isEditing) return@update state
            nextFrozen = !state.isFrozen
            state.copy(
                isFrozen = nextFrozen,
                frozenBitmap = if (nextFrozen) state.frozenBitmap else null,
                calibration = state.calibration.copy(
                    warpedFrozenBitmap = if (nextFrozen) state.calibration.warpedFrozenBitmap else null,
                ),
            )
        }
        if (!nextFrozen) {
            warpBitmapJob?.cancel()
        }
    }

    fun onFreezeFrameCaptured(bitmap: Bitmap) {
        _uiState.update { state ->
            if (state.isFrozen) state.copy(frozenBitmap = bitmap) else state
        }
        val state = _uiState.value
        if (state.isFrozen && state.calibration.isCalibrated && !state.calibration.isEditing) {
            refreshWarpedFrozenBitmap()
        }
    }

    fun onEnterCalibration() {
        val current = _uiState.value
        if (current.isScreenLocked || current.isScanning) return
        if (current.calibration.isEditing) {
            onCancelCalibration()
            return
        }
        autoDetailJob?.cancel()
        detailTimeoutJob?.cancel()
        activeDetailRequestId = 0L
        pendingDetailRequests.clear()
        wasFrozenBeforeCalibration = current.isFrozen
        val seedCorners = current.calibration.corners.takeIf { it.size == 4 }
            ?: HomographySolver.DEFAULT_CORNERS
        _uiState.update { state ->
            state.copy(
                isFrozen = true,
                detailSlice = null,
                isLoadingDetail = false,
                detailError = null,
                streamTransform = OverlayTransform(),
                calibration = state.calibration.copy(
                    isEditing = true,
                    editCorners = seedCorners,
                    isEditQuadValid = homographySolver.isValidQuad(seedCorners),
                ),
            )
        }
    }

    fun onCalibrationCornerMoved(index: Int, deltaNormalized: Offset) {
        _uiState.update { state ->
            val cal = state.calibration
            if (!cal.isEditing || index !in 0..3) return@update state
            val old = cal.editCorners[index]
            val updatedPoint = NormalizedPoint(
                x = (old.x + deltaNormalized.x).coerceIn(0f, 1f),
                y = (old.y + deltaNormalized.y).coerceIn(0f, 1f),
            )
            val updated = cal.editCorners.toMutableList().apply { set(index, updatedPoint) }
            state.copy(
                calibration = cal.copy(
                    editCorners = updated,
                    isEditQuadValid = homographySolver.isValidQuad(updated),
                ),
            )
        }
    }

    fun onApplyCalibration() {
        val state = _uiState.value
        val corners = state.calibration.editCorners
        if (state.isScreenLocked || !state.calibration.isEditing || !homographySolver.isValidQuad(corners)) {
            return
        }
        viewModelScope.launch {
            val computed = withContext(Dispatchers.Default) {
                homographySolver.computeHomography(corners)
            } ?: return@launch

            val keepFrozen = wasFrozenBeforeCalibration || _uiState.value.remoteVideoTrack == null
            _uiState.update { current ->
                current.copy(
                    isFrozen = keepFrozen,
                    frozenBitmap = if (keepFrozen) current.frozenBitmap else null,
                    streamTransform = OverlayTransform(),
                    calibration = current.calibration.copy(
                        isEditing = false,
                        isCalibrated = true,
                        corners = corners,
                        editCorners = corners,
                        isEditQuadValid = true,
                        inverseHomographyRowMajor = computed.inverseRowMajor,
                        warpedFrozenBitmap = if (keepFrozen) current.calibration.warpedFrozenBitmap else null,
                    ),
                )
            }
            preferencesRepository.saveCalibration(isCalibrated = true, corners = corners)
            if (keepFrozen) {
                refreshWarpedFrozenBitmap()
            }
        }
    }

    fun onCancelCalibration() {
        val current = _uiState.value
        if (!current.calibration.isEditing) return
        val keepFrozen = wasFrozenBeforeCalibration || current.remoteVideoTrack == null
        _uiState.update { state ->
            state.copy(
                isFrozen = keepFrozen,
                frozenBitmap = if (keepFrozen) state.frozenBitmap else null,
                calibration = state.calibration.copy(
                    isEditing = false,
                    editCorners = state.calibration.corners,
                    isEditQuadValid = homographySolver.isValidQuad(state.calibration.corners),
                    warpedFrozenBitmap = if (keepFrozen) state.calibration.warpedFrozenBitmap else null,
                ),
            )
        }
        if (keepFrozen && _uiState.value.calibration.isCalibrated) {
            refreshWarpedFrozenBitmap()
        }
    }

    fun onResetCalibration() {
        warpBitmapJob?.cancel()
        autoDetailJob?.cancel()
        detailTimeoutJob?.cancel()
        activeDetailRequestId = 0L
        pendingDetailRequests.clear()
        val defaults = HomographySolver.DEFAULT_CORNERS
        val keepFrozen = if (_uiState.value.calibration.isEditing) {
            wasFrozenBeforeCalibration || _uiState.value.remoteVideoTrack == null
        } else {
            _uiState.value.isFrozen
        }
        _uiState.update { state ->
            state.copy(
                isFrozen = keepFrozen,
                frozenBitmap = if (keepFrozen) state.frozenBitmap else null,
                streamTransform = OverlayTransform(),
                calibration = CalibrationUiState(
                    isEditing = false,
                    isCalibrated = false,
                    corners = defaults,
                    editCorners = defaults,
                    isEditQuadValid = true,
                    inverseHomographyRowMajor = null,
                    warpedFrozenBitmap = null,
                ),
            )
        }
        preferencesRepository.saveCalibration(isCalibrated = false, corners = defaults)
    }

    private fun refreshWarpedFrozenBitmap() {
        val current = _uiState.value
        val source = current.frozenBitmap ?: return
        val cal = current.calibration
        if (!cal.isCalibrated || cal.isEditing) return

        val targetAspect = resolveTargetAspectRatio(
            surface = current.overlay.surface,
            streamWidth = current.streamWidth,
            streamHeight = current.streamHeight,
        )
        warpBitmapJob?.cancel()
        warpBitmapJob = viewModelScope.launch {
            val warped = homographySolver.warpBitmap(
                source = source,
                corners = cal.corners,
                targetAspect = targetAspect,
            )
            _uiState.update { state ->
                if (state.isFrozen && state.calibration.isCalibrated && !state.calibration.isEditing &&
                    state.frozenBitmap === source
                ) {
                    state.copy(
                        calibration = state.calibration.copy(warpedFrozenBitmap = warped),
                    )
                } else {
                    state
                }
            }
        }
    }

    private fun resolveTargetAspectRatio(
        surface: SurfaceSettings,
        streamWidth: Int,
        streamHeight: Int,
    ): Float = if (surface.matchSurfaceAspect && surface.isValid) {
        surface.aspectRatio
    } else {
        (streamWidth.toFloat() / streamHeight.coerceAtLeast(1).toFloat()).coerceIn(0.25f, 4f)
    }

    fun onMinimapThumbnailCaptured(bitmap: Bitmap) {
        _uiState.update { it.copy(minimapThumbnail = bitmap) }
    }

    // Overlay integration & panel controls
    fun onImageSelected(uri: Uri) {
        overlayController.onImageSelected(uri) {
            _uiState.update {
                it.copy(
                    activeTab = ViewerPanelTab.OVERLAY,
                    gestureTarget = ViewerGestureTarget.OVERLAY,
                    isPanelExpanded = true,
                )
            }
        }
    }

    fun onSelectTab(tab: ViewerPanelTab) {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            val nextTarget = when (tab) {
                ViewerPanelTab.STREAM -> ViewerGestureTarget.STREAM
                ViewerPanelTab.OVERLAY -> ViewerGestureTarget.OVERLAY
                else -> state.gestureTarget
            }
            state.copy(
                activeTab = tab,
                gestureTarget = nextTarget,
                isPanelExpanded = true,
            )
        }
    }

    fun onTogglePanelExpanded() {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            state.copy(isPanelExpanded = !state.isPanelExpanded)
        }
    }

    fun onSelectGestureTarget(target: ViewerGestureTarget) {
        _uiState.update { state ->
            if (state.isScreenLocked) return@update state
            state.copy(gestureTarget = target)
        }
    }

    fun onSetScreenLocked(locked: Boolean) {
        _uiState.update { it.copy(isScreenLocked = locked) }
    }

    // Remote Eye controls over WebRTC DataChannel
    fun onRemoteZoomChanged(zoomRatio: Float) {
        val status = _uiState.value.eyeCameraStatus
        val clamped = zoomRatio.coerceIn(status.minZoomRatio, status.maxZoomRatio)
        _uiState.update {
            if (it.isScreenLocked) return@update it
            it.copy(eyeCameraStatus = it.eyeCameraStatus.copy(zoomRatio = clamped))
        }
        zoomDebounceJob?.cancel()
        zoomDebounceJob = viewModelScope.launch {
            delay(40L)
            peerSession.sendControlCommand(DataChannelMessage.SetZoom(clamped))
        }
    }

    fun onRemoteToggleFocusLock() {
        val next = !_uiState.value.eyeCameraStatus.isFocusLocked
        _uiState.update {
            if (it.isScreenLocked) return@update it
            it.copy(eyeCameraStatus = it.eyeCameraStatus.copy(isFocusLocked = next))
        }
        peerSession.sendControlCommand(DataChannelMessage.SetFocusLock(next))
    }

    fun onRemoteToggleExposureLock() {
        val next = !_uiState.value.eyeCameraStatus.isExposureLocked
        _uiState.update {
            if (it.isScreenLocked) return@update it
            it.copy(eyeCameraStatus = it.eyeCameraStatus.copy(isExposureLocked = next))
        }
        peerSession.sendControlCommand(DataChannelMessage.SetExposureLock(next))
    }

    fun onRemoteToggleTorch() {
        val status = _uiState.value.eyeCameraStatus
        if (!status.hasFlashUnit) return
        val next = !status.isTorchOn
        _uiState.update {
            if (it.isScreenLocked) return@update it
            it.copy(eyeCameraStatus = it.eyeCameraStatus.copy(isTorchOn = next))
        }
        peerSession.sendControlCommand(DataChannelMessage.SetTorch(next))
    }

    fun onRemoteResolutionSelected(height: Int) {
        _uiState.update {
            if (it.isScreenLocked) return@update it
            it.copy(eyeCameraStatus = it.eyeCameraStatus.copy(resolutionHeight = height))
        }
        peerSession.sendControlCommand(DataChannelMessage.SetResolution(height))
    }

    fun onRemoteFpsSelected(fps: Int) {
        _uiState.update {
            if (it.isScreenLocked) return@update it
            it.copy(eyeCameraStatus = it.eyeCameraStatus.copy(fps = fps))
        }
        peerSession.sendControlCommand(DataChannelMessage.SetFps(fps))
    }

    fun onReconnectNow() {
        val payload = _uiState.value.pairedPayload ?: return
        if (_uiState.value.isScanning) return
        wifiConnector.disconnect()
        startConnectionLoop(payload)
    }

    fun onSaveSnapshot(captureLiveFrame: () -> Bitmap?) {
        val state = _uiState.value
        if (state.isScreenLocked || state.isSavingSnapshot) return
        val baseFrame = captureLiveFrame()
            ?: (if (state.calibration.isCalibrated) state.calibration.warpedFrozenBitmap else state.frozenBitmap)
            ?: state.frozenBitmap
        if (baseFrame == null) {
            _uiState.update { it.copy(statusMessage = "Unable to capture snapshot") }
            return
        }

        val detail = state.detailSlice
        _uiState.update { it.copy(isSavingSnapshot = true) }
        viewModelScope.launch {
            val composited = withContext(Dispatchers.Default) {
                gallerySaver.compositeDetailOverFrame(baseFrame, detail)
            }
            val uri = try {
                gallerySaver.saveSnapshotToGallery(composited, "DrawingBuddy_Viewer")
            } finally {
                if (composited !== baseFrame) composited.recycle()
            }
            _uiState.update {
                it.copy(
                    isSavingSnapshot = false,
                    statusMessage = if (uri != null) "Snapshot saved to Gallery" else "Unable to capture snapshot",
                )
            }
        }
    }

    fun onToggleTimeLapse(captureLiveFrame: () -> Bitmap?) {
        val state = _uiState.value
        if (state.isScreenLocked || state.timeLapse.isSaving) return
        if (state.timeLapse.isRecording) {
            timeLapseLoopJob?.cancel()
            timeLapseLoopJob = null
            viewModelScope.launch {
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
            }
            return
        }

        val seedFrame = captureLiveFrame()
            ?: (if (state.calibration.isCalibrated) state.calibration.warpedFrozenBitmap else state.frozenBitmap)
            ?: state.frozenBitmap
        if (seedFrame == null) {
            _uiState.update { it.copy(statusMessage = "Unable to record time-lapse") }
            return
        }

        timeLapseLoopJob?.cancel()
        timeLapseLoopJob = viewModelScope.launch {
            val started = timeLapseRecorder.start(
                sampleWidth = seedFrame.width,
                sampleHeight = seedFrame.height,
                intervalMs = TimeLapseState.DEFAULT_INTERVAL_MS,
            )
            if (!started) {
                _uiState.update { it.copy(statusMessage = "Unable to record time-lapse") }
                return@launch
            }

            while (isActive && timeLapseRecorder.state.value.isRecording) {
                val currentState = _uiState.value
                val grabbed = withContext(Dispatchers.Main.immediate) {
                    captureLiveFrame()
                }
                val frame = grabbed
                    ?: (if (currentState.calibration.isCalibrated) currentState.calibration.warpedFrozenBitmap else currentState.frozenBitmap)
                    ?: currentState.frozenBitmap
                if (frame != null) {
                    val composited = withContext(Dispatchers.Default) {
                        gallerySaver.compositeDetailOverFrame(frame, currentState.detailSlice)
                    }
                    try {
                        timeLapseRecorder.appendFrame(composited)
                    } finally {
                        if (composited !== frame) composited.recycle()
                    }
                }
                delay(TimeLapseState.DEFAULT_INTERVAL_MS)
            }
        }
    }

    fun onSaveSession(name: String, previewBitmap: Bitmap?) {
        val state = _uiState.value
        val resolvedName = name.ifBlank { defaultSessionName() }
        val thumbSource = previewBitmap
            ?: (if (state.calibration.isCalibrated) state.calibration.warpedFrozenBitmap else state.frozenBitmap)
            ?: state.frozenBitmap
            ?: state.minimapThumbnail
            ?: state.overlay.overviewBitmap

        viewModelScope.launch {
            val savedId = sessionRepository.saveSession(
                existingSessionId = state.currentSessionId,
                name = resolvedName,
                mode = DrawingSessionMode.VIEWER,
                overlay = state.overlay,
                calibration = CalibrationPreferences(
                    isCalibrated = state.calibration.isCalibrated,
                    corners = state.calibration.corners,
                ),
                thumbnailSource = thumbSource,
            )
            _uiState.update {
                it.copy(
                    currentSessionId = savedId,
                    currentSessionName = resolvedName,
                    statusMessage = "Session saved",
                )
            }
        }
    }

    fun defaultSessionName(): String =
        _uiState.value.currentSessionName
            ?: "Viewer ${SimpleDateFormat("MMM d HH:mm", Locale.US).format(Date())}"

    fun dismissStatusMessage() {
        _uiState.update { it.copy(statusMessage = null) }
    }

    @Volatile private var connectionLoopGeneration = 0L

    private fun startConnectionLoop(payload: PairingPayload) {
        val loopGen = ++connectionLoopGeneration
        connectionJob?.cancel()
        connectionJob = viewModelScope.launch {
            if (!wifiConnector.hasLocalNetworkPermission()) {
                _uiState.update {
                    it.copy(
                        linkState = StreamLinkState.Connecting,
                        hasLocalNetworkPermission = false,
                        needsLocalNetworkPermission = true,
                        statusDetail = null,
                        errorMessage = "Android 17 requires Local network (Nearby devices) permission so Viewer can reach Eye over the local Wi-Fi hotspot.",
                    )
                }
                return@launch
            }
            var attempt = 0
            while (isActive && loopGen == connectionLoopGeneration) {
                attempt += 1
                val isRetry = attempt > 1
                _uiState.update {
                    it.copy(
                        linkState = if (isRetry) StreamLinkState.Reconnecting else StreamLinkState.Connecting,
                        statusDetail = "Approve Wi-Fi prompt to join ${payload.ssid}…",
                    )
                }

                var wifiLostOrFailed = false
                val isPeerLive = java.util.concurrent.atomic.AtomicBoolean(false)
                val peerEndedSignal = kotlinx.coroutines.CompletableDeferred<Unit>()

                try {
                    val hotspotLink = try {
                        wifiConnector.ensureConnected(
                            ssid = payload.ssid,
                            password = payload.password,
                            wpa3 = payload.wpa3,
                            onNetworkLost = {
                                if (loopGen == connectionLoopGeneration && connectionJob?.isActive == true) {
                                    wifiLostOrFailed = true
                                    iceDisconnectedGraceJob?.cancel()
                                    _uiState.update {
                                        it.copy(
                                            linkState = StreamLinkState.Reconnecting,
                                            statusDetail = "Wi-Fi link lost, reconnecting…",
                                            latencyMs = null,
                                        )
                                    }
                                    peerEndedSignal.complete(Unit)
                                    viewModelScope.launch { signalingClient.disconnect() }
                                }
                            },
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (wifiErr: Exception) {
                        wifiLostOrFailed = true
                        throw wifiErr
                    }

                    if (!isActive || loopGen != connectionLoopGeneration) break

                    val targetHostPreview = hotspotLink.gatewayIpv4
                        ?.takeIf { it != payload.ip }
                        ?.let { "${payload.ip} / $it" }
                        ?: payload.ip

                    _uiState.update {
                        it.copy(
                            linkState = if (isRetry) StreamLinkState.Reconnecting else StreamLinkState.Connecting,
                            statusDetail = "Connecting to $targetHostPreview:${payload.port}…",
                            errorMessage = null,
                        )
                    }

                    peerSession.initialize(
                        onIceCandidate = { candidate ->
                            if (loopGen == connectionLoopGeneration) {
                                signalingClient.send(
                                    SignalingMessage(
                                        type = "ice",
                                        sdpMid = candidate.sdpMid,
                                        sdpMLineIndex = candidate.sdpMLineIndex,
                                        candidate = candidate.sdp,
                                    ),
                                )
                            }
                        },
                        onIceStateChanged = { iceState ->
                            if (loopGen != connectionLoopGeneration) return@initialize
                            when (iceState) {
                                PeerConnection.IceConnectionState.CHECKING -> {
                                    iceDisconnectedGraceJob?.cancel()
                                    _uiState.update {
                                        it.copy(
                                            linkState = StreamLinkState.Connecting,
                                            statusDetail = "Establishing video stream…",
                                        )
                                    }
                                }
                                PeerConnection.IceConnectionState.CONNECTED,
                                PeerConnection.IceConnectionState.COMPLETED -> {
                                    iceDisconnectedGraceJob?.cancel()
                                    isPeerLive.set(true)
                                    attempt = 1
                                    _uiState.update {
                                        it.copy(
                                            linkState = StreamLinkState.Live,
                                            statusDetail = null,
                                            errorMessage = null,
                                        )
                                    }
                                }
                                PeerConnection.IceConnectionState.DISCONNECTED -> {
                                    if (connectionJob?.isActive == true && !_uiState.value.isScanning) {
                                        _uiState.update {
                                            it.copy(
                                                linkState = StreamLinkState.Reconnecting,
                                                statusDetail = "Signal hiccup, recovering…",
                                                latencyMs = null,
                                            )
                                        }
                                        iceDisconnectedGraceJob?.cancel()
                                        iceDisconnectedGraceJob = viewModelScope.launch {
                                            delay(6000L)
                                            if (loopGen == connectionLoopGeneration &&
                                                _uiState.value.linkState == StreamLinkState.Reconnecting
                                            ) {
                                                isPeerLive.set(false)
                                                peerEndedSignal.complete(Unit)
                                                signalingClient.disconnect()
                                            }
                                        }
                                    }
                                }
                                PeerConnection.IceConnectionState.FAILED,
                                PeerConnection.IceConnectionState.CLOSED -> {
                                    iceDisconnectedGraceJob?.cancel()
                                    isPeerLive.set(false)
                                    if (connectionJob?.isActive == true && !_uiState.value.isScanning) {
                                        _uiState.update {
                                            it.copy(
                                                linkState = StreamLinkState.Reconnecting,
                                                statusDetail = "Stream interrupted, reconnecting…",
                                                latencyMs = null,
                                            )
                                        }
                                        peerEndedSignal.complete(Unit)
                                        viewModelScope.launch { signalingClient.disconnect() }
                                    }
                                }
                                else -> Unit
                            }
                        },
                    )

                    startStatsLoop()

                    val signalingQueue = kotlinx.coroutines.channels.Channel<SignalingMessage>(
                        capacity = kotlinx.coroutines.channels.Channel.UNLIMITED,
                    )
                    var signalingError: Throwable? = null
                    val signalingProcessor = launch {
                        for (msg in signalingQueue) {
                            try {
                                handleIncomingSignaling(msg)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                signalingError = t
                                signalingClient.disconnect()
                                break
                            }
                        }
                    }

                    try {
                        wifiConnector.rebindProcessToActiveNetwork()
                        signalingClient.connectAndListen(
                            payload = payload,
                            network = hotspotLink.network,
                            gatewayIpv4 = hotspotLink.gatewayIpv4,
                            onAuthenticated = {
                                if (loopGen == connectionLoopGeneration) {
                                    _uiState.update {
                                        it.copy(
                                            linkState = StreamLinkState.Connecting,
                                            statusDetail = "Waiting for Eye offer…",
                                        )
                                    }
                                }
                            },
                            onMessage = { msg ->
                                if (loopGen == connectionLoopGeneration) {
                                    signalingQueue.trySend(msg)
                                }
                            },
                            onPingRttMs = { rttMs ->
                                if (loopGen == connectionLoopGeneration) {
                                    lastWsRttHalfMs = (rttMs / 2).coerceAtLeast(1)
                                }
                            },
                        )
                        signalingError?.let { throw it }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (err: Exception) {
                        val effectiveErr = signalingError ?: err
                        if (!isPeerLive.get()) throw effectiveErr
                    } finally {
                        signalingQueue.close()
                        signalingProcessor.cancel()
                    }

                    // If signaling WS closed after WebRTC media became live, keep streaming
                    // without disturbing VideoTrack until ICE actually fails or Wi-Fi drops.
                    if (isPeerLive.get() && !wifiLostOrFailed && isActive && !_uiState.value.isScanning) {
                        peerEndedSignal.await()
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (loopGen == connectionLoopGeneration) {
                        _uiState.update {
                            it.copy(
                                errorMessage = e.localizedMessage ?: "Connection failed",
                            )
                        }
                    }
                } finally {
                    if (loopGen == connectionLoopGeneration) {
                        iceDisconnectedGraceJob?.cancel()
                        statsJob?.cancel()
                        statsJob = null
                        peerSession.close()
                        signalingClient.disconnect()
                        if (wifiLostOrFailed || _uiState.value.isScanning || !isActive) {
                            wifiConnector.disconnect()
                        }
                    }
                }

                if (!isActive || _uiState.value.isScanning || loopGen != connectionLoopGeneration) break

                val backoffMs = when {
                    attempt <= 1 -> 1500L
                    attempt == 2 -> 2500L
                    else -> 4000L
                }
                _uiState.update {
                    it.copy(
                        linkState = StreamLinkState.Reconnecting,
                        statusDetail = "Reconnecting…",
                        latencyMs = null,
                    )
                }
                delay(backoffMs)
            }
        }
    }

    private suspend fun handleIncomingSignaling(message: SignalingMessage) {
        when (message.type) {
            "offer" -> {
                val offerSdp = message.sdp ?: return
                val answer = peerSession.handleOfferAndCreateAnswer(offerSdp)
                signalingClient.send(
                    SignalingMessage(
                        type = "answer",
                        sdp = answer.description,
                    ),
                )
            }
            "ice" -> {
                peerSession.handleRemoteIce(message)
            }
        }
    }

    private fun startStatsLoop() {
        statsJob?.cancel()
        statsJob = viewModelScope.launch {
            while (isActive) {
                delay(1000L)
                val webrtcLatency = peerSession.sampleLatencyMs()
                val effective = webrtcLatency ?: lastWsRttHalfMs
                if (_uiState.value.linkState == StreamLinkState.Live && effective != null) {
                    _uiState.update { it.copy(latencyMs = effective) }
                }
            }
        }
    }

    private fun stopConnectionResources() {
        connectionLoopGeneration += 1
        connectionJob?.cancel()
        connectionJob = null
        statsJob?.cancel()
        statsJob = null
        zoomDebounceJob?.cancel()
        zoomDebounceJob = null
        autoDetailJob?.cancel()
        autoDetailJob = null
        detailTimeoutJob?.cancel()
        detailTimeoutJob = null
        iceDisconnectedGraceJob?.cancel()
        iceDisconnectedGraceJob = null
        activeDetailRequestId = 0L
        pendingDetailRequests.clear()
        lastWsRttHalfMs = null
        peerSession.close()
        wifiConnector.disconnect()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { signalingClient.send(SignalingMessage(type = "bye")) }
            signalingClient.disconnect()
        }
    }

    override fun onCleared() {
        timeLapseLoopJob?.cancel()
        timeLapseLoopJob = null
        if (timeLapseRecorder.state.value.isRecording) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                timeLapseRecorder.cancel()
            }
        }
        unbindScannerCamera()
        stopConnectionResources()
        overlayController.release()
        barcodeAnalyzer.close()
        analysisExecutor.shutdown()
        super.onCleared()
    }

    private class PendingDetailMeta(
        val surfaceRect: NormalizedRect?,
        val targetAspect: Float,
        val invH: FloatArray?,
    )

    companion object {
        private const val MIN_STREAM_SCALE = 0.5f
        private const val MAX_STREAM_SCALE = 10f
        const val DETAIL_ZOOM_THRESHOLD = 1.5f
        private const val DETAIL_CLEAR_THRESHOLD = 1.35f
        private const val AUTO_DETAIL_IDLE_MS = 450L
        private const val DETAIL_TIMEOUT_MS = 8000L
        private const val DETAIL_MAX_DIM_PX = 1440
    }
}

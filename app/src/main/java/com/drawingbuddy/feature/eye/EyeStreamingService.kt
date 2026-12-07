package com.drawingbuddy.feature.eye

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.drawingbuddy.MainActivity
import com.drawingbuddy.R
import com.drawingbuddy.core.image.NormalizedRect
import com.drawingbuddy.core.network.DataChannelMessage
import com.drawingbuddy.core.network.KtorSignalingServer
import com.drawingbuddy.core.network.LocalHotspotManager
import com.drawingbuddy.core.network.PairingPayload
import com.drawingbuddy.core.network.QrCodeGenerator
import com.drawingbuddy.core.network.ServerSignalingEvent
import com.drawingbuddy.core.network.SignalingMessage
import com.drawingbuddy.core.network.StreamLinkState
import com.drawingbuddy.core.webrtc.CameraXWebRtcCapturer
import com.drawingbuddy.core.webrtc.EyePeerSession
import dagger.hilt.android.AndroidEntryPoint
import java.util.UUID
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.webrtc.PeerConnection

@AndroidEntryPoint
class EyeStreamingService : LifecycleService() {

    @Inject lateinit var hotspotManager: LocalHotspotManager
    @Inject lateinit var signalingServer: KtorSignalingServer
    @Inject lateinit var qrCodeGenerator: QrCodeGenerator
    @Inject lateinit var capturer: CameraXWebRtcCapturer
    @Inject lateinit var peerSession: EyePeerSession
    @Inject lateinit var repository: EyeSessionRepository

    private var serviceJob: Job? = null
    private var detailJob: Job? = null
    private var hasEverConnectedViewer = false
    @Volatile private var activeIceState: PeerConnection.IceConnectionState = PeerConnection.IceConnectionState.NEW

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopSessionAndSelf()
                return START_NOT_STICKY
            }
            ACTION_START, null -> {
                promoteToForeground()
                if (serviceJob?.isActive != true) {
                    startSession()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startSession() {
        hasEverConnectedViewer = false
        serviceJob = lifecycleScope.launch {
            repository.update {
                EyeSessionState(
                    isServiceRunning = true,
                    linkState = StreamLinkState.Searching,
                    statusDetail = getString(R.string.eye_starting_hotspot),
                )
            }

            try {
                val hotspot = hotspotManager.start {
                    if (repository.state.value.isServiceRunning) {
                        repository.update {
                            it.copy(
                                errorMessage = "LocalOnlyHotspot stopped",
                                linkState = StreamLinkState.Reconnecting,
                            )
                        }
                    }
                }

                val token = UUID.randomUUID().toString().replace("-", "").take(16)
                val port = signalingServer.start(expectedToken = token)
                val payload = PairingPayload(
                    ssid = hotspot.ssid,
                    password = hotspot.password,
                    ip = hotspot.ipAddress,
                    port = port,
                    token = token,
                    wpa3 = hotspot.wpa3,
                )
                val qrBitmap = qrCodeGenerator.generate(payload)

                val (videoSource, localTrack) = peerSession.createLocalVideoSourceAndTrack()
                capturer.start(this@EyeStreamingService, videoSource)

                launch {
                    peerSession.controlMessages.collect { cmd ->
                        handleControlCommand(cmd)
                    }
                }

                launch {
                    combine(peerSession.isDataChannelOpen, capturer.cameraStatus) { open, status ->
                        open to status
                    }.collect { (open, status) ->
                        if (open) {
                            peerSession.sendControlMessage(status)
                        }
                    }
                }

                repository.update {
                    it.copy(
                        isServiceRunning = true,
                        linkState = StreamLinkState.Searching,
                        statusDetail = getString(R.string.eye_scan_qr_hint),
                        errorMessage = null,
                        pairingPayload = payload,
                        qrBitmap = qrBitmap,
                        localVideoTrack = localTrack,
                    )
                }

                signalingServer.events.collect { event ->
                    when (event) {
                        is ServerSignalingEvent.ViewerAuthenticated -> handleViewerJoined()
                        is ServerSignalingEvent.MessageReceived -> {
                            if (event.message.type == "bye") {
                                handleViewerEndedSession()
                            } else {
                                runCatching { peerSession.handleSignalingMessage(event.message) }
                                    .onFailure { err ->
                                        repository.update { state ->
                                            state.copy(
                                                errorMessage = err.localizedMessage ?: "Signaling error",
                                            )
                                        }
                                    }
                            }
                        }
                        is ServerSignalingEvent.ViewerDisconnected -> {
                            val isStreamingLive = activeIceState == PeerConnection.IceConnectionState.CONNECTED ||
                                activeIceState == PeerConnection.IceConnectionState.COMPLETED
                            if (!isStreamingLive) {
                                handleViewerEndedSession()
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (se: SecurityException) {
                val msg = se.localizedMessage ?: getString(R.string.eye_permissions_denied_hint)
                val isLocationError = msg.contains("location", ignoreCase = true)
                repository.update {
                    it.copy(
                        isServiceRunning = false,
                        statusDetail = null,
                        errorMessage = if (isLocationError) {
                            "${getString(R.string.eye_location_required_error)}\n($msg)"
                        } else {
                            msg
                        },
                        needsLocationPermission = isLocationError,
                    )
                }
                cleanupResources()
                stopForegroundCompat()
                stopSelf()
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: "Failed to start Eye stream"
                val isLocationError = msg.contains("location", ignoreCase = true)
                repository.update {
                    it.copy(
                        isServiceRunning = false,
                        statusDetail = null,
                        errorMessage = msg,
                        needsLocationPermission = isLocationError,
                    )
                }
                cleanupResources()
                stopForegroundCompat()
                stopSelf()
            }
        }
    }

    private fun handleViewerEndedSession() {
        detailJob?.cancel()
        detailJob = null
        activeIceState = PeerConnection.IceConnectionState.CLOSED
        peerSession.closePeerConnection()
        repository.update {
            it.copy(
                linkState = if (hasEverConnectedViewer) {
                    StreamLinkState.Reconnecting
                } else {
                    StreamLinkState.Searching
                },
                statusDetail = if (hasEverConnectedViewer) {
                    "Viewer disconnected"
                } else {
                    getString(R.string.eye_scan_qr_hint)
                },
            )
        }
    }

    private suspend fun handleViewerJoined() {
        activeIceState = PeerConnection.IceConnectionState.NEW
        repository.update {
            it.copy(
                linkState = StreamLinkState.Connecting,
                statusDetail = "Negotiating 720p stream…",
                errorMessage = null,
            )
        }

        val iceOrderLock = Any()
        var offerSent = false
        val earlyIceCandidates = mutableListOf<SignalingMessage>()

        val offer = peerSession.startOfferForViewer(
            onIceCandidate = { candidate ->
                val iceMsg = SignalingMessage(
                    type = "ice",
                    sdpMid = candidate.sdpMid,
                    sdpMLineIndex = candidate.sdpMLineIndex,
                    candidate = candidate.sdp,
                )
                val sendNow = synchronized(iceOrderLock) {
                    if (offerSent) {
                        true
                    } else {
                        earlyIceCandidates += iceMsg
                        false
                    }
                }
                if (sendNow) {
                    lifecycleScope.launch { signalingServer.send(iceMsg) }
                }
            },
            onIceStateChanged = { iceState ->
                activeIceState = iceState
                when (iceState) {
                    PeerConnection.IceConnectionState.CHECKING -> {
                        repository.update {
                            it.copy(linkState = StreamLinkState.Connecting, statusDetail = "Establishing peer link…")
                        }
                    }
                    PeerConnection.IceConnectionState.CONNECTED,
                    PeerConnection.IceConnectionState.COMPLETED -> {
                        hasEverConnectedViewer = true
                        repository.update {
                            it.copy(linkState = StreamLinkState.Live, statusDetail = "Streaming upright HD")
                        }
                    }
                    PeerConnection.IceConnectionState.DISCONNECTED -> {
                        repository.update {
                            it.copy(linkState = StreamLinkState.Reconnecting, statusDetail = "Connection interrupted")
                        }
                    }
                    PeerConnection.IceConnectionState.FAILED,
                    PeerConnection.IceConnectionState.CLOSED -> {
                        detailJob?.cancel()
                        detailJob = null
                        if (repository.state.value.isServiceRunning) {
                            repository.update {
                                it.copy(
                                    linkState = if (hasEverConnectedViewer) {
                                        StreamLinkState.Reconnecting
                                    } else {
                                        StreamLinkState.Searching
                                    },
                                    statusDetail = if (hasEverConnectedViewer) {
                                        "Viewer disconnected"
                                    } else {
                                        getString(R.string.eye_scan_qr_hint)
                                    },
                                )
                            }
                        }
                    }
                    else -> Unit
                }
            },
        )

        signalingServer.send(
            SignalingMessage(
                type = "offer",
                sdp = offer.description,
            ),
        )
        val flushedIce = synchronized(iceOrderLock) {
            offerSent = true
            earlyIceCandidates.toList().also { earlyIceCandidates.clear() }
        }
        for (iceMsg in flushedIce) {
            signalingServer.send(iceMsg)
        }
    }

    private suspend fun handleControlCommand(command: DataChannelMessage) {
        when (command) {
            is DataChannelMessage.SetZoom -> capturer.setZoom(command.zoomRatio)
            is DataChannelMessage.SetFocusLock -> capturer.setFocusLock(command.locked)
            is DataChannelMessage.SetExposureLock -> capturer.setExposureLock(command.locked)
            is DataChannelMessage.SetTorch -> capturer.setTorch(command.enabled)
            is DataChannelMessage.SetResolution -> capturer.setResolution(command.height)
            is DataChannelMessage.SetFps -> {
                capturer.setFps(command.fps)
                peerSession.updateTargetFps(command.fps)
            }
            is DataChannelMessage.RequestDetail -> {
                detailJob?.cancel()
                detailJob = lifecycleScope.launch {
                    val cropRect = NormalizedRect(
                        left = command.left.coerceIn(0f, 0.98f),
                        top = command.top.coerceIn(0f, 0.98f),
                        right = command.right.coerceIn(0.02f, 1f),
                        bottom = command.bottom.coerceIn(0.02f, 1f),
                    )
                    val jpegBytes = capturer.captureDetailCrop(
                        left = cropRect.left,
                        top = cropRect.top,
                        right = cropRect.right,
                        bottom = cropRect.bottom,
                        maxDim = command.maxDim,
                    )
                    val sent = if (jpegBytes != null) {
                        peerSession.sendDetailCropChunks(
                            requestId = command.requestId,
                            rect = cropRect,
                            jpegBytes = jpegBytes,
                        )
                    } else {
                        false
                    }
                    if (!sent) {
                        peerSession.sendControlMessage(
                            DataChannelMessage.DetailError(
                                requestId = command.requestId,
                                message = "Unable to capture high-res detail crop",
                            ),
                        )
                    }
                }
            }
            is DataChannelMessage.DetailError,
            is DataChannelMessage.EyeCameraStatus -> Unit
        }
    }

    private fun stopSessionAndSelf() {
        detailJob?.cancel()
        detailJob = null
        serviceJob?.cancel()
        serviceJob = null
        cleanupResources()
        repository.reset()
        stopForegroundCompat()
        stopSelf()
    }

    private fun cleanupResources() {
        activeIceState = PeerConnection.IceConnectionState.CLOSED
        runCatching { capturer.stop() }
        runCatching { peerSession.releaseAll() }
        runCatching { runBlocking { signalingServer.stop() } }
        runCatching { hotspotManager.stop() }
    }

    override fun onDestroy() {
        serviceJob?.cancel()
        serviceJob = null
        cleanupResources()
        // Preserve any error/permission state when stopping after a startup failure so the UI
        // stays steady and lets the user tap Allow Location / Location settings instead of blinking.
        repository.update { current ->
            if (current.errorMessage != null || current.needsLocationPermission) {
                current.copy(
                    isServiceRunning = false,
                    localVideoTrack = null,
                    pairingPayload = null,
                    qrBitmap = null,
                )
            } else {
                EyeSessionState()
            }
        }
        super.onDestroy()
    }

    private fun promoteToForeground() {
        ensureNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.eye_notif_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(getString(R.string.eye_notif_title))
            .setContentText(getString(R.string.eye_notif_text))
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.eye_stop_stream), stopPendingIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "eye_streaming_channel"
        private const val NOTIFICATION_ID = 401
        private const val ACTION_START = "com.drawingbuddy.eye.START"
        private const val ACTION_STOP = "com.drawingbuddy.eye.STOP"

        fun startIntent(context: Context): Intent =
            Intent(context, EyeStreamingService::class.java).setAction(ACTION_START)

        fun stopIntent(context: Context): Intent =
            Intent(context, EyeStreamingService::class.java).setAction(ACTION_STOP)
    }
}

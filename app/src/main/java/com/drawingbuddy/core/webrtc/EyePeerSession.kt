package com.drawingbuddy.core.webrtc

import com.drawingbuddy.core.image.NormalizedRect
import com.drawingbuddy.core.network.ControlJson
import com.drawingbuddy.core.network.DataChannelMessage
import com.drawingbuddy.core.network.DetailPacketCodec
import com.drawingbuddy.core.network.SignalingMessage
import java.nio.ByteBuffer
import javax.inject.Inject
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

class EyePeerSession @Inject constructor(
    private val factoryProvider: WebRtcFactoryProvider,
) {
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var peerConnection: PeerConnection? = null
    private var videoSender: RtpSender? = null
    private var controlChannel: DataChannel? = null

    private val iceLock = Any()
    private val pendingIce = mutableListOf<IceCandidate>()
    private var hasRemoteDescription = false

    private val _isDataChannelOpen = MutableStateFlow(false)
    val isDataChannelOpen: StateFlow<Boolean> = _isDataChannelOpen.asStateFlow()

    private val _controlMessages = MutableSharedFlow<DataChannelMessage>(
        extraBufferCapacity = 32,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val controlMessages: SharedFlow<DataChannelMessage> = _controlMessages.asSharedFlow()

    fun createLocalVideoSourceAndTrack(): Pair<VideoSource, VideoTrack> {
        disposeMedia()
        val source = factoryProvider.factory.createVideoSource(false)
        val track = factoryProvider.factory.createVideoTrack("eye_video", source)
        track.setEnabled(true)
        videoSource = source
        localVideoTrack = track
        return source to track
    }

    suspend fun startOfferForViewer(
        onIceCandidate: (IceCandidate) -> Unit,
        onIceStateChanged: (PeerConnection.IceConnectionState) -> Unit,
    ): SessionDescription {
        closePeerConnection()
        val track = localVideoTrack ?: error("Local video track not initialized")

        val observer = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                onIceCandidate(candidate)
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                onIceStateChanged(newState)
            }

            override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onDataChannel(dataChannel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {}
            override fun onTrack(transceiver: RtpTransceiver) {}
        }

        val pc = factoryProvider.factory.createPeerConnection(
            factoryProvider.createLocalRtcConfig(),
            observer,
        ) ?: error("Failed to create PeerConnection")
        peerConnection = pc

        val dcInit = DataChannel.Init().apply { ordered = true }
        val dc = pc.createDataChannel("control", dcInit)
        controlChannel = dc
        dc?.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {
                    _isDataChannelOpen.value = dc.state() == DataChannel.State.OPEN
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    val text = bytes.toString(Charsets.UTF_8)
                    val msg = runCatching {
                        ControlJson.decodeFromString<DataChannelMessage>(text)
                    }.getOrNull() ?: return
                    _controlMessages.tryEmit(msg)
                }
            },
        )

        val sender = pc.addTrack(track, listOf("eye_stream"))
        videoSender = sender
        sender?.parameters?.let { params ->
            params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_FRAMERATE
            params.encodings.forEach { enc ->
                enc.maxBitrateBps = MAX_BITRATE_BPS
                enc.minBitrateBps = MIN_BITRATE_BPS
                enc.maxFramerate = TARGET_FPS
                enc.numTemporalLayers = 1
            }
            sender.parameters = params
        }

        pc.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
            ?.let { factoryProvider.prioritizeH264NoBFrames(it, isSender = true) }

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }
        val rawOffer = pc.awaitCreateOffer(constraints)
        val filteredOffer = SessionDescription(
            rawOffer.type,
            factoryProvider.filterSdpH264NoBFrames(rawOffer.description),
        )
        pc.awaitSetLocalDescription(filteredOffer)
        return filteredOffer
    }

    fun updateTargetFps(fps: Int) {
        val sender = videoSender ?: return
        val clamped = fps.coerceIn(10, 30)
        runCatching {
            val params = sender.parameters
            params.encodings.forEach { enc ->
                enc.maxFramerate = clamped
            }
            sender.parameters = params
        }
    }

    fun sendControlMessage(message: DataChannelMessage): Boolean {
        val dc = controlChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val json = ControlJson.encodeToString(message)
        val bytes = json.toByteArray(Charsets.UTF_8)
        return runCatching {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }.getOrDefault(false)
    }

    suspend fun sendDetailCropChunks(
        requestId: Long,
        rect: NormalizedRect,
        jpegBytes: ByteArray,
    ): Boolean {
        val dc = controlChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val chunks = DetailPacketCodec.encodeChunks(requestId, rect, jpegBytes)
        if (chunks.isEmpty()) return false
        for (chunk in chunks) {
            if (dc.state() != DataChannel.State.OPEN) return false
            var waitTries = 0
            while (dc.bufferedAmount() > 512L * 1024L && waitTries < 25) {
                delay(10L)
                waitTries++
            }
            val sent = runCatching {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(chunk), true))
            }.getOrDefault(false)
            if (!sent) return false
        }
        return true
    }

    suspend fun handleSignalingMessage(message: SignalingMessage) {
        val pc = peerConnection ?: return
        when (message.type) {
            "answer" -> {
                val sdpText = message.sdp ?: return
                val remote = SessionDescription(SessionDescription.Type.ANSWER, sdpText)
                pc.awaitSetRemoteDescription(remote)
                val buffered = synchronized(iceLock) {
                    hasRemoteDescription = true
                    pendingIce.toList().also { pendingIce.clear() }
                }
                buffered.forEach { pc.addIceCandidate(it) }
            }
            "ice" -> {
                val mid = message.sdpMid ?: return
                val idx = message.sdpMLineIndex ?: return
                val candStr = message.candidate ?: return
                val candidate = IceCandidate(mid, idx, candStr)
                val ready = synchronized(iceLock) {
                    if (hasRemoteDescription) {
                        true
                    } else {
                        pendingIce += candidate
                        false
                    }
                }
                if (ready) {
                    pc.addIceCandidate(candidate)
                }
            }
        }
    }

    fun closePeerConnection() {
        synchronized(iceLock) {
            hasRemoteDescription = false
            pendingIce.clear()
        }
        _isDataChannelOpen.value = false
        runCatching { controlChannel?.unregisterObserver() }
        runCatching { controlChannel?.close() }
        runCatching { controlChannel?.dispose() }
        controlChannel = null
        videoSender = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
    }

    fun releaseAll() {
        closePeerConnection()
        disposeMedia()
    }

    private fun disposeMedia() {
        runCatching { localVideoTrack?.dispose() }
        localVideoTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null
    }

    companion object {
        private const val MAX_BITRATE_BPS = 2_500_000
        private const val MIN_BITRATE_BPS = 600_000
        private const val TARGET_FPS = 30
    }
}

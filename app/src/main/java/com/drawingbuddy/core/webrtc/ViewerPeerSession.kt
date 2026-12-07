package com.drawingbuddy.core.webrtc

import com.drawingbuddy.core.network.ControlJson
import com.drawingbuddy.core.network.DataChannelMessage
import com.drawingbuddy.core.network.DataChannelMessage.DetailError
import com.drawingbuddy.core.network.DataChannelMessage.EyeCameraStatus
import com.drawingbuddy.core.network.DetailCropPacket
import com.drawingbuddy.core.network.DetailPacketCodec
import com.drawingbuddy.core.network.SignalingMessage
import java.nio.ByteBuffer
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.encodeToString
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack

class ViewerPeerSession @Inject constructor(
    private val factoryProvider: WebRtcFactoryProvider,
) {
    private var peerConnection: PeerConnection? = null
    private var controlChannel: DataChannel? = null
    private val iceLock = Any()
    private val pendingIce = mutableListOf<IceCandidate>()
    private var hasRemoteDescription = false

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    private val _isDataChannelOpen = MutableStateFlow(false)
    val isDataChannelOpen: StateFlow<Boolean> = _isDataChannelOpen.asStateFlow()

    private val _eyeCameraStatus = MutableStateFlow(EyeCameraStatus())
    val eyeCameraStatus: StateFlow<EyeCameraStatus> = _eyeCameraStatus.asStateFlow()

    private val _detailCrops = MutableSharedFlow<DetailCropPacket>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val detailCrops: SharedFlow<DetailCropPacket> = _detailCrops.asSharedFlow()

    private val _detailErrors = MutableSharedFlow<DetailError>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val detailErrors: SharedFlow<DetailError> = _detailErrors.asSharedFlow()

    private val detailAssembler = DetailPacketCodec.Assembler()

    private var prevJitterBufferDelay = 0.0
    private var prevJitterBufferEmittedCount = 0L

    fun initialize(
        onIceCandidate: (IceCandidate) -> Unit,
        onIceStateChanged: (PeerConnection.IceConnectionState) -> Unit,
    ) {
        close()
        val observer = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                onIceCandidate(candidate)
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                onIceStateChanged(newState)
            }

            override fun onTrack(transceiver: RtpTransceiver) {
                val track = transceiver.receiver.track() as? VideoTrack ?: return
                track.setEnabled(true)
                _remoteVideoTrack.value = track
            }

            override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {
                val track = receiver.track() as? VideoTrack ?: return
                track.setEnabled(true)
                _remoteVideoTrack.value = track
            }

            override fun onDataChannel(dataChannel: DataChannel) {
                attachControlChannel(dataChannel)
            }

            override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
            override fun onAddStream(stream: MediaStream) {}
            override fun onRemoveStream(stream: MediaStream) {}
            override fun onRenegotiationNeeded() {}
        }

        peerConnection = factoryProvider.factory.createPeerConnection(
            factoryProvider.createLocalRtcConfig(),
            observer,
        ) ?: error("Failed to create Viewer PeerConnection")
    }

    private fun attachControlChannel(dc: DataChannel) {
        runCatching { controlChannel?.unregisterObserver() }
        controlChannel = dc
        _isDataChannelOpen.value = dc.state() == DataChannel.State.OPEN
        dc.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {
                    _isDataChannelOpen.value = dc.state() == DataChannel.State.OPEN
                }

                override fun onMessage(buffer: DataChannel.Buffer) {
                    val bytes = ByteArray(buffer.data.remaining())
                    buffer.data.get(bytes)
                    if (buffer.binary) {
                        detailAssembler.pushChunk(bytes)?.let { packet ->
                            _detailCrops.tryEmit(packet)
                        }
                        return
                    }
                    val text = bytes.toString(Charsets.UTF_8)
                    val msg = runCatching {
                        ControlJson.decodeFromString<DataChannelMessage>(text)
                    }.getOrNull()
                    when (msg) {
                        is EyeCameraStatus -> _eyeCameraStatus.value = msg
                        is DetailError -> _detailErrors.tryEmit(msg)
                        else -> Unit
                    }
                }
            },
        )
    }

    fun sendControlCommand(command: DataChannelMessage): Boolean {
        val dc = controlChannel ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val json = ControlJson.encodeToString(command)
        val bytes = json.toByteArray(Charsets.UTF_8)
        return runCatching {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }.getOrDefault(false)
    }

    suspend fun handleOfferAndCreateAnswer(offerSdp: String): SessionDescription {
        val pc = peerConnection ?: error("Viewer PeerConnection not initialized")
        val filteredRemoteOffer = SessionDescription(
            SessionDescription.Type.OFFER,
            factoryProvider.filterSdpH264NoBFrames(offerSdp),
        )
        pc.awaitSetRemoteDescription(filteredRemoteOffer)
        val buffered = synchronized(iceLock) {
            hasRemoteDescription = true
            pendingIce.toList().also { pendingIce.clear() }
        }
        buffered.forEach { pc.addIceCandidate(it) }

        pc.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
            ?.let { factoryProvider.prioritizeH264NoBFrames(it, isSender = false) }

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
        }
        val rawAnswer = pc.awaitCreateAnswer(constraints)
        val filteredAnswer = SessionDescription(
            rawAnswer.type,
            factoryProvider.filterSdpH264NoBFrames(rawAnswer.description),
        )
        pc.awaitSetLocalDescription(filteredAnswer)
        return filteredAnswer
    }

    fun handleRemoteIce(message: SignalingMessage) {
        val pc = peerConnection ?: return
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

    suspend fun sampleLatencyMs(): Int? {
        val pc = peerConnection ?: return null
        val report = suspendCancellableCoroutine<RTCStatsReport> { cont ->
            pc.getStats { stats ->
                if (cont.isActive) cont.resume(stats)
            }
        }

        var oneWayRttMs: Double? = null
        var jbDelayMs = 0.0

        for (stats in report.statsMap.values) {
            when (stats.type) {
                "candidate-pair" -> {
                    val nominated = stats.members["nominated"] == true
                    val succeeded = stats.members["state"] == "succeeded"
                    if (nominated || succeeded) {
                        val rttSec = (stats.members["currentRoundTripTime"] as? Number)?.toDouble()
                        if (rttSec != null && rttSec >= 0.0) {
                            oneWayRttMs = rttSec * 500.0
                        }
                    }
                }
                "inbound-rtp" -> {
                    val kind = (stats.members["kind"] ?: stats.members["mediaType"]) as? String
                    if (kind == "video") {
                        val totalDelay = (stats.members["jitterBufferDelay"] as? Number)?.toDouble()
                        val emittedCount = (stats.members["jitterBufferEmittedCount"] as? Number)?.toLong()
                        if (totalDelay != null && emittedCount != null && emittedCount > prevJitterBufferEmittedCount) {
                            val dDelay = (totalDelay - prevJitterBufferDelay).coerceAtLeast(0.0)
                            val dCount = emittedCount - prevJitterBufferEmittedCount
                            jbDelayMs = (dDelay / dCount) * 1000.0
                            prevJitterBufferDelay = totalDelay
                            prevJitterBufferEmittedCount = emittedCount
                        }
                    }
                }
            }
        }

        return when {
            oneWayRttMs != null -> (oneWayRttMs + jbDelayMs).roundToInt().coerceAtLeast(1)
            jbDelayMs > 0.0 -> jbDelayMs.roundToInt().coerceAtLeast(1)
            else -> null
        }
    }

    fun close() {
        synchronized(iceLock) {
            hasRemoteDescription = false
            pendingIce.clear()
        }
        prevJitterBufferDelay = 0.0
        prevJitterBufferEmittedCount = 0L
        _isDataChannelOpen.value = false
        _eyeCameraStatus.value = EyeCameraStatus()
        _remoteVideoTrack.value = null
        detailAssembler.reset()
        runCatching { controlChannel?.unregisterObserver() }
        runCatching { controlChannel?.close() }
        runCatching { controlChannel?.dispose() }
        controlChannel = null
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null
    }
}

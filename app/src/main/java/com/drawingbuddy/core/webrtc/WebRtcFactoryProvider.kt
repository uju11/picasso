package com.drawingbuddy.core.webrtc

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpCapabilities
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

@Singleton
class WebRtcFactoryProvider @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val lock = Any()
    private var eglBaseInstance: EglBase? = null
    private var factoryInstance: PeerConnectionFactory? = null

    val eglBaseContext: EglBase.Context
        get() = synchronized(lock) {
            eglBaseInstance ?: EglBase.create().also { eglBaseInstance = it }
        }.eglBaseContext

    val factory: PeerConnectionFactory
        get() = synchronized(lock) {
            factoryInstance ?: createFactory().also { factoryInstance = it }
        }

    fun createLocalRtcConfig(): PeerConnection.RTCConfiguration {
        return PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            audioJitterBufferMaxPackets = 10
            audioJitterBufferFastAccelerate = true
            disableIPv6OnWifi = true
            networkPreference = PeerConnection.AdapterType.WIFI
            enableDscp = true
            iceCheckIntervalStrongConnectivityMs = 250
        }
    }

    fun prioritizeH264NoBFrames(transceiver: RtpTransceiver, isSender: Boolean) {
        val capabilities = if (isSender) {
            factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        } else {
            factory.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)
        }
        val codecs = capabilities?.codecs ?: return
        val ordered = orderH264BaselineFirst(codecs)
        if (ordered.isNotEmpty()) {
            runCatching { transceiver.setCodecPreferences(ordered) }
        }
    }

    fun filterSdpH264NoBFrames(sdp: String): String {
        val lines = sdp.split("\r\n")
        val highProfilePayloads = mutableSetOf<String>()
        val baselinePayloads = mutableListOf<String>()
        val h264Payloads = mutableListOf<String>()

        for (line in lines) {
            if (line.startsWith("a=rtpmap:") && line.contains("H264/90000", ignoreCase = true)) {
                val pt = line.substringAfter("a=rtpmap:").substringBefore(" ").trim()
                if (pt.isNotEmpty()) h264Payloads += pt
            }
        }
        for (line in lines) {
            if (line.startsWith("a=fmtp:")) {
                val pt = line.substringAfter("a=fmtp:").substringBefore(" ").trim()
                if (pt in h264Payloads) {
                    val lower = line.lowercase()
                    when {
                        lower.contains("profile-level-id=64") -> highProfilePayloads += pt
                        lower.contains("profile-level-id=42e0") || lower.contains("profile-level-id=4200") ->
                            baselinePayloads += pt
                    }
                }
            }
        }

        val preferred = baselinePayloads.ifEmpty { h264Payloads - highProfilePayloads }
        if (preferred.isEmpty()) return sdp

        val out = ArrayList<String>(lines.size)
        for (line in lines) {
            if (line.startsWith("m=video ")) {
                val parts = line.split(" ")
                if (parts.size > 3) {
                    val header = parts.take(3)
                    val payloads = parts.drop(3).filterNot { it in highProfilePayloads }
                    val reordered = preferred.filter { it in payloads } + payloads.filterNot { it in preferred }
                    out += (header + reordered).joinToString(" ")
                    continue
                }
            }
            val skipHighAttr = highProfilePayloads.any { pt ->
                line.startsWith("a=rtpmap:$pt ") ||
                    line.startsWith("a=fmtp:$pt ") ||
                    line.startsWith("a=rtcp-fb:$pt ")
            }
            if (!skipHighAttr) {
                out += line
            }
        }
        return out.joinToString("\r\n")
    }

    private fun orderH264BaselineFirst(
        codecs: List<RtpCapabilities.CodecCapability>,
    ): List<RtpCapabilities.CodecCapability> {
        val h264Baseline = mutableListOf<RtpCapabilities.CodecCapability>()
        val h264OtherNonHigh = mutableListOf<RtpCapabilities.CodecCapability>()
        val nonH264 = mutableListOf<RtpCapabilities.CodecCapability>()

        for (codec in codecs) {
            if (codec.name.equals("H264", ignoreCase = true)) {
                val profileId = codec.parameters["profile-level-id"]?.lowercase().orEmpty()
                when {
                    profileId.startsWith("64") -> Unit // Skip High Profile to prevent B-frames.
                    profileId.startsWith("42e0") || profileId.startsWith("4200") -> h264Baseline += codec
                    else -> h264OtherNonHigh += codec
                }
            } else {
                nonH264 += codec
            }
        }

        val rtxForH264 = codecs.filter { codec ->
            codec.name.equals("rtx", ignoreCase = true)
        }
        val ordered = h264Baseline + h264OtherNonHigh + nonH264.filterNot { it in rtxForH264 } + rtxForH264
        return ordered.ifEmpty { codecs }
    }

    private fun createFactory(): PeerConnectionFactory {
        val initOptions = PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
            .setEnableInternalTracer(false)
            .createInitializationOptions()
        PeerConnectionFactory.initialize(initOptions)

        val sharedContext = eglBaseContext
        // DefaultVideoEncoderFactory tries hardware codecs first (with enableH264HighProfile = false
        // for Baseline no-B-frames) and preserves software/VP8 fallback across heterogeneous chipsets.
        val encoderFactory = DefaultVideoEncoderFactory(sharedContext, false, false)
        val decoderFactory = DefaultVideoDecoderFactory(sharedContext)

        val options = PeerConnectionFactory.Options().apply {
            networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR
        }
        return PeerConnectionFactory.builder()
            .setOptions(options)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
    }
}

suspend fun PeerConnection.awaitCreateOffer(
    constraints: MediaConstraints = MediaConstraints(),
): SessionDescription = suspendCancellableCoroutine { cont ->
    createOffer(
        object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                if (cont.isActive) cont.resume(sdp)
            }

            override fun onCreateFailure(error: String?) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "createOffer failed"))
            }
        },
        constraints,
    )
}

suspend fun PeerConnection.awaitCreateAnswer(
    constraints: MediaConstraints = MediaConstraints(),
): SessionDescription = suspendCancellableCoroutine { cont ->
    createAnswer(
        object : SdpObserverAdapter() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                if (cont.isActive) cont.resume(sdp)
            }

            override fun onCreateFailure(error: String?) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "createAnswer failed"))
            }
        },
        constraints,
    )
}

suspend fun PeerConnection.awaitSetLocalDescription(
    sdp: SessionDescription,
): Unit = suspendCancellableCoroutine { cont ->
    setLocalDescription(
        object : SdpObserverAdapter() {
            override fun onSetSuccess() {
                if (cont.isActive) cont.resume(Unit)
            }

            override fun onSetFailure(error: String?) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "setLocalDescription failed"))
            }
        },
        sdp,
    )
}

suspend fun PeerConnection.awaitSetRemoteDescription(
    sdp: SessionDescription,
): Unit = suspendCancellableCoroutine { cont ->
    setRemoteDescription(
        object : SdpObserverAdapter() {
            override fun onSetSuccess() {
                if (cont.isActive) cont.resume(Unit)
            }

            override fun onSetFailure(error: String?) {
                if (cont.isActive) cont.resumeWithException(IllegalStateException(error ?: "setRemoteDescription failed"))
            }
        },
        sdp,
    )
}

private open class SdpObserverAdapter : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String?) {}
    override fun onSetFailure(error: String?) {}
}

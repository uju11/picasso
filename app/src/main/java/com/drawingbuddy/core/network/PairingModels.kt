package com.drawingbuddy.core.network

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Immutable
@Serializable
data class PairingPayload(
    val ssid: String,
    val password: String,
    val ip: String,
    val port: Int,
    val token: String,
    val wpa3: Boolean = false,
)

@Serializable
data class SignalingMessage(
    val type: String,
    val token: String? = null,
    val sdp: String? = null,
    val sdpMid: String? = null,
    val sdpMLineIndex: Int? = null,
    val candidate: String? = null,
    val timestampMs: Long? = null,
    val reason: String? = null,
)

enum class StreamLinkState {
    Searching,
    Connecting,
    Live,
    Reconnecting,
}

val NetworkJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
}

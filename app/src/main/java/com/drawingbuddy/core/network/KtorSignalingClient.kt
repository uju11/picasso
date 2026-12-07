package com.drawingbuddy.core.network

import android.net.Network
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.endpoint
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.http.HttpMethod
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.io.IOException
import java.net.InetSocketAddress
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString

@Singleton
class KtorSignalingClient @Inject constructor() {

    private val clientMutex = Mutex()
    private var httpClient: HttpClient? = null
    private var outgoingChannel: Channel<SignalingMessage>? = null
    private var activeSession: DefaultClientWebSocketSession? = null

    suspend fun connectAndListen(
        payload: PairingPayload,
        network: Network? = null,
        gatewayIpv4: String? = null,
        onAuthenticated: () -> Unit,
        onMessage: (SignalingMessage) -> Unit,
        onPingRttMs: (Int) -> Unit,
    ) {
        disconnect()
        val host = resolveReachableHost(
            network = network,
            candidates = listOfNotNull(payload.ip, gatewayIpv4)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .distinct(),
            port = payload.port,
        )

        val client = HttpClient(CIO) {
            engine {
                requestTimeout = 0L
                endpoint {
                    connectTimeout = 5_000L
                    connectAttempts = 2
                }
            }
            install(WebSockets) {
                pingIntervalMillis = 15_000L
                maxFrameSize = 1024L * 1024L
            }
        }
        val outgoing = Channel<SignalingMessage>(capacity = 64)
        clientMutex.withLock {
            httpClient = client
            outgoingChannel = outgoing
        }

        try {
            client.webSocket(
                method = HttpMethod.Get,
                host = host,
                port = payload.port,
                path = "/ws",
            ) {
                clientMutex.withLock { activeSession = this }
                send(
                    Frame.Text(
                        NetworkJson.encodeToString(
                            SignalingMessage(type = "auth", token = payload.token),
                        ),
                    ),
                )

                var authenticated = false
                coroutineScope {
                    val senderJob = launch {
                        for (msg in outgoing) {
                            send(Frame.Text(NetworkJson.encodeToString(msg)))
                        }
                    }

                    val pingJob = launch {
                        while (isActive) {
                            delay(2000L)
                            if (authenticated) {
                                outgoing.trySend(
                                    SignalingMessage(
                                        type = "ping",
                                        timestampMs = System.currentTimeMillis(),
                                    ),
                                )
                            }
                        }
                    }

                    try {
                        for (frame in incoming) {
                            val text = (frame as? Frame.Text)?.readText() ?: continue
                            val msg = runCatching {
                                NetworkJson.decodeFromString<SignalingMessage>(text)
                            }.getOrNull() ?: continue

                            when (msg.type) {
                                "auth_ok" -> {
                                    authenticated = true
                                    onAuthenticated()
                                }
                                "auth_err" -> {
                                    throw IOException(msg.reason ?: "Authentication rejected")
                                }
                                "pong" -> {
                                    msg.timestampMs?.let { sentAt ->
                                        val rtt = (System.currentTimeMillis() - sentAt).toInt().coerceAtLeast(0)
                                        onPingRttMs(rtt)
                                    }
                                }
                                else -> onMessage(msg)
                            }
                        }
                    } finally {
                        senderJob.cancel()
                        pingJob.cancel()
                    }
                }
            }
        } finally {
            disconnect()
        }
    }

    fun send(message: SignalingMessage) {
        outgoingChannel?.trySend(message)
    }

    suspend fun disconnect() {
        val (client, session, channel) = clientMutex.withLock {
            val tuple = Triple(httpClient, activeSession, outgoingChannel)
            httpClient = null
            activeSession = null
            outgoingChannel = null
            tuple
        }
        channel?.close()
        runCatching { session?.close(CloseReason(CloseReason.Codes.NORMAL, "Closed")) }
        runCatching { client?.close() }
    }

    private suspend fun resolveReachableHost(
        network: Network?,
        candidates: List<String>,
        port: Int,
    ): String = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) {
            throw IOException("Missing Eye host IP")
        }
        if (network == null) {
            return@withContext candidates.first()
        }
        var lastError: Throwable? = null
        for (ip in candidates) {
            val connected = runCatching {
                network.socketFactory.createSocket().use { socket ->
                    socket.connect(InetSocketAddress(ip, port), PROBE_CONNECT_TIMEOUT_MS)
                }
            }.onFailure { lastError = it }.isSuccess
            if (connected) {
                return@withContext ip
            }
        }
        val tried = candidates.joinToString(", ")
        val detail = lastError?.localizedMessage?.let { ": $it" }.orEmpty()
        throw IOException("Eye signaling server unreachable at $tried:$port$detail")
    }

    companion object {
        private const val PROBE_CONNECT_TIMEOUT_MS = 3_500
    }
}

package com.drawingbuddy.core.network

import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString

sealed interface ServerSignalingEvent {
    data object ViewerAuthenticated : ServerSignalingEvent
    data class MessageReceived(val message: SignalingMessage) : ServerSignalingEvent
    data object ViewerDisconnected : ServerSignalingEvent
}

@Singleton
class KtorSignalingServer @Inject constructor() {

    private val sessionMutex = Mutex()
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var activeSession: DefaultWebSocketServerSession? = null

    private val _events = MutableSharedFlow<ServerSignalingEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<ServerSignalingEvent> = _events.asSharedFlow()

    suspend fun start(expectedToken: String): Int {
        stop()

        val created = embeddedServer(CIO, port = 0, host = "0.0.0.0") {
            install(WebSockets) {
                pingPeriod = 15.seconds
                timeout = 45.seconds
                maxFrameSize = 1024L * 1024L
                masking = false
            }
            routing {
                webSocket("/ws") {
                    handleSession(this, expectedToken)
                }
            }
        }
        created.start(wait = false)
        server = created
        return created.engine.resolvedConnectors().first().port
    }

    suspend fun send(message: SignalingMessage) {
        val target = sessionMutex.withLock { activeSession } ?: return
        val payload = NetworkJson.encodeToString(message)
        runCatching {
            target.send(Frame.Text(payload))
        }
    }

    suspend fun stop() {
        sessionMutex.withLock {
            runCatching {
                activeSession?.close(CloseReason(CloseReason.Codes.GOING_AWAY, "Server stopped"))
            }
            activeSession = null
        }
        val current = server
        server = null
        runCatching { current?.stop(200, 1000) }
    }

    private suspend fun handleSession(
        session: DefaultWebSocketServerSession,
        expectedToken: String,
    ) {
        var isAuthenticated = false
        try {
            for (frame in session.incoming) {
                val text = (frame as? Frame.Text)?.readText() ?: continue
                val msg = runCatching {
                    NetworkJson.decodeFromString<SignalingMessage>(text)
                }.getOrNull() ?: continue

                if (!isAuthenticated) {
                    if (msg.type == "auth" && msg.token == expectedToken) {
                        isAuthenticated = true
                        replaceActiveSession(session)
                        session.send(Frame.Text(NetworkJson.encodeToString(SignalingMessage(type = "auth_ok"))))
                        _events.tryEmit(ServerSignalingEvent.ViewerAuthenticated)
                    } else {
                        session.send(
                            Frame.Text(
                                NetworkJson.encodeToString(
                                    SignalingMessage(type = "auth_err", reason = "Invalid token"),
                                ),
                            ),
                        )
                        session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid token"))
                        return
                    }
                    continue
                }

                if (msg.type == "ping") {
                    session.send(
                        Frame.Text(
                            NetworkJson.encodeToString(
                                SignalingMessage(type = "pong", timestampMs = msg.timestampMs),
                            ),
                        ),
                    )
                    continue
                }

                _events.tryEmit(ServerSignalingEvent.MessageReceived(msg))
            }
        } finally {
            val removed = sessionMutex.withLock {
                if (activeSession === session) {
                    activeSession = null
                    true
                } else {
                    false
                }
            }
            if (removed && isAuthenticated) {
                _events.tryEmit(ServerSignalingEvent.ViewerDisconnected)
            }
        }
    }

    private suspend fun replaceActiveSession(session: DefaultWebSocketServerSession) {
        val old = sessionMutex.withLock {
            val prev = activeSession
            activeSession = session
            prev
        }
        if (old != null && old !== session) {
            runCatching {
                old.close(CloseReason(CloseReason.Codes.NORMAL, "Replaced by reconnecting viewer"))
            }
        }
    }
}

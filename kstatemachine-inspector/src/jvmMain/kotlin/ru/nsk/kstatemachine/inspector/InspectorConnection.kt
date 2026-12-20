/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.websocket.*
import io.ktor.http.*
import io.ktor.websocket.*
import ru.nsk.kstatemachine.VisibleForTesting
import ru.nsk.kstatemachine.trace.format.LiveProtocol
import kotlin.time.Duration.Companion.seconds

/** A connection to a viewer, carrying text frames. Replaceable in tests. */
@VisibleForTesting
interface InspectorConnection {
    suspend fun send(text: String)

    /** Next text frame, or `null` when the connection is closed */
    suspend fun receive(): String?

    suspend fun close()
}

/** Opens [InspectorConnection]s, throws if the viewer is not reachable. Replaceable in tests. */
@VisibleForTesting
interface InspectorConnector {
    suspend fun connect(): InspectorConnection

    /** Releases resources, called once when the inspector stops */
    fun release() = Unit
}

/** WebSocket connector, see [LiveProtocol] */
internal class WebSocketConnector(private val host: String, private val port: Int) : InspectorConnector {
    private val client = HttpClient(CIO) {
        install(WebSockets) {
            pingInterval = 10.seconds // notices a viewer that disappeared without closing the connection
        }
    }

    override suspend fun connect(): InspectorConnection {
        val session = client.webSocketSession(method = HttpMethod.Get, host = host, port = port, path = LiveProtocol.PATH)
        return WebSocketConnection(session)
    }

    override fun release() = client.close()
}

private class WebSocketConnection(private val session: DefaultClientWebSocketSession) : InspectorConnection {
    override suspend fun send(text: String) = session.send(Frame.Text(text))

    override suspend fun receive(): String? {
        while (true) {
            val frame = session.incoming.receiveCatching().getOrNull() ?: return null
            if (frame is Frame.Text) return frame.readText()
        }
    }

    override suspend fun close() = session.close()
}

/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.*
import io.ktor.websocket.*
import kotlinx.coroutines.awaitCancellation
import ru.nsk.kstatemachine.SwitchEvent
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.state
import ru.nsk.kstatemachine.state.transition
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.trace.format.*
import java.util.Collections
import kotlin.time.Duration.Companion.milliseconds

/** A viewer on a real WebSocket server, answering the handshake with [answer] (`null`: never answers) */
private class WebSocketViewer(answer: (HelloRecord) -> TraceRecord?) {
    private val _received = Collections.synchronizedList(mutableListOf<DecodedLine>())

    /** A copy, safe to read while frames arrive */
    val received: List<DecodedLine> get() = synchronized(_received) { _received.toList() }
    private val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
        install(WebSockets)
        routing {
            webSocket(LiveProtocol.PATH) {
                val hello = (incoming.receive() as Frame.Text).readText()
                val helloRecord = (LiveProtocol.decodeFrame(hello).single() as DecodedLine.Record).record as HelloRecord
                val reply = answer(helloRecord) ?: awaitCancellation()
                send(Frame.Text(LiveProtocol.encodeFrame(listOf(reply))))
                for (frame in incoming) {
                    if (frame is Frame.Text) _received += LiveProtocol.decodeFrame(frame.readText())
                }
            }
        }
    }

    suspend fun start(): Int {
        server.start(wait = false)
        return server.engine.resolvedConnectors().first().port
    }

    fun stop() = server.stop(gracePeriodMillis = 0, timeoutMillis = 500)

    val records get() = received.map { (it as DecodedLine.Record).record }
}

private suspend fun withViewer(answer: (HelloRecord) -> TraceRecord?, block: suspend (WebSocketViewer, Int) -> Unit) {
    val viewer = WebSocketViewer(answer)
    val port = viewer.start()
    try {
        block(viewer, port)
    } finally {
        viewer.stop()
    }
}

class InspectorWebSocketTest : FreeSpec({
    "machine records reach a WebSocket viewer" {
        withViewer({ WelcomeRecord(TRACE_FORMAT_VERSION, serverName = "test server") }) { viewer, port ->
            val inspector = KStateMachineInspector {
                appName = "e2e"
                this.port = port
                logger = {}
            }
            awaitUntil { inspector.status == InspectorStatus.CONNECTED }
            val machine = createStdLibStateMachine(
                "traffic",
                creationArguments = buildCreationArguments { tracer = inspector.tracer() }
            ) {
                val green = state("green")
                initialState("red") { transition<SwitchEvent>("go") { targetState = green } }
            }
            machine.processEvent(SwitchEvent)
            awaitUntil { viewer.records.lastOrNull() is TransitionCompleteRecord }
            inspector.closeAndWait()

            viewer.received.forEach { it.shouldBeInstanceOf<DecodedLine.Record>() }
            val records = viewer.records
            records.first().shouldBeInstanceOf<StartedRecord>().m shouldBe "traffic#1"
            records.filterIsInstance<TransitionCompleteRecord>().last().active shouldContainExactly
                    listOf("traffic/green")
            records.checkSequenceIntegrity()
            records.last() shouldBe DetachedRecord("traffic#1", DetachReason.CLOSED)
        }
    }

    "handshake matrix over WebSocket" - {
        suspend fun statusWith(answer: (HelloRecord) -> TraceRecord?): Pair<InspectorStatus, List<String>> {
            var result: Pair<InspectorStatus, List<String>>? = null
            withViewer(answer) { _, port ->
                val logs = Collections.synchronizedList(mutableListOf<String>())
                val inspector = KStateMachineInspector {
                    this.port = port
                    handshakeTimeout = 300.milliseconds
                    reconnectDelay = 10.milliseconds
                    maxReconnectDelay = 20.milliseconds
                    logger = { logs += it }
                }
                awaitUntil { inspector.status != InspectorStatus.CONNECTING }
                result = inspector.status to logs.toList()
                inspector.close()
            }
            return result!!
        }

        "welcome of the same version" {
            statusWith { WelcomeRecord(TRACE_FORMAT_VERSION) }.first shouldBe InspectorStatus.CONNECTED
        }

        "welcome of a newer minor version" {
            statusWith { WelcomeRecord(FormatVersion(TRACE_FORMAT_VERSION.major, 99)) }.first shouldBe
                    InspectorStatus.CONNECTED
        }

        "reject" {
            val (status, logs) = statusWith { RejectRecord("version", "2.x", "update the app library") }
            status shouldBe InspectorStatus.REFUSED
            logs.last() shouldContain "update the app library"
        }

        "server that never answers" {
            val (status, logs) = statusWith { null }
            status shouldBe InspectorStatus.REFUSED
            logs.last() shouldContain "update the plugin"
        }
    }

    "invalid settings are rejected" {
        shouldThrow<IllegalArgumentException> { KStateMachineInspector { bufferSize = 0 } }
        shouldThrow<IllegalArgumentException> { KStateMachineInspector { port = 0 } }
    }

    "a viewer that is not running is retried without failing" {
        val logs = Collections.synchronizedList(mutableListOf<String>())
        val inspector = KStateMachineInspector {
            port = 1
            reconnectDelay = 10.milliseconds
            maxReconnectDelay = 20.milliseconds
            logger = { logs += it }
        }
        awaitUntil { logs.isNotEmpty() }
        inspector.status shouldBe InspectorStatus.CONNECTING
        logs.single() shouldContain "not reachable"
        inspector.closeAndWait()
        inspector.status shouldBe InspectorStatus.CLOSED
    }
})

/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import kotlinx.coroutines.*
import ru.nsk.kstatemachine.trace.format.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Connects to the viewer, performs the handshake and sends queued items, reconnecting with backoff when the viewer
 * is not reachable. Runs only in the inspector's own scope, never on a machine thread.
 */
internal class InspectorTransport(
    private val config: InspectorConfig,
    private val state: InspectorState,
    private val connector: InspectorConnector,
    private val hello: HelloRecord,
    private val onStatus: (InspectorStatus) -> Unit,
) {
    private val endpoint = "${config.host}:${config.port}"
    private var lastLogged: String? = null

    /** Sequence number of the last record sent per machine in the current connection */
    private val lastSent = HashMap<String, Long>()

    /** Handshakes in a row the viewer did not answer in time */
    private var handshakeTimeouts = 0

    private sealed interface Outcome {
        /** Try again later */
        data object Retry : Outcome

        /** Do not try again: the viewer cannot read our records */
        data object Refused : Outcome

        /** The inspector is closed and everything is flushed */
        data object Closed : Outcome
    }

    suspend fun run() {
        var delay = config.reconnectDelay
        var refused = false
        try {
            while (!state.isClosed) {
                onStatus(InspectorStatus.CONNECTING)
                val connection = try {
                    connector.connect()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logOnce("viewer at $endpoint is not reachable (${e.message ?: e::class.simpleName}), will retry")
                    waitBeforeRetry(delay)
                    delay = minOf(delay * 2, config.maxReconnectDelay)
                    continue
                }
                val outcome = try {
                    session(connection) { delay = config.reconnectDelay }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logOnce("connection to $endpoint lost (${e.message ?: e::class.simpleName}), will retry")
                    Outcome.Retry
                } finally {
                    state.goOffline()
                    withContext(NonCancellable) { runCatching { connection.close() } }
                }
                if (outcome == Outcome.Refused) {
                    refused = true
                    state.close() // tracers stop doing work
                    break
                }
                if (outcome == Outcome.Closed) break
                if (!state.isClosed) waitBeforeRetry(delay)
                delay = minOf(delay * 2, config.maxReconnectDelay) // reset when the viewer accepts the stream
            }
        } finally {
            onStatus(if (refused) InspectorStatus.REFUSED else InspectorStatus.CLOSED)
        }
    }

    private suspend fun session(connection: InspectorConnection, onAccepted: () -> Unit): Outcome {
        connection.send(LiveProtocol.encodeFrame(listOf(hello)))
        val answer = withTimeoutOrNull(config.handshakeTimeout) { HandshakeAnswer(connection.receive()) }
        if (answer == null) {
            // usually a busy viewer (IDE startup, GC pause, slow adb link), so try again a few times
            if (++handshakeTimeouts < MAX_HANDSHAKE_TIMEOUTS) {
                logOnce("viewer at $endpoint did not answer the handshake in ${config.handshakeTimeout}, will retry")
                return Outcome.Retry
            }
            return refuse(
                "viewer at $endpoint did not answer the handshake $MAX_HANDSHAKE_TIMEOUTS times. It is probably " +
                        "not the KStateMachine plugin, or an old version of it without live tracing; update the plugin."
            )
        }
        handshakeTimeouts = 0
        val text = answer.text ?: run {
            // for example the IDE is shutting down, not a version problem
            logOnce("viewer at $endpoint closed the connection during the handshake, will retry")
            return Outcome.Retry
        }
        if (!checkHandshake(text)) return Outcome.Refused

        onAccepted()
        lastSent.clear()
        state.goLive()
        onStatus(InspectorStatus.CONNECTED)
        logOnce("connected to $endpoint")

        return coroutineScope {
            val peerClosed = async { while (connection.receive() != null) Unit } // the viewer does not send more
            try {
                sendLoop(connection, peerClosed)
            } finally {
                peerClosed.cancel()
            }
        }
    }

    private suspend fun sendLoop(connection: InspectorConnection, peerClosed: Deferred<Unit>): Outcome {
        while (true) {
            state.pollReleased()
            val batch = state.takeBatch(MAX_BATCH)
            if (batch.isNotEmpty()) {
                val records = batch.flatMap { toRecords(it) }
                if (records.isNotEmpty()) connection.send(LiveProtocol.encodeFrame(records))
                continue
            }
            if (state.isClosed) return Outcome.Closed // everything is flushed
            if (peerClosed.isCompleted) {
                logOnce("viewer at $endpoint closed the connection, will retry")
                return Outcome.Retry
            }
            withTimeoutOrNull(IDLE_CHECK_INTERVAL) { state.wakeUp.receive() }
        }
    }

    private fun toRecords(item: OutItem): List<TraceRecord> = when (item) {
        is OutItem.Record -> {
            when (val record = item.record) {
                is MachineRecord -> lastSent[record.m] = record.seq
                is DetachedRecord -> lastSent.remove(record.m)
                else -> Unit
            }
            listOf(item.record)
        }
        is OutItem.Resync -> buildList {
            var last = lastSent[item.machineId] ?: -1L
            if (last < item.started.seq) {
                add(item.started)
                last = item.started.seq
            }
            if (item.toSeq > last) {
                add(GapRecord(item.machineId, last + 1, item.toSeq, item.reason))
                add(SnapshotRecord(item.machineId, item.toSeq, item.ts, item.active, item.stopped))
                last = item.toSeq
            }
            lastSent[item.machineId] = last
        }
    }

    private class HandshakeAnswer(val text: String?)

    private fun refuse(message: String): Outcome.Refused {
        log("$message $STOP_HINT")
        return Outcome.Refused
    }

    /** @return true if the viewer accepted the stream and can read it */
    private fun checkHandshake(answer: String): Boolean {
        val stopHint = STOP_HINT
        return when (val record = (LiveProtocol.decodeFrame(answer).singleOrNull() as? DecodedLine.Record)?.record) {
            is WelcomeRecord -> when (val compatibility = checkCompatibility(TRACE_FORMAT_VERSION, record.v)) {
                Compatibility.Compatible -> true
                is Compatibility.Incompatible -> {
                    log("viewer at $endpoint cannot read this trace: ${compatibility.message} $stopHint")
                    false
                }
            }
            is RejectRecord -> {
                val hint = record.hint?.let { " $it." } ?: ""
                log(
                    "viewer at $endpoint rejected this app: ${record.reason}. It reads trace format ${record.supported}, " +
                            "the app writes $TRACE_FORMAT_VERSION.$hint $stopHint"
                )
                false
            }
            else -> {
                log("viewer at $endpoint answered the handshake with an unexpected message; update the plugin. $stopHint")
                false
            }
        }
    }

    private suspend fun waitBeforeRetry(delay: Duration) {
        withTimeoutOrNull(delay) {
            while (!state.isClosed) state.wakeUp.receive() // closing interrupts the wait
        }
    }

    /** Logs a connection state message once, until the state changes */
    private fun logOnce(message: String) {
        if (message == lastLogged) return
        lastLogged = message
        log(message)
    }

    private fun log(message: String) {
        try {
            config.logger(message)
        } catch (_: Exception) {
            // a failing logger must not stop the transport
        }
    }

    private companion object {
        const val MAX_BATCH = 500
        const val MAX_HANDSHAKE_TIMEOUTS = 3
        const val STOP_HINT = "Live tracing is off until the app restarts."
        val IDLE_CHECK_INTERVAL = 1.seconds
    }
}

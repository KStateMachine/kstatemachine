/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import ru.nsk.kstatemachine.trace.format.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * In-memory viewer for [KStateMachineInspector] tests. [answer] decides how the handshake is answered (`null` means
 * no answer). Records received after the handshake are collected in [records], per connection in [connections].
 */
class FakeViewer(
    private val answer: (HelloRecord) -> TraceRecord? = { WelcomeRecord(TRACE_FORMAT_VERSION, serverName = "fake") },
) : InspectorConnector {
    /** Number of connect() calls that should fail before connecting succeeds */
    @Volatile
    var failingConnects = 0
    val connectAttempts = AtomicInteger()
    private val _hellos = SyncList<HelloRecord>()
    private val _records = SyncList<TraceRecord>()
    private val _connections = SyncList<Connection>()

    /** Copies, safe to read while the inspector keeps sending */
    val hellos: List<HelloRecord> get() = _hellos.copy()
    val records: List<TraceRecord> get() = _records.copy()
    val connections: List<Connection> get() = _connections.copy()

    /** When set, sending a frame suspends until it completes, to simulate a slow viewer */
    @Volatile
    var sendGate: CompletableDeferred<Unit>? = null

    /** Number of connections the viewer closes right after receiving the hello, without answering */
    @Volatile
    var closingOnHello = 0

    /** When set, connecting suspends until it completes, to simulate a viewer that starts later */
    @Volatile
    var connectGate: CompletableDeferred<Unit>? = null

    override suspend fun connect(): InspectorConnection {
        connectGate?.await()
        connectAttempts.incrementAndGet()
        if (failingConnects > 0) {
            failingConnects--
            throw java.net.ConnectException("Connection refused")
        }
        return Connection().also { _connections += it }
    }

    inner class Connection : InspectorConnection {
        private val incoming = Channel<String>(Channel.UNLIMITED)
        private var handshakeDone = false
        private val _records = SyncList<TraceRecord>()
        val records: List<TraceRecord> get() = _records.copy()

        @Volatile
        var isClosed = false
            private set

        override suspend fun send(text: String) {
            val decoded = LiveProtocol.decodeFrame(text).map { (it as DecodedLine.Record).record }
            if (!handshakeDone) {
                handshakeDone = true
                val hello = decoded.single() as HelloRecord
                _hellos += hello
                if (closingOnHello > 0) {
                    closingOnHello--
                    incoming.close()
                    return
                }
                answer(hello)?.let { incoming.send(LiveProtocol.encodeFrame(listOf(it))) }
                return
            }
            sendGate?.await()
            _records += decoded
            this@FakeViewer._records += decoded
        }

        override suspend fun receive(): String? = incoming.receiveCatching().getOrNull()

        override suspend fun close() {
            isClosed = true
            incoming.close()
        }

        /** The viewer goes away */
        fun closeByPeer() {
            incoming.close()
        }
    }
}

private class SyncList<T> {
    private val list = ArrayList<T>()
    operator fun plusAssign(item: T) = synchronized(list) { list += item }
    operator fun plusAssign(items: List<T>) = synchronized(list) { list += items }
    fun copy(): List<T> = synchronized(list) { list.toList() }
}

suspend fun awaitUntil(timeout: Duration = 5.seconds, condition: suspend () -> Boolean) {
    withTimeout(timeout) {
        while (!condition()) delay(10)
    }
}

/**
 * Checks the stream rule of [LiveProtocol]: for every machine, records have contiguous sequence numbers, and every
 * jump is explained by a gap followed by a snapshot.
 */
fun List<TraceRecord>.checkSequenceIntegrity() {
    val expected = HashMap<String, Long>()
    var pendingSnapshot: Pair<String, Long>? = null
    for (record in this) {
        val snapshotOf = pendingSnapshot
        if (snapshotOf != null) {
            val (m, seq) = snapshotOf
            check(record is SnapshotRecord && record.m == m && record.seq == seq) { "gap of $m not followed by snapshot: $record" }
            expected[m] = seq + 1
            pendingSnapshot = null
            continue
        }
        when (record) {
            is StartedRecord -> expected[record.m] = record.seq + 1
            is GapRecord -> {
                val next = expected[record.m]
                check(next == null || record.fromSeq == next) { "gap $record does not start at $next" }
                pendingSnapshot = record.m to record.toSeq
            }
            is MachineRecord -> {
                val next = expected[record.m]
                check(next != null) { "record before started: $record" }
                check(record.seq == next) { "expected seq $next of ${record.m}, got $record" }
                expected[record.m] = next + 1
            }
            is DetachedRecord -> expected.remove(record.m)
            else -> Unit
        }
    }
}

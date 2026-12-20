/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace.format

/**
 * Rules of a live trace stream between an app (client) and a viewer such as the IDE plugin (server).
 *
 * Transport: a WebSocket connection to `ws://<host>:<port>[PATH]`, [DEFAULT_PORT] by default.
 *
 * Framing: every message is a text frame with one or more records in the JSON Lines format of [TraceJsonLines],
 * separated by `\n` (see [encodeFrame] and [decodeFrame]). A frame never splits a record.
 *
 * Handshake:
 * 1. The client sends a frame with a single [HelloRecord] and nothing else until the server answers.
 * 2. The server answers with a frame with a single [WelcomeRecord] or [RejectRecord].
 *    It rejects a client whose [HelloRecord.v] it cannot read (see [checkCompatibility]).
 * 3. After a welcome the client checks that the server can read its version too. If it cannot, or the server
 *    rejected it, the client tells the user once and does not send to that server again. A server that does not
 *    answer in time may be busy, the client tries again a few times before it gives up the same way.
 * 4. After a welcome the client sends machine records. For each machine it starts with that machine's
 *    [StartedRecord]; if records were not sent since then, a [GapRecord] with [GapReason.NOT_CONNECTED] and a
 *    [SnapshotRecord] follow, so every jump in a machine's sequence numbers is explained by a gap.
 *
 * Each connection is a new stream: after a reconnect the client starts again from the handshake.
 */
@ExperimentalTraceFormatApi
object LiveProtocol {
    const val DEFAULT_PORT = 7381

    /** WebSocket path of the trace stream endpoint */
    const val PATH = "/kstatemachine/trace"

    /** Encodes [records] to the text of one frame */
    fun encodeFrame(records: List<TraceRecord>): String = records.joinToString("\n") { TraceJsonLines.encode(it) }

    /** Decodes the text of one frame. Empty lines are skipped; decoding never throws. */
    fun decodeFrame(text: String): List<DecodedLine> =
        text.split('\n').filter { it.isNotBlank() }.map { TraceJsonLines.decode(it.trimEnd('\r')) }
}

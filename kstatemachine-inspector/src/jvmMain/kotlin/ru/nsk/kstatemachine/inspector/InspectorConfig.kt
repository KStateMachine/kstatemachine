/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.serialization.trace.TraceRecordMapper
import ru.nsk.kstatemachine.trace.format.LiveProtocol
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Settings of a [KStateMachineInspector], set in its configuration block:
 * ```
 * KStateMachineInspector {
 *     appName = "MyApp"
 *     host = "10.0.2.2" // Android emulator
 * }
 * ```
 */
@ExperimentalKStateMachineApi
class InspectorConfig internal constructor() {
    /** Shown by the viewer to tell apps apart */
    var appName: String? = null

    /**
     * Where the viewer listens. `127.0.0.1` for an app on the same computer, `10.0.2.2` for an Android emulator, or
     * `127.0.0.1` on a device after `adb reverse tcp:<port> tcp:<port>`.
     */
    var host: String = "127.0.0.1"

    /** Where the viewer listens */
    var port: Int = LiveProtocol.DEFAULT_PORT

    /**
     * How many records may wait for sending. When the viewer is slower, waiting records are dropped and the viewer
     * resynchronizes from the current state.
     */
    var bufferSize: Int = 10_000

    /** Longer `toString()` results of events, arguments and data are truncated */
    var maxStringLength: Int = TraceRecordMapper.DEFAULT_MAX_STRING_LENGTH

    /**
     * How long to wait for the viewer to answer the handshake. A viewer that does not answer is retried; after
     * several timeouts in a row the inspector gives up, see [InspectorStatus.REFUSED].
     */
    var handshakeTimeout: Duration = 5.seconds

    /** First delay before connecting again, doubled on every failure up to [maxReconnectDelay] */
    var reconnectDelay: Duration = 1.seconds

    var maxReconnectDelay: Duration = 30.seconds

    /** Receives the inspector's messages (connection state, version problems) */
    var logger: (String) -> Unit = { println("KStateMachineInspector: $it") }

    internal fun validate() {
        require(bufferSize > 0) { "bufferSize must be positive" }
        require(maxStringLength > 0) { "maxStringLength must be positive" }
        require(port in 1..65535) { "port must be in 1..65535" }
        require(handshakeTimeout.isPositive()) { "handshakeTimeout must be positive" }
        require(reconnectDelay.isPositive() && maxReconnectDelay >= reconnectDelay) {
            "reconnectDelay must be positive and not greater than maxReconnectDelay"
        }
    }
}

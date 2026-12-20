/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

@file:OptIn(ExperimentalKStateMachineApi::class)

package ru.nsk.kstatemachine.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.state.machineOrNull
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.StateMachineImpl
import kotlin.time.TimeSource

internal typealias TraceEventBuilder =
        (machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark) -> TraceEvent

/**
 * Owns a machine's [Tracer] and guarantees that it never affects the machine: an exception from delivering an event
 * disables this tracer for this machine, is logged once, and is never rethrown.
 */
@OptIn(ExperimentalKStateMachineApi::class)
internal class TracerGuard(private val tracer: Tracer, private val owner: StateMachine) {
    var isEnabled = true
        private set

    suspend fun deliver(event: TraceEvent) {
        if (!isEnabled) return
        try {
            tracer.onTrace(event)
        } catch (t: Throwable) {
            disable(t)
        }
    }

    suspend fun disable(cause: Throwable) {
        if (!isEnabled) return
        isEnabled = false
        try {
            tracer.onTracingDisabled(cause)
        } catch (_: Throwable) {
            // ignored by contract
        }
        try {
            owner.logger.log { "$owner tracer failed and was disabled: $cause" }
        } catch (_: Throwable) {
            // tracing must never break the machine, even through logging
        }
    }
}

/**
 * Delivers an event about this state to the tracer of the machine that owns the state, if it has an enabled one.
 * Like logging and listeners, tracing is per machine: events of a composed (nested) machine go only to its own
 * tracer, never to the tracer of the machine it is composed into.
 * Does nothing (and allocates nothing) without an enabled tracer. If building the event fails, the tracer is disabled.
 */
@OptIn(ExperimentalKStateMachineApi::class)
internal suspend inline fun IState.trace(build: TraceEventBuilder) {
    val machine = machineOrNull() as? StateMachineImpl ?: return
    val guard = machine.tracerGuard?.takeIf { it.isEnabled } ?: return
    val event = try {
        build(machine, machine.nextTraceSeq++, TimeSource.Monotonic.markNow())
    } catch (t: Throwable) {
        guard.disable(t)
        return
    }
    guard.deliver(event)
}

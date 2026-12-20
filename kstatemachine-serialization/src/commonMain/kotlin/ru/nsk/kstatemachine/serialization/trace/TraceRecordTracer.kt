/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.serialization.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.trace.format.*

/**
 * A [Tracer] that converts events to [TraceRecord]s with [mapper] and passes them to [onRecord], on the machine's
 * thread. A base for writers and transports of the trace format.
 *
 * Stream integrity is handled here: an event that cannot be converted is replaced by a [GapRecord] with
 * [GapReason.CONVERSION_FAILED] followed by a [SnapshotRecord], and when the machine disables the tracer a
 * [DetachedRecord] with [DetachReason.TRACER_FAILED] is passed for each machine of this tracer.
 */
@ExperimentalKStateMachineApi
open class TraceRecordTracer(
    val mapper: TraceRecordMapper = TraceRecordMapper(),
    private val onRecord: (TraceRecord) -> Unit,
) : Tracer {
    override fun onTrace(event: TraceEvent) {
        val record = try {
            mapper.map(event)
        } catch (_: Exception) {
            val machineId = mapper.machineId(event.machine)
            onRecord(GapRecord(machineId, event.seq, event.seq, GapReason.CONVERSION_FAILED))
            onRecord(mapper.snapshot(event.machine, event.seq))
            return
        }
        onRecord(record)
    }

    override fun onTracingDisabled(cause: Throwable) {
        mapper.knownMachines.values.forEach {
            onRecord(DetachedRecord(it, DetachReason.TRACER_FAILED, cause.toString()))
        }
    }
}

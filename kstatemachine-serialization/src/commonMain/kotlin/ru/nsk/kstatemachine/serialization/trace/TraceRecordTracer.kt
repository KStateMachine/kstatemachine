/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.serialization.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.trace.format.*

/**
 * A [Tracer] of one machine that converts its events to [TraceRecord]s with [mapper] and passes them to [onRecord],
 * on the machine's thread. A base for writers and transports of the trace format.
 *
 * It traces the first machine that uses it. If another machine uses it, it fails for that machine only (the machine
 * turns tracing off and logs the reason), the first machine is not affected. Create a tracer for each machine,
 * including composed (nested) machines.
 *
 * Stream integrity is handled here: an event that cannot be converted is replaced by a [GapRecord] with
 * [GapReason.CONVERSION_FAILED] followed by a [SnapshotRecord]. When the machine disables the tracer, a
 * [DetachedRecord] with [DetachReason.TRACER_FAILED] is passed, and nothing more.
 *
 * @param machineIdFactory creates the machine id written to the records, once, for the first event. By default
 * `<name>#1` (or `machine#1` for an unnamed machine). Pass a factory with a shared counter to keep ids unique across
 * tracers that write to one stream.
 */
@ExperimentalKStateMachineApi
class TraceRecordTracer(
    private val mapper: TraceRecordMapper = TraceRecordMapper(),
    private val machineIdFactory: (StateMachine) -> String = { "${it.name ?: "machine"}#1" },
    private val onRecord: (TraceRecord) -> Unit,
) : Tracer {
    private var machine: StateMachine? = null
    private var machineId: String? = null
    private var isDisabled = false

    override fun onTrace(event: TraceEvent) {
        if (isDisabled) return
        val id = bind(event.machine)
        val record = try {
            mapper.map(event, id)
        } catch (_: Exception) {
            onRecord(GapRecord(id, event.seq, event.seq, GapReason.CONVERSION_FAILED))
            onRecord(mapper.snapshot(event.machine, id, event.seq))
            return
        }
        onRecord(record)
    }

    override fun onTracingDisabled(cause: Throwable) {
        if (cause is AnotherMachineException) return // only the other machine stopped using this tracer
        if (isDisabled) return
        isDisabled = true
        val id = machineId ?: return
        onRecord(DetachedRecord(id, DetachReason.TRACER_FAILED, cause.toString()))
    }

    /** @return the id of the traced machine */
    private fun bind(eventMachine: StateMachine): String {
        val traced = machine
        if (traced == null) {
            return machineIdFactory(eventMachine).also {
                machine = eventMachine
                machineId = it
            }
        }
        if (eventMachine !== traced) throw AnotherMachineException(traced, eventMachine)
        return checkNotNull(machineId)
    }

    private class AnotherMachineException(traced: StateMachine, other: StateMachine) : IllegalStateException(
        "a trace record tracer traces one machine, it already traces $traced and cannot trace $other. " +
                "Create a tracer for each machine."
    )
}

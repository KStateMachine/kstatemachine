/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.serialization.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.ChildMode
import ru.nsk.kstatemachine.state.DataState
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.state.activeStates
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.trace.*
import ru.nsk.kstatemachine.trace.format.*
import ru.nsk.kstatemachine.transition.EventAndArgument
import ru.nsk.kstatemachine.transition.TransitionParams
import ru.nsk.kstatemachine.transition.unwrappedArgument
import ru.nsk.kstatemachine.transition.unwrappedEvent
import kotlin.time.TimeSource

/**
 * Converts [TraceEvent]s to [TraceRecord]s of the trace format. This is the only place where the library meets the
 * format.
 *
 * Call [map] on the machine's thread (from [Tracer.onTrace]): it captures `toString()` of user objects immediately.
 * `toString()` failures are written as a placeholder text instead of failing the conversion.
 *
 * Each distinct machine gets an id from [machineIdFactory], by default `<name>#<n>` (or `machine#<n>` for unnamed),
 * unique within this mapper. The mapper keeps machines it has seen until they are destroyed.
 *
 * Active state lists ([TransitionCompleteRecord.active], [SnapshotRecord.active]) contain all active states of the
 * machine, same as [ru.nsk.kstatemachine.state.activeStates]: a composed machine is listed, its own states are not.
 *
 * @param maxStringLength longer `toString()` results are truncated
 * @param origin timestamps are microseconds since this mark
 * @param machineIdFactory creates the id of a machine the first time the mapper sees it. Pass a shared factory to keep
 * ids unique across several mappers.
 */
@ExperimentalKStateMachineApi
class TraceRecordMapper(
    private val maxStringLength: Int = DEFAULT_MAX_STRING_LENGTH,
    private val origin: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow(),
    private val machineIdFactory: ((StateMachine) -> String)? = null,
) {
    private val machineIds = mutableMapOf<StateMachine, String>()
    private var machineCounter = 0

    /** Machines this mapper has seen and that are not destroyed yet, with their ids */
    val knownMachines: Map<StateMachine, String> get() = machineIds.toMap()

    fun machineId(machine: StateMachine): String = machineIds.getOrPut(machine) {
        machineIdFactory?.invoke(machine) ?: "${machine.name ?: "machine"}#${++machineCounter}"
    }

    /** Microseconds since [origin] */
    fun timestamp(mark: TimeSource.Monotonic.ValueTimeMark = TimeSource.Monotonic.markNow()): Long =
        (mark - origin).inWholeMicroseconds

    fun map(event: TraceEvent): TraceRecord {
        val m = machineId(event.machine)
        val seq = event.seq
        val ts = timestamp(event.time)
        return when (event) {
            is TraceEvent.Started -> StartedRecord(
                m, seq, ts,
                name = event.machine.name,
                structureHashCode = event.structure.structureHashCode,
                root = event.structure.root.toRecord(),
            )
            is TraceEvent.Stopped -> StoppedRecord(m, seq, ts)
            is TraceEvent.Destroyed -> DestroyedRecord(m, seq, ts).also { machineIds.remove(event.machine) }
            is TraceEvent.FatalError -> FatalErrorRecord(m, seq, ts, event.exception.toString().safeTruncate())
            is TraceEvent.TransitionTriggered -> TransitionTriggeredRecord(
                m, seq, ts,
                transition = event.transitionParams.transition.traceId,
                event = event.transitionParams.eventInfo(),
                targets = event.targetStates.map { it.traceId },
            )
            is TraceEvent.TransitionComplete -> TransitionCompleteRecord(
                m, seq, ts,
                transition = event.transitionParams.transition.traceId,
                active = event.activeStates.map { it.traceId },
            )
            is TraceEvent.StateEntered -> StateEnteredRecord(
                m, seq, ts, event.state.traceId, event.transitionParams.transition.traceId, event.state.dataText()
            )
            is TraceEvent.StateExited -> StateExitedRecord(
                m, seq, ts, event.state.traceId, event.transitionParams.transition.traceId
            )
            is TraceEvent.StateFinished -> StateFinishedRecord(
                m, seq, ts, event.state.traceId, event.transitionParams.transition.traceId
            )
            is TraceEvent.ChoiceResolved -> ChoiceResolvedRecord(
                m, seq, ts, event.state.traceId, event.targetState.traceId
            )
            is TraceEvent.EventIgnored -> EventIgnoredRecord(
                m, seq, ts, event.eventAndArgument.eventInfo(), event.reason.name
            )
            is TraceEvent.EventPending -> EventPendingRecord(m, seq, ts, event.eventAndArgument.eventInfo())
            is TraceEvent.EventDeferred -> EventDeferredRecord(m, seq, ts, event.eventAndArgument.eventInfo())
            is TraceEvent.EventDeferredReleased -> EventReleasedRecord(m, seq, ts, event.eventAndArgument.eventInfo())
            is TraceEvent.EventDeferredCancelled -> EventCancelledRecord(m, seq, ts, eventInfo(event.event, null))
        }
    }

    /**
     * Current active states of [machine] (see [TransitionCompleteRecord.active]). Call on the machine's thread.
     * [seq] should be the seq of the last record of this machine, so readers see no gap.
     */
    fun snapshot(machine: StateMachine, seq: Long): SnapshotRecord =
        SnapshotRecord(
            machineId(machine), seq, timestamp(), machine.activeStates().map { it.traceId },
            stopped = !machine.isRunning && !machine.isDestroyed,
        )

    private fun TransitionParams<*>.eventInfo() = eventInfo(unwrappedEvent, unwrappedArgument)

    private fun EventAndArgument<*>.eventInfo() = eventInfo(event, argument)

    private fun eventInfo(event: Event, argument: Any?) = EventInfo(
        type = event::class.simpleName ?: "Event",
        text = safeToString(event),
        argument = argument?.let { safeToString(it) },
    )

    private fun IState.dataText(): String? {
        if (this !is DataState<*>) return null
        val data = try {
            data
        } catch (_: Throwable) {
            return null
        }
        return safeToString(data)
    }

    private fun safeToString(value: Any): String = try {
        value.toString()
    } catch (t: Throwable) {
        "<toString() failed: ${t::class.simpleName}>"
    }.safeTruncate()

    private fun String.safeTruncate() = if (length <= maxStringLength) this else take(maxStringLength) + "…"

    private fun StateNode.toRecord(): StateNodeRecord = StateNodeRecord(
        id = id,
        name = name,
        kind = kind.name,
        initial = isInitial,
        data = isDataState,
        parallel = childMode == ChildMode.PARALLEL,
        children = children.map { it.toRecord() },
        transitions = transitions.map { it.toRecord() },
    )

    private fun TransitionNode.toRecord() = TransitionNodeRecord(
        id = id,
        name = name,
        event = eventType,
        type = type.name,
        targets = targets,
        joinSources = joinSources,
    )

    companion object {
        const val DEFAULT_MAX_STRING_LENGTH = 1024
    }
}

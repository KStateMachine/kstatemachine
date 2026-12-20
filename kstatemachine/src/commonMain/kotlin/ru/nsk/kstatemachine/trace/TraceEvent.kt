/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.event.DeferredEvent
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.transition.EventAndArgument
import ru.nsk.kstatemachine.transition.TransitionParams
import ru.nsk.kstatemachine.transition.unwrappedEvent
import kotlin.time.TimeSource

/**
 * Structured description of something a state machine did. Delivered to a [Tracer].
 *
 * Events reference live machine objects (states, transitions, events). A tracer that keeps events for later must be
 * aware that those objects keep changing; capture what it needs (for example `toString()` or [traceId]) in
 * [Tracer.onTrace].
 */
@ExperimentalKStateMachineApi
sealed class TraceEvent(
    /** The machine where the event happened, its tracer receives the event */
    val machine: StateMachine,
    /**
     * Sequence number of the event within [machine], starting from 0. It increments by one for every event about
     * [machine] delivered to its tracer, so a tracer that filters events sees gaps.
     */
    val seq: Long,
    val time: TimeSource.Monotonic.ValueTimeMark,
) {
    /** Human readable one-line description, without [seq] and machine prefix */
    abstract val description: String

    /** Human readable one-line representation, used by [TextTracer] */
    fun format() = "#$seq ${machine.name ?: "StateMachine"}: $description"

    override fun toString() = format()

    /**
     * The machine started. [structure] describes its states and transitions, so a trace is self-describing.
     */
    class Started internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val structure: MachineStructure,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "started"
    }

    class Stopped internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "stopped"
    }

    class Destroyed internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "destroyed"
    }

    /** An exception escaped event processing. The machine is destroyed after it. */
    class FatalError internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val exception: Throwable,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "fatal error, machine will be destroyed: $exception"
    }

    /** A transition was selected for an event and is about to switch states. */
    class TransitionTriggered internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val transitionParams: TransitionParams<*>,
        /** Empty for a target-less transition */
        val targetStates: Set<IState>,
    ) : TraceEvent(machine, seq, time) {
        override val description: String
            get() {
                val event = transitionParams.unwrappedEvent
                val targets = if (targetStates.isNotEmpty()) "to [${targetStates.joinToString()}]" else "[target-less]"
                return "${event::class.simpleName} triggers ${transitionParams.transition} from " +
                        "${transitionParams.transition.sourceState} $targets"
            }
    }

    /** A transition finished. [activeStates] are the machine's active states after it. */
    class TransitionComplete internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val transitionParams: TransitionParams<*>,
        val activeStates: Set<IState>,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "${transitionParams.transition} complete, active [${activeStates.joinToString()}]"
    }

    class StateEntered internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val state: IState,
        val transitionParams: TransitionParams<*>,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "entered $state"
    }

    class StateExited internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val state: IState,
        val transitionParams: TransitionParams<*>,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "exited $state"
    }

    class StateFinished internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val state: IState,
        val transitionParams: TransitionParams<*>,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "$state finished"
    }

    /** A choice pseudo-state resolved its target. */
    class ChoiceResolved internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val state: IState,
        val targetState: IState,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "$state resolved to $targetState"
    }

    /** An event did not cause a transition. */
    class EventIgnored internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val eventAndArgument: EventAndArgument<*>,
        val reason: IgnoreReason,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "ignored ${eventAndArgument.event::class.simpleName}: ${reason.text}"
    }

    /** An event arrived while another one was being processed, it is handed to the pending event handler. */
    class EventPending internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val eventAndArgument: EventAndArgument<*>,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "${eventAndArgument.event::class.simpleName} is pending"
    }

    /** A [DeferredEvent] is held until it is ready. */
    class EventDeferred internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val eventAndArgument: EventAndArgument<*>,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "holds ${eventAndArgument.event::class.simpleName} until it is ready"
    }

    /** A held [DeferredEvent] became ready and is processed now. */
    class EventDeferredReleased internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val eventAndArgument: EventAndArgument<*>,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "releases held ${eventAndArgument.event::class.simpleName}"
    }

    /** A held [DeferredEvent] was cancelled. */
    class EventDeferredCancelled internal constructor(
        machine: StateMachine, seq: Long, time: TimeSource.Monotonic.ValueTimeMark,
        val event: Event,
    ) : TraceEvent(machine, seq, time) {
        override val description get() = "cancelled held ${event::class.simpleName}"
    }
}

/** Why an event did not cause a transition */
@ExperimentalKStateMachineApi
enum class IgnoreReason(internal val text: String) {
    /** No active state has a transition matching the event */
    NO_MATCHING_TRANSITION("no matching transition"),
    /** The machine is finished and does not process events */
    MACHINE_FINISHED("machine is finished"),
    /** The event is a [ru.nsk.kstatemachine.event.ConditionalEvent] whose condition is not satisfied */
    CONDITION_NOT_SATISFIED("event condition is not satisfied"),
}

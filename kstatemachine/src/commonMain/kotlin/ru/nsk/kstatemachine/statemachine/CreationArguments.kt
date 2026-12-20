/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2024.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.statemachine

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.Tracer
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

enum class NonBlankNamesRequirement {
    DISABLED,
    STATES,
    TRANSITIONS,
    STATES_AND_TRANSITIONS,
}

interface CreationArguments {
    /**
     * Allows the library to automatically call destroy() on current state owning machine instance if user tries
     * to reuse its states in another machine. Usually this is a result of using object states in sequentially created
     * similar machines. destroy() will be called on the previous machine instance.
     * If set to false an exception will be thrown on state reuse attempt.
     * Default: true
     */
    val autoDestroyOnStatesReuse: Boolean

    /**
     * Enables Undo transition.
     * Default: false
     */
    val isUndoEnabled: Boolean

    /**
     * If set to true, when multiple transitions match event the first matching transition is selected.
     * if set to false, when multiple transitions match event exception is thrown.
     * Default: false
     */
    val doNotThrowOnMultipleTransitionsMatch: Boolean

    /**
     * If enabled, throws exception on the machine start,
     * if it contains states or transitions with null or blank names
     * Default: DISABLED
     */
    val requireNonBlankNames: NonBlankNamesRequirement

    /**
     * If set, enables incoming events recording in order to restore [StateMachine] later.
     * By default, event recording is disabled.
     * Use [StateMachine.eventRecorder] to access the recording result.
     * Default: null
     */
    val eventRecordingArguments: EventRecordingArguments?

    /**
     * The library checks if you are trying to use multithreaded Dispatcher like
     * Dispatchers.Default or Dispatcher.IO which is usually an error.
     * @see [https://kstatemachine.github.io/kstatemachine/pages/multithreading.html#use-single-threaded-coroutinescope]
     * You can skip this validation setting the flag to true.
     * Default: false
     */
    val skipCoroutineScopeValidityCheck: Boolean

    /**
     * If set, the machine reports structured [TraceEvent]s about everything it does to this [Tracer].
     * A failing tracer never affects the machine, see [Tracer] for the contract.
     * Tracing is per machine: a machine composed into this one is not traced by this tracer, set one on it as well.
     * Not part of [ru.nsk.kstatemachine.visitors.structureHashCode].
     * Default: null
     */
    @ExperimentalKStateMachineApi
    val tracer: Tracer? get() = null
}

interface CreationArgumentsBuilder : CreationArguments {
    override var autoDestroyOnStatesReuse: Boolean
    override var isUndoEnabled: Boolean
    override var doNotThrowOnMultipleTransitionsMatch: Boolean
    override var requireNonBlankNames: NonBlankNamesRequirement
    override var eventRecordingArguments: EventRecordingArguments?
    override var skipCoroutineScopeValidityCheck: Boolean

    @ExperimentalKStateMachineApi
    override var tracer: Tracer?
}

private data class CreationArgumentsBuilderImpl(
    override var autoDestroyOnStatesReuse: Boolean = true,
    override var isUndoEnabled: Boolean = false,
    override var doNotThrowOnMultipleTransitionsMatch: Boolean = false,
    override var requireNonBlankNames: NonBlankNamesRequirement = NonBlankNamesRequirement.DISABLED,
    override var eventRecordingArguments: EventRecordingArguments? = null,
    override var skipCoroutineScopeValidityCheck: Boolean = false,
) : CreationArgumentsBuilder {
    /**
     * Intentionally not a constructor property: it must not take part in data class toString()/equals(),
     * because toString() is a part of structureHashCode, which must not depend on tracing.
     */
    @ExperimentalKStateMachineApi
    override var tracer: Tracer? = null
}

@OptIn(ExperimentalContracts::class, ExperimentalKStateMachineApi::class)
fun buildCreationArguments(builder: CreationArgumentsBuilder.() -> Unit): CreationArguments {
    contract {
        callsInPlace(builder, InvocationKind.EXACTLY_ONCE)
    }
    val built = CreationArgumentsBuilderImpl().apply(builder)
    return built.copy().also { it.tracer = built.tracer }
}

interface EventRecordingArguments {
    /**
     * If enabled removes all recorded events when detects that the machine was stopped and started again.
     * Default: true
     */
    val clearRecordsOnMachineRestart: Boolean

    /**
     * If enabled skips ignored events, supposing they do not affect restoration of the machine
     * Default: true
     */
    val skipIgnoredEvents: Boolean
}

interface EventRecordingArgumentsBuilder : EventRecordingArguments {
    override var clearRecordsOnMachineRestart: Boolean
    override var skipIgnoredEvents: Boolean
}

private data class EventRecordingArgumentsBuilderImpl(
    override var clearRecordsOnMachineRestart: Boolean = true,
    override var skipIgnoredEvents: Boolean = true,
) : EventRecordingArgumentsBuilder

@OptIn(ExperimentalContracts::class)
fun buildEventRecordingArguments(builder: EventRecordingArgumentsBuilder.() -> Unit): EventRecordingArguments {
    contract {
        callsInPlace(builder, InvocationKind.EXACTLY_ONCE)
    }
    return EventRecordingArgumentsBuilderImpl().apply(builder).copy()
}



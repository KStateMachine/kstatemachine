/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2024.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.statemachine

import ru.nsk.kstatemachine.event.DeferredEvent
import ru.nsk.kstatemachine.state.ChildMode
import ru.nsk.kstatemachine.state.DataState
import ru.nsk.kstatemachine.state.DefaultState
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.transition.EventAndArgument

/**
 * Defines state machine API for internal library usage.
 */
internal abstract class InternalStateMachine(name: String?, childMode: ChildMode) :
    BuildingStateMachine, DefaultState(name, childMode) {
    internal abstract val areListenersMuted: Boolean
    internal abstract fun openListenersMutationSection(): ListenersMutationSection

    internal abstract suspend fun startFrom(states: Set<IState>, argument: Any?)
    internal abstract suspend fun <D : Any> startFrom(state: DataState<D>, data: D, argument: Any?)

    /**
     * Repeats recorded decision without calling [DeferredEvent.isReady]: [ProcessingResult.PENDING] event is held and
     * might be released only after the next event, others are processed.
     */
    internal abstract suspend fun restoreDeferredEvent(
        eventAndArgument: EventAndArgument<*>,
        recordedResult: ProcessingResult
    ): ProcessingResult

    internal abstract fun delayListenerException(exception: Exception)
}
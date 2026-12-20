/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.metainfo.JoinTransitionMetaInfo
import ru.nsk.kstatemachine.metainfo.findMetaInfo
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.state.pseudo.UndoState
import ru.nsk.kstatemachine.statemachine.START_TRANSITION_NAME
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.UNDO_TRANSITION_NAME
import ru.nsk.kstatemachine.transition.*
import ru.nsk.kstatemachine.transition.TransitionDirectionProducerPolicy.CollectTargetStatesPolicy
import ru.nsk.kstatemachine.visitors.structureHashCode

/**
 * Read-only snapshot of a machine's states and transitions. Ids match [traceId] of the live objects, so trace events
 * can be correlated with it.
 */
@ExperimentalKStateMachineApi
class MachineStructure internal constructor(
    val root: StateNode,
    /** Same value as [structureHashCode] of the machine */
    val structureHashCode: Int,
) {
    override fun toString() = "MachineStructure(root=${root.id}, structureHashCode=$structureHashCode)"
}

@ExperimentalKStateMachineApi
enum class StateNodeKind {
    /**
     * A state machine: the root one, or a composed (nested) one. A composed machine is a leaf without children and
     * transitions, it is traced separately by its own tracer.
     */
    MACHINE,
    STATE,
    FINAL,
    /** Choice pseudo-state, its targets are computed at runtime */
    CHOICE,
    HISTORY_SHALLOW,
    HISTORY_DEEP,
    /** Library-generated state that supports undo transitions */
    UNDO,
    /** Any other pseudo-state */
    PSEUDO,
}

@ExperimentalKStateMachineApi
class StateNode internal constructor(
    /** [traceId] of the state */
    val id: String,
    val name: String?,
    val kind: StateNodeKind,
    /** True if this state is the initial state of its parent */
    val isInitial: Boolean,
    val isDataState: Boolean,
    val childMode: ChildMode,
    val children: List<StateNode>,
    /** Transitions declared on this state. Library-generated start and undo transitions are not listed. */
    val transitions: List<TransitionNode>,
) {
    override fun toString() = "StateNode($id, $kind)"
}

@ExperimentalKStateMachineApi
class TransitionNode internal constructor(
    /** [traceId] of the transition */
    val id: String,
    val name: String?,
    /** Simple class name of the event the transition matches */
    val eventType: String?,
    val type: TransitionType,
    /**
     * Ids of target states, empty for a target-less transition, `null` when targets are computed at runtime
     * (conditional transitions) and are not known statically.
     */
    val targets: List<String>?,
    /** For join transitions, ids of the states that must all be finished */
    val joinSources: List<String>,
) {
    override fun toString() = "TransitionNode($id -> $targets)"
}

/**
 * Captures the structure of this machine. Machines composed into it are leaf nodes of kind [StateNodeKind.MACHINE]:
 * they manage their states by their own and are traced separately (the root node of a composed machine's own structure
 * has the same id as its leaf node here).
 * Statically known transition targets are resolved without calling conditional lambdas, the same way as
 * PlantUML export without `unsafeCallConditionalLambdas` does.
 */
@ExperimentalKStateMachineApi
suspend fun StateMachine.captureStructure(): MachineStructure =
    MachineStructure(StructureBuilder.buildNode(this), structureHashCode)

/**
 * Not a [ru.nsk.kstatemachine.visitors.CoVisitor] on purpose: it is used while the machine is processing an event, so it
 * must not switch coroutine context, and it builds a tree which is natural to do with recursion.
 */
@OptIn(ExperimentalKStateMachineApi::class)
private object StructureBuilder {
    private val libraryTransitionNames = setOf(START_TRANSITION_NAME, UNDO_TRANSITION_NAME)

    suspend fun buildNode(state: IState, isRoot: Boolean = true): StateNode {
        val isComposedMachine = !isRoot && state is StateMachine
        return StateNode(
            id = state.traceId,
            name = state.name,
            kind = state.kind(),
            isInitial = state.parent?.initialState === state,
            isDataState = state is DataState<*>,
            childMode = state.childMode,
            children = if (isComposedMachine) emptyList() else state.states.map { buildNode(it, isRoot = false) },
            transitions = if (isComposedMachine) emptyList() else state.transitions
                .filter { it.name !in libraryTransitionNames }
                .map { buildTransition(it) },
        )
    }

    private fun IState.kind() = when (this) {
        is StateMachine -> StateNodeKind.MACHINE
        is HistoryState -> when (historyType) {
            HistoryType.SHALLOW -> StateNodeKind.HISTORY_SHALLOW
            HistoryType.DEEP -> StateNodeKind.HISTORY_DEEP
        }
        is UndoState -> StateNodeKind.UNDO
        is RedirectPseudoState -> StateNodeKind.CHOICE
        is PseudoState -> StateNodeKind.PSEUDO
        is IFinalState -> StateNodeKind.FINAL
        else -> StateNodeKind.STATE
    }

    private suspend fun <E : Event> buildTransition(transition: Transition<E>): TransitionNode {
        val direction = (transition as? InternalTransition<E>)
            ?.produceTargetStateDirection(CollectTargetStatesPolicy())
        val targets = when (direction) {
            is TargetState -> direction.targetStates.map { it.traceId }
            Stay -> emptyList()
            NoTransition, null -> null
        }
        return TransitionNode(
            id = transition.traceId,
            name = transition.name,
            eventType = transition.eventMatcher.eventClass.simpleName,
            type = transition.type,
            targets = targets,
            joinSources = transition.metaInfo.findMetaInfo<JoinTransitionMetaInfo>()
                ?.joinStates?.map { it.traceId }.orEmpty(),
        )
    }
}

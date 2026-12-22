/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.statemachine.START_TRANSITION_NAME
import ru.nsk.kstatemachine.statemachine.STARTING_TRANSITION_NAME
import ru.nsk.kstatemachine.statemachine.UNDO_TRANSITION_NAME
import ru.nsk.kstatemachine.transition.Transition

/**
 * Stable identifier of a state inside its machine tree, used by [MachineStructure] and to correlate [TraceEvent]s
 * with it.
 *
 * It is a path from the root machine: segments separated by `/`, each one is the state name, or `#<index>` (index
 * among siblings in declaration order) for a state without a name or with a name its siblings share.
 * Characters `/`, `#`, `@` and `%` inside names are percent-encoded, so `#` always marks an index.
 *
 * Example: `traffic/red`, `traffic/#2`.
 */
@ExperimentalKStateMachineApi
val IState.traceId: String
    get() {
        val segments = ArrayDeque<String>()
        var current: IState? = this
        while (current != null) {
            segments.addFirst(current.idSegment())
            current = current.parent
        }
        return segments.joinToString(SEPARATOR)
    }

/**
 * Stable identifier of a transition: `<source state traceId>@<name>` for a named transition with a unique name
 * among the transitions of its source state, otherwise `<source state traceId>@#<index>` where index counts user
 * transitions of the source state in declaration order (library-generated transitions are not counted).
 * Library-generated start and undo transitions have ids `<machine traceId>@#start` and `<machine traceId>@#undo`, where
 * the machine traceId is the id of the machine's own state (its root in [MachineStructure]).
 * Everything that happens while the machine starts (including the machine entering itself) has the start id.
 *
 * Example: `traffic/red@switch`, `traffic/red@#0`.
 */
@ExperimentalKStateMachineApi
val Transition<*>.traceId: String
    get() {
        val source = sourceState.traceId
        when (name) {
            START_TRANSITION_NAME -> return "$source@#start"
            UNDO_TRANSITION_NAME -> return "$source@#undo"
        }
        val siblings = sourceState.transitions.filter { it.name != START_TRANSITION_NAME && it.name != UNDO_TRANSITION_NAME }
        val index = siblings.indexOfFirst { it === this }
        // the library's transition for the machine entering itself is not added to any state
        if (index == -1 && name == STARTING_TRANSITION_NAME) return "$source@#start"
        val name = name
        if (!name.isNullOrBlank() && siblings.count { it.name == name } == 1)
            return "$source@${name.encodeIdPart()}"
        return "$source@#$index"
    }

private const val SEPARATOR = "/"

private fun IState.idSegment(): String {
    val parent = parent ?: return name?.takeIf { it.isNotBlank() }?.encodeIdPart() ?: "#0"
    val siblings = parent.states
    val name = name
    if (!name.isNullOrBlank() && siblings.count { it.name == name } == 1) return name.encodeIdPart()
    return "#${siblings.indexOfFirst { it === this }}"
}

private fun String.encodeIdPart() = replace("%", "%25").replace("/", "%2F").replace("#", "%23").replace("@", "%40")

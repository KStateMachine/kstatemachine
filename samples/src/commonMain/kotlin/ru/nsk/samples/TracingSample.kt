/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.samples

import kotlinx.coroutines.runBlocking
import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStateMachine
import ru.nsk.kstatemachine.trace.InMemoryTracer
import ru.nsk.kstatemachine.trace.TextTracer
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.samples.TracingSample.SwitchEvent
import ru.nsk.samples.TracingSample.UnknownEvent

private object TracingSample {
    object SwitchEvent : Event {
        override fun toString() = "SwitchEvent"
    }

    object UnknownEvent : Event {
        override fun toString() = "UnknownEvent"
    }
}

/**
 * Prints every trace event and keeps the last ones in memory, then inspects ignored events.
 */
@OptIn(ExperimentalKStateMachineApi::class)
fun main() = runBlocking {
    val recent = InMemoryTracer(capacity = 100)

    val machine = createStateMachine(
        this,
        name = "Traffic light",
        creationArguments = buildCreationArguments {
            // Each tracer is isolated: if one of them fails, the other keeps working
            tracer = Tracer.of(TextTracer(::println), recent)
        }
    ) {
        val yellow = state("yellow")
        initialState("red") {
            transition<SwitchEvent>("switch") { targetState = yellow }
        }
    }

    machine.processEvent(SwitchEvent)
    machine.processEvent(UnknownEvent)

    recent.events.filterIsInstance<TraceEvent.EventIgnored>().forEach {
        println("Ignored ${it.eventAndArgument.event}, reason: ${it.reason}")
    }
}

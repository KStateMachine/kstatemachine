/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.samples

import kotlinx.coroutines.runBlocking
import ru.nsk.kstatemachine.event.DeferredEvent
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.State
import ru.nsk.kstatemachine.state.activeStates
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.onEntry
import ru.nsk.kstatemachine.state.state
import ru.nsk.kstatemachine.state.transition
import ru.nsk.kstatemachine.statemachine.ProcessingResult
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.createStateMachine
import ru.nsk.samples.DeferredEventSample.ClickEvent
import ru.nsk.samples.DeferredEventSample.OperationCompleteEvent

private object DeferredEventSample {
    /** Delegation allows to specify the condition by lambda */
    class ClickEvent(val operation: String, condition: DeferredEvent) : DeferredEvent by condition

    object OperationCompleteEvent : Event
}

/**
 * Demonstrates [DeferredEvent].
 *
 * A user clicks a button while the machine is busy with another operation.
 * The click is not lost, the machine holds it until the "idle" state becomes active.
 */
fun main() = runBlocking {
    lateinit var idle: State
    lateinit var processing: State
    val startedOperations = mutableListOf<String>()

    val machine = createStateMachine(this, name = "DeferredEventSample") {
        logger = StateMachine.Logger { println(it()) }

        processing = state("processing") {
            onEntry {
                val operation = (it.event as ClickEvent).operation
                println("Processing operation: $operation")
                startedOperations += operation
            }
            // there is no transition for ClickEvent here
        }

        idle = initialState("idle") {
            transition<ClickEvent> { targetState = processing }
        }

        processing.transition<OperationCompleteEvent> { targetState = idle }
    }

    fun click(operation: String) = ClickEvent(operation) { it.activeStates().contains(idle) }

    // The machine is idle, the event is processed immediately
    check(machine.processEvent(click("save")) == ProcessingResult.PROCESSED)

    // The machine is busy, it holds the events until they are ready
    check(machine.processEvent(click("upload")) == ProcessingResult.PENDING)
    check(machine.processEvent(click("share")) == ProcessingResult.PENDING)
    check(startedOperations == listOf("save"))

    // Held events are released one by one, as "upload" makes the machine busy again
    machine.processEvent(OperationCompleteEvent)
    check(startedOperations == listOf("save", "upload"))

    machine.processEvent(OperationCompleteEvent)
    check(startedOperations == listOf("save", "upload", "share"))

    machine.processEvent(OperationCompleteEvent)
    check(idle in machine.activeStates())
    println("Done")
}

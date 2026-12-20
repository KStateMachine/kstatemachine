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
import ru.nsk.kstatemachine.serialization.trace.JsonLinesTraceWriter
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStateMachine
import ru.nsk.kstatemachine.trace.format.DecodedLine
import ru.nsk.kstatemachine.trace.format.ExperimentalTraceFormatApi
import ru.nsk.kstatemachine.trace.format.HeaderRecord
import ru.nsk.kstatemachine.trace.format.TraceJsonLines
import ru.nsk.kstatemachine.trace.format.checkCompatibility
import ru.nsk.samples.TraceFileSample.SwitchEvent

private object TraceFileSample {
    object SwitchEvent : Event
}

/**
 * Writes a trace in the versioned JSON Lines format (normally to a `.ksmtrace` file), then reads it back.
 */
@OptIn(ExperimentalKStateMachineApi::class, ExperimentalTraceFormatApi::class)
fun main() = runBlocking {
    val lines = mutableListOf<String>() // a file in a real app, see JsonLinesTraceWriter docs

    val machine = createStateMachine(
        this,
        name = "Traffic light",
        creationArguments = buildCreationArguments {
            tracer = JsonLinesTraceWriter(appName = "TraceFileSample") { lines += it }
        }
    ) {
        val yellow = state("yellow")
        initialState("red") {
            transition<SwitchEvent>("switch") { targetState = yellow }
        }
    }
    machine.processEvent(SwitchEvent)

    lines.forEach(::println)

    // Reading never throws: each line is a record, an unknown record type or a malformed line
    val records = lines.map { TraceJsonLines.decode(it) }.filterIsInstance<DecodedLine.Record>().map { it.record }
    val header = records.first() as HeaderRecord
    println("Format ${header.v}: ${checkCompatibility(header.v)}, ${records.size} records")
}

/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.serialization.trace

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.types.shouldBeInstanceOf
import ru.nsk.kstatemachine.CoroutineStarterType
import ru.nsk.kstatemachine.SwitchEvent
import ru.nsk.kstatemachine.SwitchEventL1
import ru.nsk.kstatemachine.TestException
import ru.nsk.kstatemachine.createTestStateMachine
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.destroy
import ru.nsk.kstatemachine.statemachine.stop
import ru.nsk.kstatemachine.transition.targetState
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.trace.format.*

private object BadToStringEvent : Event {
    override fun toString(): String = throw TestException("toString")
}

private fun List<String>.decodeAll() = map { TraceJsonLines.decode(it).shouldBeInstanceOf<DecodedLine.Record>().record }

class JsonLinesTraceWriterTest : FreeSpec({
    CoroutineStarterType.entries.forEach { coroutineStarterType ->
        "$coroutineStarterType" - {
            "writes a readable trace of a machine" {
                val lines = mutableListOf<String>()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    name = "machine",
                    creationArguments = buildCreationArguments {
                        tracer = JsonLinesTraceWriter(appName = "test") { lines += it }
                    },
                ) {
                    val counter = dataState<Int>("counter", defaultData = 7)
                    initialState("idle") {
                        transitionConditionally<SwitchEvent>("go") { direction = { targetState(counter) } }
                    }
                }
                machine.processEvent(SwitchEvent, argument = 5)
                machine.processEvent(SwitchEventL1)
                machine.processEvent(BadToStringEvent)
                machine.destroy()

                val records = lines.decodeAll()
                records.first() shouldBe HeaderRecord(TRACE_FORMAT_VERSION, appName = "test")
                records.map { it::class.simpleName } shouldContainExactly listOf(
                    "HeaderRecord", "StartedRecord", "StateEnteredRecord", "TransitionTriggeredRecord",
                    "StateEnteredRecord", "TransitionCompleteRecord",
                    "TransitionTriggeredRecord", "StateExitedRecord", "StateEnteredRecord", "TransitionCompleteRecord",
                    "EventIgnoredRecord", "EventIgnoredRecord", "StoppedRecord", "DestroyedRecord",
                )

                val started = records[1].shouldBeInstanceOf<StartedRecord>()
                started.m shouldBe "machine#1"
                started.root.children.map { it.id } shouldContainExactly listOf("machine/counter", "machine/idle")

                val triggered = records[6].shouldBeInstanceOf<TransitionTriggeredRecord>()
                triggered.transition shouldBe "machine/idle@go"
                triggered.event.type shouldBe "SwitchEvent"
                triggered.event.argument shouldBe "5"
                triggered.targets shouldContainExactly listOf("machine/counter")

                records[8].shouldBeInstanceOf<StateEnteredRecord>().data shouldBe "7"

                // state records name their transition, the machine's own entry belongs to the start transition
                records[2].shouldBeInstanceOf<StateEnteredRecord>().transition shouldBe "machine@#start"
                records[4].shouldBeInstanceOf<StateEnteredRecord>().transition shouldBe "machine@#start"
                records[7].shouldBeInstanceOf<StateExitedRecord>().transition shouldBe "machine/idle@go"
                records[8].shouldBeInstanceOf<StateEnteredRecord>().transition shouldBe "machine/idle@go"
                records[9].shouldBeInstanceOf<TransitionCompleteRecord>().active shouldContainExactly
                        listOf("machine/counter")

                val badEvent = records[11].shouldBeInstanceOf<EventIgnoredRecord>().event
                badEvent.text shouldBe "<toString() failed: TestException>"

                val seqs = records.filterIsInstance<MachineRecord>().map { it.seq }
                seqs shouldContainExactly seqs.indices.map { it.toLong() }
                records.filterIsInstance<MachineRecord>().zipWithNext().forEach { (a, b) -> (a.ts <= b.ts) shouldBe true }
            }

            "long strings are truncated" {
                val lines = mutableListOf<String>()
                val longEvent = object : Event {
                    override fun toString() = "x".repeat(100)
                }
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments {
                        tracer = JsonLinesTraceWriter(mapper = TraceRecordMapper(maxStringLength = 10)) { lines += it }
                    },
                ) { initialState("a") }
                machine.processEvent(longEvent)

                val ignored = lines.decodeAll().last().shouldBeInstanceOf<EventIgnoredRecord>()
                ignored.event.text shouldBe "x".repeat(10) + "…"
            }

            "writes detached when the machine disables the writer" {
                val lines = mutableListOf<String>()
                var failNext = false
                val writer = JsonLinesTraceWriter { line ->
                    if (failNext && "\"ignored\"" in line) throw TestException("disk full")
                    lines += line
                }
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    name = "machine",
                    creationArguments = buildCreationArguments { tracer = writer },
                ) { initialState("a") }
                failNext = true
                machine.processEvent(SwitchEvent)
                machine.processEvent(SwitchEventL1)

                val last = lines.decodeAll().last().shouldBeInstanceOf<DetachedRecord>()
                last.m shouldBe "machine#1"
                last.reason shouldBe DetachReason.TRACER_FAILED
                last.message!! shouldEndWith "disk full"
                machine.isRunning shouldBe true
            }

            "a writer used by another machine fails only for that machine" {
                val lines = mutableListOf<String>()
                val writer = JsonLinesTraceWriter { lines += it }
                val first = createTestStateMachine(
                    coroutineStarterType,
                    name = "first",
                    creationArguments = buildCreationArguments { tracer = writer },
                ) {
                    val b = state("b")
                    initialState("a") { transition<SwitchEvent> { targetState = b } }
                }
                val second = createTestStateMachine(
                    coroutineStarterType,
                    name = "second",
                    creationArguments = buildCreationArguments { tracer = writer },
                ) {
                    val b = state("b")
                    initialState("a") { transition<SwitchEvent> { targetState = b } }
                }
                second.processEvent(SwitchEvent) // tracing of the second machine is off, it works normally
                first.processEvent(SwitchEvent)

                val records = lines.decodeAll()
                records.filterIsInstance<MachineRecord>().map { it.m }.toSet() shouldBe setOf("first#1")
                records.filterIsInstance<DetachedRecord>().shouldBeEmpty()
                records.last().shouldBeInstanceOf<TransitionCompleteRecord>().active shouldContainExactly
                        listOf("first/b")
                second.activeStates().map { it.name } shouldContainExactly listOf("b")
            }

            "snapshot tells whether the machine is stopped" {
                val mapper = TraceRecordMapper()
                val machine = createTestStateMachine(coroutineStarterType, name = "m") { initialState("a") }
                mapper.snapshot(machine, "m#1", seq = 0).stopped shouldBe false
                machine.stop()
                mapper.snapshot(machine, "m#1", seq = 0).stopped shouldBe true
                mapper.snapshot(machine, "m#1", seq = 0).active.shouldBeEmpty()
            }

            "a composed machine has its own writer, its trace is linked to the parent by ids" {
                val parentLines = mutableListOf<String>()
                val childLines = mutableListOf<String>()
                val child = createTestStateMachine(
                    coroutineStarterType,
                    name = "child",
                    start = false,
                    creationArguments = buildCreationArguments { tracer = JsonLinesTraceWriter { childLines += it } },
                ) {
                    val inner2 = state("inner2")
                    initialState("inner") { transition<SwitchEvent> { targetState = inner2 } }
                }
                createTestStateMachine(
                    coroutineStarterType,
                    name = "parent",
                    creationArguments = buildCreationArguments { tracer = JsonLinesTraceWriter { parentLines += it } },
                ) { addInitialState(child) }
                child.processEvent(SwitchEvent) // a composed machine processes its own events

                val parentRecords = parentLines.decodeAll().filterIsInstance<MachineRecord>()
                val childRecords = childLines.decodeAll().filterIsInstance<MachineRecord>()
                parentRecords.map { it.m }.toSet() shouldBe setOf("parent#1")
                childRecords.map { it.m }.toSet() shouldBe setOf("child#1")
                listOf(parentRecords, childRecords).forEach { records ->
                    records.map { it.seq } shouldContainExactly records.indices.map { it.toLong() }
                }
                // the root of the child's structure is the leaf node of the composed machine in the parent's
                val parentRoot = parentRecords.filterIsInstance<StartedRecord>().single().root
                val childRoot = childRecords.filterIsInstance<StartedRecord>().single().root
                parentRoot.children.single().id shouldBe childRoot.id
                childRoot.id shouldBe "parent/child"
                // active lists of the parent list the composed machine, but not its states
                parentRecords.filterIsInstance<TransitionCompleteRecord>().last().active shouldContainExactly
                        listOf("parent/child")
                childRecords.filterIsInstance<TransitionCompleteRecord>().last().active shouldContainExactly
                        listOf("parent/child/inner2")
            }
        }
    }

    "a tracer can be combined with the writer" {
        val lines = mutableListOf<String>()
        Tracer.of(JsonLinesTraceWriter { lines += it }, Tracer { }) // compiles and is a Tracer
        lines shouldBe emptyList()
    }
})

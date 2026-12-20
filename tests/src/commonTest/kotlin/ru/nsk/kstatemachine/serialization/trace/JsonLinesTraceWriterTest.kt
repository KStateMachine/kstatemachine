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

            "snapshot tells whether the machine is stopped" {
                val mapper = TraceRecordMapper()
                val machine = createTestStateMachine(coroutineStarterType, name = "m") { initialState("a") }
                mapper.snapshot(machine, seq = 0).stopped shouldBe false
                machine.stop()
                mapper.snapshot(machine, seq = 0).stopped shouldBe true
                mapper.snapshot(machine, seq = 0).active.shouldBeEmpty()
            }

            "a shared writer gives composed machines distinct ids, contiguous seq and own active lists" {
                val lines = mutableListOf<String>()
                val mapper = TraceRecordMapper()
                val writer = JsonLinesTraceWriter(mapper = mapper) { lines += it }
                val child = createTestStateMachine(
                    coroutineStarterType,
                    name = "child",
                    start = false,
                    creationArguments = buildCreationArguments { tracer = writer },
                ) {
                    val inner2 = state("inner2")
                    initialState("inner") { transition<SwitchEvent> { targetState = inner2 } }
                }
                val parent = createTestStateMachine(
                    coroutineStarterType,
                    name = "parent",
                    creationArguments = buildCreationArguments { tracer = writer },
                ) { addInitialState(child) }
                child.processEvent(SwitchEvent) // a composed machine processes its own events

                val records = lines.decodeAll().filterIsInstance<MachineRecord>()
                records.map { it.m }.toSet() shouldBe setOf("parent#1", "child#2")
                records.filterIsInstance<StateEnteredRecord>().count { it.state == "parent/child/inner2" } shouldBe 1
                records.groupBy { it.m }.forEach { (_, perMachine) ->
                    perMachine.map { it.seq } shouldContainExactly perMachine.indices.map { it.toLong() }
                }
                val complete = records.filterIsInstance<TransitionCompleteRecord>().last()
                complete.m shouldBe "child#2"
                complete.active shouldContainExactly listOf("parent/child/inner2")
                // active lists of the parent list the composed machine, but not its states
                records.filterIsInstance<TransitionCompleteRecord>().first { it.m == "parent#1" }
                    .active shouldContainExactly listOf("parent/child")
                mapper.snapshot(parent, seq = 0).active shouldContainExactly listOf("parent/child")
                mapper.snapshot(child, seq = 0).active shouldContainExactly listOf("parent/child/inner2")
            }
        }
    }

    "a tracer can be combined with the writer" {
        val lines = mutableListOf<String>()
        Tracer.of(JsonLinesTraceWriter { lines += it }, Tracer { }) // compiles and is a Tracer
        lines shouldBe emptyList()
    }
})

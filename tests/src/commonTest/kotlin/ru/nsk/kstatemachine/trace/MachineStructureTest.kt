/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import ru.nsk.kstatemachine.CoroutineStarterType
import ru.nsk.kstatemachine.SwitchEvent
import ru.nsk.kstatemachine.SwitchEventL1
import ru.nsk.kstatemachine.createTestStateMachine
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.transition.TransitionType
import ru.nsk.kstatemachine.transition.targetState
import ru.nsk.kstatemachine.visitors.structureHashCode

private fun StateNode.child(name: String) = children.single { it.name == name }

/** All nodes of the tree, depth first */
private fun StateNode.flatten(): List<StateNode> = listOf(this) + children.flatMap { it.flatten() }

class MachineStructureTest : FreeSpec({
    CoroutineStarterType.entries.forEach { coroutineStarterType ->
        "$coroutineStarterType" - {
            "captures hierarchy, kinds and transitions" {
                val machine = createTestStateMachine(coroutineStarterType, name = "machine", start = false) {
                    val done = finalState("done")
                    initialState("work") {
                        val second = state("second") {
                            transition<SwitchEvent>("finish") { targetState = done }
                        }
                        initialState("first") {
                            transition<SwitchEvent>("next") { targetState = second }
                            transition<SwitchEventL1>("stay") // target-less
                        }
                        historyState("history", historyType = HistoryType.DEEP)
                    }
                    state("regions", ChildMode.PARALLEL) {
                        state("r1")
                        state("r2")
                    }
                    choiceState("choice") { done }
                    dataState<Int>("data", defaultData = 1)
                    transitionConditionally<SwitchEventL1>("conditional") { direction = { targetState(done) } }
                }
                val structure = machine.captureStructure()
                val root = structure.root

                structure.structureHashCode shouldBe machine.structureHashCode
                root.id shouldBe "machine"
                root.kind shouldBe StateNodeKind.MACHINE
                root.children.map { it.name } shouldContainExactly listOf("done", "work", "regions", "choice", "data")

                root.child("done").kind shouldBe StateNodeKind.FINAL
                root.child("choice").kind shouldBe StateNodeKind.CHOICE
                root.child("data").isDataState shouldBe true
                root.child("regions").childMode shouldBe ChildMode.PARALLEL

                val work = root.child("work")
                work.isInitial shouldBe true
                work.id shouldBe "machine/work"
                work.child("first").isInitial shouldBe true
                work.child("second").isInitial shouldBe false
                work.child("history").kind shouldBe StateNodeKind.HISTORY_DEEP

                val first = work.child("first")
                first.transitions.map { it.id } shouldContainExactly listOf("machine/work/first@next", "machine/work/first@stay")
                first.transitions[0].targets shouldContainExactly listOf("machine/work/second")
                first.transitions[0].eventType shouldBe "SwitchEvent"
                first.transitions[0].type shouldBe TransitionType.LOCAL
                first.transitions[1].targets!!.shouldBeEmpty()

                work.child("second").transitions.single().targets shouldContainExactly listOf("machine/done")

                // start transition is library-generated and not listed, conditional targets are not known statically
                val conditional = root.transitions.single()
                conditional.id shouldBe "machine@conditional"
                conditional.targets.shouldBeNull()
            }

            "captures join transitions and composed machines" {
                val child = createTestStateMachine(coroutineStarterType, name = "child", start = false) {
                    val inner2 = state("inner2")
                    initialState("inner") { transition<SwitchEvent> { targetState = inner2 } }
                }
                val machine = createTestStateMachine(coroutineStarterType, name = "machine", start = false) {
                    val processing = state("processing")
                    initialState("parallel", ChildMode.PARALLEL) {
                        lateinit var join1: IState
                        lateinit var join2: IState
                        state("a") {
                            join1 = state("join1")
                            initialState("a1") { transition<SwitchEvent> { targetState = join1 } }
                        }
                        state("b") {
                            join2 = state("join2")
                            initialState("b1") { transition<SwitchEventL1> { targetState = join2 } }
                        }
                        joinTransition(join1, join2, name = "join", targetState = processing)
                    }
                    addState(child)
                }
                val root = machine.captureStructure().root

                val join = root.child("parallel").transitions.single()
                join.id shouldBe "machine/parallel@join"
                join.joinSources shouldContainExactly listOf("machine/parallel/a/join1", "machine/parallel/b/join2")
                join.targets shouldContainExactly listOf("machine/processing")

                val childNode = root.child("child")
                childNode.kind shouldBe StateNodeKind.MACHINE
                childNode.id shouldBe "machine/child"
                // a composed machine is a leaf, it is traced by its own tracer
                childNode.children.shouldBeEmpty()
                childNode.transitions.shouldBeEmpty()
                // its own structure has the same root id and all its states
                val childRoot = child.captureStructure().root
                childRoot.id shouldBe childNode.id
                childRoot.child("inner").transitions.single().targets shouldContainExactly listOf("machine/child/inner2")
            }

            "ids of unnamed states and transitions use indexes" {
                lateinit var unnamed: IState
                val machine = createTestStateMachine(coroutineStarterType, name = "m/x", start = false) {
                    state("named")
                    unnamed = initialState {
                        transition<SwitchEvent>()
                        transition<SwitchEventL1>()
                    }
                }
                val root = machine.captureStructure().root

                root.id shouldBe "m%2Fx"
                unnamed.traceId shouldBe "m%2Fx/#1"
                root.flatten().map { it.id } shouldContainExactly listOf("m%2Fx", "m%2Fx/named", "m%2Fx/#1")
                unnamed.transitions.map { it.traceId } shouldContainExactly listOf("m%2Fx/#1@#0", "m%2Fx/#1@#1")
            }

            "undo state and transition have reserved ids" {
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    name = "machine",
                    creationArguments = buildCreationArguments { isUndoEnabled = true },
                ) {
                    val state2 = state("state2")
                    initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                }
                machine.captureStructure().root.flatten().map { it.kind } shouldContainExactly listOf(
                    StateNodeKind.MACHINE, StateNodeKind.UNDO, StateNodeKind.STATE, StateNodeKind.STATE,
                )
                machine.transitions.map { it.traceId } shouldContainExactly listOf("machine@#start", "machine@#undo")
            }

            "Started event carries the structure with ids matching live objects" {
                val tracer = InMemoryTracer()
                lateinit var state2: IState
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    name = "machine",
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) {
                    state2 = state("state2")
                    initialState("state1") { transition<SwitchEvent>("go") { targetState = state2 } }
                }
                machine.processEvent(SwitchEvent)

                val started = tracer.events.first().shouldBeInstanceOf<TraceEvent.Started>()
                val ids = started.structure.root.flatten().map { it.id }.toSet()
                val transitionIds = started.structure.root.flatten().flatMap { node -> node.transitions.map { it.id } }

                val complete = tracer.events.last().shouldBeInstanceOf<TraceEvent.TransitionComplete>()
                complete.activeStates.forEach { (it.traceId in ids) shouldBe true }
                complete.transitionParams.transition.traceId shouldBe "machine/state1@go"
                transitionIds shouldContainExactly listOf("machine/state1@go")
                state2.traceId shouldBe "machine/state2"
            }
        }
    }
})

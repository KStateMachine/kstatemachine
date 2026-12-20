/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import ru.nsk.kstatemachine.CoroutineStarterType
import ru.nsk.kstatemachine.SwitchEvent
import ru.nsk.kstatemachine.SwitchEventL1
import ru.nsk.kstatemachine.TestException
import ru.nsk.kstatemachine.createTestStateMachine
import ru.nsk.kstatemachine.event.ConditionalEvent
import ru.nsk.kstatemachine.event.DeferredEvent
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.*
import ru.nsk.kstatemachine.testError
import ru.nsk.kstatemachine.transition.onTriggered
import ru.nsk.kstatemachine.visitors.structureHashCode
import kotlin.coroutines.cancellation.CancellationException

private class ConditionEvent(private val satisfied: Boolean) : ConditionalEvent {
    override suspend fun isSatisfied(machine: StateMachine) = satisfied
}

private class ToggleDeferredEvent(var ready: Boolean = false) : DeferredEvent {
    override suspend fun isReady(machine: StateMachine) = ready
}

private object BadToStringEvent : Event {
    override fun toString(): String = testError("toString failure")
}

/** A state whose toString() throws, it fails a [TextTracer] when the state is entered */
private class BadToStringState(name: String) : DefaultState(name) {
    override fun toString(): String = testError("toString failure")
}

private class ThrowingTracer(private val throwOnCall: Int = 1) : Tracer {
    var calls = 0
    var disabledCalls = 0

    override fun onTrace(event: TraceEvent) {
        if (++calls == throwOnCall) throw TestException("tracer failure")
    }

    override fun onTracingDisabled(cause: Throwable) {
        ++disabledCalls
    }
}

private fun List<TraceEvent>.kinds() = map { it::class.simpleName }

/** Builds a simple two state machine and runs a fixed scenario, returns what listeners observed */
private suspend fun runScenario(coroutineStarterType: CoroutineStarterType, tracer: Tracer?): List<String> {
    val observed = mutableListOf<String>()
    val machine = createTestStateMachine(
        coroutineStarterType,
        name = "scenario",
        creationArguments = buildCreationArguments { this.tracer = tracer },
    ) {
        val state2 = addState(BadToStringState("state2")) {
            onEntry { observed += "enter state2" }
            transition<SwitchEvent>("back") { onTriggered { observed += "back triggered" } }
        }
        initialState("state1") {
            onEntry { observed += "enter state1" }
            onExit { observed += "exit state1" }
            transition<SwitchEvent>("forward") {
                targetState = state2
                onTriggered { observed += "forward triggered" }
            }
        }
        onTransitionComplete { activeStates, _ -> observed += "complete ${activeStates.map { it.name }}" }
        ignoredEventHandler = StateMachine.IgnoredEventHandler { observed += "ignored ${it.event::class.simpleName}" }
    }
    observed += "result ${machine.processEvent(SwitchEvent)}"
    observed += "result ${machine.processEvent(SwitchEventL1)}"
    observed += "result ${machine.processEvent(SwitchEvent)}"
    observed += "result ${machine.processEvent(BadToStringEvent)}"
    observed += "active ${machine.activeStates().map { it.name }}"
    machine.stop()
    observed += "running ${machine.isRunning}"
    return observed
}

class TracingTest : FreeSpec({
    CoroutineStarterType.entries.forEach { coroutineStarterType ->
        "$coroutineStarterType" - {
            "events are delivered in order with increasing seq" {
                val tracer = InMemoryTracer()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    name = "machine",
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) {
                    val state2 = state("state2")
                    initialState("state1") {
                        transition<SwitchEvent> { targetState = state2 }
                    }
                }
                machine.processEvent(SwitchEvent)

                val events = tracer.events
                events.kinds() shouldContainExactly listOf(
                    "Started", "StateEntered", "TransitionTriggered", "StateEntered", "TransitionComplete",
                    "TransitionTriggered", "StateExited", "StateEntered", "TransitionComplete",
                )
                events.map { it.seq } shouldContainExactly events.indices.map { it.toLong() }
                events.forEach { it.machine shouldBe machine }
                events.zipWithNext().forEach { (a, b) -> (a.time <= b.time) shouldBe true }

                val complete = events.last() as TraceEvent.TransitionComplete
                complete.activeStates.map { it.name } shouldContainExactly listOf("state2")
                val triggered = events[5] as TraceEvent.TransitionTriggered
                triggered.targetStates.map { it.name } shouldContainExactly listOf("state2")
            }

            "stop and destroy are traced" {
                val tracer = InMemoryTracer()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) { initialState("state1") }
                tracer.clear()
                machine.stop()
                machine.destroy(stop = false)

                // stop() does not exit states, the same as for listeners
                tracer.events.kinds() shouldContainExactly listOf("Stopped", "Destroyed")
            }

            "ignored events carry a reason" - {
                "no matching transition" {
                    val tracer = InMemoryTracer()
                    val machine = createTestStateMachine(
                        coroutineStarterType,
                        creationArguments = buildCreationArguments { this.tracer = tracer },
                    ) { initialState("state1") }
                    tracer.clear()
                    machine.processEvent(SwitchEvent) shouldBe ProcessingResult.IGNORED

                    val ignored = tracer.events.single().shouldBeInstanceOf<TraceEvent.EventIgnored>()
                    ignored.eventAndArgument.event shouldBe SwitchEvent
                    ignored.reason shouldBe IgnoreReason.NO_MATCHING_TRANSITION
                }

                "condition not satisfied" {
                    val tracer = InMemoryTracer()
                    val machine = createTestStateMachine(
                        coroutineStarterType,
                        creationArguments = buildCreationArguments { this.tracer = tracer },
                    ) {
                        val state2 = state("state2")
                        initialState("state1") { transition<ConditionEvent> { targetState = state2 } }
                    }
                    tracer.clear()
                    machine.processEvent(ConditionEvent(satisfied = false)) shouldBe ProcessingResult.IGNORED

                    tracer.events.single().shouldBeInstanceOf<TraceEvent.EventIgnored>()
                        .reason shouldBe IgnoreReason.CONDITION_NOT_SATISFIED
                }

                "machine finished" {
                    val tracer = InMemoryTracer()
                    val machine = createTestStateMachine(
                        coroutineStarterType,
                        creationArguments = buildCreationArguments { this.tracer = tracer },
                    ) { initialFinalState("final") }
                    tracer.clear()
                    machine.processEvent(SwitchEvent) shouldBe ProcessingResult.IGNORED

                    tracer.events.single().shouldBeInstanceOf<TraceEvent.EventIgnored>()
                        .reason shouldBe IgnoreReason.MACHINE_FINISHED
                }

                "reason is reset for the next event" {
                    val tracer = InMemoryTracer()
                    val machine = createTestStateMachine(
                        coroutineStarterType,
                        creationArguments = buildCreationArguments { this.tracer = tracer },
                    ) {
                        val state2 = state("state2")
                        initialState("state1") { transition<ConditionEvent> { targetState = state2 } }
                    }
                    machine.processEvent(ConditionEvent(satisfied = false))
                    tracer.clear()
                    machine.processEvent(SwitchEvent)

                    tracer.events.single().shouldBeInstanceOf<TraceEvent.EventIgnored>()
                        .reason shouldBe IgnoreReason.NO_MATCHING_TRANSITION
                }
            }

            "deferred events are traced when held, released and cancelled" {
                val tracer = InMemoryTracer()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) {
                    val state2 = state("state2")
                    initialState("state1") {
                        transition<ToggleDeferredEvent> { targetState = state2 }
                        transition<SwitchEventL1>()
                    }
                }
                val released = ToggleDeferredEvent()
                val cancelled = ToggleDeferredEvent()
                tracer.clear()

                machine.processEvent(released) shouldBe ProcessingResult.PENDING
                machine.processEvent(cancelled) shouldBe ProcessingResult.PENDING
                machine.cancelDeferredEvent(cancelled) shouldBe true
                released.ready = true
                machine.processEvent(SwitchEventL1)

                tracer.events.kinds() shouldContainExactly listOf(
                    "EventDeferred", "EventDeferred", "EventDeferredCancelled",
                    "TransitionTriggered", "TransitionComplete", // SwitchEventL1 target-less
                    "EventDeferredReleased", "TransitionTriggered", "StateExited", "StateEntered", "TransitionComplete",
                )
                tracer.events[2].shouldBeInstanceOf<TraceEvent.EventDeferredCancelled>().event shouldBe cancelled
                tracer.events[5].shouldBeInstanceOf<TraceEvent.EventDeferredReleased>()
                    .eventAndArgument.event shouldBe released
            }

            "event sent while processing is traced as pending" {
                val tracer = InMemoryTracer()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) {
                    val state2 = state("state2")
                    initialState("state1") {
                        transition<SwitchEvent> {
                            targetState = state2
                            onTriggered { it.transition.sourceState.machine.processEvent(SwitchEventL1) }
                        }
                    }
                }
                tracer.clear()
                machine.processEvent(SwitchEvent)

                val pending = tracer.events[1].shouldBeInstanceOf<TraceEvent.EventPending>()
                pending.eventAndArgument.event shouldBe SwitchEventL1
                tracer.events.last().shouldBeInstanceOf<TraceEvent.EventIgnored>()
                    .eventAndArgument.event shouldBe SwitchEventL1
            }

            "choice resolution and state finish are traced" {
                val tracer = InMemoryTracer()
                lateinit var final: IState
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) {
                    final = finalState("final")
                    val choice = choiceState("choice") { final }
                    initialState("state1") { transition<SwitchEvent> { targetState = choice } }
                }
                tracer.clear()
                machine.processEvent(SwitchEvent)

                val resolved = tracer.events.filterIsInstance<TraceEvent.ChoiceResolved>().single()
                resolved.state.name shouldBe "choice"
                resolved.targetState shouldBe final
                tracer.events.filterIsInstance<TraceEvent.StateFinished>().single().state shouldBe machine
            }

            "fatal error is traced before the machine is destroyed" {
                val tracer = InMemoryTracer()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) {
                    val state2 = state("state2") { onEntry { throw TestException("entry failure") } }
                    initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                    listenerExceptionHandler = StateMachine.ListenerExceptionHandler { throw it }
                }
                tracer.clear()
                shouldThrow<TestException> { machine.processEvent(SwitchEvent) }

                // listener exceptions are delayed, the machine is not destroyed by them
                machine.isDestroyed shouldBe false
                tracer.events.filterIsInstance<TraceEvent.FatalError>().shouldBeEmpty()

                val tracer2 = InMemoryTracer()
                val machine2 = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { this.tracer = tracer2 },
                ) {
                    initialState("state1") {
                        transition<DeferredEvent>()
                    }
                }
                tracer2.clear()
                shouldThrow<TestException> {
                    machine2.processEvent(DeferredEvent { throw TestException("isReady failure") })
                }
                machine2.isDestroyed shouldBe true
                tracer2.events.kinds() shouldContainExactly listOf("EventDeferred", "FatalError", "Destroyed")
                tracer2.events[1].shouldBeInstanceOf<TraceEvent.FatalError>().exception.message shouldBe "isReady failure"
            }

            "failing tracer never affects the machine" - {
                "throwing on the first event" {
                    val reference = runScenario(coroutineStarterType, tracer = null)
                    val tracer = ThrowingTracer(throwOnCall = 1)
                    runScenario(coroutineStarterType, tracer) shouldContainExactly reference
                    tracer.calls shouldBe 1
                    tracer.disabledCalls shouldBe 1
                }

                "throwing in the middle of processing" {
                    val reference = runScenario(coroutineStarterType, tracer = null)
                    val tracer = ThrowingTracer(throwOnCall = 7)
                    runScenario(coroutineStarterType, tracer) shouldContainExactly reference
                    tracer.calls shouldBe 7
                    tracer.disabledCalls shouldBe 1
                }

                "throwing from event toString while formatting" {
                    val reference = runScenario(coroutineStarterType, tracer = null)
                    val lines = mutableListOf<String>()
                    runScenario(coroutineStarterType, TextTracer { lines += it }) shouldContainExactly reference
                    lines.last() shouldContain "Tracing disabled"
                    lines.last() shouldContain "toString failure"
                }

                "failure is logged once" {
                    val logs = mutableListOf<String>()
                    val tracer = ThrowingTracer(throwOnCall = 1)
                    val machine = createTestStateMachine(
                        coroutineStarterType,
                        creationArguments = buildCreationArguments { this.tracer = tracer },
                    ) {
                        logger = StateMachine.Logger { logs += it() }
                        val state2 = state("state2")
                        initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                    }
                    machine.processEvent(SwitchEvent)

                    logs.filter { "tracer failed" in it } shouldHaveSize 1
                }

                "throwing onTracingDisabled and logger are ignored" {
                    val tracer = object : Tracer {
                        override fun onTrace(event: TraceEvent) = throw TestException("onTrace")
                        override fun onTracingDisabled(cause: Throwable) = throw TestException("onTracingDisabled")
                    }
                    val machine = createTestStateMachine(
                        coroutineStarterType,
                        creationArguments = buildCreationArguments { this.tracer = tracer },
                    ) {
                        logger = StateMachine.Logger { if ("tracer failed" in it()) throw TestException("logger") }
                        val state2 = state("state2")
                        initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                    }
                    machine.processEvent(SwitchEvent) shouldBe ProcessingResult.PROCESSED
                    machine.activeStates().map { it.name } shouldContainExactly listOf("state2")
                }

                "cancellation from the logger is not swallowed" {
                    val tracer = Tracer { throw TestException("onTrace") }
                    shouldThrow<CancellationException> {
                        createTestStateMachine(
                            coroutineStarterType,
                            creationArguments = buildCreationArguments { this.tracer = tracer },
                        ) {
                            logger = StateMachine.Logger {
                                if ("tracer failed" in it()) throw CancellationException("cancelled")
                            }
                            initialState("state1")
                        }
                    }
                }
            }

            "composite tracer isolates failing tracers" {
                val failing = ThrowingTracer(throwOnCall = 2)
                val healthy = InMemoryTracer()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { tracer = Tracer.of(failing, healthy) },
                ) {
                    val state2 = state("state2")
                    initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                }
                machine.processEvent(SwitchEvent)

                failing.calls shouldBe 2
                failing.disabledCalls shouldBe 1
                healthy.events shouldHaveSize 9
                healthy.disabledCause.shouldBeNull()
            }

            "filter forwards matching events only" {
                val tracer = InMemoryTracer()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments {
                        this.tracer = tracer.filter { it is TraceEvent.TransitionTriggered }
                    },
                ) {
                    val state2 = state("state2")
                    initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                }
                machine.processEvent(SwitchEvent)

                tracer.events.kinds() shouldContainExactly listOf("TransitionTriggered", "TransitionTriggered")
                // seq numbers are assigned by the machine, so filtered events keep their original numbers
                tracer.events.map { it.seq } shouldContainExactly listOf(2L, 5L)
            }

            "machines do not share tracers or sequence numbers" {
                val tracer1 = InMemoryTracer()
                val tracer2 = InMemoryTracer()
                val machine1 = createTestStateMachine(
                    coroutineStarterType,
                    name = "m1",
                    creationArguments = buildCreationArguments { tracer = tracer1 },
                ) { initialState("a") }
                createTestStateMachine(
                    coroutineStarterType,
                    name = "m2",
                    creationArguments = buildCreationArguments { tracer = tracer2 },
                ) { initialState("b") }
                machine1.processEvent(SwitchEvent)

                tracer1.events.forEach { it.machine.name shouldBe "m1" }
                tracer2.events.forEach { it.machine.name shouldBe "m2" }
                tracer1.events.size shouldBe tracer2.events.size + 1
                tracer2.events.first().seq shouldBe 0
            }

            "composed machine events reach only its own tracer" {
                val parentTracer = InMemoryTracer()
                val childTracer = InMemoryTracer()
                val child = createTestStateMachine(
                    coroutineStarterType,
                    name = "child",
                    start = false,
                    creationArguments = buildCreationArguments { tracer = childTracer },
                ) {
                    val c2 = state("c2")
                    initialState("c1") { transition<SwitchEvent> { targetState = c2 } }
                }
                createTestStateMachine(
                    coroutineStarterType,
                    name = "parent",
                    creationArguments = buildCreationArguments { tracer = parentTracer },
                ) {
                    addInitialState(child)
                }
                childTracer.events.first().shouldBeInstanceOf<TraceEvent.Started>()
                parentTracer.clear()
                childTracer.clear()
                child.processEvent(SwitchEvent)

                val childEntered = childTracer.events.filterIsInstance<TraceEvent.StateEntered>().single()
                childEntered.state.name shouldBe "c2"
                childEntered.machine shouldBe child
                childTracer.events.forEach { it.machine shouldBe child }
                parentTracer.events.shouldBeEmpty()
            }

            "composed machine without own tracer is not traced by the parent tracer" {
                val parentTracer = InMemoryTracer()
                val child = createTestStateMachine(coroutineStarterType, name = "child", start = false) {
                    val c2 = state("c2")
                    initialState("c1") { transition<SwitchEvent> { targetState = c2 } }
                }
                val parent = createTestStateMachine(
                    coroutineStarterType,
                    name = "parent",
                    creationArguments = buildCreationArguments { tracer = parentTracer },
                ) {
                    addInitialState(child)
                }
                child.processEvent(SwitchEvent)

                parentTracer.events.forEach { it.machine shouldBe parent }
                // entering the composed machine is its own event (like its listeners), the parent sees it as active
                parentTracer.events.filterIsInstance<TraceEvent.StateEntered>().map { it.state } shouldBe listOf(parent)
                parentTracer.events.filterIsInstance<TraceEvent.TransitionComplete>().single()
                    .activeStates shouldBe setOf(child)
            }

            "tracer does not change structureHashCode" {
                val build: suspend BuildingStateMachine.() -> Unit = {
                    val state2 = state("state2")
                    initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                }
                val plain = createTestStateMachine(coroutineStarterType, start = false, init = build)
                val traced = createTestStateMachine(
                    coroutineStarterType,
                    start = false,
                    creationArguments = buildCreationArguments { tracer = InMemoryTracer() },
                    init = build,
                )
                traced.structureHashCode shouldBe plain.structureHashCode
                traced.creationArguments.tracer.shouldNotBeNull()
            }

            "InMemoryTracer keeps the last events" {
                val tracer = InMemoryTracer(capacity = 3)
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { this.tracer = tracer },
                ) {
                    val state2 = state("state2")
                    initialState("state1") { transition<SwitchEvent> { targetState = state2 } }
                }
                machine.processEvent(SwitchEvent)

                tracer.events.kinds() shouldContainExactly listOf("StateExited", "StateEntered", "TransitionComplete")
                tracer.droppedCount shouldBe 6
                tracer.clear()
                tracer.events.shouldBeEmpty()
                tracer.droppedCount shouldBe 0
                shouldThrow<IllegalArgumentException> { InMemoryTracer(capacity = 0) }
            }

            "TextTracer writes one line per event" {
                val lines = mutableListOf<String>()
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    name = "text",
                    creationArguments = buildCreationArguments { tracer = TextTracer { lines += it } },
                ) {
                    val state2 = state("state2")
                    initialState("state1") { transition<SwitchEvent>("go") { targetState = state2 } }
                }
                lines.clear()
                machine.processEvent(SwitchEvent)
                machine.processEvent(SwitchEventL1)

                lines shouldContainExactly listOf(
                    "#5 text: SwitchEvent triggers DefaultTransition(go) from DefaultState(state1) to [DefaultState(state2)]",
                    "#6 text: exited DefaultState(state1)",
                    "#7 text: entered DefaultState(state2)",
                    "#8 text: DefaultTransition(go) complete, active [DefaultState(state2)]",
                    "#9 text: ignored SwitchEventL1: no matching transition",
                )
            }
        }
    }
})

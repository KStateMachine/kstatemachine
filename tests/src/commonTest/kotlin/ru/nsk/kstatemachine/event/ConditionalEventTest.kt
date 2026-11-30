/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.event

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.called
import io.mockk.verify
import io.mockk.verifySequence
import kotlinx.coroutines.delay
import ru.nsk.kstatemachine.*
import ru.nsk.kstatemachine.event.ConditionalEventTestData.Click
import ru.nsk.kstatemachine.event.ConditionalEventTestData.ClickData
import ru.nsk.kstatemachine.persistence.*
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.*
import ru.nsk.kstatemachine.statemachine.ProcessingResult.*
import ru.nsk.kstatemachine.transition.onTriggered

private object ConditionalEventTestData {
    class Click(condition: ConditionalEvent) : ConditionalEvent by condition

    class ClickData(override val data: Int, private val valid: Boolean) : DataEvent<Int>, ConditionalEvent {
        override suspend fun isSatisfied(machine: StateMachine) = valid
    }
}

class ConditionalEventTest : FreeSpec({
    CoroutineStarterType.entries.forEach { coroutineStarterType ->
        "$coroutineStarterType" - {
            "true condition triggers transition" {
                val callbacks = mockkCallbacks()
                lateinit var state2: State
                var calls = 0
                val machine = createTestStateMachine(coroutineStarterType) {
                    state2 = state("state2")
                    initialState("state1") {
                        transition<Click> {
                            targetState = state2
                            callbacks.listen(this)
                        }
                    }
                }
                val event = Click { ++calls; true }

                machine.processEvent(event) shouldBe PROCESSED
                state2.isActive shouldBe true
                calls shouldBe 1
                verifySequence { callbacks.onTransitionTriggered(event) }
            }

            "false condition ignores event" {
                val callbacks = mockkCallbacks()
                lateinit var state1: State
                val machine = createTestStateMachine(coroutineStarterType) {
                    val state2 = state("state2")
                    state1 = initialState("state1") {
                        transition<Click> {
                            targetState = state2
                            callbacks.listen(this)
                        }
                    }
                    ignoredEventHandler = StateMachine.IgnoredEventHandler { callbacks.onIgnoredEvent(it.event) }
                }
                val event = Click { false }

                machine.processEvent(event) shouldBe IGNORED
                state1.isActive shouldBe true
                verifySequence { callbacks.onIgnoredEvent(event) }
            }

            "condition is not called if there is no matching transition" {
                val machine = createTestStateMachine(coroutineStarterType) {
                    initialState("state1")
                }
                machine.processEvent(Click { error("should not be called") }) shouldBe IGNORED
            }

            "condition is not called if guard rejects transition" {
                val machine = createTestStateMachine(coroutineStarterType) {
                    initialState("state1") {
                        transition<Click> { guard = { false } }
                    }
                }
                machine.processEvent(Click { error("should not be called") }) shouldBe IGNORED
            }

            "false condition does not fall through to parent transition" {
                val callbacks = mockkCallbacks()
                var calls = 0
                val machine = createTestStateMachine(coroutineStarterType) {
                    transition<Click> { callbacks.listen(this) }
                    initialState("state1") {
                        transition<Click> { callbacks.listen(this) }
                    }
                }

                machine.processEvent(Click { ++calls != 1 }) shouldBe IGNORED
                calls shouldBe 1
                verify { callbacks wasNot called }
            }

            "false condition does not fall through to another parallel region" {
                val callbacks = mockkCallbacks()
                var calls = 0
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    childMode = ChildMode.PARALLEL,
                    creationArguments = buildCreationArguments { doNotThrowOnMultipleTransitionsMatch = true },
                ) {
                    state("region1") { transition<Click> { callbacks.listen(this) } }
                    state("region2") { transition<Click> { callbacks.listen(this) } }
                }

                machine.processEvent(Click { ++calls != 1 }) shouldBe IGNORED
                calls shouldBe 1
                verify { callbacks wasNot called }
            }

            "condition of pending event is checked when the event is processed" {
                var valid = true
                lateinit var state2: State
                val machine = createTestStateMachine(coroutineStarterType) {
                    val state3 = state("state3")
                    state2 = state("state2") {
                        onEntry {
                            machine.processEvent(Click { valid }) shouldBe PENDING
                            valid = false
                        }
                        transition<Click>(targetState = state3)
                    }
                    initialState("state1") {
                        transition<SwitchEvent>(targetState = state2)
                    }
                }

                machine.processEvent(SwitchEvent) shouldBe PROCESSED
                valid shouldBe false
                state2.isActive shouldBe true
            }

            "bare lambda event matches only ConditionalEvent transition" {
                var clicks = 0
                var conditionals = 0
                val machine = createTestStateMachine(coroutineStarterType) {
                    transition<ConditionalEvent> { onTriggered { ++conditionals } }
                    initialState("state1") {
                        transition<Click> { onTriggered { ++clicks } }
                    }
                }

                machine.processEvent(ConditionalEvent { true }) shouldBe PROCESSED
                clicks shouldBe 0
                conditionals shouldBe 1

                machine.processEvent(Click { true }) shouldBe PROCESSED
                clicks shouldBe 1
                conditionals shouldBe 1
            }

            "condition receives processing machine and can check its active states" {
                lateinit var state1: State
                lateinit var state2: State
                val machine = createTestStateMachine(coroutineStarterType) {
                    state2 = state("state2")
                    state1 = initialState("state1")
                    transition<Click>(targetState = state2)
                }
                var received: StateMachine? = null
                val event = Click {
                    received = it
                    state1 in it.activeStates()
                }

                machine.processEvent(event) shouldBe PROCESSED
                received shouldBe machine
                state2.isActive shouldBe true
                machine.processEvent(event) shouldBe IGNORED
            }

            "target-less transition" {
                var triggered = 0
                val machine = createTestStateMachine(coroutineStarterType) {
                    initialState("state1") {
                        transition<Click> { onTriggered { ++triggered } }
                    }
                }

                machine.processEvent(Click { false }) shouldBe IGNORED
                triggered shouldBe 0
                machine.processEvent(Click { true }) shouldBe PROCESSED
                triggered shouldBe 1
            }

            "ConditionalEvent combined with DataEvent" {
                lateinit var dataState: DataState<Int>
                val machine = createTestStateMachine(coroutineStarterType) {
                    dataState = dataState("dataState")
                    initialState("state1") {
                        dataTransition<ClickData, Int> { targetState = dataState }
                    }
                }

                machine.processEvent(ClickData(1, valid = false)) shouldBe IGNORED
                dataState.isActive shouldBe false
                machine.processEvent(ClickData(2, valid = true)) shouldBe PROCESSED
                dataState.data shouldBe 2
            }

            if (coroutineStarterType != CoroutineStarterType.STD_LIB) {
                "suspending condition" {
                    val machine = createTestStateMachine(coroutineStarterType) {
                        initialState("state1") { transition<Click>() }
                    }
                    machine.processEvent(Click { delay(1); true }) shouldBe PROCESSED
                    machine.processEvent(Click { delay(1); false }) shouldBe IGNORED
                }
            }

            "exception from condition destroys machine" {
                val machine = createTestStateMachine(coroutineStarterType) {
                    initialState("state1") { transition<Click>() }
                }
                shouldThrow<TestException> { machine.processEvent(Click { testError() }) }
                machine.isDestroyed shouldBe true
            }

            "undo does not call condition again" {
                var calls = 0
                lateinit var state2: State
                val machine = createTestStateMachine(
                    coroutineStarterType,
                    creationArguments = buildCreationArguments { isUndoEnabled = true }
                ) {
                    val state3 = state("state3")
                    state2 = state("state2") { transition<SwitchEvent>(targetState = state3) }
                    initialState("state1") { transition<Click>(targetState = state2) }
                }
                machine.processEvent(Click { ++calls == 1 }) shouldBe PROCESSED
                machine.processEvent(SwitchEvent)

                machine.undo() shouldBe PROCESSED // wraps Click event
                state2.isActive shouldBe true
                calls shouldBe 1
            }

            "rejected event is not recorded by default" {
                val machine = createRecordingMachine(coroutineStarterType)
                machine.processEvent(Click { false })
                machine.eventRecorder.getRecordedEvents().records shouldHaveSize 1 // start event
            }

            "rejected event is recorded as ignored without skipIgnoredEvents flag" {
                val machine = createRecordingMachine(coroutineStarterType, skipIgnored = false)
                val event = Click { false }
                machine.processEvent(event)

                val record = machine.eventRecorder.getRecordedEvents().records.last()
                record.eventAndArgument.event shouldBe event
                record.processingResult shouldBe IGNORED
            }

            // condition and guard are expected to behave the same on restoration
            listOf("condition", "guard").forEach { kind ->
                listOf(true, false).forEach { initiallyValid ->
                    "$kind is evaluated again on restoration, initially $initiallyValid" {
                        var valid = initiallyValid
                        suspend fun createMachine() = createRecordingMachine(
                            coroutineStarterType,
                            skipIgnored = false,
                            guard = { kind != "guard" || valid },
                        )
                        val source = createMachine()
                        source.processEvent(Click { kind != "condition" || valid }) shouldBe
                                if (initiallyValid) PROCESSED else IGNORED
                        val recordedEvents = source.eventRecorder.getRecordedEvents()

                        // same outcome
                        val restored = createMachine()
                        restored.restoreByRecordedEvents(recordedEvents)
                        restored.activeStates().map { it.name } shouldBe source.activeStates().map { it.name }

                        // different outcome
                        valid = !initiallyValid
                        val exception = shouldThrow<RestorationResultValidationException> {
                            createMachine().restoreByRecordedEvents(recordedEvents)
                        }
                        exception.result.results.last().warnings.single().warningType shouldBe
                                WarningType.ProcessingResultNotMatch
                    }
                }
            }
        }
    }
})

private suspend fun createRecordingMachine(
    coroutineStarterType: CoroutineStarterType,
    skipIgnored: Boolean = true,
    guard: () -> Boolean = { true },
) = createTestStateMachine(
    coroutineStarterType,
    name = "machine",
    creationArguments = buildCreationArguments {
        eventRecordingArguments = buildEventRecordingArguments { skipIgnoredEvents = skipIgnored }
    }
) {
    val state2 = state("state2")
    initialState("state1") {
        transition<Click> {
            this.guard = { guard() }
            targetState = state2
        }
    }
}

/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.event

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import ru.nsk.kstatemachine.*
import ru.nsk.kstatemachine.event.DeferredEventTestData.Click
import ru.nsk.kstatemachine.event.DeferredEventTestData.DoneEvent
import ru.nsk.kstatemachine.event.DeferredEventTestData.ValidatedClick
import ru.nsk.kstatemachine.persistence.*
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.*
import ru.nsk.kstatemachine.statemachine.ProcessingResult.*
import ru.nsk.kstatemachine.transition.EventAndArgument
import ru.nsk.kstatemachine.transition.onTriggered

private object DeferredEventTestData {
    class Click(condition: DeferredEvent) : DeferredEvent by condition
    class ValidatedClick(ready: DeferredEvent, valid: ConditionalEvent) :
        DeferredEvent by ready, ConditionalEvent by valid

    object DoneEvent : Event
}

/** Starts in busy state, [DoneEvent] moves it to idle, [Click] and [SwitchEvent] move it back to busy. */
private class ButtonMachine(val log: MutableList<Any?> = mutableListOf()) {
    lateinit var idle: State
    lateinit var busy: State
    lateinit var machine: StateMachine

    fun click(isReady: () -> Boolean = { true }) = Click { idle.isActive && isReady() }

    suspend fun create(
        type: CoroutineStarterType,
        creationArguments: CreationArguments = buildCreationArguments {},
        init: suspend BuildingStateMachine.(ButtonMachine) -> Unit = {},
    ) = apply {
        machine = createTestStateMachine(type, "machine", creationArguments = creationArguments) {
            idle = state("idle")
            busy = initialState("busy")
            busy.transition<DoneEvent> { targetState = idle }
            idle.transition<Click> {
                targetState = busy
                onTriggered { log += it.argument }
            }
            idle.transition<ValidatedClick> { targetState = busy }
            idle.transition<SwitchEvent> {
                targetState = busy
                onTriggered { log += "switch" }
            }
            init(this@ButtonMachine)
        }
    }
}

private fun recordingArguments() = buildCreationArguments {
    eventRecordingArguments = buildEventRecordingArguments {}
}

/** Event with argument 1 should stay held during restoration, and should be released only after the next event */
private suspend fun checkHeldAfterRestoration(
    type: CoroutineStarterType,
    recorded: RecordedEvents,
    init: suspend BuildingStateMachine.(ButtonMachine) -> Unit = {},
) {
    with(ButtonMachine().create(type, recordingArguments(), init)) {
        // listeners are not muted to see that the event is not processed, default StrictValidator is used
        machine.restoreByRecordedEvents(recorded, muteListeners = false)
        log.shouldBeEmpty()
        idle.isActive shouldBe true
        machine.eventRecorder.getRecordedEvents() shouldBe recorded
        machine.processEvent(SecondEvent) shouldBe IGNORED
        log shouldContainExactly listOf(1)
    }
}

private class LoggingMachine(val machine: StateMachine, val log: List<Any?>)

/** Processes each [Click] with target-less transition */
private suspend fun createLogging(type: CoroutineStarterType): LoggingMachine {
    val log = mutableListOf<Any?>()
    val machine = createTestStateMachine(type) {
        initialState("state1") { transition<Click> { onTriggered { log += it.argument } } }
    }
    return LoggingMachine(machine, log)
}

private suspend fun createNested(type: CoroutineStarterType, onClick: () -> Unit) =
    createTestStateMachine(type, "inner", start = false) {
        initialState("state1") { transition<Click> { onTriggered { onClick() } } }
    }

class DeferredEventTest : FreeSpec({
    CoroutineStarterType.entries.forEach { type ->
        "$type" - {
            "ready event is processed immediately" {
                with(ButtonMachine().create(type)) {
                    machine.processEvent(DoneEvent)
                    machine.processEvent(click(), 1) shouldBe PROCESSED
                    log shouldContainExactly listOf(1)
                }
            }

            "held events are released one at a time in FIFO order" {
                with(ButtonMachine().create(type)) {
                    (1..3).forEach { machine.processEvent(click(), it) shouldBe PENDING }
                    log.shouldBeEmpty()
                    (1..3).forEach {
                        machine.processEvent(DoneEvent) shouldBe PROCESSED
                        log shouldContainExactly (1..it).toList()
                        busy.isActive shouldBe true
                    }
                    machine.processEvent(DoneEvent)
                    idle.isActive shouldBe true
                }
            }

            "not ready event does not block others" {
                with(ButtonMachine().create(type)) {
                    machine.processEvent(click { false }, 1)
                    machine.processEvent(click(), 2)
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(2)
                }
            }

            "same event instance may be held several times" {
                with(ButtonMachine().create(type)) {
                    val event = click()
                    machine.processEvent(event)
                    machine.processEvent(event)
                    machine.processEvent(DoneEvent)
                    log.size shouldBe 1
                    machine.processEvent(DoneEvent)
                    log.size shouldBe 2
                }
            }

            "held event is not passed to IgnoredEventHandler" {
                with(ButtonMachine().create(type) { ignoredEventHandler = throwingIgnoredEventHandler() }) {
                    machine.processEvent(click()) shouldBe PENDING
                }
            }

            "ready event without matching transition is ignored and not held again" {
                val ignored = mutableListOf<Event>()
                var ready = false
                with(ButtonMachine().create(type) {
                    ignoredEventHandler = StateMachine.IgnoredEventHandler { ignored += it.event }
                }) {
                    val event = Click { ready }
                    machine.processEvent(event) shouldBe PENDING
                    ready = true
                    machine.processEvent(SwitchEvent) shouldBe IGNORED // ignored event triggers the check also
                    ignored shouldContainExactly listOf(SwitchEvent, event)
                    machine.processEvent(DoneEvent)
                    log.shouldBeEmpty()
                }
            }

            "isReady is called once on arrival and receives processing machine" {
                with(ButtonMachine().create(type)) {
                    val received = mutableListOf<StateMachine>()
                    machine.processEvent(Click { received += it; false })
                    received shouldContainExactly listOf(machine)
                }
            }

            "pending queue is processed before held events" {
                with(ButtonMachine().create(type) { button ->
                    button.idle.onEntry { machine.processEvent(SwitchEvent) }
                }) {
                    machine.processEvent(click(), 1)
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf("switch")
                    busy.isActive shouldBe true
                }
            }

            "event from pending queue does not overtake held event" {
                with(ButtonMachine().create(type) { button ->
                    button.idle.onEntry { if (it.argument == "post") machine.processEvent(Click { button.idle.isActive }, 2) }
                }) {
                    machine.processEvent(click(), 1)
                    machine.processEvent(DoneEvent, "post")
                    log shouldContainExactly listOf(1)
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(1, 2)
                }
            }

            "event from pending queue is released if the held one is still not ready" {
                with(ButtonMachine().create(type) { button ->
                    button.idle.onEntry { machine.processEvent(Click { button.idle.isActive }, 2) }
                }) {
                    machine.processEvent(click { false }, 1)
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(2)
                }
            }

            "event posted while machine starts" {
                val button = ButtonMachine()
                button.create(type) {
                    onStarted { machine.processEvent(Click { button.idle.isActive }, 1) }
                }
                with(button) {
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(1)
                }
            }

            "queued event is not checked in transient state" {
                lateinit var transient: State
                lateinit var stable: State
                var triggered = 0
                val machine = createTestStateMachine(type) {
                    stable = state("stable")
                    transient = state("transient") {
                        autoTransition(targetState = stable)
                        transition<Click> { onTriggered { ++triggered } }
                    }
                    initialState("initial") {
                        transition<SwitchEvent> {
                            targetState = transient
                            // is queued before the event of autoTransition
                            onTriggered { this@createTestStateMachine.processEvent(Click { transient.isActive }) }
                        }
                    }
                }
                machine.processEvent(SwitchEvent)
                stable.isActive shouldBe true
                triggered shouldBe 0
            }

            "works with throwing PendingEventHandler" {
                with(ButtonMachine().create(type) { pendingEventHandler = throwingPendingEventHandler() }) {
                    machine.processEvent(click(), 1)
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(1)
                }
            }

            "custom PendingEventHandler receives event sent from listener, machine does not hold it" {
                val pending = mutableListOf<Event>()
                var calls = 0
                val event = Click { ++calls; false }
                with(ButtonMachine().create(type) { button ->
                    pendingEventHandler = StateMachine.PendingEventHandler { pending += it.event }
                    button.idle.onEntry { machine.processEvent(event) shouldBe PENDING }
                }) {
                    machine.processEvent(DoneEvent)
                    machine.processEvent(FirstEvent)
                    pending shouldContainExactly listOf(event)
                    calls shouldBe 0
                }
            }

            "held event may be released in transient state with custom PendingEventHandler" {
                listOf(true, false).forEach { useQueue ->
                    val pending = mutableListOf<Event>()
                    lateinit var transient: State
                    var triggered = 0
                    val machine = createTestStateMachine(type) {
                        if (!useQueue)
                            pendingEventHandler = StateMachine.PendingEventHandler { pending += it.event }
                        val stable = state("stable")
                        transient = state("transient") {
                            autoTransition(targetState = stable)
                            transition<Click> { onTriggered { ++triggered } }
                        }
                        initialState("initial") { transition<SwitchEvent>(targetState = transient) }
                    }
                    machine.processEvent(Click { transient.isActive }) shouldBe PENDING
                    machine.processEvent(SwitchEvent)
                    triggered shouldBe if (useQueue) 0 else 1
                }
            }

            "waits for states of parallel regions" {
                lateinit var ready1: State
                lateinit var ready2: State
                var triggered = 0
                val machine = createTestStateMachine(type, childMode = ChildMode.PARALLEL) {
                    state("region1") {
                        ready1 = state("ready1")
                        initialState("s1") { transition<FirstEvent>(targetState = ready1) }
                    }
                    state("region2") {
                        ready2 = state("ready2")
                        initialState("s2") { transition<SecondEvent>(targetState = ready2) }
                    }
                    transition<Click> { onTriggered { ++triggered } }
                }

                machine.processEvent(Click { it.activeStates().containsAll(listOf(ready1, ready2)) }) shouldBe PENDING
                machine.processEvent(FirstEvent)
                triggered shouldBe 0
                machine.processEvent(SecondEvent)
                triggered shouldBe 1
            }

            "combined with ConditionalEvent" {
                with(ButtonMachine().create(type)) {
                    var valid = true
                    val event = ValidatedClick({ idle.isActive }, { valid })
                    machine.processEvent(event) shouldBe PENDING
                    valid = false
                    machine.processEvent(DoneEvent)
                    idle.isActive shouldBe true // event is dropped
                    valid = true
                    machine.processEvent(FirstEvent)
                    idle.isActive shouldBe true
                    machine.processEvent(event) shouldBe PROCESSED
                }
            }

            "restart drops held events" {
                with(ButtonMachine().create(type)) {
                    machine.processEvent(click(), 1)
                    machine.restart()
                    machine.processEvent(DoneEvent)
                    log.shouldBeEmpty()
                }
            }

            "destroy drops held events" {
                with(ButtonMachine().create(type, recordingArguments())) {
                    machine.processEvent(click { error("should not be called") }, 1)
                    machine.destroy()
                    log.shouldBeEmpty()
                    machine.eventRecorder.getRecordedEvents().records.none { it.processingResult == PENDING } shouldBe true
                }
            }

            "destroy without stop drops held events" {
                with(ButtonMachine().create(type, recordingArguments())) {
                    val recorder = machine.eventRecorder
                    machine.processEvent(click())
                    machine.destroy(stop = false)
                    recorder.getRecordedEvents().records.none { it.processingResult == PENDING } shouldBe true
                }
            }

            "event queued while checking another one is also checked" {
                with(ButtonMachine().create(type)) {
                    machine.processEvent(click { false }, 1)
                    machine.processEvent(DoneEvent)
                    var posted = false
                    machine.processEvent(Click {
                        if (!posted) {
                            posted = true
                            machine.processEvent(click(), 2)
                        }
                        false
                    }) shouldBe PENDING
                    log shouldContainExactly listOf(2)
                }
            }

            "exception while processing does not cause extra check of next event" {
                with(ButtonMachine().create(type) { ignoredEventHandler = throwingIgnoredEventHandler() }) {
                    shouldThrow<IllegalStateException> { machine.processEvent(FirstEvent) }
                    var calls = 0
                    machine.processEvent(Click { ++calls; false }) shouldBe PENDING
                    calls shouldBe 1
                }
            }

            "finished machine drops held events and does not hold new ones" {
                var calls = 0
                val machine = createTestStateMachine(type, creationArguments = recordingArguments()) {
                    val final = finalState("final")
                    initialState("state1") { transition<SwitchEvent>(targetState = final) }
                }
                machine.processEvent(Click { ++calls; false }) shouldBe PENDING
                machine.processEvent(SwitchEvent)
                machine.isFinished shouldBe true
                machine.eventRecorder.getRecordedEvents().records.none { it.processingResult == PENDING } shouldBe true
                machine.processEvent(Click { ++calls; false }) shouldBe IGNORED
                calls shouldBe 1
            }

            "held events survive listener exception" {
                with(ButtonMachine().create(type) { button -> button.idle.onEntry { if (it.argument == "throw") testError() } }) {
                    machine.processEvent(click(), 1)
                    shouldThrow<TestException> { machine.processEvent(DoneEvent, "throw") }
                    machine.isDestroyed shouldBe false
                    log.shouldBeEmpty()
                    machine.processEvent(FirstEvent)
                    log shouldContainExactly listOf(1)
                }
            }

            "exception from isReady destroys machine" {
                listOf(true, false).forEach { throwOnArrival ->
                    with(ButtonMachine().create(type)) {
                        var shouldThrow = throwOnArrival
                        val event = Click { if (shouldThrow) testError() else false }
                        if (!throwOnArrival) {
                            machine.processEvent(event) shouldBe PENDING
                            shouldThrow = true
                        }
                        shouldThrow<TestException> {
                            machine.processEvent(if (throwOnArrival) event else DoneEvent)
                        }
                        machine.isDestroyed shouldBe true
                    }
                }
            }

            if (type != CoroutineStarterType.STD_LIB) {
                "suspending isReady" {
                    with(ButtonMachine().create(type)) {
                        machine.processEvent(Click { delay(1); idle.isActive }, 1) shouldBe PENDING
                        machine.processEvent(DoneEvent)
                        log shouldContainExactly listOf(1)
                    }
                }
            }

            "undo releases held event and does not check undone event" {
                var calls = 0
                with(ButtonMachine().create(type, buildCreationArguments { isUndoEnabled = true })) {
                    machine.processEvent(DoneEvent)
                    machine.processEvent(Click { ++calls; true }, 1)
                    machine.processEvent(click(), 2) shouldBe PENDING
                    machine.undo() shouldBe PROCESSED // back to idle
                    log shouldContainExactly listOf(1, 2)
                    machine.undo()
                    idle.isActive shouldBe true
                    calls shouldBe 1
                }
            }

            "event is recorded when it is processed, waiting one is recorded at the end" {
                with(ButtonMachine().create(type, recordingArguments())) {
                    val events = List(2) { click() }
                    events.forEach { machine.processEvent(it) }
                    machine.processEvent(DoneEvent)
                    machine.eventRecorder.getRecordedEvents().records.drop(1) shouldContainExactly listOf(
                        Record(EventAndArgument(DoneEvent, null), PROCESSED),
                        Record(EventAndArgument(events[0], null), PROCESSED),
                        Record(EventAndArgument(events[1], null), PENDING),
                    )
                }
            }

            "restored machine continues to hold waiting event" {
                fun click() = Click { it.requireState("idle").isActive }

                val source = ButtonMachine().create(type, recordingArguments())
                source.machine.processEvent(click(), 1)
                source.machine.processEvent(click(), 2)
                source.machine.processEvent(DoneEvent)
                val recorded = source.machine.eventRecorder.getRecordedEvents()

                with(ButtonMachine().create(type, recordingArguments())) {
                    machine.restoreByRecordedEvents(recorded)
                    busy.isActive shouldBe true
                    machine.eventRecorder.getRecordedEvents().records.drop(1) shouldContainExactly
                            recorded.records.drop(1)
                    log.clear()
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(2)
                }
            }

            "restoration holds event that was ready after listener exception" {
                fun click() = Click { it.requireState("idle").isActive }
                val source = ButtonMachine().create(type, recordingArguments()) { it.idle.onEntry { testError() } }
                source.machine.processEvent(click(), 1)
                shouldThrow<TestException> { source.machine.processEvent(DoneEvent) }

                checkHeldAfterRestoration(type, source.machine.eventRecorder.getRecordedEvents())
            }

            "restoration holds event recorded from listener before the check" {
                lateinit var recorded: RecordedEvents
                val source = ButtonMachine().create(type, recordingArguments()) { button ->
                    button.idle.onEntry { machine.processEvent(FirstEvent) }
                    button.idle.transition<FirstEvent> {
                        onTriggered { recorded = button.machine.eventRecorder.getRecordedEvents() }
                    }
                }
                source.machine.processEvent(Click { it.requireState("idle").isActive }, 1)
                source.machine.processEvent(DoneEvent)

                checkHeldAfterRestoration(type, recorded) { it.idle.transition<FirstEvent>() }
            }

            "restoration holds event that became ready because of external value" {
                var external = false
                val source = ButtonMachine().create(type, recordingArguments())
                source.machine.processEvent(DoneEvent)
                source.machine.processEvent(Click { external }, 1)
                external = true

                checkHeldAfterRestoration(type, source.machine.eventRecorder.getRecordedEvents())
            }

            "restoration does not call isReady of held events and keeps their order" {
                var calls = 0
                val events = List(2) { Click { ++calls; false } }
                val source = ButtonMachine().create(type, recordingArguments())
                events.forEach { source.machine.processEvent(it) }
                val recorded = source.machine.eventRecorder.getRecordedEvents()
                calls = 0

                with(ButtonMachine().create(type, recordingArguments())) {
                    machine.restoreByRecordedEvents(recorded).results.map { it.processingResult.getOrThrow() } shouldBe
                            listOf(PROCESSED, PENDING, PENDING)
                    calls shouldBe 0
                    machine.eventRecorder.getRecordedEvents() shouldBe recorded
                    machine.hasProcessedEvents shouldBe true
                }
            }

            "listener exception while entering final state drops held events" {
                suspend fun create(isThrowing: Boolean) =
                    createTestStateMachine(type, "machine", creationArguments = recordingArguments()) {
                        val final = finalState("final") { onEntry { if (isThrowing) testError() } }
                        initialState("state1") { transition<SwitchEvent>(targetState = final) }
                    }

                val source = create(isThrowing = true)
                source.processEvent(Click { false }) shouldBe PENDING
                shouldThrow<TestException> { source.processEvent(SwitchEvent) }
                source.isFinished shouldBe true
                val recorded = source.eventRecorder.getRecordedEvents()
                recorded.records.map { it.processingResult } shouldContainExactly listOf(PROCESSED, PROCESSED)

                val restored = create(isThrowing = false)
                restored.restoreByRecordedEvents(recorded)
                restored.isFinished shouldBe true
            }

            "stopping outer machine does not stop nested one, so it keeps held events" {
                var isReady = false
                var fired = 0
                val inner = createNested(type) { fired++ }
                val outer = createTestStateMachine(type, "outer") { addInitialState(inner) }
                inner.processEvent(Click { isReady }) shouldBe PENDING
                outer.stop()
                inner.isRunning shouldBe true
                isReady = true
                inner.processEvent(FirstEvent)
                fired shouldBe 1
            }

            if (type != CoroutineStarterType.STD_LIB) {
                "machine stopped while isReady is suspended" {
                    listOf(false, true).forEach { answer ->
                        listOf(false, true).forEach { stopOuter ->
                            coroutineScope {
                                var fired = 0
                                val inner = createNested(type) { fired++ }
                                val outer = createTestStateMachine(type, "outer") { addInitialState(inner) }
                                val entered = CompletableDeferred<Unit>()
                                val gate = CompletableDeferred<Unit>()
                                val result = async {
                                    inner.processEvent(Click {
                                        if (entered.complete(Unit)) {
                                            gate.await()
                                            answer
                                        } else true
                                    })
                                }
                                entered.await()
                                if (stopOuter) outer.stop() else inner.stop() // own stop is pending
                                inner.isRunning shouldBe true
                                gate.complete(Unit)
                                result.await() shouldBe if (answer) PROCESSED else PENDING
                                inner.isRunning shouldBe stopOuter
                                if (!stopOuter) inner.start()
                                inner.processEvent(FirstEvent)
                                // own stop drops not ready event, outer stop does not affect it
                                fired shouldBe if (answer || stopOuter) 1 else 0
                            }
                        }
                    }
                }
            }

            "arriving event does not overtake held one that became ready because of external value" {
                var isReady = false
                with(createLogging(type)) {
                    machine.processEvent(Click { isReady }, 1) shouldBe PENDING
                    isReady = true
                    machine.processEvent(Click { true }, 2) shouldBe PROCESSED
                    log shouldContainExactly listOf(1, 2)
                }
            }

            "arriving event releases held one even if it is not ready itself" {
                var isReady = false
                with(createLogging(type)) {
                    machine.processEvent(Click { isReady }, 1) shouldBe PENDING
                    isReady = true
                    machine.processEvent(Click { false }, 2) shouldBe PENDING
                    log shouldContainExactly listOf(1)
                }
            }

            "arriving ready event is not blocked by not ready held one" {
                with(createLogging(type)) {
                    machine.processEvent(Click { false }, 1) shouldBe PENDING
                    machine.processEvent(Click { true }, 2) shouldBe PROCESSED
                    log shouldContainExactly listOf(2)
                }
            }

            "arriving event is checked after the effects of released one" {
                var isReady = false
                with(ButtonMachine().create(type)) {
                    machine.processEvent(DoneEvent)
                    machine.processEvent(click { isReady }, 1) shouldBe PENDING
                    isReady = true
                    machine.processEvent(click(), 2) shouldBe PENDING // the first one moved machine to busy
                    log shouldContainExactly listOf(1)
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(1, 2)
                }
            }

            "arriving event that has no transition returns IGNORED while another one is held" {
                val ignored = mutableListOf<Any?>()
                with(ButtonMachine().create(type) { // busy state does not process clicks
                    ignoredEventHandler = StateMachine.IgnoredEventHandler { ignored += it.argument }
                }) {
                    machine.processEvent(Click { false }, 1) shouldBe PENDING
                    machine.processEvent(Click { true }, 2) shouldBe IGNORED
                    ignored shouldContainExactly listOf(2)
                }
            }

            "result belongs to arriving event, even if the same instance is already held" {
                var readyCalls = 0
                with(ButtonMachine().create(type)) {
                    val event = Click { idle.isActive && ++readyCalls > 1 }
                    machine.processEvent(DoneEvent)
                    machine.processEvent(event, 1) shouldBe PENDING
                    machine.processEvent(event, 1) shouldBe PENDING // the older one is processed
                    log shouldContainExactly listOf(1)
                }
            }

            "follow-up event of released event is processed before arriving one" {
                var isReady = false
                val order = mutableListOf<Any?>()
                lateinit var machine: StateMachine
                machine = createTestStateMachine(type) {
                    initialState("state1") {
                        transition<Click> {
                            onTriggered {
                                order += it.argument
                                if (it.argument == 1) machine.processEvent(SwitchEvent)
                            }
                        }
                        transition<SwitchEvent> { onTriggered { order += "switch" } }
                    }
                }
                machine.processEvent(Click { isReady }, 1)
                isReady = true
                machine.processEvent(Click { true }, 2) shouldBe PROCESSED
                order shouldContainExactly listOf(1, "switch", 2)
            }

            "arriving event is dropped if released one stops the machine" {
                var isReady = false
                var fired = 0
                lateinit var machine: StateMachine
                machine = createTestStateMachine(type) {
                    initialState("state1") {
                        transition<Click> {
                            onTriggered {
                                fired++
                                machine.stop()
                            }
                        }
                    }
                }
                machine.processEvent(Click { isReady })
                isReady = true
                machine.processEvent(Click { true }) shouldBe PENDING
                machine.isRunning shouldBe false
                machine.start()
                machine.processEvent(FirstEvent)
                fired shouldBe 1
            }

            "restoration does not call isReady of processed events" {
                var calls = 0
                var isReady = true
                val source = ButtonMachine().create(type, recordingArguments())
                source.machine.processEvent(DoneEvent)
                source.machine.processEvent(Click { ++calls; isReady }, 1) shouldBe PROCESSED
                val recorded = source.machine.eventRecorder.getRecordedEvents()
                isReady = false
                calls = 0

                listOf(StrictValidator, EmptyValidator).forEach { validator ->
                    with(ButtonMachine().create(type, recordingArguments())) {
                        machine.restoreByRecordedEvents(recorded, validator = validator)
                        busy.isActive shouldBe true
                        calls shouldBe 0
                        machine.eventRecorder.getRecordedEvents() shouldBe recorded
                    }
                }
            }

            "restoration does not call isReady of ignored events" {
                var isReady = true
                val arguments = buildCreationArguments {
                    eventRecordingArguments = buildEventRecordingArguments { skipIgnoredEvents = false }
                }
                val source = ButtonMachine().create(type, arguments)
                source.machine.processEvent(Click { isReady }) shouldBe IGNORED
                val recorded = source.machine.eventRecorder.getRecordedEvents()
                isReady = false

                with(ButtonMachine().create(type, arguments)) {
                    machine.restoreByRecordedEvents(recorded)
                    machine.eventRecorder.getRecordedEvents() shouldBe recorded
                }
            }

            "restoration evaluates ConditionalEvent of processed deferred event" {
                var isValid = true
                val source = ButtonMachine().create(type, recordingArguments())
                source.machine.processEvent(DoneEvent)
                source.machine.processEvent(ValidatedClick({ true }, { isValid })) shouldBe PROCESSED
                val recorded = source.machine.eventRecorder.getRecordedEvents()
                isValid = false

                with(ButtonMachine().create(type, recordingArguments())) {
                    machine.restoreByRecordedEvents(recorded, validator = EmptyValidator)
                        .results.last().processingResult.getOrThrow() shouldBe IGNORED
                    idle.isActive shouldBe true
                }
            }

            "cancel held event" {
                with(ButtonMachine().create(type, recordingArguments())) {
                    val events = List(3) { click() }
                    events.forEachIndexed { i, event -> machine.processEvent(event, i) shouldBe PENDING }
                    machine.cancelDeferredEvent(events[1]) shouldBe true
                    machine.eventRecorder.getRecordedEvents().records.drop(1) shouldContainExactly listOf(
                        Record(EventAndArgument(events[0], 0), PENDING),
                        Record(EventAndArgument(events[2], 2), PENDING),
                    )
                    machine.processEvent(DoneEvent)
                    machine.processEvent(DoneEvent)
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(0, 2)
                }
            }

            "cancel returns false for event which is not held" {
                with(ButtonMachine().create(type)) {
                    machine.cancelDeferredEvent(click()) shouldBe false // never sent
                    machine.processEvent(DoneEvent)
                    val processed = click()
                    machine.processEvent(processed, 1) shouldBe PROCESSED
                    machine.cancelDeferredEvent(processed) shouldBe false
                    val held = click()
                    machine.processEvent(held) shouldBe PENDING
                    machine.cancelDeferredEvent(held) shouldBe true
                    machine.cancelDeferredEvent(held) shouldBe false // already cancelled
                    log shouldContainExactly listOf(1)
                }
            }

            "cancel removes all holdings of the same instance" {
                with(ButtonMachine().create(type)) {
                    val event = click()
                    machine.processEvent(event, 1) shouldBe PENDING
                    machine.processEvent(event, 2) shouldBe PENDING
                    machine.cancelDeferredEvent(event) shouldBe true
                    machine.processEvent(DoneEvent)
                    log.shouldBeEmpty()
                }
            }

            "blocking cancel" {
                with(ButtonMachine().create(type)) {
                    val event = click()
                    machine.processEvent(event) shouldBe PENDING
                    machine.cancelDeferredEventBlocking(event) shouldBe true
                    machine.processEvent(DoneEvent)
                    log.shouldBeEmpty()
                }
            }

            "event pending in the queue cannot be cancelled until processing ends" {
                val event = Click { it.requireState("idle").isActive }
                var cancelled: Boolean? = null
                with(ButtonMachine().create(type) { button ->
                    button.busy.onExit {
                        button.machine.processEvent(event, 1) shouldBe PENDING
                        cancelled = button.machine.cancelDeferredEvent(event)
                    }
                }) {
                    machine.processEvent(DoneEvent)
                    cancelled shouldBe false
                    log shouldContainExactly listOf(1)
                }
            }

            "cancel from listener of another event" {
                with(ButtonMachine().create(type)) {
                    val event = click()
                    machine.processEvent(event, 1) shouldBe PENDING
                    idle.onEntry { machine.cancelDeferredEvent(event) shouldBe true }
                    machine.processEvent(DoneEvent)
                    log.shouldBeEmpty()
                    idle.isActive shouldBe true
                }
            }

            "cancel from isReady of another held event" {
                var cancelledCalls = 0
                var isCancelling = false
                with(ButtonMachine().create(type)) {
                    lateinit var cancelled: Click
                    val first = Click {
                        if (isCancelling) machine.cancelDeferredEvent(cancelled) shouldBe true
                        false
                    }
                    cancelled = Click { ++cancelledCalls; isCancelling } // ready, but cancelled before its check
                    machine.processEvent(DoneEvent)
                    machine.processEvent(first, 1) shouldBe PENDING
                    machine.processEvent(cancelled, 2) shouldBe PENDING
                    cancelledCalls shouldBe 1 // on arrival
                    isCancelling = true
                    machine.processEvent(FirstEvent)
                    cancelledCalls shouldBe 1 // removed before its next check
                    log.shouldBeEmpty()
                    idle.isActive shouldBe true
                }
            }

            "cancel of older event from isReady releases the right one" {
                with(createLogging(type)) {
                    var isCancelling = false
                    var isLastReady = false
                    val older = Click { false }
                    val cancelling = Click {
                        if (isCancelling) {
                            isCancelling = false
                            it.cancelDeferredEvent(older) shouldBe true // shifts the next ones
                            true
                        } else false
                    }
                    machine.processEvent(older, 1) shouldBe PENDING
                    machine.processEvent(cancelling, 2) shouldBe PENDING
                    machine.processEvent(Click { isLastReady }, 3) shouldBe PENDING
                    isCancelling = true
                    machine.processEvent(FirstEvent)
                    log shouldContainExactly listOf(2)
                    isLastReady = true
                    machine.processEvent(FirstEvent)
                    log shouldContainExactly listOf(2, 3)
                }
            }

            "event cancelling itself in isReady is not processed" {
                with(ButtonMachine().create(type)) {
                    lateinit var event: Click
                    var isCancelling = false
                    event = Click {
                        if (isCancelling) machine.cancelDeferredEvent(event) shouldBe true
                        isCancelling
                    }
                    machine.processEvent(DoneEvent)
                    machine.processEvent(event, 1) shouldBe PENDING
                    isCancelling = true
                    machine.processEvent(FirstEvent)
                    log.shouldBeEmpty()
                    idle.isActive shouldBe true
                    machine.cancelDeferredEvent(event) shouldBe false
                }
            }

            "isDeferredEventHeld follows event lifecycle" {
                with(ButtonMachine().create(type)) {
                    val other = Click { false }
                    machine.processEvent(other) shouldBe PENDING // held during the whole test
                    val event = click()
                    machine.isDeferredEventHeld(event) shouldBe false // not sent
                    machine.processEvent(event, 1) shouldBe PENDING
                    machine.isDeferredEventHeld(event) shouldBe true
                    machine.isDeferredEventHeld(event) shouldBe true // does not change anything
                    machine.processEvent(DoneEvent)
                    log shouldContainExactly listOf(1)
                    machine.isDeferredEventHeld(event) shouldBe false // released

                    val cancelled = Click { false }
                    machine.processEvent(cancelled) shouldBe PENDING
                    machine.cancelDeferredEvent(cancelled) shouldBe true
                    machine.isDeferredEventHeld(cancelled) shouldBe false

                    val stopped = Click { false }
                    machine.processEvent(stopped) shouldBe PENDING
                    machine.isDeferredEventHeldBlocking(stopped) shouldBe true
                    machine.stop()
                    machine.isDeferredEventHeld(stopped) shouldBe false
                }
            }

            "isDeferredEventHeld is true while any holding of the instance remains" {
                with(createLogging(type)) {
                    var readyCount = 0
                    val event = Click { readyCount > 0 && readyCount-- > 0 }
                    machine.processEvent(event, 1) shouldBe PENDING
                    machine.processEvent(event, 2) shouldBe PENDING
                    readyCount = 1
                    machine.processEvent(FirstEvent)
                    log shouldContainExactly listOf(1)
                    machine.isDeferredEventHeld(event) shouldBe true
                }
            }

            "isDeferredEventHeld is false for event pending in the queue" {
                val event = Click { it.requireState("idle").isActive }
                var isHeld: Boolean? = null
                with(ButtonMachine().create(type) { button ->
                    button.busy.onExit {
                        button.machine.processEvent(event, 1) shouldBe PENDING
                        isHeld = button.machine.isDeferredEventHeld(event)
                    }
                }) {
                    machine.processEvent(DoneEvent)
                    isHeld shouldBe false
                    log shouldContainExactly listOf(1)
                }
            }

            "cancel on stopped machine returns false" {
                with(ButtonMachine().create(type)) {
                    val event = click()
                    machine.processEvent(event) shouldBe PENDING
                    machine.stop()
                    machine.cancelDeferredEvent(event) shouldBe false
                }
            }

            "restoration is not allowed on machine holding event" {
                with(ButtonMachine().create(type, recordingArguments())) {
                    val recorded = machine.eventRecorder.getRecordedEvents()
                    machine.processEvent(click())
                    shouldThrow<IllegalStateException> { machine.restoreByRecordedEvents(recorded) }
                }
            }
        }
    }
})

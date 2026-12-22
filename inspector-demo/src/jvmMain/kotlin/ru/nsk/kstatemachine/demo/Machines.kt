/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.demo

import kotlinx.coroutines.CoroutineScope
import ru.nsk.kstatemachine.event.DataEvent
import ru.nsk.kstatemachine.event.DeferredEvent
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.event.FinishedEvent
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStateMachine
import ru.nsk.kstatemachine.statemachine.onStateEntry
import ru.nsk.kstatemachine.statemachine.restart
import ru.nsk.kstatemachine.statemachine.stop
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.transition.noTransition
import ru.nsk.kstatemachine.transition.targetState
import kotlin.time.Duration

// Events of the document machine
data object Open : Event
data object Next : Event
data class Pause(override val data: String) : DataEvent<String>
data object Resume : Event
data object Submit : Event
data object SpellingOk : Event
data object LayoutOk : Event
data object Reject : Event
data object Published : Event
data object Close : Event

/** Edits are held while the document is being published, and released when it is published */
class Edit(private val document: Document) : DeferredEvent {
    override suspend fun isReady(machine: StateMachine) = !document.publishing.isActive
    override fun toString() = "Edit"
}

// Events of a download machine
data object Cancel : Event

/** Endless traffic light that switches by itself, so a viewer always has something new to show */
suspend fun createTrafficLight(scope: CoroutineScope, step: Duration, tracer: Tracer?): StateMachine =
    createStateMachine(scope, name = "traffic-light", creationArguments = buildCreationArguments {
        this.tracer = tracer
    }) {
        val green = state("green")
        val yellow = state("yellow")
        val red = initialState("red")
        red.autoTransition("go", delay = step * 2, targetState = green)
        green.autoTransition("slow down", delay = step * 2, targetState = yellow)
        yellow.autoTransition("stop", delay = step, targetState = red)
    }

/**
 * A document workflow that uses most of the library features: nested states, a choice, shallow history, a data
 * state, a parallel state with final states and [FinishedEvent], a conditional transition, a pending event, a
 * deferred event, undo, a composed machine (upload) and a final state.
 */
class Document private constructor(val machine: StateMachine, val upload: StateMachine) {
    lateinit var publishing: IState
        private set

    /** Even rounds edit the document first, odd ones send it to review directly */
    var round = 0

    /** A reviewer rejects only once per round */
    var rejectedInRound = false

    /** Starts the next round from the beginning */
    suspend fun restart(nextRound: Int) {
        round = nextRound
        rejectedInRound = false
        upload.stop() // see the comment in create()
        machine.restart()
    }

    companion object {
        suspend fun create(
            scope: CoroutineScope,
            step: Duration,
            documentTracer: Tracer?,
            uploadTracer: Tracer?,
        ): Document {
            // composed into the document machine, reports only to its own tracer
            val upload = createStateMachine(
                scope,
                name = "upload",
                start = false,
                creationArguments = buildCreationArguments { tracer = uploadTracer },
            ) {
                val uploaded = state("uploaded")
                val sending = state("sending") { autoTransition("sent", delay = step, targetState = uploaded) }
                initialState("connecting") { autoTransition("connected", delay = step / 2, targetState = sending) }
            }
            lateinit var document: Document
            val machine = createStateMachine(
                scope,
                name = "document",
                start = false,
                creationArguments = buildCreationArguments {
                    tracer = documentTracer
                    isUndoEnabled = true
                },
            ) {
                val closed = finalState("closed")
                val published = state("published")
                val publishing = addState(upload)
                lateinit var editing: State
                lateinit var editingHistory: HistoryState

                val review = state("review", childMode = ChildMode.PARALLEL) {
                    state("spelling") {
                        val ok = finalState("spelling ok")
                        initialState("checking spelling") { transition<SpellingOk> { targetState = ok } }
                    }
                    state("layout") {
                        val ok = finalState("layout ok")
                        initialState("checking layout") { transition<LayoutOk> { targetState = ok } }
                    }
                    // processed after the current transition completes (a pending event)
                    onEntry { machine.processEvent(SpellingOk) }
                    transition<FinishedEvent>("approved") { targetState = publishing }
                    transitionConditionally<Reject>("reject") {
                        direction = {
                            if (document.rejectedInRound) noTransition()
                            else {
                                document.rejectedInRound = true
                                targetState(editing)
                            }
                        }
                    }
                }
                val paused = dataState<String>("paused") {
                    transitionOn<Resume>("resume") { targetState = { editingHistory } }
                }
                editing = state("editing") {
                    val formatting = state("formatting")
                    val draft = initialState("draft") { transition<Next> { targetState = formatting } }
                    formatting.transition<Next> { targetState = draft }
                    editingHistory = historyState("history", defaultState = draft)
                    dataTransition<Pause, String>("pause", targetState = paused)
                    transition<Submit>("submit") { targetState = review }
                }
                val route = choiceState("route") { if (document.round % 2 == 0) editing else review }
                initialState("idle") { transition<Open>("open") { targetState = route } }
                published.transition<Edit>("edit") { targetState = editing }
                transition<Published>("published") { targetState = published }
                transition<Close>("close") { targetState = closed }
            }
            document = Document(machine, upload)
            document.publishing = upload

            // The upload machine starts when the document enters it. It stops itself when it is done, so it starts
            // again next time: a composed machine that keeps running has no active states when it is entered again
            // (a library issue).
            upload.onStateEntry { state, _ ->
                if (state.name == "uploaded") {
                    machine.processEvent(Published)
                    upload.stop()
                }
            }
            machine.start()
            return document
        }
    }
}

/** A short-lived machine: it is created, finishes (or is cancelled) and is destroyed */
suspend fun createDownload(
    scope: CoroutineScope,
    step: Duration,
    tracer: Tracer?,
): StateMachine = createStateMachine(scope, name = "download", creationArguments = buildCreationArguments {
    this.tracer = tracer
}) {
    val done = finalState("done")
    val cancelled = finalState("cancelled")
    val verifying = state("verifying") { autoTransition("verified", delay = step, targetState = done) }
    val downloading = state("downloading") {
        autoTransition("downloaded", delay = step * 2, targetState = verifying)
    }
    initialState("queued") { autoTransition("begin", delay = step / 2, targetState = downloading) }
    transition<Cancel>("cancel") { targetState = cancelled }
}

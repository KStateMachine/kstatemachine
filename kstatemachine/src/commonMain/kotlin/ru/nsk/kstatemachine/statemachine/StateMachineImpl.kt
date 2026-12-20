/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2024.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.statemachine

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.coroutines.CoroutineAbstraction
import ru.nsk.kstatemachine.event.*
import ru.nsk.kstatemachine.isSubStateOf
import ru.nsk.kstatemachine.metainfo.IgnoreUnsafeCallConditionalLambdasMetaInfo
import ru.nsk.kstatemachine.persistence.EventRecorder
import ru.nsk.kstatemachine.persistence.EventRecorderImpl
import ru.nsk.kstatemachine.state.*
import ru.nsk.kstatemachine.state.pseudo.UndoState
import ru.nsk.kstatemachine.statemachine.ProcessingResult.*
import ru.nsk.kstatemachine.trace.IgnoreReason
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.TracerGuard
import ru.nsk.kstatemachine.trace.captureStructure
import ru.nsk.kstatemachine.trace.trace
import ru.nsk.kstatemachine.transition.*
import ru.nsk.kstatemachine.transition.TransitionDirectionProducerPolicy.DefaultPolicy
import ru.nsk.kstatemachine.visitors.CheckMetaInfoStructureVisitor
import ru.nsk.kstatemachine.visitors.CheckUniqueNamesVisitor
import ru.nsk.kstatemachine.visitors.CleanupVisitor
import ru.nsk.kstatemachine.visitors.checkNonBlankNames
import kotlin.reflect.KClass

internal const val START_TRANSITION_NAME = "start transition"
internal const val UNDO_TRANSITION_NAME = "undo transition"
/** Library-generated transition used only for the machine entering itself on start, not added to any state */
internal const val STARTING_TRANSITION_NAME = "Starting"

@OptIn(ExperimentalKStateMachineApi::class)
internal class StateMachineImpl(
    name: String?,
    childMode: ChildMode,
    override val creationArguments: CreationArguments,
    override val coroutineAbstraction: CoroutineAbstraction,
) : InternalStateMachine(name, childMode) {
    private val _machineListeners = mutableSetOf<StateMachine.Listener>()
    override val machineListeners: Collection<StateMachine.Listener> get() = _machineListeners
    override var logger: StateMachine.Logger = StateMachine.Logger {}
        set(value) {
            checkPropertyNotMutedOnRunningMachine(StateMachine.Logger::class)
            field = value
        }
    override var ignoredEventHandler = StateMachine.IgnoredEventHandler {}
        set(value) {
            checkPropertyNotMutedOnRunningMachine(StateMachine.IgnoredEventHandler::class)
            field = value
        }
    override var pendingEventHandler: StateMachine.PendingEventHandler = queuePendingEventHandler()
        set(value) {
            checkPropertyNotMutedOnRunningMachine(StateMachine.PendingEventHandler::class)
            field = value
        }
    override var listenerExceptionHandler = StateMachine.ListenerExceptionHandler { throw it }
        set(value) {
            checkPropertyNotMutedOnRunningMachine(StateMachine.ListenerExceptionHandler::class)
            field = value
        }
    private var _isDestroyed: Boolean = false
    override val isDestroyed get() = _isDestroyed

    private var _isRunning = false
    override val isRunning get() = _isRunning

    /**
     * Flag for event processing mechanism, which takes place in [processEventBlocking] and during [startBlocking]/[startFrom].
     * It is not possible to process new event while previous processing is incomplete.
     */
    private var isProcessingEvent = false

    private var _hasProcessedEvents: Boolean = false
    override val hasProcessedEvents get() = _hasProcessedEvents

    private var delayedListenerException: Exception? = null

    private var _areListenersMuted = false
    override val areListenersMuted get() = _areListenersMuted

    internal val tracerGuard: TracerGuard? = creationArguments.tracer?.let { TracerGuard(it, this) }

    /** Sequence number of the next trace event about this machine, whichever tracer receives it */
    internal var nextTraceSeq = 0L

    /** Why the last event was ignored, only for tracing. Set by [doProcessEvent] before it returns false. */
    private var ignoreReason = IgnoreReason.NO_MATCHING_TRANSITION

    /** [DeferredEvent]s that are not ready yet, the oldest first */
    private val heldEvents = mutableListOf<EventAndArgument<*>>()

    private val _eventRecorder = creationArguments.eventRecordingArguments?.let {
        EventRecorderImpl(this, it) { heldEvents }
    }

    override val eventRecorder: EventRecorder
        get() = checkNotNull(_eventRecorder) {
            "Event recording is not enabled. Use ${CreationArguments::eventRecordingArguments.name} parameter " +
                    "of createStateMachine() method family, to enable it first"
        }

    init {
        transitionConditionally<StartEvent>(START_TRANSITION_NAME) {
            direction = {
                when (event) {
                    is StartEventImpl -> {
                        if (event.startStates.size == 1) {
                            targetState(event.startState)
                        } else {
                            targetParallelStates(event.startStates)
                        }
                    }
                    is StartDataEventImpl<*> -> targetState(event.startState)
                }
            }
            metaInfo = IgnoreUnsafeCallConditionalLambdasMetaInfo
        }
        if (creationArguments.isUndoEnabled) {
            val undoState = addState(UndoState())
            transition<WrappedEvent>(UNDO_TRANSITION_NAME, undoState)
        }
    }

    override fun openListenersMutationSection() = object : ListenersMutationSection {
        init {
            check(!_areListenersMuted) {
                "Seems ${ListenersMutationSection::class.simpleName} is already open, multiple simultaneous sections are not supported"
            }
            _areListenersMuted = true
        }

        override fun close() {
            _areListenersMuted = false
        }
    }

    override fun delayListenerException(exception: Exception) {
        if (delayedListenerException == null)
            delayedListenerException = exception
    }

    override fun <L : StateMachine.Listener> addListener(listener: L): L {
        require(_machineListeners.add(listener)) { "$listener is already added" }
        return listener
    }

    override fun removeListener(listener: StateMachine.Listener) {
        _machineListeners.remove(listener)
    }

    override suspend fun start(argument: Any?): Unit = startFrom(setOf(this), argument)

    override suspend fun startFrom(states: Set<IState>, argument: Any?): Unit =
        doStartFrom(StartEventImpl(states), argument)

    override suspend fun <D : Any> startFrom(state: DataState<D>, data: D, argument: Any?): Unit =
        doStartFrom(StartDataEventImpl(state, data), argument)

    private suspend fun doStartFrom(event: StartEvent, argument: Any?): Unit =
        coroutineAbstraction.withContext {
            checkBeforeRunMachine()
            // fixme loosing this params (but similar (not same target) will be recreated on transition)
            val eventAndArgument = EventAndArgument(event, argument)
            eventProcessingScope {
                val step1Result = runCheckingExceptions {
                    val transitionParams = makeStartTransitionParams(event, this, event.startState, argument)
                    runMachine(transitionParams)
                    processStep1(eventAndArgument)
                }
                processStep2(eventAndArgument, step1Result)
            }
        }

    private fun checkBeforeRunMachine() {
        accept(CheckUniqueNamesVisitor())
        accept(CheckMetaInfoStructureVisitor())
        checkNonBlankNames(creationArguments.requireNonBlankNames)
        checkNotDestroyed()
        check(!isRunning) { "$this is already started" }
        check(!isProcessingEvent) { "$this is already processing event, this is internal error, please report a bug" }
        if (childMode == ChildMode.EXCLUSIVE)
            requireInitialState()
    }

    /** Should be called only from [runCheckingExceptions] */
    private suspend fun runMachine(transitionParams: TransitionParams<*>) {
        _isRunning = true
        _hasProcessedEvents = false
        log { "$this started" }
        traceStarted()
        machineNotify { onStarted(transitionParams) }
        doEnter(transitionParams)
    }

    /**
     * The structure is captured only when somebody traces this machine. A failure to capture it is reported through
     * the tracer guard (which disables tracing), so it never affects the machine.
     */
    private suspend fun traceStarted() {
        if (tracerGuard?.isEnabled != true) return
        val structure = try {
            Result.success(captureStructure())
        } catch (t: Throwable) {
            Result.failure(t)
        }
        trace { m, seq, time -> TraceEvent.Started(m, seq, time, structure.getOrThrow()) }
    }

    /** Should be called only from [runCheckingExceptions] */
    private suspend fun doStop() {
        _isRunning = false
        recursiveStop()
        log { "$this stopped" }
        trace { m, seq, time -> TraceEvent.Stopped(m, seq, time) }
        machineNotify { onStopped() }
    }

    override suspend fun processEvent(event: Event, argument: Any?): ProcessingResult =
        processEvent(EventAndArgument(event, argument), skipReadyCheck = false)

    override suspend fun restoreDeferredEvent(
        eventAndArgument: EventAndArgument<*>,
        recordedResult: ProcessingResult
    ): ProcessingResult {
        if (recordedResult != PENDING) return processEvent(eventAndArgument, skipReadyCheck = true)
        return coroutineAbstraction.withContext {
            checkNotDestroyed()
            check(isRunning) { "$this is not started, call ${::start.name}() first" }
            hold(eventAndArgument) // outside of event processing, so isReady() is not called
            PENDING
        }
    }

    private suspend fun processEvent(
        eventAndArgument: EventAndArgument<*>,
        skipReadyCheck: Boolean
    ): ProcessingResult {
        val event = eventAndArgument.event
        check(event !is StartEvent) {
            "Incorrect ${StartEvent::class.simpleName} usage. Use ${::start.name}() method instead"
        }
        return coroutineAbstraction.withContext {
            checkNotDestroyed()
            check(isRunning || event is DestroyEvent) { "$this is not started, call ${::start.name}() first" }

            if (isProcessingEvent) {
                trace { m, seq, time -> TraceEvent.EventPending(m, seq, time, eventAndArgument) }
                pendingEventHandler.onPendingEvent(eventAndArgument)
                // pending event cannot be processed while previous event is still processing
                // even if PendingEventHandler does not throw. QueuePendingEventHandler implementation stores such events
                // to be processed later.
                return@withContext ProcessingResult.PENDING
            }

            var releasedResult: ProcessingResult? = null
            val result = eventProcessingScope(
                // event may be held and released by the same call, the same event instance may be held several times
                onReleased = { released, result -> if (released === eventAndArgument) releasedResult = result }
            ) {
                if (skipReadyCheck) process(eventAndArgument) else processOrHold(eventAndArgument)
            }
            releasedResult ?: result
        }
    }

    private fun EventAndArgument<*>.wrap(): EventAndArgument<*> {
        return if (creationArguments.isUndoEnabled && event is UndoEvent) {
            val wrapped = requireState<UndoState>().makeWrappedEvent()
            EventAndArgument(wrapped, argument)
        } else {
            this
        }
    }

    /** [DeferredEvent] is held, [eventProcessingScope] processes it when it is ready */
    private suspend fun processOrHold(eventAndArgument: EventAndArgument<*>): ProcessingResult {
        if (eventAndArgument.event is DeferredEvent && !isFinished) {
            hold(eventAndArgument)
            return PENDING
        }
        return process(eventAndArgument)
    }

    private suspend fun hold(eventAndArgument: EventAndArgument<*>) {
        log { "$this holds ${eventAndArgument.event::class.simpleName} until it is ready" }
        trace { m, seq, time -> TraceEvent.EventDeferred(m, seq, time, eventAndArgument) }
        heldEvents += eventAndArgument
        _hasProcessedEvents = true
    }

    private suspend fun isReady(event: DeferredEvent) = runCheckingExceptions { event.isReady(this) }

    override suspend fun cancelDeferredEvent(event: DeferredEvent): Boolean = coroutineAbstraction.withContext {
        val isRemoved = heldEvents.removeAll { it.event === event }
        if (isRemoved) {
            log { "$this cancelled held ${event::class.simpleName}" }
            trace { m, seq, time -> TraceEvent.EventDeferredCancelled(m, seq, time, event) }
        }
        isRemoved
    }

    override suspend fun isDeferredEventHeld(event: DeferredEvent): Boolean = coroutineAbstraction.withContext {
        heldEvents.any { it.event === event }
    }

    /**
     * Removes and processes the oldest ready event if any.
     * @return false if there is no ready event
     */
    private suspend fun processReadyHeldEvent(onReleased: (EventAndArgument<*>, ProcessingResult) -> Unit): Boolean {
        // iterates over a copy, as isReady() might cancel held events
        for ((snapshotIndex, held) in heldEvents.toList().withIndex()) {
            if (indexOfHeld(held, snapshotIndex) == -1) continue // cancelled while checking
            if (!isReady(held.event as DeferredEvent)) continue
            val index = indexOfHeld(held, snapshotIndex)
            if (index == -1) continue // cancelled by its own isReady()
            heldEvents.removeAt(index)
            log { "$this releases held ${held.event::class.simpleName}" }
            trace { m, seq, time -> TraceEvent.EventDeferredReleased(m, seq, time, held) }
            onReleased(held, process(held))
            return true
        }
        return false
    }

    /**
     * Held events are only appended, unless cancelled or cleared. So [held] stays at its [snapshotIndex] and the list
     * is searched only after a removal.
     * @return -1 if [held] was removed
     */
    private fun indexOfHeld(held: EventAndArgument<*>, snapshotIndex: Int) =
        if (heldEvents.getOrNull(snapshotIndex) === held) snapshotIndex else heldEvents.indexOfFirst { it === held }

    private suspend fun process(eventAndArgument: EventAndArgument<*>): ProcessingResult {
        val step1Result = runCheckingExceptions {
            processStep1(eventAndArgument)
        }
        return processStep2(eventAndArgument, step1Result)
    }

    /**
     * Should be called only from [runCheckingExceptions]
     */
    private suspend fun processStep1(eventAndArgument: EventAndArgument<*>): Step1Result {
        val wrappedEventAndArgument = eventAndArgument.wrap()
        val eventProcessed = when (val event = wrappedEventAndArgument.event) {
            is StopEvent -> {
                doStop()
                true
            }
            is DestroyEvent -> {
                if (event.stop && isRunning) doStop()
                doDestroy()
                true
            }
            else -> doProcessEvent(wrappedEventAndArgument)
        }
        // finished machine does not process events. Cleared here, as delayed listener exception is thrown after this
        // block and skips the rest of processing
        if (isFinished) heldEvents.clear()
        val processingResult = if (eventProcessed) PROCESSED else IGNORED
        _eventRecorder?.onProcessEvent(eventAndArgument, processingResult)
        return Step1Result(wrappedEventAndArgument, processingResult)
    }

    /**
     * Possible exceptions from this step should reach the user (caller)
     * So it should not be called from [runCheckingExceptions]
     */
    private suspend fun processStep2(
        eventAndArgument: EventAndArgument<*>,
        step1Result: Step1Result,
    ): ProcessingResult {
        when (step1Result.processingResult) {
            PROCESSED -> {
                if (eventAndArgument.event !is StartEvent)
                    _hasProcessedEvents = true
            }
            IGNORED -> {
                log { "$this ignored ${step1Result.wrappedEventAndArgument.event::class.simpleName}" }
                val reason = ignoreReason
                trace { m, seq, time ->
                    TraceEvent.EventIgnored(m, seq, time, step1Result.wrappedEventAndArgument, reason)
                }
                ignoredEventHandler.onIgnoredEvent(step1Result.wrappedEventAndArgument)
            }
            PENDING -> error("Internal error, $PENDING is not expected here")
        }
        return step1Result.processingResult
    }

    /**
     * Runs block of code that processes event, and processes all pending events from queue after it if
     * [QueuePendingEventHandler] is used. When the queue is empty, held [DeferredEvent]s that are ready are processed
     * one by one, oldest first, draining the queue after each of them. Queued events are checked only when the queue is
     * empty, so they do not see transient states.
     * This method is transparent for exceptions.
     */
    private suspend fun <R> eventProcessingScope(
        onReleased: (EventAndArgument<*>, ProcessingResult) -> Unit = { _, _ -> },
        block: suspend () -> R
    ): R {
        val queue = pendingEventHandler as? QueuePendingEventHandler
        queue?.checkEmpty()

        val result: R
        isProcessingEvent = true
        try {
            result = block()

            while (true) {
                if (isDestroyed || !isRunning) { // if it happens while event processing
                    queue?.clear()
                    break
                }
                val queued = queue?.nextEventAndArgument()
                if (queued != null) {
                    processOrHold(queued)
                    continue
                }
                if (processReadyHeldEvent(onReleased)) continue
                val queuedWhileChecking = queue?.nextEventAndArgument() ?: break // isReady() might queue events
                processOrHold(queuedWhileChecking)
            }
        } catch (e: Exception) {
            queue?.clear()
            throw e
        } finally {
            isProcessingEvent = false
        }
        return result
    }

    /**
     * Runs block of code that internally triggers notification listeners.
     *
     * As listeners exceptions are delayed and may be rethrown to a caller (user) and this should not cause machine
     * destruction.
     * Watch [runCheckingExceptions] blocks are not nested it is not supported and wrong.
     */
    private suspend fun <R> runCheckingExceptions(block: suspend () -> R): R {
        val result: R
        try {
            result = block()
        } catch (e: Exception) {
            log { "Fatal exception happened, $this machine is in unpredictable state and will be destroyed: $e" }
            trace { m, seq, time -> TraceEvent.FatalError(m, seq, time, e) }
            runCatching { doDestroy() }
            throw e
        }
        delayedListenerException?.let {
            delayedListenerException = null
            listenerExceptionHandler.onException(it)
        }
        return result
    }

    /**
     * @return true if event was processed (transition was performed), false if it was ignored
     */
    private suspend fun <E : Event> doProcessEvent(eventAndArgument: EventAndArgument<E>): Boolean {
        val (event, argument) = eventAndArgument
        ignoreReason = IgnoreReason.NO_MATCHING_TRANSITION
        if (isFinished) {
            log { "$this is finished, skipping event ${event::class.simpleName}, with argument $argument" }
            ignoreReason = IgnoreReason.MACHINE_FINISHED
            return false
        }

        val (transition, direction) = recursiveFindUniqueResolvedTransition(eventAndArgument) ?: return false

        if (event is ConditionalEvent && !event.isSatisfied(this)) {
            log { "$this rejected ${event::class.simpleName}, its condition is not satisfied" }
            ignoreReason = IgnoreReason.CONDITION_NOT_SATISFIED
            return false
        }

        val transitionParams = TransitionParams(transition, direction, event, argument)

        @Suppress("UNCHECKED_CAST")
        val targetStates = (direction.targetStates as Set<InternalState>).also { targetStates ->
            val alienState = targetStates.find { it !== this && !it.isSubStateOf(this) }
            check(alienState == null) {
                "Transitioning to targetState $alienState from another state machine is not possible"
            }
        }

        log {
            val targetsText = if (targetStates.isNotEmpty()) "to [${targetStates.joinToString()}]" else "[target-less]"
            "${event::class.simpleName} triggers $transition from ${transition.sourceState} $targetsText"
        }
        trace { m, seq, time -> TraceEvent.TransitionTriggered(m, seq, time, transitionParams, targetStates) }

        transition.transitionNotify { onTriggered(transitionParams) }
        machineNotify { onTransitionTriggered(transitionParams) }

        switchToTargetStates(targetStates, transition.sourceState, transitionParams)

        recursiveAfterTransitionComplete(transitionParams)

        val activeStates = activeStates()
        log { "$transition complete, active [${activeStates.joinToString()}]" }
        trace { m, seq, time -> TraceEvent.TransitionComplete(m, seq, time, transitionParams, activeStates) }
        transition.transitionNotify { onComplete(activeStates, transitionParams) }
        machineNotify { onTransitionComplete(activeStates, transitionParams) }

        return true
    }

    /**
     * Starts machine if it is inner state of another one machine
     */
    override suspend fun doEnter(transitionParams: TransitionParams<*>) {
        if (!isRunning) start() else super.doEnter(transitionParams)
    }

    override suspend fun recursiveStop() {
        heldEvents.clear()
        super.recursiveStop()
    }

    override suspend fun cleanup() {
        heldEvents.clear()
        _machineListeners.clear()
        super.cleanup()
    }

    /** Should be called only from [runCheckingExceptions] */
    private suspend fun doDestroy() {
        _isDestroyed = true
        machineNotify { onDestroyed() }
        log { "$this destroyed" }
        trace { m, seq, time -> TraceEvent.Destroyed(m, seq, time) }
        accept(CleanupVisitor())
    }
}

internal fun StateMachine.checkNotDestroyed() = check(!isDestroyed) { "$this is already destroyed" }

/**
 * Method should be used for running code that sends notifications for outer world (calls listeners)
 */
internal suspend inline fun InternalStateMachine.runDelayingException(crossinline block: suspend () -> Unit) =
    try {
        block()
    } catch (e: Exception) {
        delayListenerException(e)
    }

internal suspend inline fun <reified E : StartEvent> makeStartTransitionParams(
    event: E,
    sourceState: IState,
    targetState: IState = sourceState,
    argument: Any?
): TransitionParams<*> {
    val transition = DefaultTransition(
        STARTING_TRANSITION_NAME,
        EventMatcher.isInstanceOf<E>(),
        TransitionType.LOCAL,
        null,
        sourceState,
        targetState,
    )

    return TransitionParams(
        transition,
        transition.produceTargetStateDirection(DefaultPolicy(EventAndArgument(event, argument))),
        event,
        argument,
    )
}

private fun StateMachine.checkPropertyNotMutedOnRunningMachine(propertyType: KClass<*>) =
    check(!isRunning) { "Can not change ${propertyType.simpleName} after state machine started" }

private data class Step1Result(
    val wrappedEventAndArgument: EventAndArgument<*>,
    val processingResult: ProcessingResult,
)
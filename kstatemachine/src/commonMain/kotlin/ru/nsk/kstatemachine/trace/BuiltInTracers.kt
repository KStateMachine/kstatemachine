/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi

/**
 * Writes every event as one human readable line ([TraceEvent.format]) to [output].
 *
 * ```
 * tracer = TextTracer(::println)
 * ```
 */
@ExperimentalKStateMachineApi
class TextTracer(private val output: (String) -> Unit) : Tracer {
    override fun onTrace(event: TraceEvent) = output(event.format())

    override fun onTracingDisabled(cause: Throwable) = output("Tracing disabled: $cause")
}

/**
 * Keeps the last [capacity] events in memory. Useful in tests (assert on what the machine did) and for diagnostics
 * (dump the last events when something goes wrong).
 *
 * Not thread-safe: read [events] from the machine's thread.
 */
@ExperimentalKStateMachineApi
class InMemoryTracer(val capacity: Int = DEFAULT_CAPACITY) : Tracer {
    init {
        require(capacity > 0) { "capacity must be positive, was $capacity" }
    }

    private val buffer = ArrayDeque<TraceEvent>()

    /** Number of events dropped because the buffer was full */
    var droppedCount: Long = 0
        private set

    /** The cause passed to [onTracingDisabled], if tracing was disabled */
    var disabledCause: Throwable? = null
        private set

    /** Snapshot of kept events, the oldest first */
    val events: List<TraceEvent> get() = buffer.toList()

    override fun onTrace(event: TraceEvent) {
        if (buffer.size == capacity) {
            buffer.removeFirst()
            ++droppedCount
        }
        buffer.addLast(event)
    }

    override fun onTracingDisabled(cause: Throwable) {
        disabledCause = cause
    }

    fun clear() {
        buffer.clear()
        droppedCount = 0
    }

    companion object {
        const val DEFAULT_CAPACITY = 1000
    }
}

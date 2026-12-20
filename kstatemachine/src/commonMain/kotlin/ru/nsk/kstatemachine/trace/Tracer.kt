/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.statemachine.CreationArguments

/**
 * Receives structured [TraceEvent]s describing everything a state machine does.
 *
 * Tracing is a debugging feature, similar to [ru.nsk.kstatemachine.statemachine.StateMachine.Logger], but produces
 * structured data instead of text. A tracer is set per machine with [CreationArguments.tracer].
 *
 * Contract:
 * * [onTrace] is called synchronously on the machine's thread, in the order events happen. It must be fast and
 *   must not block. Hand slow work (I/O, network) off to another thread.
 * * A tracer can never break the machine. If [onTrace] throws, the machine catches the exception, disables tracing
 *   for itself, logs the failure once and calls [onTracingDisabled]. Event processing continues unchanged.
 * * The tracer must not change the machine (process events, add listeners etc.) from [onTrace].
 */
@ExperimentalKStateMachineApi
fun interface Tracer {
    fun onTrace(event: TraceEvent)

    /**
     * Called once when the machine stops calling this tracer, because [onTrace] (or building the event for it)
     * threw [cause]. Exceptions thrown from this method are ignored.
     */
    fun onTracingDisabled(cause: Throwable) = Unit

    companion object {
        /**
         * Combines several tracers into one. Each tracer is isolated: if one of them throws, only that tracer is
         * disabled (and gets [onTracingDisabled]), the others keep receiving events.
         *
         * Requires at least two tracers, so meaningless calls with zero or one tracer do not compile.
         */
        fun of(tracer1: Tracer, tracer2: Tracer, vararg tracers: Tracer): Tracer =
            CompositeTracer(listOf(tracer1, tracer2, *tracers))
    }
}

/**
 * Returns a tracer that forwards to this one only the events matching [predicate].
 */
@ExperimentalKStateMachineApi
fun Tracer.filter(predicate: (TraceEvent) -> Boolean): Tracer {
    val delegate = this
    return object : Tracer {
        override fun onTrace(event: TraceEvent) {
            if (predicate(event)) delegate.onTrace(event)
        }

        override fun onTracingDisabled(cause: Throwable) = delegate.onTracingDisabled(cause)
    }
}

@OptIn(ExperimentalKStateMachineApi::class)
private class CompositeTracer(tracers: List<Tracer>) : Tracer {
    private val entries = tracers.map { Entry(it) }

    override fun onTrace(event: TraceEvent) {
        for (entry in entries) {
            if (entry.isDisabled) continue
            try {
                entry.tracer.onTrace(event)
            } catch (t: Throwable) {
                entry.disable(t)
            }
        }
    }

    override fun onTracingDisabled(cause: Throwable) {
        for (entry in entries) {
            if (!entry.isDisabled) entry.disable(cause)
        }
    }

    private class Entry(val tracer: Tracer) {
        var isDisabled = false
            private set

        fun disable(cause: Throwable) {
            isDisabled = true
            try {
                tracer.onTracingDisabled(cause)
            } catch (_: Throwable) {
                // ignored by contract
            }
        }
    }
}

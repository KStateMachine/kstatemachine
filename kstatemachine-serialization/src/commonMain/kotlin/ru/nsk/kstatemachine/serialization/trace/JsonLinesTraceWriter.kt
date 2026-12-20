/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.serialization.trace

import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.trace.format.*

/**
 * A [Tracer] that writes the trace in the KStateMachine trace format (JSON Lines, `.ksmtrace`) line by line to
 * [writeLine]. The first line is a [HeaderRecord].
 *
 * [writeLine] is called on the machine's thread, keep it fast. For example, on JVM:
 * ```
 * val file = File("app.ksmtrace").bufferedWriter()
 * val tracer = JsonLinesTraceWriter(appName = "MyApp") { file.appendLine(it); file.flush() }
 * ```
 * A record that cannot be converted is skipped and replaced by a [GapRecord] followed by a [SnapshotRecord], so
 * readers can resynchronize. If the machine disables the writer, a [DetachedRecord] is written (when [writeLine]
 * still works), and the writer writes nothing more.
 *
 * A writer traces one machine: create a writer for each machine, including composed (nested) machines, which report
 * only to their own tracer. If another machine uses the writer, the writer fails for that machine only (the machine
 * turns tracing off and logs the reason), the trace of the first machine is not affected.
 *
 * @param mapper converts events to records, it may be shared
 */
@ExperimentalKStateMachineApi
class JsonLinesTraceWriter(
    private val appName: String? = null,
    private val platform: String? = null,
    mapper: TraceRecordMapper = TraceRecordMapper(),
    private val writeLine: (String) -> Unit,
) : Tracer {
    private var headerWritten = false
    private val recordTracer = TraceRecordTracer(mapper) { record ->
        writeHeaderOnce()
        writeLine(TraceJsonLines.encode(record))
    }

    override fun onTrace(event: TraceEvent) = recordTracer.onTrace(event)

    override fun onTracingDisabled(cause: Throwable) = recordTracer.onTracingDisabled(cause)

    private fun writeHeaderOnce() {
        if (headerWritten) return
        headerWritten = true
        writeLine(TraceJsonLines.encode(HeaderRecord(TRACE_FORMAT_VERSION, appName = appName, platform = platform)))
    }
}

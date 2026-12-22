/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import kotlinx.coroutines.*
import ru.nsk.kstatemachine.VisibleForTesting
import ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi
import ru.nsk.kstatemachine.serialization.trace.TraceRecordMapper
import ru.nsk.kstatemachine.serialization.trace.TraceRecordTracer
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.trace.format.HelloRecord
import ru.nsk.kstatemachine.trace.format.TRACE_FORMAT_VERSION
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@ExperimentalKStateMachineApi
enum class InspectorStatus {
    /** Looking for the viewer, or waiting before the next attempt */
    CONNECTING,

    /** The viewer accepted the stream, records are sent */
    CONNECTED,

    /** The viewer cannot read this app's trace (or did not answer the handshake). Nothing is sent anymore. */
    REFUSED,

    /** [KStateMachineInspector.close] was called */
    CLOSED,
}

/**
 * Streams traces of state machines to a viewer, such as the KStateMachine IDE plugin, while the app runs.
 * It is a debugging tool: add it to debug builds only.
 *
 * Create one instance and pass a tracer from it to each machine you want to see:
 * ```
 * val inspector = KStateMachineInspector { appName = "MyApp" }
 * val machine = createStateMachine(scope, creationArguments = buildCreationArguments { tracer = inspector.tracer() }) {
 *     // ...
 * }
 * // when the app stops
 * inspector.close() // or closeAndWait() right before the process exits
 * ```
 *
 * Guarantees:
 * * It never affects the machines. Network work runs on the inspector's own threads; on the machine's thread a tracer
 *   only converts the event to a record and queues it.
 * * Connecting to a viewer that cannot read this app's trace version fails with one clear log message, not at random
 *   later. See [InspectorConfig.logger].
 * * If the viewer starts later or reconnects, it receives the current state of every machine. If it cannot keep up,
 *   waiting records are dropped and it resynchronizes; machines are never slowed down.
 * * Machines are not kept in memory by the inspector.
 */
@ExperimentalKStateMachineApi
class KStateMachineInspector @VisibleForTesting constructor(
    connector: InspectorConnector?,
    configure: InspectorConfig.() -> Unit,
) : AutoCloseable {
    /** @param configure sets [InspectorConfig] values, it is called once here */
    constructor(configure: InspectorConfig.() -> Unit = {}) : this(null, configure)

    private val config = InspectorConfig().apply(configure).also { it.validate() }

    private val origin = TimeSource.Monotonic.markNow()
    private val machineCounter = AtomicInteger()
    private val mapper = TraceRecordMapper(config.maxStringLength, origin) // stateless, shared by all tracers
    private val state = InspectorState(config.bufferSize) { (TimeSource.Monotonic.markNow() - origin).inWholeMicroseconds }
    private val connector = connector ?: WebSocketConnector(config.host, config.port)
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + CoroutineName("KStateMachineInspector") +
                CoroutineExceptionHandler { _, e -> log("internal error: $e") }
    )

    @Volatile
    var status: InspectorStatus = InspectorStatus.CONNECTING
        private set

    private val transportJob: Job

    init {
        val hello = HelloRecord(
            v = TRACE_FORMAT_VERSION,
            appName = config.appName,
            platform = detectPlatform(),
            libraryVersion = BuildInfo.LIBRARY_VERSION,
            clientVersion = BuildInfo.LIBRARY_VERSION,
            pid = detectPid(),
        )
        val transport = InspectorTransport(config, state, this.connector, hello) { status = it }
        transportJob = scope.launch { transport.run() }
        transportJob.invokeOnCompletion { this.connector.release() }
    }

    /**
     * Creates a tracer for one machine. Use a separate tracer for each machine, including composed (nested) machines.
     * A tracer used by another machine fails for that machine only (the machine turns tracing off and logs the
     * reason).
     */
    fun tracer(): Tracer = InspectorTracer()

    /**
     * Stops the inspector. Does not block: the viewer is told that the machines are detached in the background,
     * within a short time limit. Tracers do nothing afterward.
     */
    override fun close() {
        state.close()
        scope.launch {
            if (withTimeoutOrNull(CLOSE_TIMEOUT) { transportJob.join() } == null) transportJob.cancel()
        }
    }

    /**
     * Like [close], but suspends until the viewer was told that the machines are detached (or a short time limit
     * passed). Use it when the process exits right after, for example at the end of `main` of a JVM app:
     * the inspector's threads do not keep the process alive.
     */
    suspend fun closeAndWait() {
        close()
        transportJob.join()
    }

    /** Ids of machines the inspector currently knows, for tests */
    @VisibleForTesting
    val knownMachineIds: Set<String> get() = state.knownMachineIds()

    /** How many times the viewer could not keep up and records were dropped, for tests */
    @VisibleForTesting
    val overflowCount: Int get() = state.overflowCount

    private inner class InspectorTracer : Tracer {
        private var currentMachine: StateMachine? = null
        private val recordTracer = TraceRecordTracer(
            mapper,
            machineIdFactory = { "${it.name ?: "machine"}#${machineCounter.incrementAndGet()}" },
        ) { record -> state.onRecord(currentMachine, record) }

        override fun onTrace(event: TraceEvent) {
            if (state.isClosed) return
            currentMachine = event.machine
            try {
                recordTracer.onTrace(event)
            } finally {
                currentMachine = null
            }
        }

        override fun onTracingDisabled(cause: Throwable) = recordTracer.onTracingDisabled(cause)
    }

    private fun log(message: String) {
        try {
            config.logger(message)
        } catch (_: Exception) {
            // ignored
        }
    }

    private companion object {
        val CLOSE_TIMEOUT = 2.seconds

        /** `null` if the platform does not tell it */
        fun detectPid(): Long? = try {
            ProcessHandle.current().pid() // Java 9+, not on Android
        } catch (_: Throwable) {
            try {
                (Class.forName("android.os.Process").getMethod("myPid").invoke(null) as Int).toLong()
            } catch (_: Throwable) {
                null
            }
        }

        fun detectPlatform(): String {
            val vmName = System.getProperty("java.vm.name").orEmpty()
            val vendor = System.getProperty("java.vendor").orEmpty()
            return if (vmName.contains("Dalvik", ignoreCase = true) || vendor.contains("Android", ignoreCase = true))
                "Android"
            else
                "JVM ${System.getProperty("java.version").orEmpty()}"
        }
    }
}

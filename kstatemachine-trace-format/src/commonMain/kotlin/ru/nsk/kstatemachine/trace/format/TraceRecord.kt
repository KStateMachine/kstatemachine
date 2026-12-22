/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace.format

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One line of a KStateMachine trace (a `.ksmtrace` file or a live trace stream).
 *
 * This module does not depend on the KStateMachine library, so tools can read traces without it.
 * Records about a machine carry its id [MachineRecord.m] (unique within one trace), a sequence number [MachineRecord.seq]
 * (increments by one per machine, a gap means lost records) and a timestamp [MachineRecord.ts] in microseconds since
 * the trace started.
 * State and transition ids are the library's `traceId` values, they match ids in [StateNodeRecord] and
 * [TransitionNodeRecord]. Two transition ids are reserved and have no node: `<root id>@#start` (the machine starting,
 * including the machine entering itself) and `<root id>@#undo` (the library's undo transition), where `<root id>` is
 * [StartedRecord.root]'s id (`traffic@#start`), not the machine id [MachineRecord.m] (`traffic#1`). Readers must
 * tolerate any other id they cannot find as well (for example after a gap).
 *
 * An `active` list contains all active states of the machine. A machine composed into it is listed as one state, its
 * own states are not: every machine has its own records (see [StartedRecord]).
 */
@ExperimentalTraceFormatApi
@Serializable
sealed class TraceRecord

/** Record about one machine */
@ExperimentalTraceFormatApi
sealed interface MachineRecord {
    val m: String
    val seq: Long
    val ts: Long
}

// ---- stream level ----

/** First line of a trace file */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("header")
data class HeaderRecord(
    val v: FormatVersion,
    val appName: String? = null,
    val platform: String? = null,
    val libraryVersion: String? = null,
) : TraceRecord()

/** Live stream handshake, sent by a client first. Nothing else is sent before [WelcomeRecord]. */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("hello")
data class HelloRecord(
    val v: FormatVersion,
    val appName: String? = null,
    val platform: String? = null,
    val libraryVersion: String? = null,
    val clientVersion: String? = null,
    /** Process id of the app, tells apart several running instances of one app */
    val pid: Long? = null,
) : TraceRecord()

/** Live stream handshake, server accepts the client. [v] is the version the server reads. */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("welcome")
data class WelcomeRecord(
    val v: FormatVersion,
    val serverName: String? = null,
    val serverVersion: String? = null,
) : TraceRecord()

/** Live stream handshake, server refuses the client. The client must stop sending to this server. */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("reject")
data class RejectRecord(
    val reason: String,
    /** Format versions the server reads, for example `"1.x"` */
    val supported: String,
    /** What the user should do, for example "update the KStateMachine plugin" */
    val hint: String? = null,
) : TraceRecord()

// ---- machine lifecycle ----

/**
 * The machine started. [root] describes its structure. A machine composed into it is a leaf node of kind `MACHINE`;
 * when that machine is traced too, it has its own records and the root node of its [StartedRecord] has the same id as
 * the leaf node.
 */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("started")
data class StartedRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val name: String?,
    val structureHashCode: Int,
    val root: StateNodeRecord,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("stopped")
data class StoppedRecord(override val m: String, override val seq: Long, override val ts: Long) :
    TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("destroyed")
data class DestroyedRecord(override val m: String, override val seq: Long, override val ts: Long) :
    TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("error")
data class FatalErrorRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val message: String,
) : TraceRecord(), MachineRecord

// ---- transitions and states ----

@ExperimentalTraceFormatApi
@Serializable
@SerialName("triggered")
data class TransitionTriggeredRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val transition: String,
    val event: EventInfo,
    /** Empty for a target-less transition */
    val targets: List<String>,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("complete")
data class TransitionCompleteRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val transition: String,
    /** All active states of the machine after the transition */
    val active: List<String>,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("entered")
data class StateEnteredRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val state: String,
    /**
     * Id of the transition this happened in, the same as in the [TransitionTriggeredRecord] and
     * [TransitionCompleteRecord] around it, so readers can group a transition's records even after a gap. For a
     * composed machine entered or exited by a transition of the outer machine, it is the id of that outer transition.
     */
    val transition: String,
    /** `toString()` of the state data for a data state */
    val data: String? = null,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("exited")
data class StateExitedRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val state: String,
    /** See [StateEnteredRecord.transition] */
    val transition: String,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("finished")
data class StateFinishedRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val state: String,
    /** See [StateEnteredRecord.transition] */
    val transition: String,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("choice")
data class ChoiceResolvedRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val state: String,
    val target: String,
) : TraceRecord(), MachineRecord

// ---- events ----

@ExperimentalTraceFormatApi
@Serializable
@SerialName("ignored")
data class EventIgnoredRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val event: EventInfo,
    /** `NO_MATCHING_TRANSITION`, `MACHINE_FINISHED`, `CONDITION_NOT_SATISFIED` or a value added later */
    val reason: String,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("pending")
data class EventPendingRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val event: EventInfo,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("deferred")
data class EventDeferredRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val event: EventInfo,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("released")
data class EventReleasedRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val event: EventInfo,
) : TraceRecord(), MachineRecord

@ExperimentalTraceFormatApi
@Serializable
@SerialName("cancelled")
data class EventCancelledRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val event: EventInfo,
) : TraceRecord(), MachineRecord

// ---- stream integrity, written by trace writers and transports, never by the machine ----

/**
 * Current active states of a machine (see [TraceRecord] for what `active` contains). Written after a
 * [GapRecord], and when a live stream (re)connects, so a reader can resynchronize.
 */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("snapshot")
data class SnapshotRecord(
    override val m: String,
    override val seq: Long,
    override val ts: Long,
    val active: List<String>,
    /** True if the machine was started and then stopped. A stopped machine has no active states. */
    val stopped: Boolean = false,
) : TraceRecord(), MachineRecord

/** Records [fromSeq]..[toSeq] of machine [m] were lost. The stream continues. */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("gap")
data class GapRecord(
    val m: String,
    val fromSeq: Long,
    val toSeq: Long,
    /** One of [GapReason] values, or a value added later */
    val reason: String,
) : TraceRecord()

/** Nothing more will be written for machine [m]. The machine itself may keep running. */
@ExperimentalTraceFormatApi
@Serializable
@SerialName("detached")
data class DetachedRecord(
    val m: String,
    /** One of [DetachReason] values, or a value added later */
    val reason: String,
    val message: String? = null,
) : TraceRecord()

// ---- nested data ----

@ExperimentalTraceFormatApi
@Serializable
data class EventInfo(
    /** Simple class name of the event */
    val type: String,
    /** `toString()` of the event, possibly truncated */
    val text: String? = null,
    /** `toString()` of the event argument, possibly truncated */
    val argument: String? = null,
)

@ExperimentalTraceFormatApi
@Serializable
data class StateNodeRecord(
    val id: String,
    val name: String? = null,
    /** `MACHINE`, `STATE`, `FINAL`, `CHOICE`, `HISTORY_SHALLOW`, `HISTORY_DEEP`, `UNDO`, `PSEUDO` or a value added later */
    val kind: String,
    val initial: Boolean = false,
    val data: Boolean = false,
    val parallel: Boolean = false,
    val children: List<StateNodeRecord> = emptyList(),
    val transitions: List<TransitionNodeRecord> = emptyList(),
)

@ExperimentalTraceFormatApi
@Serializable
data class TransitionNodeRecord(
    val id: String,
    val name: String? = null,
    val event: String? = null,
    /** `LOCAL` or `EXTERNAL` */
    val type: String,
    /** Target state ids, empty for target-less, null when computed at runtime */
    val targets: List<String>? = null,
    val joinSources: List<String> = emptyList(),
)

/** Known values of [GapRecord.reason]. Readers must accept other values too. */
@ExperimentalTraceFormatApi
object GapReason {
    /** A transport dropped records because its buffer was full */
    const val BUFFER_OVERFLOW = "BUFFER_OVERFLOW"

    /** A writer could not convert an event to a record */
    const val CONVERSION_FAILED = "CONVERSION_FAILED"

    /** A live stream was not connected when the records were produced, see [LiveProtocol] */
    const val NOT_CONNECTED = "NOT_CONNECTED"
}

/** Known values of [DetachedRecord.reason]. Readers must accept other values too. */
@ExperimentalTraceFormatApi
object DetachReason {
    /** The machine disabled the tracer because it failed */
    const val TRACER_FAILED = "TRACER_FAILED"

    /** The writer or transport was closed */
    const val CLOSED = "CLOSED"

    /** The app does not reference the machine anymore (it was garbage collected without being destroyed) */
    const val MACHINE_RELEASED = "MACHINE_RELEASED"
}

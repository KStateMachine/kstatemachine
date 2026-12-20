/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import kotlinx.coroutines.channels.Channel
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.trace.format.*
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/** What waits for sending */
internal sealed interface OutItem {
    class Record(val record: TraceRecord) : OutItem

    /**
     * Brings the viewer to the cached state of a machine: its [started] record if it was not sent, then a gap up to
     * [toSeq] and a snapshot, if records up to [toSeq] were not sent.
     */
    class Resync(
        val machineId: String,
        val started: StartedRecord,
        val toSeq: Long,
        val ts: Long,
        val active: List<String>,
        val stopped: Boolean,
        val reason: String,
    ) : OutItem
}

/**
 * State shared by machine threads (producers) and the transport (consumer), guarded by one lock:
 * - a DTO-only cache of every known machine (its started record, active states and last seq), so a viewer that
 *   connects late or loses records can be brought to the current state;
 * - the bounded queue of items waiting for sending, filled only while a viewer is connected.
 *
 * Machines are referenced weakly, a machine the app does not use anymore is evicted (see [pollReleased]).
 *
 * Detach and destroy records end a machine's stream, they are never dropped and do not count against the buffer.
 * A destroyed machine stays in the cache until its destroy record is sent, so a resync can still lead up to it.
 */
internal class InspectorState(private val bufferSize: Int, private val timestamp: () -> Long) {
    private class MachineRef(machine: StateMachine, val id: String, queue: ReferenceQueue<StateMachine>) :
        WeakReference<StateMachine>(machine, queue)

    private class Entry(val ref: MachineRef) {
        var started: StartedRecord? = null
        val active = LinkedHashSet<String>()
        var lastSeq = -1L
        var stopped = false

        /** Destroyed, its destroy record waits for sending */
        var destroyed = false
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>()
    private val releasedQueue = ReferenceQueue<StateMachine>()
    private val queue = ArrayDeque<OutItem>()
    private var queuedRecords = 0 // records counted against bufferSize

    /** Wakes the transport up when there is something to send */
    val wakeUp = Channel<Unit>(Channel.CONFLATED)

    /** True while a viewer is connected and accepted, records are queued only then */
    @Volatile
    var isLive = false
        private set

    /** No records are accepted anymore */
    @Volatile
    var isClosed = false
        private set

    var overflowCount = 0
        private set

    /** Called on a machine thread for each record of [machine] */
    fun onRecord(machine: StateMachine?, record: TraceRecord) {
        pollReleased() // cheap, keeps the cache clean also while no viewer is connected
        onRecordLocked(machine, record)
    }

    private fun onRecordLocked(machine: StateMachine?, record: TraceRecord): Unit = synchronized(lock) {
        if (isClosed) return
        when (record) {
            is DetachedRecord -> entries.remove(record.m)
            is MachineRecord -> machine?.let { updateCache(it, record) }
            else -> Unit
        }
        if (isLive) enqueue(OutItem.Record(record))
    }

    private fun updateCache(machine: StateMachine, record: MachineRecord) {
        val entry = entries.getOrPut(record.m) { Entry(MachineRef(machine, record.m, releasedQueue)) }
        entry.lastSeq = record.seq
        when (record) {
            is StartedRecord -> {
                entry.started = record
                entry.active.clear()
                entry.stopped = false
            }
            is StoppedRecord -> {
                entry.stopped = true
                entry.active.clear() // same as activeStates() of a stopped machine
            }
            is StateEnteredRecord -> if (record.state != entry.started?.root?.id) entry.active += record.state
            is StateExitedRecord -> entry.active -= record.state
            is TransitionCompleteRecord -> entry.active.replaceWith(record.active)
            is SnapshotRecord -> {
                entry.active.replaceWith(record.active)
                entry.stopped = record.stopped
            }
            is DestroyedRecord -> if (isLive) entry.destroyed = true else entries.remove(record.m)
            else -> Unit
        }
    }

    private fun enqueue(item: OutItem) {
        queue.addLast(item)
        if (!item.isKept() && ++queuedRecords > bufferSize) overflow()
        wakeUp.trySend(Unit)
    }

    /** A record that ends a machine's stream: never dropped and not counted against [bufferSize] */
    private fun OutItem.isKept() = this is OutItem.Record && (record is DetachedRecord || record is DestroyedRecord)

    /**
     * The viewer is slower than the machines: drop what waits and resynchronize every machine from the cache, which
     * already includes the dropped records. Pending detach and destroy records are kept after the resync items.
     */
    private fun overflow() {
        overflowCount++
        val kept = queue.filter { it.isKept() }
        queue.clear()
        queuedRecords = 0
        queueResyncAll(GapReason.BUFFER_OVERFLOW)
        queue.addAll(kept)
    }

    private fun queueResyncAll(reason: String) {
        val ts = timestamp()
        for ((id, entry) in entries) {
            val started = entry.started ?: continue
            // a destroyed machine is brought up to its destroy record, which follows
            val toSeq = if (entry.destroyed) entry.lastSeq - 1 else entry.lastSeq
            queue.addLast(OutItem.Resync(id, started, toSeq, ts, entry.active.toList(), entry.stopped, reason))
        }
    }

    /**
     * A viewer accepted the stream. In one step with switching to live, so that no record is lost or sent twice:
     * everything before is covered by the resync items, everything after is queued.
     */
    fun goLive() {
        pollReleased() // released machines must not be replayed
        goLiveLocked()
    }

    private fun goLiveLocked(): Unit = synchronized(lock) {
        if (isClosed) return
        isLive = true
        queue.clear()
        queuedRecords = 0
        queueResyncAll(GapReason.NOT_CONNECTED)
        wakeUp.trySend(Unit)
    }

    fun goOffline(): Unit = synchronized(lock) {
        isLive = false
        queue.clear()
        queuedRecords = 0
        entries.values.removeAll { it.destroyed } // the next viewer does not need them
    }

    fun takeBatch(max: Int): List<OutItem> = synchronized(lock) {
        val batch = ArrayList<OutItem>(minOf(max, queue.size))
        while (batch.size < max) {
            val item = queue.removeFirstOrNull() ?: break
            if (item.isKept()) {
                if (item is OutItem.Record && item.record is DestroyedRecord) entries.remove(item.record.m)
            } else if (item is OutItem.Record) {
                queuedRecords--
            }
            batch += item
        }
        batch
    }

    fun hasQueued(): Boolean = synchronized(lock) { queue.isNotEmpty() }

    /** Stops accepting records. While live, every known machine gets a final detach record. */
    fun close(): Unit = synchronized(lock) {
        if (isClosed) return
        if (isLive) {
            entries.filterValues { !it.destroyed }.keys.forEach {
                enqueue(OutItem.Record(DetachedRecord(it, DetachReason.CLOSED)))
            }
        }
        entries.clear()
        isClosed = true
        wakeUp.trySend(Unit)
    }

    /** Evicts machines that were garbage collected without being destroyed */
    fun pollReleased() {
        while (true) {
            val ref = releasedQueue.poll() as? MachineRef ?: return
            synchronized(lock) {
                val entry = entries[ref.id]
                // a destroyed machine is removed when its destroy record is sent
                if (entry?.ref === ref && !entry.destroyed) {
                    entries.remove(ref.id)
                    if (isLive) enqueue(OutItem.Record(DetachedRecord(ref.id, DetachReason.MACHINE_RELEASED)))
                }
            }
        }
    }

    /** Ids of machines in the cache that are not destroyed, for tests and diagnostics */
    fun knownMachineIds(): Set<String> = synchronized(lock) { entries.filterValues { !it.destroyed }.keys }

    private fun LinkedHashSet<String>.replaceWith(items: List<String>) {
        clear()
        addAll(items)
    }
}

/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.inspector

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import ru.nsk.kstatemachine.SwitchEvent
import ru.nsk.kstatemachine.TestException
import ru.nsk.kstatemachine.state.initialState
import ru.nsk.kstatemachine.state.invoke
import ru.nsk.kstatemachine.state.state
import ru.nsk.kstatemachine.state.transition
import ru.nsk.kstatemachine.statemachine.StateMachine
import ru.nsk.kstatemachine.statemachine.buildCreationArguments
import ru.nsk.kstatemachine.statemachine.createStdLibStateMachine
import ru.nsk.kstatemachine.statemachine.destroy
import ru.nsk.kstatemachine.statemachine.stop
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.trace.format.*
import java.util.Collections
import kotlin.time.Duration.Companion.milliseconds

/** Machine `name` with states a <-> b switched by [SwitchEvent] */
private suspend fun toggleMachine(tracer: Tracer, name: String = "toggle"): StateMachine =
    createStdLibStateMachine(name, creationArguments = buildCreationArguments { this.tracer = tracer }) {
        val a = initialState("a")
        val b = state("b")
        a { transition<SwitchEvent>("go") { targetState = b } }
        b { transition<SwitchEvent>("back") { targetState = a } }
    }

private fun testConfig(
    logs: MutableList<String> = mutableListOf(),
    bufferSize: Int = 10_000,
): InspectorConfig.() -> Unit = {
    appName = "test-app"
    this.bufferSize = bufferSize
    handshakeTimeout = 300.milliseconds
    reconnectDelay = 10.milliseconds
    maxReconnectDelay = 40.milliseconds
    logger = { logs += it }
}

/**
 * The viewer knows the active states of [count] machines: from a complete record (machine started while connected)
 * or from a snapshot (machine started before)
 */
private fun FakeViewer.knowsStateOf(count: Int) =
    records.filter { it is TransitionCompleteRecord || it is SnapshotRecord }.map { (it as MachineRecord).m }.toSet().size == count

private fun syncLogs(): MutableList<String> = Collections.synchronizedList(mutableListOf())

class KStateMachineInspectorTest : FreeSpec({
    "handshake sends a hello with versions first" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig())
        awaitUntil { inspector.status == InspectorStatus.CONNECTED }

        val hello = viewer.hellos.single()
        hello.v shouldBe TRACE_FORMAT_VERSION
        hello.appName shouldBe "test-app"
        hello.platform!! shouldContain "JVM"
        hello.libraryVersion.isNullOrBlank() shouldBe false
        hello.pid shouldBe ProcessHandle.current().pid()
        inspector.closeAndWait()
        inspector.status shouldBe InspectorStatus.CLOSED
    }

    "a viewer connecting late gets the current state of a machine, then live records" {
        val viewer = FakeViewer()
        val viewerStarted = CompletableDeferred<Unit>()
        viewer.connectGate = viewerStarted
        val inspector = KStateMachineInspector(viewer, testConfig())
        val machine = toggleMachine(inspector.tracer())
        machine.processEvent(SwitchEvent) // a -> b, before the viewer is there
        viewerStarted.complete(Unit)

        awaitUntil { inspector.status == InspectorStatus.CONNECTED && viewer.records.size >= 3 }
        val started = viewer.records[0].shouldBeInstanceOf<StartedRecord>()
        started.m shouldBe "toggle#1"
        started.root.children.map { it.id } shouldContainExactly listOf("toggle/a", "toggle/b")
        val gap = viewer.records[1].shouldBeInstanceOf<GapRecord>()
        gap.reason shouldBe GapReason.NOT_CONNECTED
        gap.fromSeq shouldBe started.seq + 1
        viewer.records[2].shouldBeInstanceOf<SnapshotRecord>().active shouldContainExactly listOf("toggle/b")

        machine.processEvent(SwitchEvent) // b -> a, live
        awaitUntil { viewer.records.lastOrNull() is TransitionCompleteRecord }
        (viewer.records.last() as TransitionCompleteRecord).active shouldContainExactly listOf("toggle/a")
        viewer.records.checkSequenceIntegrity()
        inspector.close()
    }

    "connection failures are retried and logged once" {
        val logs = syncLogs()
        val viewer = FakeViewer()
        viewer.failingConnects = 5
        val inspector = KStateMachineInspector(viewer, testConfig(logs))
        awaitUntil { inspector.status == InspectorStatus.CONNECTED }

        viewer.connectAttempts.get() shouldBe 6
        logs.count { "not reachable" in it } shouldBe 1
        inspector.close()
    }

    "a viewer that goes away is reconnected and gets the state again" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig())
        val machine = toggleMachine(inspector.tracer())
        awaitUntil { viewer.connections.size == 1 && viewer.knowsStateOf(1) }

        viewer.connections[0].closeByPeer()
        awaitUntil { viewer.connections.size == 2 && inspector.status == InspectorStatus.CONNECTED }
        machine.processEvent(SwitchEvent)
        awaitUntil { viewer.connections[1].records.any { it is TransitionCompleteRecord } }

        val second = viewer.connections[1].records
        second.first().shouldBeInstanceOf<StartedRecord>() // a new stream starts from the machine's structure
        second.checkSequenceIntegrity()
        inspector.close()
    }

    "a slow viewer gets a gap and a snapshot instead of slowing the machine down" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig(bufferSize = 5))
        val machine = toggleMachine(inspector.tracer())
        awaitUntil { viewer.knowsStateOf(1) }

        val gate = CompletableDeferred<Unit>()
        viewer.sendGate = gate
        machine.processEvent(SwitchEvent) // the transport takes these and blocks on sending
        delay(100)
        repeat(10) { machine.processEvent(SwitchEvent) } // 40 records, more than the buffer holds
        (inspector.overflowCount > 0) shouldBe true
        viewer.sendGate = null
        gate.complete(Unit)

        awaitUntil { viewer.records.any { it is GapRecord && it.reason == GapReason.BUFFER_OVERFLOW } }
        delay(200) // everything waiting is sent
        viewer.records.checkSequenceIntegrity()
        val lastActive = viewer.records.last().let {
            (it as? SnapshotRecord)?.active ?: (it as TransitionCompleteRecord).active
        }
        lastActive shouldContainExactly listOf("toggle/b") // 11 switches from a
        inspector.close()
    }

    "close sends detached for every machine and stops tracing" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig())
        val tracer = inspector.tracer()
        val machine = toggleMachine(tracer, "m1")
        toggleMachine(inspector.tracer(), "m2")
        awaitUntil { viewer.knowsStateOf(2) }

        inspector.closeAndWait()
        viewer.records.filterIsInstance<DetachedRecord>().map { it.m to it.reason } shouldContainExactly listOf(
            "m1#1" to DetachReason.CLOSED, "m2#2" to DetachReason.CLOSED,
        )
        val count = viewer.records.size
        machine.processEvent(SwitchEvent) // the tracer does nothing now
        viewer.records.size shouldBe count
        viewer.connections.single().isClosed shouldBe true
    }

    "a disabled tracer detaches only its own machines" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig())
        val failing = inspector.tracer()
        toggleMachine(failing, "m1")
        toggleMachine(inspector.tracer(), "m2")
        awaitUntil { viewer.knowsStateOf(2) }

        failing.onTracingDisabled(TestException("test")) // what the machine does when a tracer fails
        awaitUntil { viewer.records.any { it is DetachedRecord } }
        val detached = viewer.records.filterIsInstance<DetachedRecord>().single()
        detached.m shouldBe "m1#1"
        detached.reason shouldBe DetachReason.TRACER_FAILED
        inspector.knownMachineIds shouldBe setOf("m2#2")
        inspector.close()
    }

    "a tracer used by another machine fails only for that machine" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig())
        val tracer = inspector.tracer()
        val first = toggleMachine(tracer, "first")
        val second = toggleMachine(tracer, "second") // tracing of the second machine is turned off
        awaitUntil { viewer.knowsStateOf(1) }
        second.processEvent(SwitchEvent)
        first.processEvent(SwitchEvent)

        awaitUntil { viewer.records.lastOrNull() is TransitionCompleteRecord }
        viewer.records.filterIsInstance<MachineRecord>().map { it.m }.toSet() shouldBe setOf("first#1")
        viewer.records.filterIsInstance<DetachedRecord>().shouldBeEmpty()
        inspector.knownMachineIds shouldBe setOf("first#1")
        inspector.close()
    }

    "destroyed machines are forgotten" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig())
        val machine = toggleMachine(inspector.tracer())
        inspector.knownMachineIds shouldBe setOf("toggle#1")
        machine.destroy()
        inspector.knownMachineIds.shouldBeEmpty()
        inspector.close()
    }

    "machines released by the app are forgotten and detached" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig())
        toggleMachine(inspector.tracer()) // not referenced anywhere
        awaitUntil { viewer.knowsStateOf(1) }

        awaitUntil(timeout = 10_000.milliseconds) {
            System.gc()
            viewer.records.any { it is DetachedRecord }
        }
        viewer.records.filterIsInstance<DetachedRecord>().single().reason shouldBe DetachReason.MACHINE_RELEASED
        inspector.knownMachineIds.shouldBeEmpty()
        inspector.close()
    }

    "machines released while no viewer is connected are forgotten and never replayed" {
        val viewer = FakeViewer()
        val viewerStarted = CompletableDeferred<Unit>()
        viewer.connectGate = viewerStarted
        val inspector = KStateMachineInspector(viewer, testConfig())
        toggleMachine(inspector.tracer(), "released") // not referenced anywhere
        val kept = toggleMachine(inspector.tracer(), "kept")

        awaitUntil(timeout = 10_000.milliseconds) {
            System.gc()
            kept.processEvent(SwitchEvent) // the cache is cleaned up on records, without a viewer
            inspector.knownMachineIds == setOf("kept#2")
        }
        viewerStarted.complete(Unit)
        awaitUntil { viewer.knowsStateOf(1) }
        viewer.records.none { (it as? MachineRecord)?.m == "released#1" || (it as? DetachedRecord)?.m == "released#1" } shouldBe true
        inspector.close()
    }

    "a viewer connecting late sees that a machine is stopped" {
        val viewer = FakeViewer()
        val viewerStarted = CompletableDeferred<Unit>()
        viewer.connectGate = viewerStarted
        val inspector = KStateMachineInspector(viewer, testConfig())
        val machine = toggleMachine(inspector.tracer())
        machine.stop()
        viewerStarted.complete(Unit)

        awaitUntil { viewer.knowsStateOf(1) }
        val snapshot = viewer.records.filterIsInstance<SnapshotRecord>().single()
        snapshot.stopped shouldBe true
        snapshot.active.shouldBeEmpty()

        machine.start() // a restart has its own started record
        awaitUntil { viewer.records.count { it is StartedRecord } == 2 }
        viewer.records.checkSequenceIntegrity()
        inspector.close()
    }

    "a viewer closing the connection during the handshake is retried" {
        val logs = syncLogs()
        val viewer = FakeViewer()
        viewer.closingOnHello = 1 // for example the IDE is shutting down
        val inspector = KStateMachineInspector(viewer, testConfig(logs))
        awaitUntil { inspector.status == InspectorStatus.CONNECTED }
        viewer.connectAttempts.get() shouldBe 2
        logs.first() shouldContain "during the handshake"
        inspector.close()
    }

    "handshake failures stop the inspector with one clear message" - {
        suspend fun refusedBy(attempts: Int = 1, answer: (HelloRecord) -> TraceRecord?): List<String> {
            val logs = syncLogs()
            val viewer = FakeViewer(answer)
            val inspector = KStateMachineInspector(viewer, testConfig(logs))
            val machine = toggleMachine(inspector.tracer())
            awaitUntil { inspector.status == InspectorStatus.REFUSED }
            machine.processEvent(SwitchEvent) // the machine is not affected
            delay(50)
            viewer.connectAttempts.get() shouldBe attempts // never tries again
            viewer.records.shouldBeEmpty()
            inspector.knownMachineIds.shouldBeEmpty()
            return logs.toList()
        }

        "reject" {
            val logs = refusedBy { RejectRecord("version", supported = "2.x", hint = "update the app library") }
            logs.single() shouldContain "rejected"
            logs.single() shouldContain "update the app library"
        }

        "no answer three times in a row" {
            val logs = refusedBy(attempts = 3) { null }
            logs.first() shouldContain "will retry"
            logs.last() shouldContain "update the plugin"
        }

        "welcome from a viewer that reads only a newer major version" {
            refusedBy { WelcomeRecord(FormatVersion(TRACE_FORMAT_VERSION.major + 1, 0)) }.single() shouldContain
                    "cannot read"
        }

        "unexpected answer" {
            refusedBy { StoppedRecord("x", 0, 0) }.single() shouldContain "unexpected"
        }
    }

    "a viewer that does not answer the handshake in time is retried" {
        val logs = syncLogs()
        var hellos = 0
        val viewer = FakeViewer { if (hellos++ == 0) null else WelcomeRecord(TRACE_FORMAT_VERSION) } // a busy IDE
        val inspector = KStateMachineInspector(viewer, testConfig(logs))
        awaitUntil { inspector.status == InspectorStatus.CONNECTED }
        viewer.connectAttempts.get() shouldBe 2
        logs.first() shouldContain "did not answer the handshake"
        logs.first() shouldContain "will retry"
        inspector.close()
    }

    "a destroyed machine is reported also when the viewer cannot keep up" {
        val viewer = FakeViewer()
        val inspector = KStateMachineInspector(viewer, testConfig(bufferSize = 5))
        val destroyed = toggleMachine(inspector.tracer(), "destroyed")
        val busy = toggleMachine(inspector.tracer(), "busy")
        awaitUntil { viewer.knowsStateOf(2) }

        val gate = CompletableDeferred<Unit>()
        viewer.sendGate = gate
        busy.processEvent(SwitchEvent) // the transport takes these and blocks on sending
        delay(100)
        destroyed.processEvent(SwitchEvent)
        destroyed.destroy()
        repeat(10) { busy.processEvent(SwitchEvent) } // overflows the buffer
        (inspector.overflowCount > 0) shouldBe true
        viewer.sendGate = null
        gate.complete(Unit)

        awaitUntil { viewer.records.any { it is DestroyedRecord } }
        delay(200) // everything waiting is sent
        viewer.records.checkSequenceIntegrity()
        viewer.records.filterIsInstance<DestroyedRecord>().single().m shouldBe "destroyed#1"
        inspector.knownMachineIds shouldBe setOf("busy#2")
        inspector.close()
    }

    "a viewer of a newer minor version is accepted" {
        val viewer = FakeViewer { WelcomeRecord(FormatVersion(TRACE_FORMAT_VERSION.major, TRACE_FORMAT_VERSION.minor + 5)) }
        val inspector = KStateMachineInspector(viewer, testConfig())
        awaitUntil { inspector.status == InspectorStatus.CONNECTED }
        inspector.close()
    }

    "a failing logger does not break the inspector" {
        val viewer = FakeViewer()
        viewer.failingConnects = 2
        val inspector = KStateMachineInspector(viewer) {
            testConfig().invoke(this)
            logger = { throw TestException("logger") }
        }
        awaitUntil { inspector.status == InspectorStatus.CONNECTED }
        inspector.close()
    }
})

/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.demo

import kotlinx.coroutines.*
import ru.nsk.kstatemachine.event.Event
import ru.nsk.kstatemachine.event.UndoEvent
import ru.nsk.kstatemachine.inspector.KStateMachineInspector
import ru.nsk.kstatemachine.serialization.trace.JsonLinesTraceWriter
import ru.nsk.kstatemachine.state.IState
import ru.nsk.kstatemachine.state.onFinished
import ru.nsk.kstatemachine.statemachine.*
import ru.nsk.kstatemachine.trace.TextTracer
import ru.nsk.kstatemachine.trace.TraceEvent
import ru.nsk.kstatemachine.trace.Tracer
import ru.nsk.kstatemachine.transition.TransitionParams
import kotlinx.coroutines.channels.Channel
import java.io.BufferedWriter
import java.io.File
import java.util.concurrent.Executors
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

private const val USAGE = """
KStateMachine inspector demo. Runs several machines and traces them.

Usage: ./gradlew :inspector-demo:runJvm --args="[options]"

Options (tracing modes may be combined; without any, --live is used):
  --live               stream to the IDE plugin (KStateMachine tool window, Live tab)
  --host <host>        viewer host for --live (default 127.0.0.1)
  --port <port>        viewer port for --live (default 7381)
  --record <dir>       write a .ksmtrace file per machine into <dir>
  --text               print trace events to the console
  --fail-tracer <n>    the document tracer throws on its n-th event, so the machine turns tracing off
  --step <ms>          time between scripted steps (default 1500)
  --rounds <n>         stop after n document rounds (default: endless, 2 with --record)
  --downloads <n>      how many download machines may run at once (default 2, 0 to turn off)
  --help               this text

Machines:
  traffic-light  switches by itself forever
  document       a scripted workflow using most library features, restarted after every round
  upload         composed into document
  download       short-lived machines, created, finished and destroyed regularly
"""

private const val CONSOLE_HELP = """
Commands:
  pause | resume | step      control the script (step runs one scripted step while paused)
  send <event>               send an event to document: ${"open next pause resume submit spelling layout reject edit close undo unknown"}
  restart                    restart document
  download                   start a download now
  cancel                     cancel the newest download
  help | quit
"""

private class Options(
    val live: Boolean,
    val host: String,
    val port: Int?,
    val recordDir: File?,
    val text: Boolean,
    val failTracerAt: Int?,
    val step: Duration,
    val rounds: Int?,
    val maxDownloads: Int,
)

private fun parse(args: Array<String>): Options {
    var live = false
    var host = "127.0.0.1"
    var port: Int? = null
    var recordDir: File? = null
    var text = false
    var failTracerAt: Int? = null
    var step = 1500.milliseconds
    var rounds: Int? = null
    var maxDownloads = 2
    val iterator = args.iterator()
    fun value(option: String) = if (iterator.hasNext()) iterator.next() else fail("$option needs a value")
    while (iterator.hasNext()) {
        when (val option = iterator.next()) {
            "--live" -> live = true
            "--host" -> host = value(option)
            "--port" -> port = value(option).toInt()
            "--record" -> recordDir = File(value(option))
            "--text" -> text = true
            "--fail-tracer" -> failTracerAt = value(option).toInt()
            "--step" -> step = value(option).toLong().milliseconds
            "--rounds" -> rounds = value(option).toInt()
            "--downloads" -> maxDownloads = value(option).toInt()
            "--help", "-h" -> {
                println(USAGE)
                exitProcess(0)
            }
            else -> fail("unknown option $option")
        }
    }
    if (!text && recordDir == null) live = true
    if (recordDir != null && rounds == null) rounds = 2
    return Options(live, host, port, recordDir, text, failTracerAt, step, rounds, maxDownloads)
}

private fun fail(message: String): Nothing {
    System.err.println("$message\n$USAGE")
    exitProcess(1)
}

/** Creates the tracers of every machine for the chosen modes, one tracer per machine */
private class Tracing(private val options: Options) : AutoCloseable {
    private val inspector = if (options.live) KStateMachineInspector {
        appName = "inspector-demo"
        host = options.host
        options.port?.let { port = it }
    } else null
    private val files = mutableListOf<BufferedWriter>()
    private val fileCounts = mutableMapOf<String, Int>()

    init {
        options.recordDir?.mkdirs()
    }

    fun tracer(name: String): Tracer? {
        val tracers = buildList {
            inspector?.let { add(it.tracer()) }
            options.recordDir?.let { dir ->
                val index = fileCounts.merge(name, 1, Int::plus)
                val file = File(dir, if (index == 1) "$name.ksmtrace" else "$name-$index.ksmtrace")
                val writer = file.bufferedWriter().also { files += it }
                add(JsonLinesTraceWriter(appName = "inspector-demo") { writer.appendLine(it); writer.flush() })
            }
            if (options.text) add(TextTracer { println("  trace: $it") })
        }
        return when (tracers.size) {
            0 -> null
            1 -> tracers[0]
            else -> Tracer.of(tracers[0], tracers[1], *tracers.drop(2).toTypedArray())
        }
    }

    suspend fun closeAndWait() {
        inspector?.closeAndWait()
        files.forEach { it.close() }
    }

    override fun close() {
        inspector?.close()
        files.forEach { it.close() }
    }
}

/** Throws on the n-th event, to show that a failing tracer is turned off and the machine keeps working */
private class FailingTracer(private val delegate: Tracer?, private val failAt: Int) : Tracer {
    private var count = 0

    override fun onTrace(event: TraceEvent) {
        if (++count == failAt) error("demo tracer failure on event #$count")
        delegate?.onTrace(event)
    }

    override fun onTracingDisabled(cause: Throwable) {
        println("document tracer was turned off: ${cause.message}")
        delegate?.onTracingDisabled(cause)
    }
}

private class Demo(private val options: Options, private val scope: CoroutineScope, private val tracing: Tracing) {
    private lateinit var document: Document
    private val downloads = ArrayDeque<StateMachine>()
    private var paused = false
    private val stepSignal = Channel<Unit>(Channel.CONFLATED)
    private var downloadsStarted = 0

    suspend fun start() {
        createTrafficLight(scope, options.step, tracing.tracer("traffic-light"))
        val documentTracer = tracing.tracer("document").let { tracer ->
            options.failTracerAt?.let { FailingTracer(tracer, it) } ?: tracer
        }
        document = Document.create(scope, options.step, documentTracer, tracing.tracer("upload"))
        document.machine.addListener(object : StateMachine.Listener {
            override suspend fun onTransitionComplete(activeStates: Set<IState>, transitionParams: TransitionParams<*>) = println("document: ${transitionParams.event} -> [${activeStates.joinToString { it.name ?: "?" }}]")
        })
    }

    /** One round of the document script, each element is one step */
    private fun round(): List<Pair<String, suspend () -> Unit>> {
        val machine = document.machine
        fun send(event: Event): Pair<String, suspend () -> Unit> = "send $event" to { machine.processEvent(event); Unit }
        fun wait(): Pair<String, suspend () -> Unit> = "wait" to {}
        val editFirst = document.round % 2 == 0
        return buildList {
            add(send(Resume)) // ignored, nothing is paused
            add(send(Open)) // the choice decides where to go
            if (editFirst) {
                add(send(Next))
                add("undo" to { machine.undo(); Unit })
                add(send(Next))
                add(send(Pause("coffee")))
                add(send(Resume)) // back to the remembered (history) state
                add(send(Submit))
                add(send(Reject)) // sent back to editing
                add(send(Submit))
                add(send(Reject)) // rejected only once, now ignored
            }
            add(send(LayoutOk)) // the review is finished, publishing starts
            add(send(Edit(document))) // held until the document is published
            add(wait())
            add(wait()) // published, the held edit is released
            add(send(Next))
            add(send(Close)) // final state, the machine finishes
        }
    }

    suspend fun runScript() {
        var stepsSinceDownload = 0
        while (true) {
            for ((name, action) in round()) {
                awaitStep()
                println("script: $name")
                action()
                if (options.maxDownloads > 0 && ++stepsSinceDownload >= 4) {
                    stepsSinceDownload = 0
                    startDownload()
                }
            }
            val finishedRound = document.round + 1
            if (options.rounds != null && finishedRound >= options.rounds) return
            awaitStep()
            println("script: restart document")
            document.restart(finishedRound)
        }
    }

    private suspend fun awaitStep() {
        if (paused) stepSignal.receive() else delay(options.step)
    }

    fun startDownload() {
        downloads.removeAll { it.isDestroyed }
        if (downloads.size >= options.maxDownloads.coerceAtLeast(1)) return
        scope.launch {
            val download = createDownload(scope, options.step, tracing.tracer("download"))
            val number = ++downloadsStarted
            println("download #$number started")
            downloads += download
            download.onFinished {
                // the viewer shows the machine as destroyed a bit later
                scope.launch {
                    delay(options.step * 2)
                    download.destroy()
                    println("download #$number destroyed")
                }
            }
        }
    }

    suspend fun command(line: String) {
        val words = line.trim().split(Regex("\\s+"))
        val machine = document.machine
        when (words.firstOrNull()) {
            "", null -> Unit
            "help" -> println(CONSOLE_HELP)
            "pause" -> paused = true.also { println("script paused, 'step' runs one step") }
            "resume" -> {
                paused = false
                stepSignal.trySend(Unit)
            }
            "step" -> stepSignal.trySend(Unit)
            "restart" -> document.restart(document.round)
            "download" -> startDownload()
            "cancel" -> downloads.lastOrNull { !it.isDestroyed }?.processEvent(Cancel)
            "send" -> {
                val event = when (words.getOrNull(1)) {
                    "open" -> Open
                    "next" -> Next
                    "pause" -> Pause(words.getOrNull(2) ?: "console")
                    "resume" -> Resume
                    "submit" -> Submit
                    "spelling" -> SpellingOk
                    "layout" -> LayoutOk
                    "reject" -> Reject
                    "edit" -> Edit(document)
                    "close" -> Close
                    "undo" -> UndoEvent
                    "unknown" -> object : Event {
                        override fun toString() = "Unknown"
                    }
                    else -> null
                }
                if (event == null) println("unknown event, see 'help'")
                else println("document: ${machine.processEvent(event)}")
            }
            else -> println("unknown command, see 'help'")
        }
    }
}

fun main(args: Array<String>) {
    val options = parse(args)
    // machines are not thread-safe, so all of them run on one thread
    val dispatcher = Executors.newSingleThreadExecutor { Thread(it, "machines").apply { isDaemon = true } }
        .asCoroutineDispatcher()
    val scope = CoroutineScope(dispatcher + SupervisorJob() + CoroutineExceptionHandler { _, e ->
        System.err.println("demo error: $e")
    })
    val tracing = Tracing(options)
    val demo = Demo(options, scope, tracing)
    runBlocking(dispatcher) {
        demo.start()
        println("Running, type 'help' for commands. ${if (options.live) "Open the KStateMachine tool window in the IDE." else ""}")
        val script = scope.launch { demo.runScript() }
        val console = Thread {
            val reader = System.`in`.bufferedReader()
            while (true) {
                // without a console (stdin closed) the demo runs until the script ends or the process is killed
                val line = reader.readLine() ?: return@Thread
                if (line.trim() == "quit") break
                scope.launch { demo.command(line) }
            }
            script.cancel()
        }
        console.isDaemon = true
        console.start()
        script.join()
        println(if (script.isCancelled) "quit" else "script finished")
        scope.cancel() // stops the machines' timers before their tracers are closed
        withContext(Dispatchers.IO) { tracing.closeAndWait() }
    }
    exitProcess(0)
}

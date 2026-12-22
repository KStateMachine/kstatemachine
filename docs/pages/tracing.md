---
layout: page
title: Tracing
---

# Tracing
{: .no_toc }

## Page contents
{: .no_toc .text-delta }

- TOC
{:toc}

Tracing reports everything a state machine does as **structured events**: the machine started, an event triggered a
transition, a state was entered, an event was ignored and why, a deferred event was held or released, and so on.

It is a debugging feature on the same level as [logging](testing.html#logging), and works well together with it:

|                         | Logging                       | Tracing                                         | Event recording ([persistence](persistence.html)) |
|-------------------------|-------------------------------|-------------------------------------------------|---------------------------------------------------|
| Output                  | Text messages                 | Structured `TraceEvent` objects                 | Processed events with their results               |
| Purpose                 | Read what happened            | Inspect, assert, store or visualize what happened | Restore a machine by replaying events           |
| Contains states entered | In message text               | Yes, with stable ids                            | No                                                |
| Can break the machine   | A throwing logger does        | Never                                           | -                                                 |

{: .note }
Tracing API is **experimental**. Opt in with `@OptIn(ExperimentalKStateMachineApi::class)`, see
[API stability](api_stability.html#experimental-api).

## Enable tracing

A tracer is set per machine with the `tracer` creation argument. There is no global configuration: if you want the
same tracer for many machines, pass it to each of them.

```kotlin
val machine = createStateMachine(
    scope,
    name = "Traffic light",
    creationArguments = buildCreationArguments {
        tracer = TextTracer(::println)
    }
) {
    // ...
}
```

Output:

```
#0 Traffic light: started
#1 Traffic light: entered StateMachineImpl(Traffic light)
#2 Traffic light: StartEventImpl triggers DefaultTransition(start transition) from StateMachineImpl(Traffic light) to [StateMachineImpl(Traffic light)]
#3 Traffic light: entered DefaultState(red)
#4 Traffic light: DefaultTransition(start transition) complete, active [DefaultState(red)]
#5 Traffic light: SwitchEvent triggers DefaultTransition(switch) from DefaultState(red) to [DefaultState(yellow)]
#6 Traffic light: exited DefaultState(red)
#7 Traffic light: entered DefaultState(yellow)
#8 Traffic light: DefaultTransition(switch) complete, active [DefaultState(yellow)]
#9 Traffic light: ignored UnknownEvent: no matching transition
```

## The Tracer contract

`Tracer` is a `fun interface` with one method, `onTrace(event: TraceEvent)`, and an optional
`onTracingDisabled(cause: Throwable)`.

* `onTrace` is called **synchronously on the machine's thread**, in the order things happen. Keep it fast and never
  block in it. Hand slow work (disk, network) to another thread.
* A tracer **can never break the machine**. If building or delivering an event throws, the machine disables tracing for
  itself, logs the failure once through its logger and calls `onTracingDisabled`. Event processing continues exactly
  as without a tracer.
* Do not change the machine (process events, add listeners) from `onTrace`.
* Events reference live objects (states, transitions, your events). If you keep events for later, remember that those
  objects keep changing; capture what you need (for example `toString()` or `traceId`) in `onTrace`.

## Events

Every `TraceEvent` has `machine` (the machine where it happened),
`seq` (increments by one for each event the machine delivers to the tracer; a filtered tracer sees gaps) and `time`
(a monotonic time mark).

Like logging and listeners, tracing is per machine. A composed (nested) machine reports its events only to its own
tracer, never to the tracer of the machine it is composed into. To trace both, set a tracer on each of them (it can be
the same instance). In the structure of the outer machine, a composed machine is a leaf node of kind `MACHINE`, and
`activeStates` list it as one state, without its own states.

| Event                    | When                                                                                       |
|--------------------------|--------------------------------------------------------------------------------------------|
| `Started`                | The machine started. Carries a `MachineStructure` snapshot, so a trace is self-describing. |
| `Stopped`, `Destroyed`   | The machine stopped or was destroyed.                                                      |
| `FatalError`             | An exception escaped event processing, the machine is destroyed after it.                  |
| `TransitionTriggered`    | A transition was selected for an event. Has `transitionParams` and `targetStates`.         |
| `TransitionComplete`     | A transition finished. Has the machine's `activeStates` after it.                          |
| `StateEntered`, `StateExited`, `StateFinished` | A state was entered, exited or finished.                             |
| `ChoiceResolved`         | A choice pseudo-state resolved its target.                                                 |
| `EventIgnored`           | An event did not cause a transition. `reason` tells why: no matching transition, machine finished, or the event's condition is not satisfied. |
| `EventPending`           | An event arrived while another one was processed and was handed to the pending event handler. |
| `EventDeferred`, `EventDeferredReleased`, `EventDeferredCancelled` | A [deferred event](events.html) was held, released or cancelled. |

Stopping a machine does not exit its states (the same as for listeners), so `Stopped` is not preceded by `StateExited`
events.

## Built-in tracers

* `TextTracer(output)` writes one readable line per event, for example to `println` or Android `Log`.
* `InMemoryTracer(capacity)` keeps the last events in memory. Use it in tests, or to dump the last events when
  something goes wrong in production.
* `Tracer.of(a, b, ...)` combines tracers. Each one is isolated: a failing tracer is disabled alone, the others keep
  working.
* `tracer.filter { event -> ... }` forwards only matching events.

## Tracing in tests

Assert on what the machine did, including things listeners do not show (ignored events and their reasons, deferred
events):

```kotlin
val tracer = InMemoryTracer()
val machine = createStateMachine(scope, creationArguments = buildCreationArguments { this.tracer = tracer }) {
    // ...
}
machine.processEvent(SwitchEvent)

val ignored = tracer.events.filterIsInstance<TraceEvent.EventIgnored>()
ignored.single().reason shouldBe IgnoreReason.CONDITION_NOT_SATISFIED
```

## Structure and ids

`machine.captureStructure()` returns a read-only `MachineStructure` (the same object `TraceEvent.Started` carries):
states with their kind, initial flag, child mode, children and transitions with statically known targets.
Conditional transition targets are computed at runtime, so they are `null` in the structure.

`IState.traceId` and `Transition.traceId` are stable ids that match the structure:

* a state id is a path of names from the root machine, `traffic/red`; an unnamed state (or one whose name its
  siblings share) gets its index among siblings instead, `traffic/#2`;
* a transition id is `<state id>@<name>`, or `<state id>@#<index>` for an unnamed transition;
* the library's start and undo transitions have the reserved ids `<root state id>@#start` and `<root state id>@#undo`,
  where the root state id is the id of the machine's own state (`traffic@#start`), not the machine id of the records
  (`traffic#1`).
  They are not listed in the structure.

## Trace files

`kstatemachine-serialization` writes traces in a versioned JSON Lines format (`.ksmtrace`), one record per line.
The format itself lives in the separate `kstatemachine-trace-format` artifact, which has no dependency on the
library, so tools can read traces without it.

```kotlin
val file = File("app.ksmtrace").bufferedWriter()
val machine = createStateMachine(
    scope,
    creationArguments = buildCreationArguments {
        tracer = JsonLinesTraceWriter(appName = "MyApp") { line -> file.appendLine(line); file.flush() }
    }
) {
    // ...
}
```

The first line is a header with the format version. Each machine gets an id (`<name>#<n>`), and its records have
contiguous sequence numbers, so a gap means lost records. Records about states (entered, exited, finished) carry the
id of the transition they happened in, so a reader can show a whole transition as one action. Active state lists contain the states of that machine only
(a composed machine is listed as one state, it has its own records if it is traced). `toString()` of your events and data is captured (truncated to
`maxStringLength`, 1024 characters by default); a `toString()` that throws is written as a placeholder, it does not
stop the trace.

A writer traces one machine: create a writer (and a file) for each machine you want to trace, including composed
machines. A writer that gets events of a second machine fails for that machine only: the library turns tracing off
for it and logs the reason, the first machine keeps being traced. The trace of a composed machine is linked to its
parent's trace by ids: the root id in its `started` record is the id of its node in the parent's structure.

### Format version

The format has its own `major.minor` version, independent of the library version:

* a **minor** version only adds record types or optional fields. Older readers of the same major version skip what
  they do not know;
* a **major** version breaks compatibility. Readers detect it from the header and report the trace as incompatible
  (with a hint which side to update) instead of failing on it.

Readers decode lines with `TraceJsonLines.decode(line)`, which never throws: it returns a record, an unknown record
type, or a malformed line. `checkCompatibility(version)` tells whether a header's version can be read.

## Live inspector

To watch machines of a running app in the IDE instead of writing a file, use the
[Live inspector](inspector.html): it streams the same records to the KStateMachine IDE plugin.

---
layout: page
title: Events
nav_order: 4
---

# Events
{: .no_toc }

## Page contents
{: .no_toc .text-delta }

- TOC
{:toc}

All events that can be processed by the library are subclassed from `Event` class.
User defined events often contain properties that serve like data inputs for your StateMachine.

Conceptually events notify a StateMachine about outside world changes.
Generally it is not recommended to confuse them with commands, see [do not section](#do-not) for details.

## Event processing

When a StateMachine is created, configured and started it is ready to process incoming events.
It is done with `processEvent()` functions family.

* `processEvent()` - suspendable version, synchronous
* `processEventBlocking()` - blocking version. Not suspendable, synchronous. Uses `kotlinx.coroutines.runBlocking`
  internally if you use StateMachine with coroutines support. Or just runs code in-place for StdLib StateMachine
  instance.
* `processEventByLaunch()` - (available in `kstatemachine-coroutines` artifact) Not suspendable, asynchronous, uses
  StateMachine's `CoroutineScope` to process event in a new coroutine by `kotlinx.coroutines.launch` function.
  Cannot be used with StdLib StateMachine instance (throws in this case).
* `processEventByAsync()` - (available in `kstatemachine-coroutines` artifact) Not suspendable, asynchronous, uses
  StateMachine's `CoroutineScope` to process event in a new coroutine by `kotlinx.coroutines.async` function.
  Returns`kotlinx.coroutines.Deferred` with `ProcessingResult`.
  Cannot be used with StdLib StateMachine instance (throws in this case).

All `processEvent` variants return or resolve to `ProcessingResult`:

| Value       | Meaning                                                                                                         |
|-------------|-----------------------------------------------------------------------------------------------------------------|
| `PROCESSED` | A matching transition was found and triggered                                                                   |
| `IGNORED`   | No matching transition found; event was passed to `IgnoredEventHandler`                                         |
| `PENDING`   | Another event is currently being processed; this event was queued or dropped depending on `PendingEventHandler`. Or it is a [deferred event](#deferred-events) that is not ready yet |

### Choosing a processEvent variant

| Variant                  | Suspends | Returns                      | When to use                                                                    |
|--------------------------|----------|------------------------------|--------------------------------------------------------------------------------|
| `processEvent()`         | yes      | `ProcessingResult`           | Default choice from coroutine code                                             |
| `processEventBlocking()` | no       | `ProcessingResult`           | Non-coroutine context; **never call from a listener callback** (deadlock risk) |
| `processEventByLaunch()` | no       | `Unit`                       | Fire-and-forget; you do not need the result                                    |
| `processEventByAsync()`  | no       | `Deferred<ProcessingResult>` | Non-suspending dispatch when you need to check the result later                |

`processEventByLaunch` and `processEventByAsync` are only available in the `kstatemachine-coroutines` artifact
and cannot be used with a `StdLib` machine instance.
See [Coroutines artifact](coroutines_artifact.html) for code examples.

## Ignored events

By default, state machine simply ignores events that does not match any defined transition. You can see those events if
logging is enabled or use custom `IgnoredEventHandler` for example to throw error:

```kotlin
createStateMachine(scope) {
    // ...
    ignoredEventHandler = StateMachine.IgnoredEventHandler {
        error("unexpected ${it.event}")
    }
}
```

The library provides implementation of such throwing handler by `throwingIgnoredEventHandler()` function.

## Pending events

A **pending event** is an event posted while the machine is already processing another event — the most common
case is calling `processEvent()` from inside a listener callback.

### Default behaviour — queue

`queuePendingEventHandler()` is the **default** handler. It stores incoming events in a FIFO queue and replays
them in order immediately after the current event finishes processing. This means you can freely call
`processEvent()` from any listener without worrying about re-entrancy:

```kotlin
createStateMachine(scope) {
    // queuePendingEventHandler() is already the default; shown here for clarity
    pendingEventHandler = queuePendingEventHandler()

    val state2 = state("state2")
    initialState("state1") {
        onEntry {
            // Safe: SecondEvent is queued and delivered after SwitchEvent finishes
            machine.processEvent(SecondEvent)
        }
        transitionOn<SwitchEvent> { targetState = { state2 } }
        transitionOn<SecondEvent> { targetState = { /* ... */ state2 } }
    }
}
machine.processEvent(SwitchEvent)
// Both SwitchEvent and SecondEvent are fully processed by the time this returns
```

`processEvent()` returns `ProcessingResult.PENDING` for any event that is queued rather than processed
immediately. The queued events are processed synchronously in the same call before `processEvent()` returns
to the original caller.

This is the recommended way to send **follow-up events**: emit the follow-up event from an
`onEntry`, `onExit`, or transition listener callback and it will be delivered in the correct order.

### Throwing handler

Use `throwingPendingEventHandler()` during development to catch unexpected re-entrant calls:

```kotlin
createStateMachine(scope) {
    pendingEventHandler = throwingPendingEventHandler()
}
```

### Custom handler

You can provide any `PendingEventHandler` implementation to integrate with an external queue, logging
system, or dispatcher:

```kotlin
createStateMachine(scope) {
    pendingEventHandler = PendingEventHandler { eventAndArgument ->
        myExternalQueue.post(eventAndArgument.event)
    }
}
```

{: .note }
A `PendingEventHandler` that silently discards events leads to undefined machine state and missing
notifications. Prefer `queuePendingEventHandler()` unless you have a specific reason to drop events.

## Conditional events

A check made before calling `processEvent()` may become outdated, as the event might be queued and the state might
change before the event is processed. `ConditionalEvent` carries its condition with it, and the machine checks it at
the moment of processing:

```kotlin
class Click(condition: ConditionalEvent) : ConditionalEvent by condition

machine.processEvent(Click { machine -> state1 in machine.activeStates() })
```

The lambda receives the machine that is processing the event, so it is easy to inspect its active states. It should
only inspect the machine, not change it.

You can also override `isSatisfied()` method in your event class:

```kotlin
class Click(private val requestId: Int) : ConditionalEvent {
    override suspend fun isSatisfied(machine: StateMachine) = requestId == latestRequestId
}
```

The condition is called once, after a matching transition is found (and its `guard` is passed). If it returns `false`
the whole event is ignored: other transitions (of parent states for example) are not looked up, and `processEvent()`
returns `ProcessingResult.IGNORED`. The event is dropped, it is not stored to be processed later.

Use a transition `guard` for rules of the machine itself, and `ConditionalEvent` to check that the event is still valid
from the sender's point of view. Like a guard, the condition should not have side effects, and an exception thrown from
it destroys the machine.

{: .note }
A bare `ConditionalEvent { ... }` does not have its own event type. It matches `transition<ConditionalEvent>` but never
`transition<Click>`.

{: .note }
When events are restored with `restoreByRecordedEvents()` the condition is evaluated again, same as guards.
Events with lambda conditions are not serializable, so override `isSatisfied()` method in events that you persist.

## Deferred events

Sometimes an event comes when the machine is not able to process it yet, for example a user clicks a button while
another operation is running. `DeferredEvent` waits until its condition is met:

```kotlin
class Click(condition: DeferredEvent) : DeferredEvent by condition

machine.processEvent(Click { machine -> idleState in machine.activeStates() })
```

As with `ConditionalEvent`, you can override the method (`isReady()`) in your event class instead of using a lambda.

* If `isReady()` returns `false`, the machine holds the event and `processEvent()` returns `ProcessingResult.PENDING`.
* The condition is checked again after each event processed by the machine, and when another deferred event arrives
  (when the pending queue is empty).
* A ready event is processed as an ordinary one. If no transition matches at that moment, it is ignored and is not held
  again.
* Events are released one at a time, the oldest ready first, and the rest are checked again after it. Events that are
  not ready do not block others. An arriving event takes its place after the held ones. If it is released during the same
  `processEvent()` call, its own result is returned, otherwise `PENDING`.
* Held events are dropped when the machine is stopped, destroyed or finished.
  Stopping or destroying an outer machine does not stop a nested one, so the nested machine keeps its held events.
* A held event can be cancelled with `machine.cancelDeferredEvent(event)`, see below.

|                                  | Checked                 | If `false`                                        |
|----------------------------------|-------------------------|---------------------------------------------------|
| `DeferredEvent.isReady()`        | before transition lookup | the event is held and checked again later          |
| `ConditionalEvent.isSatisfied()` | after transition lookup  | the event is ignored                               |

An event may implement both interfaces: wait until the machine is ready, but drop the event if it is outdated by then.

### Cancelling and checking deferred event

If the event is not needed anymore, remove it from the machine:

```kotlin
val click = Click { machine -> idleState in machine.activeStates() }
machine.processEvent(click) // PENDING

machine.cancelDeferredEvent(click) // true, the event will not be processed
```

`cancelDeferredEvent()` returns `false` if the event is not held: it is already processed or ignored, or it is still
pending in the queue. An event sent from a listener is in the queue until the current processing ends, so it can be
cancelled only after that.

To check whether the event is still held without cancelling it, use `machine.isDeferredEventHeld(click)`. It returns
`false` in the same cases. For example, this way you can drop a new event if an older one is still waiting:

```kotlin
if (lastClick?.let { machine.isDeferredEventHeld(it) } != true) {
    lastClick = Click { machine -> idleState in machine.activeStates() }.also { machine.processEvent(it) }
}
```

See [deferred event sample](https://github.com/KStateMachine/kstatemachine/blob/master/samples/src/commonMain/kotlin/ru/nsk/samples/DeferredEventSample.kt)

{: .note }
The machine does not observe external values. If `isReady()` depends on them, on data set manually, or on states of a
nested machine, the change is noticed only after the next event processed by this machine. An event that never becomes
ready is held until the machine stops.

{: .note }
Use deferred events with `queuePendingEventHandler()` (the default one). The machine holds deferred events by itself, so
they are held and released with other handlers too, but some guarantees depend on the queue. With another handler:
a deferred event sent from a listener goes to the handler instead of being held, and held events are checked
before follow-up events (automatic transitions for example) are processed, so they may be released in a state that is
about to be left.

{: .note }
Do not send events from `isReady()`, this may lead to an infinite loop. The machine is busy during the check, so the sent
event is queued. After it is processed (even if it is ignored), the machine checks held events again: `isReady()` is
called, sends one more event, and so on. While `isReady()` sends an event on each call and returns `false`, the loop never
ends and the original `processEvent()` call does not return.

{: .note }
The condition is checked only between events, when all follow-up events (automatic transitions for example) are
processed, so it does not see states that are entered and left on the way. Because of this, a deferred event sent from a listener
is processed after other queued events, even if it is ready.

{: .note }
Event recording keeps held events: they are placed at the end of `RecordedEvents` and are held again after restoration.
`isReady()` is not called during restoration. Waiting events are released only after the next event, even if they are already
ready, and recorded processed events are processed without waiting. `ConditionalEvent` is still evaluated, same as guards.
`SavedStateConfig` does not contain them. Events with lambda conditions are not serializable, so override `isReady()`
method in events that you persist.

## Event argument

Usually if event may hold some data we define `Event` subclass, it is type safe. Sometimes if data is optional it may be
simpler to use event argument. You can specify arbitrary argument with an event in `processEvent()` function. Then you
can get this argument in a state and transition listeners.

```kotlin
val machine = createStateMachine(scope) {
    state("offState").onEntry {
        println("Event ${it.event} argument: ${it.argument}")
    }
    // ...
}
// Pass argument with event
machine.processEvent(TurnOn, 42)
```

{: .note }
Type of arguments is `Any?`, so it is not type safe to use them.

## Do not

State machine is a powerful tool to control states, so let it do its job. Do not try to rule it from outside
(selecting a target state) by sending different event types depending on business logic state. Let the state machine
to make decisions itself.

Wrong - managing target state from outside:

```kotlin
if (somethingHappend)
    machine.processEvent(GoToState1Event)
else
    machine.processEvent(GoToState2Event)
```

Correct - let the state machine to make decisions on an event:

```kotlin
machine.processEvent(SomethingHappenedEvent)
```

In certain scenarios (like a `state pattern` maybe) it is fine to use events like some kind of _setState() /
goToState()_
functions but in general it is wrong, as events are not commands.
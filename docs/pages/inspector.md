---
layout: page
title: Live inspector
---

# Live inspector
{: .no_toc }

## Page contents
{: .no_toc .text-delta }

- TOC
{:toc}

The `kstatemachine-inspector` artifact streams the [trace](tracing.html) of your state machines from a running app
to a viewer: the [KStateMachine Visual](plugin.html) IDE plugin shows the machine graph with the active states, the
transitions as they fire, and the event log.

{: .note }
The inspector is experimental (`@ExperimentalKStateMachineApi`) and supports JVM and Android apps. The live view of
the IDE plugin is in development.

## Setup

The inspector is a debugging tool, add it to debug builds only:

```kotlin
dependencies {
    debugImplementation("io.github.nsk90:kstatemachine-inspector:<Tag>")
}
```

Create one inspector for the app and pass a tracer from it to each machine you want to see:

```kotlin
val inspector = KStateMachineInspector { appName = "MyApp" }

val machine = createStateMachine(
    scope,
    creationArguments = buildCreationArguments { tracer = inspector.tracer() },
) {
    // ...
}

// when the app stops
inspector.close()
```

`close()` does not block. If the process exits right after it (for example at the end of `main` of a JVM app), call
`closeAndWait()` instead, so the viewer is told that the machines are gone; the inspector's threads do not keep the
process alive.

There is no global setup: you own the inspector instance and decide which machines use it. A tracer traces one
machine: call `tracer()` for each machine. Composed (nested) machines are traced separately, give them their own
tracer too if you want to see them. A tracer used by a second machine fails for that machine only: the library turns
tracing off for it and logs the reason.

If your debug and release builds share code, keep the inspector behind your own small interface in the debug source
set, so release builds do not reference it.

## Settings

| Setting             | Default                  | Meaning                                                                              |
|---------------------|--------------------------|--------------------------------------------------------------------------------------|
| `appName`           | `null`                   | Shown by the viewer to tell apps apart                                               |
| `host`              | `127.0.0.1`              | Where the viewer listens                                                             |
| `port`              | `7381`                   | Where the viewer listens                                                             |
| `bufferSize`        | `10000`                  | How many records may wait for sending, see [Guarantees](#guarantees)                  |
| `maxStringLength`   | `1024`                   | Longer `toString()` results of events, arguments and data are truncated              |
| `handshakeTimeout`  | 5 seconds                | How long to wait for the viewer to answer, retried up to 3 times in a row            |
| `reconnectDelay`, `maxReconnectDelay` | 1 and 30 seconds | Delay before connecting again, doubled on every failure                     |
| `logger`            | `println`                | Receives the inspector's messages: connection state and version problems             |

`inspector.status` tells the current state: `CONNECTING`, `CONNECTED`, `REFUSED` (the viewer cannot read this app's
trace, see [Troubleshooting](#troubleshooting)) or `CLOSED`.

## Android

The app and the viewer run on different devices, so tell the inspector where the viewer is:

* **Emulator**: `host = "10.0.2.2"` (the computer running the emulator).
* **Device over USB**: keep the default host and forward the port with `adb reverse tcp:7381 tcp:7381`.

Also make sure that the debug build can open the connection:

* the app needs the `android.permission.INTERNET` permission (a library cannot add it for you);
* the connection is not encrypted (`ws://`). Android 9+ blocks such connections by default, so allow them in the debug
  build for the viewer host, with a debug-only
  [network security config](https://developer.android.com/privacy-and-security/security-config):

  ```xml
  <!-- src/debug/res/xml/network_security_config.xml -->
  <network-security-config>
      <domain-config cleartextTrafficPermitted="true">
          <domain includeSubdomains="false">10.0.2.2</domain>
          <domain includeSubdomains="false">127.0.0.1</domain>
      </domain-config>
  </network-security-config>
  ```

## Guarantees

* **It never affects the machines.** On the machine's thread a tracer only converts the event to a record and queues
  it. Connecting and sending run on the inspector's own threads. Any failure is logged and handled there; like any
  tracer, it can never break the machine (see [the Tracer contract](tracing.html#the-tracer-contract)).
* **The viewer can come and go.** The app does not need the viewer: without it the inspector keeps trying to connect
  in the background, logging the problem once. When the viewer connects (or reconnects), it gets the current state of
  every machine, and then live records.
* **Machines are never slowed down.** If the viewer cannot keep up and more than `bufferSize` records wait, the
  waiting records are dropped and the viewer resynchronizes from the current state. The viewer sees exactly where
  records are missing. Records that end a machine's trace (destroyed, detached) are never dropped.
* **No leaks.** The inspector does not keep machines in memory. Destroyed machines and machines the app no longer
  references are forgotten, and the viewer is told so.
* `close()` does not block: the viewer is told in the background that the machines are detached.

## Troubleshooting

The app and the viewer check that they understand each other when they connect. If they do not, the inspector logs
one clear message, stops sending (`inspector.status` is `REFUSED`), and the app keeps working normally:

| Message                                     | What to do                                                                 |
|---------------------------------------------|----------------------------------------------------------------------------|
| `... did not answer the handshake 3 times ...` | Something other than the plugin listens on `host`/`port`, or an old plugin version without live tracing. Check the port, update the plugin. A single timeout (`... will retry`) is usually a busy IDE and is retried. |
| `... rejected this app ... It reads trace format 2.x, the app writes 1.0 ...` | The plugin is newer than the library in the app. Update the library, or follow the hint in the message. |
| `... cannot read this trace: Trace format ... is not supported ... Update ...` | The plugin and the library use different major format versions. The message names the side to update. |
| `... is not reachable ..., will retry`      | The viewer is not running, the plugin is an old version without the live view, or `host`/`port` are wrong (see [Android](#android)). The inspector keeps trying. |

The trace format version, not the library version, decides compatibility (see
[Format version](tracing.html#format-version)): any plugin and library that use the same major format version work
together.

## Writing your own viewer

The protocol is part of `kstatemachine-trace-format`, which does not depend on the library: see `LiveProtocol` for the
endpoint, framing and handshake rules. A viewer accepts WebSocket connections on `/kstatemachine/trace`, answers the
client's `hello` record with a `welcome` (or a `reject`), and then reads frames of JSON Lines records, the same records
as in [trace files](tracing.html#trace-files).

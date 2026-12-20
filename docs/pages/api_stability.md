---
layout: page
title: API stability
---

# API stability
{: .no_toc }

## Page contents
{: .no_toc .text-delta }

- TOC
{:toc}

KStateMachine is moving towards a stable **1.x** line. This page describes what you can rely on when you upgrade.

## Versioning

KStateMachine follows [Semantic Versioning](https://semver.org/) starting with `1.0.0`:

| Release           | What may change                                                                  |
|-------------------|----------------------------------------------------------------------------------|
| Patch (`1.0.x`)   | Bug fixes only. No API changes.                                                                                                                                     |
| Minor (`1.x.0`)   | New API, new deprecations. **Binary compatible.** Source compatible, except deprecations escalated to `ERROR` after at least one minor release at `WARNING`. |
| Major (`x.0.0`)   | Removal of API that went through the deprecation cycle, other breaking changes.                                                                                    |

Before `1.0.0` (the `0.x` line) minor releases may still contain breaking changes. They are listed in the
[release notes](https://github.com/KStateMachine/kstatemachine/releases) and in the [migration guide](migration.html).

## What is covered

The **stable public API** of the published artifacts: `kstatemachine`, `kstatemachine-coroutines`,
`kstatemachine-serialization`, `kstatemachine-trace-format` and `kstatemachine-inspector`. Binary (JVM) compatibility is kept across all `1.x` releases. Source compatibility
is kept too, with one planned exception: a deprecation that has been at `WARNING` for at least one minor release
may be raised to `ERROR` (see [Deprecation cycle](#deprecation-cycle)). This is the same model the Kotlin standard
library uses.

Binary compatibility is checked on every build by the
[binary-compatibility-validator](https://github.com/Kotlin/binary-compatibility-validator) against the committed
`api/*.api` files, so an accidental breaking change cannot be released unnoticed.

Not covered:

* API marked with `@ExperimentalKStateMachineApi` (see below).
* Members marked with `@VisibleForTesting`. They are public only for tests.
* `internal` declarations, even if they are technically reachable.
* The exact text of log messages and exception messages.
* The `samples` module.

## Deprecation cycle

Stable API is never removed without warning. Every removal goes through these steps:

1. **Minor N**: the API is marked `@Deprecated(level = DeprecationLevel.WARNING)` with a `ReplaceWith` hint
   whenever an automatic replacement is possible. Your code still compiles, the IDE offers a quick-fix.
2. **Minor N + 1 or later**: the deprecation level may be raised to `DeprecationLevel.ERROR`. Already compiled
   binaries keep working, but code using the API no longer compiles until it migrates. This is the only
   source-incompatible change a minor release can make.
3. **Next major**: the API may be removed (or kept as `HIDDEN` where binary compatibility still matters).

Each deprecation is listed in the release notes and, when migration needs explanation, in the
[migration guide](migration.html).

## Experimental API

New features are first released as **experimental** and marked with `@ExperimentalKStateMachineApi`.
Using them requires an explicit opt-in:

```kotlin
@OptIn(ExperimentalKStateMachineApi::class)
fun setUp() { /* ... */ }
```

or for a whole module:

```kotlin
kotlin {
    compilerOptions {
        optIn.add("ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi")
    }
}
```

`kstatemachine-trace-format` does not depend on the library, so it has its own opt-in annotation with the same
meaning: `@ExperimentalTraceFormatApi` (`ru.nsk.kstatemachine.trace.format.ExperimentalTraceFormatApi`).

Experimental API is tested and usable in production, but its shape may still change in a **minor** release
without a deprecation cycle. Once it is considered settled, it graduates to stable in a minor release: the
annotation is removed and from then on the regular deprecation cycle applies.

## Persisted data

Data saved by the persistence features (`RecordedEvents` and `SavedStateConfig`, serialized with
`kstatemachine-serialization`) is **only guaranteed to restore with the same library version** that saved it.

Both carry a `structureHashCode` that guards against restoring on a structurally different machine. The hash
also covers library details that are not part of your machine definition: the creation arguments, the names
of implementation classes, and the `toString()` of data classes and default data. A library upgrade (even a minor
one that only adds a creation argument) can therefore change the hash of an unchanged machine, and restoring
data saved before the upgrade fails the structure check.

The same applies when class names change in your own build, for example with code shrinking or obfuscation
(R8/ProGuard) between app versions, or when data is saved on one platform and restored on another.

If you need saved data to survive an upgrade:

* Restore and re-save it with the old version, or keep the old version until the data is no longer needed.
* Or, if you are sure the machine itself did not change, pass `disableStructureHashCodeCheck = true` when restoring.

## Versioned formats

Trace files and live trace streams use a format with its own `major.minor` version, independent of the library
version. A minor format version only adds data and stays readable by older readers of the same major version; a
major format version change is detected and reported as incompatible instead of failing at runtime.
See [Tracing: format version](tracing.html#format-version).

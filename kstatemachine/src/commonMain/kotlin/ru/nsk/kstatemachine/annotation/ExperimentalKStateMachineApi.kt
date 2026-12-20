/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.annotation

/**
 * Marks KStateMachine API that is still experimental.
 *
 * Experimental API is fully functional and tested, but its shape is not covered by the
 * [API stability policy](https://kstatemachine.github.io/kstatemachine/pages/api_stability.html):
 * it may change or be removed in a minor release without a deprecation cycle.
 * Once it graduates, the annotation is removed and the API becomes stable.
 *
 * Opt in with `@OptIn(ExperimentalKStateMachineApi::class)` at the use site, or module-wide with the
 * compiler option `-opt-in=ru.nsk.kstatemachine.annotation.ExperimentalKStateMachineApi`.
 */
@RequiresOptIn(
    message = "This KStateMachine API is experimental and may change in minor releases.",
    level = RequiresOptIn.Level.WARNING,
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
@MustBeDocumented
annotation class ExperimentalKStateMachineApi

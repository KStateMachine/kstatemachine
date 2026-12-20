/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace.format

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/**
 * Marks API of the trace format module that is still experimental: it may change in minor releases.
 * The format itself is versioned separately with [FormatVersion].
 */
@RequiresOptIn(
    message = "KStateMachine trace format API is experimental and may change in minor releases.",
    level = RequiresOptIn.Level.WARNING,
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
@MustBeDocumented
annotation class ExperimentalTraceFormatApi

/**
 * Version of the trace format, written as `"major.minor"`.
 *
 * * A **minor** version only adds data: new record types or new optional fields. Readers of an older minor version
 *   with the same major skip what they do not know.
 * * A **major** version breaks compatibility. Readers must refuse data of another major version and report it
 *   instead of failing on it.
 */
@ExperimentalTraceFormatApi
@Serializable(with = FormatVersionSerializer::class)
data class FormatVersion(val major: Int, val minor: Int) : Comparable<FormatVersion> {
    init {
        require(major >= 0 && minor >= 0) { "Version numbers must not be negative: $major.$minor" }
    }

    /** True if a reader supporting this version can read data written with [dataVersion] */
    fun canRead(dataVersion: FormatVersion) = major == dataVersion.major

    override fun compareTo(other: FormatVersion) = compareValuesBy(this, other, { it.major }, { it.minor })

    override fun toString() = "$major.$minor"

    companion object {
        /** @return parsed version, or null if [text] is not `"major.minor"` */
        fun parseOrNull(text: String): FormatVersion? {
            val parts = text.split('.')
            if (parts.size != 2) return null
            val major = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val minor = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            return FormatVersion(major, minor)
        }
    }
}

/** The trace format version written by this library version */
@ExperimentalTraceFormatApi
val TRACE_FORMAT_VERSION = FormatVersion(1, 0)

@OptIn(ExperimentalTraceFormatApi::class)
internal object FormatVersionSerializer : KSerializer<FormatVersion> {
    override val descriptor = PrimitiveSerialDescriptor("ru.nsk.kstatemachine.trace.format.FormatVersion", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: FormatVersion) = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): FormatVersion {
        val text = decoder.decodeString()
        return FormatVersion.parseOrNull(text) ?: throw IllegalArgumentException("Invalid format version: $text")
    }
}

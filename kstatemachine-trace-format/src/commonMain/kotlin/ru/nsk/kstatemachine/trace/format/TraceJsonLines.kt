/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.trace.format

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

/** Result of decoding one trace line. Decoding never throws. */
@ExperimentalTraceFormatApi
sealed interface DecodedLine {
    val line: String

    data class Record(val record: TraceRecord, override val line: String) : DecodedLine

    /**
     * A well-formed record of a type this reader does not know, usually written by a newer minor format version.
     * Readers should skip it.
     */
    data class Unknown(val type: String, override val line: String) : DecodedLine

    /** A line that is not a valid record */
    data class Malformed(val error: String, override val line: String) : DecodedLine
}

/**
 * JSON Lines codec for [TraceRecord]s: one JSON object per line, the record type in field `t`.
 * Decoding is tolerant: unknown fields are ignored, unknown record types and broken lines are reported, not thrown.
 */
@ExperimentalTraceFormatApi
object TraceJsonLines {
    /** File extension of trace files, without the dot */
    const val FILE_EXTENSION = "ksmtrace"

    @OptIn(ExperimentalSerializationApi::class)
    private val json = Json {
        classDiscriminator = TYPE_FIELD
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = false
    }

    private const val TYPE_FIELD = "t"

    @OptIn(ExperimentalSerializationApi::class)
    private val knownTypes: Set<String> =
        TraceRecord.serializer().descriptor.getElementDescriptor(1).let { subclasses ->
            (0 until subclasses.elementsCount).map { subclasses.getElementName(it) }.toSet()
        }

    /** Encodes [record] to a single line, without a line terminator */
    fun encode(record: TraceRecord): String = json.encodeToString(TraceRecord.serializer(), record)

    fun decode(line: String): DecodedLine {
        val element = try {
            json.parseToJsonElement(line)
        } catch (e: Exception) {
            return DecodedLine.Malformed("not JSON: ${e.message}", line)
        }
        if (element !is JsonObject) return DecodedLine.Malformed("not a JSON object", line)
        val typeElement = element[TYPE_FIELD] as? JsonPrimitive
        if (typeElement == null || !typeElement.isString)
            return DecodedLine.Malformed("missing record type field '$TYPE_FIELD'", line)
        val type = typeElement.jsonPrimitive.content
        if (type !in knownTypes) return DecodedLine.Unknown(type, line)
        return try {
            DecodedLine.Record(json.decodeFromJsonElement(TraceRecord.serializer(), element), line)
        } catch (e: Exception) {
            DecodedLine.Malformed("invalid '$type' record: ${e.message}", line)
        }
    }
}

/** Result of checking a trace's [HeaderRecord] or a client's [HelloRecord] */
@ExperimentalTraceFormatApi
sealed interface Compatibility {
    data object Compatible : Compatibility

    /** The data uses a format major version the reader does not support */
    data class Incompatible(val dataVersion: FormatVersion, val readerVersion: FormatVersion) : Compatibility {
        /** Human readable explanation with a hint which side to update */
        val message: String
            get() {
                val update = if (dataVersion > readerVersion) "the reader (for example the IDE plugin)" else
                    "the KStateMachine library of the app"
                return "Trace format $dataVersion is not supported, supported: ${readerVersion.major}.x. Update $update."
            }
    }
}

@ExperimentalTraceFormatApi
fun checkCompatibility(
    dataVersion: FormatVersion,
    readerVersion: FormatVersion = TRACE_FORMAT_VERSION,
): Compatibility = if (readerVersion.canRead(dataVersion))
    Compatibility.Compatible
else
    Compatibility.Incompatible(dataVersion, readerVersion)

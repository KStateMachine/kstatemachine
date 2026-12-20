/*
 * Author: Mikhail Fedotov
 * Github: https://github.com/KStateMachine
 * Copyright (c) 2026.
 * All rights reserved.
 */

package ru.nsk.kstatemachine.serialization.trace

import io.kotest.core.spec.style.FreeSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import ru.nsk.kstatemachine.trace.format.*

/**
 * Lines written by format version 1.0. Keep them unchanged: every later 1.x reader must still read them.
 * When the format gets a new version, add its golden lines next to these instead of replacing them.
 */
private val GOLDEN_V1_0 = listOf(
    """{"t":"header","v":"1.0","appName":"app"}""",
    """{"t":"started","m":"m#1","seq":0,"ts":10,"name":"m","structureHashCode":42,"root":{"id":"m","name":"m","kind":"MACHINE","children":[{"id":"m/a","name":"a","kind":"STATE","initial":true,"transitions":[{"id":"m/a@go","name":"go","event":"SwitchEvent","type":"LOCAL","targets":["m/b"]}]},{"id":"m/b","name":"b","kind":"FINAL"}]}}""",
    """{"t":"complete","m":"m#1","seq":0,"ts":15,"transition":"m@#start","active":["m/a"]}""", // reserved id, no node
    """{"t":"triggered","m":"m#1","seq":1,"ts":20,"transition":"m/a@go","event":{"type":"SwitchEvent","text":"SwitchEvent"},"targets":["m/b"]}""",
    """{"t":"exited","m":"m#1","seq":2,"ts":21,"state":"m/a","transition":"m/a@go"}""",
    """{"t":"entered","m":"m#1","seq":3,"ts":22,"state":"m/b","transition":"m/a@go","data":"1"}""",
    """{"t":"complete","m":"m#1","seq":4,"ts":23,"transition":"m/a@go","active":["m/b"]}""",
    """{"t":"ignored","m":"m#1","seq":5,"ts":30,"event":{"type":"Other"},"reason":"NO_MATCHING_TRANSITION"}""",
    """{"t":"gap","m":"m#1","fromSeq":6,"toSeq":9,"reason":"BUFFER_OVERFLOW"}""",
    """{"t":"snapshot","m":"m#1","seq":9,"ts":40,"active":["m/b"]}""",
    """{"t":"detached","m":"m#1","reason":"CLOSED"}""",
    """{"t":"hello","v":"1.0","appName":"app","clientVersion":"x"}""",
    """{"t":"welcome","v":"1.0","serverName":"plugin"}""",
    """{"t":"reject","reason":"version","supported":"1.x","hint":"update"}""",
    """{"t":"gap","m":"m#1","fromSeq":1,"toSeq":9,"reason":"NOT_CONNECTED"}""",
    """{"t":"detached","m":"m#1","reason":"MACHINE_RELEASED"}""",
    """{"t":"snapshot","m":"m#1","seq":12,"ts":50,"active":[],"stopped":true}""",
)

/** Frame of a live stream, see [LiveProtocol]: records separated by `\n` */
private const val GOLDEN_FRAME_V1_0 =
    """{"t":"stopped","m":"m#1","seq":1,"ts":2}""" + "\n" + """{"t":"destroyed","m":"m#1","seq":2,"ts":3}"""

class TraceFormatTest : FreeSpec({
    "golden 1.0 lines decode to the expected records" {
        val records = GOLDEN_V1_0.map { TraceJsonLines.decode(it).shouldBeInstanceOf<DecodedLine.Record>().record }

        records[0] shouldBe HeaderRecord(FormatVersion(1, 0), appName = "app")
        records[2].shouldBeInstanceOf<TransitionCompleteRecord>().transition shouldBe "m@#start"
        val started = records[1].shouldBeInstanceOf<StartedRecord>()
        started.root.children[0].initial shouldBe true
        started.root.children[0].transitions.single().targets shouldContainExactly listOf("m/b")
        records[5].shouldBeInstanceOf<StateEnteredRecord>().data shouldBe "1"
        records[5].shouldBeInstanceOf<StateEnteredRecord>().transition shouldBe "m/a@go"
        records[4].shouldBeInstanceOf<StateExitedRecord>().transition shouldBe "m/a@go"
        records[8] shouldBe GapRecord("m#1", 6, 9, GapReason.BUFFER_OVERFLOW)
        records[10] shouldBe DetachedRecord("m#1", DetachReason.CLOSED)
        records.last().shouldBeInstanceOf<SnapshotRecord>().stopped shouldBe true
        records[9].shouldBeInstanceOf<SnapshotRecord>().stopped shouldBe false // absent field
    }

    "records round-trip to the same golden lines" {
        GOLDEN_V1_0.forEach { line ->
            val record = TraceJsonLines.decode(line).shouldBeInstanceOf<DecodedLine.Record>().record
            TraceJsonLines.encode(record) shouldBe line
        }
    }

    "live protocol frames" - {
        "golden frame decodes to its records" {
            LiveProtocol.decodeFrame(GOLDEN_FRAME_V1_0).map {
                it.shouldBeInstanceOf<DecodedLine.Record>().record
            } shouldContainExactly listOf(StoppedRecord("m#1", 1, 2), DestroyedRecord("m#1", 2, 3))
        }

        "frame round-trips" {
            LiveProtocol.encodeFrame(listOf(StoppedRecord("m#1", 1, 2), DestroyedRecord("m#1", 2, 3))) shouldBe
                    GOLDEN_FRAME_V1_0
        }

        "empty lines and CRLF are tolerated, broken lines are reported" {
            val decoded = LiveProtocol.decodeFrame("\n{\"t\":\"stopped\",\"m\":\"m#1\",\"seq\":1,\"ts\":2}\r\n\nbroken\n")
            decoded.size shouldBe 2
            decoded[0].shouldBeInstanceOf<DecodedLine.Record>()
            decoded[1].shouldBeInstanceOf<DecodedLine.Malformed>()
        }
    }

    "decoding is tolerant" - {
        "unknown fields from a newer minor version are ignored" {
            val decoded = TraceJsonLines.decode("""{"t":"stopped","m":"m#1","seq":1,"ts":2,"newField":[1,2]}""")
            decoded.shouldBeInstanceOf<DecodedLine.Record>().record shouldBe StoppedRecord("m#1", 1, 2)
        }

        "unknown record type is reported, not thrown" {
            val decoded = TraceJsonLines.decode("""{"t":"futureRecord","x":1}""")
            decoded.shouldBeInstanceOf<DecodedLine.Unknown>().type shouldBe "futureRecord"
        }

        "broken lines are reported as malformed" {
            listOf(
                "not json",
                "[1,2]",
                """{"m":"no type"}""",
                """{"t":5}""",
                """{"t":"stopped","m":"m#1"}""", // missing required fields
                """{"t":"header","v":"one"}""", // invalid version
                "",
            ).forEach { TraceJsonLines.decode(it).shouldBeInstanceOf<DecodedLine.Malformed>() }
        }
    }

    "format version compatibility" - {
        "same major is compatible in both directions of minor" {
            checkCompatibility(FormatVersion(1, 0), readerVersion = FormatVersion(1, 3)) shouldBe Compatibility.Compatible
            checkCompatibility(FormatVersion(1, 5), readerVersion = FormatVersion(1, 0)) shouldBe Compatibility.Compatible
        }

        "newer major data asks to update the reader" {
            val result = checkCompatibility(FormatVersion(2, 0), readerVersion = FormatVersion(1, 0))
            result.shouldBeInstanceOf<Compatibility.Incompatible>().message shouldContain "Update the reader"
        }

        "older major data asks to update the app library" {
            val result = checkCompatibility(FormatVersion(1, 2), readerVersion = FormatVersion(2, 0))
            result.shouldBeInstanceOf<Compatibility.Incompatible>().message shouldContain "library of the app"
        }

        "parsing" {
            FormatVersion.parseOrNull("1.0") shouldBe FormatVersion(1, 0)
            FormatVersion.parseOrNull("12.34") shouldBe FormatVersion(12, 34)
            listOf("1", "1.0.0", "a.b", "-1.0", "").forEach { FormatVersion.parseOrNull(it) shouldBe null }
        }

        "current version is 1.0" {
            TRACE_FORMAT_VERSION shouldBe FormatVersion(1, 0)
        }
    }
})

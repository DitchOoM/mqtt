package com.ditchoom.mqtt.conformance

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Script
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.WorkMeter

/**
 * Topic names and filters (4.7 of both specifications, and the UTF-8 rules of 1.5.3 and 1.5.4): the bytes of a name or a
 * filter arrive in any cut, and are read once whole. A row is `name`, `filter` or `match` (a filter and a name, split by
 * 0xFF, a byte no UTF-8 text holds). The bytes are read through the buffer path the decoders use; when they are well-formed
 * text the String path must agree with it.
 */
internal abstract class TopicTable(
    version: String,
    private val statements: Statements,
) : ConformanceTable<Events>(if (version == MQTT_311) "mqtt311-topics" else "mqtt5-topics") {
    /** The spec's statement ids for each rule; they differ between the versions. */
    class Statements(
        val spec: String,
        val wildcardInName: String,
        val misplacedHash: String,
        val misplacedPlus: String,
        val dollar: String,
        val notEmpty: String,
        val noNull: String,
        val noNullTopic: String,
        val tooLong: String,
        val illFormed: String,
        val bom: String,
        val caseSensitive: String,
        val levels: String,
    )

    override val workBudget get() = WorkBudget(base = 64, perByte = 40)

    private val sep = "ff"

    private fun hex(text: String) = text.encodeToByteArray().joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    private fun kind(
        tag: String,
        bytes: String,
    ): Script = packet(tag + bytes)

    // A row's first byte tags what it is: fe name, fd filter, fc match (never UTF-8 lead bytes).
    private fun nm(
        statement: String,
        variant: String,
        text: String,
        expect: String,
    ) = row(OasisClause(statements.spec, statement, "name: $variant"), kind("fe", hex(text)), "Name($expect)")

    private fun nmRaw(
        statement: String,
        variant: String,
        hexBytes: String,
        expect: String,
    ) = row(OasisClause(statements.spec, statement, "name: $variant"), kind("fe", hexBytes), "Name($expect)")

    private fun ft(
        statement: String,
        variant: String,
        text: String,
        expect: String,
    ) = row(OasisClause(statements.spec, statement, "filter: $variant"), kind("fd", hex(text)), "Filter($expect)")

    private fun mt(
        statement: String,
        variant: String,
        filter: String,
        name: String,
        expect: Boolean,
    ) = row(
        OasisClause(statements.spec, statement, "match: $variant: '$filter' on '$name'"),
        kind("fc", hex(filter) + sep + hex(name)),
        "Match($expect)",
    )

    private val s get() = statements

    override val cases: List<Case<Events>> =
        listOf(
            nm(s.notEmpty, "empty", "", "Empty"),
            nm(s.noNull, "null character", "a\u0000b", "NullCharacter"),
            nmRaw(s.illFormed, "lone continuation byte", "61 80".replace(" ", ""), "IllFormedUtf8"),
            nmRaw(s.illFormed, "overlong slash (c0 af)", "c0af", "IllFormedUtf8"),
            nmRaw(s.illFormed, "surrogate d800 (ed a0 80)", "eda080", "IllFormedUtf8"),
            nmRaw(s.illFormed, "above U+10FFFF (f4 90 80 80)", "f4908080", "IllFormedUtf8"),
            nmRaw(s.illFormed, "truncated three byte sequence", "e282", "IllFormedUtf8"),
            nmRaw(s.illFormed, "five byte lead (f8)", "f888808080", "IllFormedUtf8"),
            nm(s.noNull, "two byte letter is fine", "café", "Ok"),
            nm(s.noNull, "four byte code point is fine", "a/😀", "Ok"),
            nm(s.bom, "U+FEFF at the start is part of the name", "a", "Ok"),
            nm(s.wildcardInName, "plus", "a/+", "WildcardInName"),
            nm(s.wildcardInName, "hash", "a/#", "WildcardInName"),
            nm(s.wildcardInName, "hash alone", "#", "WildcardInName"),
            nm(s.levels, "single level", "a", "Ok"),
            nm(s.levels, "leading slash is an empty first level", "/a", "Ok"),
            nm(s.levels, "trailing slash is an empty last level", "a/", "Ok"),
            nm(s.levels, "slash alone", "/", "Ok"),
            nm(s.dollar, "dollar name", "\$SYS/broker", "Ok"),
            ft(s.notEmpty, "empty", "", "Empty"),
            ft(s.noNullTopic, "null character", "a\u0000", "NullCharacter"),
            ft(s.wildcardInName, "plus alone", "+", "Ok"),
            ft(s.wildcardInName, "hash alone", "#", "Ok"),
            ft(s.wildcardInName, "plus level in the middle", "a/+/b", "Ok"),
            ft(s.wildcardInName, "hash last", "a/#", "Ok"),
            ft(s.misplacedHash, "hash not last", "#/a", "MisplacedWildcard"),
            ft(s.misplacedHash, "hash not a whole level", "a#", "MisplacedWildcard"),
            ft(s.misplacedHash, "hash after text in its level", "a/b#", "MisplacedWildcard"),
            ft(s.misplacedHash, "two hashes", "#/#", "MisplacedWildcard"),
            ft(s.misplacedPlus, "plus after text in its level", "a+", "MisplacedWildcard"),
            ft(s.misplacedPlus, "plus before text in its level", "+a", "MisplacedWildcard"),
            ft(s.misplacedPlus, "plus in the middle of a level", "a/b+c/d", "MisplacedWildcard"),
            ft(s.misplacedPlus, "two pluses in one level", "++", "MisplacedWildcard"),
            ft(s.levels, "empty levels", "a//b", "Ok"),
            ft(s.levels, "leading and trailing empty levels", "/a/", "Ok"),
            ft(s.levels, "plus then hash", "+/#", "Ok"),
            ft(s.dollar, "dollar filter", "\$SYS/#", "Ok"),
            // matching (4.7.1, 4.7.2)
            mt(s.levels, "equal", "sport/tennis/player1", "sport/tennis/player1", true),
            mt(s.levels, "different", "sport/tennis/player1", "sport/tennis/player2", false),
            mt(s.levels, "a longer name", "sport/tennis", "sport/tennis/player1", false),
            mt(s.levels, "a shorter name", "sport/tennis/player1", "sport/tennis", false),
            mt(s.caseSensitive, "topic names are case sensitive", "Sport", "sport", false),
            mt(s.misplacedHash, "hash matches the parent level", "sport/#", "sport", true),
            mt(s.misplacedHash, "hash matches deeper levels", "sport/#", "sport/tennis/player1", true),
            mt(s.misplacedHash, "hash matches an empty level below", "sport/#", "sport/", true),
            mt(s.misplacedHash, "hash alone matches everything else", "#", "a/b/c", true),
            mt(s.misplacedHash, "hash alone matches a lone slash", "#", "/", true),
            mt(s.misplacedPlus, "plus matches one level", "sport/+/player1", "sport/tennis/player1", true),
            mt(s.misplacedPlus, "plus matches an empty level", "sport/+", "sport/", true),
            mt(s.misplacedPlus, "plus does not match the parent", "sport/+", "sport", false),
            mt(s.misplacedPlus, "plus does not match two levels", "sport/+", "sport/tennis/player1", false),
            mt(s.misplacedPlus, "plus plus matches a leading empty level", "+/+", "/finance", true),
            mt(s.misplacedPlus, "plus alone does not match two levels", "+", "/finance", false),
            mt(s.misplacedPlus, "leading slash then plus", "/+", "/finance", true),
            mt(s.dollar, "hash does not match a dollar name", "#", "\$SYS/broker", false),
            mt(s.dollar, "plus does not match a dollar level", "+/broker", "\$SYS/broker", false),
            mt(s.dollar, "plus alone does not match a dollar name", "+", "\$SYS", false),
            mt(s.dollar, "a dollar filter matches its own tree", "\$SYS/#", "\$SYS/broker/load", true),
            mt(s.dollar, "an exact dollar filter matches", "\$SYS/broker", "\$SYS/broker", true),
            mt(s.dollar, "a wildcard after the first level matches", "\$SYS/+/load", "\$SYS/broker/load", true),
            mt(s.dollar, "a dollar sign inside a name is nothing special", "a/#", "a/\$b", true),
            mt(s.dollar, "hash matches a name that only contains a dollar", "#", "a\$", true),
            mt(s.caseSensitive, "multibyte letters match byte-wise", "café/+", "café/x", true),
            mt(s.caseSensitive, "case differs in a multibyte letter", "café", "cafÉ", false),
        ) + sizeRows()

    private fun sizeRows(): List<Case<Events>> {
        val max = TOPIC_MAX
        return listOf(
            row(OasisClause(statements.spec, statements.tooLong, "name: 65535 bytes"), packet("fe" + "61".repeat(max)), "Name(Ok)"),
            row(
                OasisClause(statements.spec, statements.tooLong, "name: 65536 bytes"),
                packet("fe" + "61".repeat(max + 1)),
                "Name(TooLong)",
            ),
            row(OasisClause(statements.spec, statements.tooLong, "filter: 65535 bytes"), packet("fd" + "61".repeat(max)), "Filter(Ok)"),
            row(
                OasisClause(statements.spec, statements.tooLong, "filter: 65536 bytes"),
                packet("fd" + "61".repeat(max + 1)),
                "Filter(TooLong)",
            ),
        )
    }

    override fun observe(
        case: Case<Events>,
        steps: List<Step>,
    ): Events {
        // In blocks: a name of 65 535 bytes comes in every cut, and a list of boxed bytes made this 19 s in a native debug binary.
        val parts = ArrayList<ByteArray>()
        for (step in steps) {
            if (step !is Step.Peer) continue
            WorkMeter.charge(step.bytes.remaining().toLong())
            val p = step.bytes.position()
            parts += step.bytes.readByteArray(step.bytes.remaining())
            step.bytes.position(p)
        }
        val all = ByteArray(parts.sumOf { it.size })
        var at = 0
        for (part in parts) {
            part.copyInto(all, at)
            at += part.size
        }
        val tag = all[0].toInt() and 0xFF
        val body = all.copyOfRange(1, all.size)
        return Events(
            when (tag) {
                0xFE -> "Name(${nameOutcome(body)})"
                0xFD -> "Filter(${filterOutcome(body)})"
                else -> {
                    val cut = body.indexOf(0xFF.toByte())
                    val f = filterOf(body.copyOfRange(0, cut))
                    val n = nameOf(body.copyOfRange(cut + 1, body.size))
                    "Match(${f.matches(n)})"
                }
            },
        )
    }

    private fun buffer(bytes: ByteArray): ReadBuffer {
        val b = BufferFactory.managed().allocate(bytes.size.coerceAtLeast(1).bytes)
        b.writeBytes(bytes, 0, bytes.size)
        b.resetForRead()
        return b
    }

    private fun nameOf(bytes: ByteArray): TopicName =
        TopicName.parse(buffer(bytes), 0, bytes.size).fold({ it }, { error("not a name: $it") })

    private fun filterOf(bytes: ByteArray): TopicFilter =
        TopicFilter.parse(buffer(bytes), 0, bytes.size).fold({ it }, { error("not a filter: $it") })

    private fun nameOutcome(bytes: ByteArray): String {
        val viaBuffer = TopicName.parse(buffer(bytes), 0, bytes.size).fold({ "Ok" }, { problem(it) })
        stringAgrees(bytes, viaBuffer) { TopicName.parse(it).fold({ "Ok" }, { f -> problem(f) }) }
        return viaBuffer
    }

    private fun filterOutcome(bytes: ByteArray): String {
        val viaBuffer = TopicFilter.parse(buffer(bytes), 0, bytes.size).fold({ "Ok" }, { problem(it) })
        stringAgrees(bytes, viaBuffer) { TopicFilter.parse(it).fold({ "Ok" }, { f -> problem(f) }) }
        return viaBuffer
    }

    // The String path knows no ill-formed bytes: it is held to the buffer path only for text that decodes and re-encodes to the same bytes.
    private fun stringAgrees(
        bytes: ByteArray,
        viaBuffer: String,
        viaString: (String) -> String,
    ) {
        if (bytes.size > 4096) return
        val text = bytes.decodeToString()
        if (!text.encodeToByteArray().contentEquals(bytes)) return
        val other = viaString(text)
        check(other == viaBuffer) { "the String path says $other and the buffer path $viaBuffer for ${bytes.size} bytes" }
    }

    private fun problem(failure: Any): String = (failure as com.ditchoom.mqtt.InvalidTopic).problem.name

    private companion object {
        const val TOPIC_MAX = 65535
    }
}

internal class Mqtt311TopicTable :
    TopicTable(
        MQTT_311,
        Statements(
            spec = MQTT_311,
            wildcardInName = "MQTT-4.7.1-1",
            misplacedHash = "MQTT-4.7.1-2",
            misplacedPlus = "MQTT-4.7.1-3",
            dollar = "MQTT-4.7.2-1",
            notEmpty = "MQTT-4.7.3-1",
            noNull = "MQTT-4.7.3-2",
            noNullTopic = "MQTT-4.7.3-2",
            tooLong = "MQTT-4.7.3-3",
            illFormed = "MQTT-1.5.3-1",
            bom = "MQTT-1.5.3-3",
            caseSensitive = "MQTT-4.7.3-4",
            levels = "§4.7.1.1",
        ),
    )

internal class Mqtt5TopicTable :
    TopicTable(
        MQTT_5,
        Statements(
            spec = MQTT_5,
            wildcardInName = "MQTT-4.7.0-1",
            misplacedHash = "MQTT-4.7.1-1",
            misplacedPlus = "MQTT-4.7.1-2",
            dollar = "MQTT-4.7.2-1",
            notEmpty = "MQTT-4.7.3-1",
            noNull = "MQTT-1.5.4-2",
            noNullTopic = "MQTT-4.7.3-2",
            tooLong = "MQTT-4.7.3-3",
            illFormed = "MQTT-1.5.4-1",
            bom = "MQTT-1.5.4-3",
            caseSensitive = "MQTT-4.7.3-4",
            levels = "§4.7.1.1",
        ),
    )

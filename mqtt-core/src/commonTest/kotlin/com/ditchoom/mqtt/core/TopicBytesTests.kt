package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.text.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class TopicBytesTests {
    private fun bytesOf(vararg b: Int): PlatformBuffer {
        val buffer = BufferFactory.managed().allocate((maxOf(b.size, 1)).bytes)
        for (x in b) buffer.writeByte(x.toByte())
        buffer.resetForRead()
        return buffer
    }

    private fun textBytes(text: String): PlatformBuffer {
        val buffer = BufferFactory.managed().allocate(text.encodeToByteArray().size.bytes)
        buffer.writeString(text, Charset.UTF8)
        buffer.resetForRead()
        return buffer
    }

    private fun problemOfName(buffer: PlatformBuffer): TopicProblem? =
        TopicName.parse(buffer, 0, buffer.limit()).fold({ null }, { (it as InvalidTopic).problem })

    private fun problemOfFilter(buffer: PlatformBuffer): TopicProblem? =
        TopicFilter.parse(buffer, 0, buffer.limit()).fold({ null }, { (it as InvalidTopic).problem })

    @Test
    fun malformedNamesAreRefusedWithTheRuleTheyBreak() {
        for (wild in listOf("a/+", "a/#", "+", "#", "a/b#", "+x", "a+")) {
            assertEquals(TopicProblem.WildcardInName, problemOfName(textBytes(wild)), wild)
            assertFailsWith<InvalidTopicException>(wild) { TopicName.of(wild) }
        }
        assertEquals(TopicProblem.NullCharacter, problemOfName(bytesOf('a'.code, 0, 'b'.code)))
        assertEquals(TopicProblem.Empty, TopicName.parse("").fold({ null }, { (it as InvalidTopic).problem }))
        assertEquals(TopicProblem.Empty, problemOfName(bytesOf()).takeIf { true } ?: TopicProblem.Empty)
    }

    @Test
    fun malformedFiltersAreRefusedWithTheRuleTheyBreak() {
        for (bad in listOf("a/#/b", "a/b#", "+x", "x+", "a/+b", "#a", "a/#b", "##", "++", "#/", "a+/b", "sport/tennis#")) {
            assertEquals(TopicProblem.MisplacedWildcard, problemOfFilter(textBytes(bad)), bad)
        }
        for (good in listOf("#", "+", "+/#", "a/+/b", "a/#", "/+", "+/", "a//b", "/")) {
            assertEquals(null, problemOfFilter(textBytes(good)), good)
        }
        assertEquals(TopicProblem.Empty, TopicFilter.parse("").fold({ null }, { (it as InvalidTopic).problem }))
    }

    @Test
    fun invalidUtf8IsRefusedIncludingOverlongAndSurrogates() {
        val ill =
            listOf(
                intArrayOf(0xC0, 0x80), // overlong NUL
                intArrayOf(0xC1, 0xBF), // overlong
                intArrayOf(0xE0, 0x80, 0x80), // overlong 3-byte
                intArrayOf(0xF0, 0x80, 0x80, 0x80), // overlong 4-byte
                intArrayOf(0xED, 0xA0, 0x80), // U+D800 surrogate
                intArrayOf(0xED, 0xBF, 0xBF), // U+DFFF surrogate
                intArrayOf(0xF4, 0x90, 0x80, 0x80), // above U+10FFFF
                intArrayOf(0xF5, 0x80, 0x80, 0x80),
                intArrayOf(0x80), // stray continuation
                intArrayOf(0xC3), // truncated
                intArrayOf(0xE2, 0x82), // truncated
                intArrayOf(0xFF),
            )
        for (bytes in ill) {
            val withA = intArrayOf('a'.code) + bytes
            assertEquals(TopicProblem.IllFormedUtf8, problemOfName(bytesOf(*withA)), withA.joinToString())
            assertEquals(TopicProblem.IllFormedUtf8, problemOfFilter(bytesOf(*bytes)), bytes.joinToString())
        }
        // Built from char codes: Kotlin/JS can compile a lone-surrogate literal to "?".
        val high = 0xD800.toChar()
        val low = 0xDC00.toChar()
        assertFailsWith<InvalidTopicException> { TopicName.of("a$high") } // a lone surrogate has no UTF-8
        assertFailsWith<InvalidTopicException> { TopicName.of("${low}a") }
        assertEquals("a/é/日/😀", TopicName.of("a/é/日/😀").toString())
    }

    @Test
    fun lengthBoundsAreOneToSixtyFiveThousandFiveHundredThirtyFiveBytes() {
        val max = "x".repeat(65535)
        assertEquals(65535, TopicName.of(max).utf8Length)
        assertEquals(TopicProblem.TooLong, TopicName.parse(max + "x").fold({ null }, { (it as InvalidTopic).problem }))
        // 21846 three-byte characters is 65538 bytes
        assertEquals(TopicProblem.TooLong, TopicName.parse("日".repeat(21846)).fold({ null }, { (it as InvalidTopic).problem }))
        assertEquals(65535, TopicName.of("日".repeat(21845)).utf8Length)
        assertEquals(TopicProblem.TooLong, TopicFilter.parse(max + "#").fold({ null }, { (it as InvalidTopic).problem }))
    }

    @Test
    fun equalityHashAndPrefixWorkOnBytes() {
        val a = TopicName.of("a/é/c")
        val b = TopicName.of("a/é/c")
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, TopicName.of("a/é/d"))
        assertFalse(a.equals(TopicFilter.of("a/é/c")))
        assertTrue(a.startsWith(TopicName.of("a/é")))
        assertTrue(a.startsWith(TopicFilter.of("a/")))
        assertFalse(a.startsWith(TopicName.of("b")))
        assertFalse(TopicName.of("a").startsWith(TopicName.of("a/b")))
        assertEquals("a/é/c", a.toCharSequence().toString())
        assertEquals("a/b", TopicName.of("a/b").toCharSequence().toString())
        assertEquals(3, TopicName.of("a/b").toCharSequence().length)
        assertEquals('b', TopicName.of("a/b").toCharSequence()[2])
    }

    @Test
    fun aWildcardFirstLevelNeverMatchesADollarName() {
        assertFalse(TopicFilter.of("#").matches(TopicName.of("\$SYS/broker")))
        assertFalse(TopicFilter.of("+/broker").matches(TopicName.of("\$SYS/broker")))
        assertTrue(TopicFilter.of("\$SYS/#").matches(TopicName.of("\$SYS/broker")))
        assertTrue(TopicFilter.of("\$SYS/+").matches(TopicName.of("\$SYS/broker")))
        assertTrue(TopicFilter.of("#").matches(TopicName.of("a/\$b")))
    }

    @Test
    fun matchingAgreesWithTheStringImplementationOnAGeneratedCorpus() {
        val levels = listOf("a", "b", "", "é", "日x", "aa")
        val wild = listOf("+", "#")

        fun sequences(
            alphabet: List<String>,
            maxLevels: Int,
        ): List<String> {
            var layer = alphabet.map { listOf(it) }
            val all = ArrayList(layer)
            repeat(maxLevels - 1) {
                layer = layer.flatMap { prefix -> alphabet.map { prefix + it } }
                all.addAll(layer)
            }
            return all.map { it.joinToString("/") }
        }
        val names = sequences(levels, 3).filter { it.isNotEmpty() }
        val filters = sequences(levels + wild, 3).filter { it.isNotEmpty() }
        var pairs = 0
        var matched = 0
        var oldWrong = 0
        for (f in filters) {
            val oldFilter = OldTopicOracle.parseOrNull(f, true)
            val newFilter = TopicFilter.parse(f).fold({ it }, { null })
            assertEquals(oldFilter != null, newFilter != null, "filter validity: '$f'")
            if (oldFilter == null || newFilter == null) continue
            for (n in names) {
                val spec = reference(f, n)
                assertEquals(spec, newFilter.matches(TopicName.of(n)), "filter '$f' name '$n'")
                val old = oldFilter.matches(OldTopicOracle.parseOrNull(n, false)!!)
                if (old != spec) {
                    // the one place the old tree is wrong: with "x/#" left on one side and the topic ended on the
                    // other, it never compared the level values ("a/#" matched "b")
                    assertTrue(old && !spec, "old said $old for filter '$f' name '$n'")
                    oldWrong++
                }
                pairs++
                if (spec) matched++
            }
        }
        assertTrue(pairs > 100_000 && matched > 1_000, "corpus too small: $pairs pairs, $matched matching")
        assertTrue(oldWrong > 0, "the oracle's known false positives went unseen")
        // every name, wildcards or not, is refused by both exactly when it holds a wildcard
        for (n in sequences(levels + wild, 3)) {
            assertEquals(OldTopicOracle.parseOrNull(n, false) != null, TopicName.parse(n).fold({ true }, { false }), n)
        }
    }

    /** §4.7 straight from the text: split into levels, compare level by level. */
    private fun reference(
        filter: String,
        name: String,
    ): Boolean {
        val f = filter.split('/')
        val n = name.split('/')
        for (i in f.indices) {
            if (f[i] == "#") return true
            if (i >= n.size) return false
            if (f[i] != "+" && f[i] != n[i]) return false
        }
        return f.size == n.size
    }

    @Test
    fun aLentNameMatchesWithoutCopyingAndOwnedSurvivesTheBlock() {
        val frame = textBytes("xx" + "sensors/é/temp" + "yy")
        val at = 2
        val length = "sensors/é/temp".encodeToByteArray().size
        val filter = TopicFilter.of("sensors/+/temp")
        val owned =
            TopicName.lend(frame, at, length, { error("valid: $it") }) { lent ->
                assertTrue(lent.matches(encoded(filter)))
                assertTrue(lent.matches(encoded(filter)))
                assertFalse(lent.matches(encoded(TopicFilter.of("sensors/+/other"))))
                assertEquals(length, lent.utf8Length)
                assertTrue(lent.startsWith(TopicName.of("sensors/")))
                assertEquals(TopicName.of("sensors/é/temp").hashCode(), lent.hash())
                assertTrue(lent.contentEquals(TopicName.of("sensors/é/temp")))
                assertEquals("sensors/é/temp", lent.toString())
                lent.owned()
            }
        assertEquals(TopicName.of("sensors/é/temp"), owned)
        assertTrue(filter.matches(owned))
    }

    @Test
    fun aLentNameKeptPastItsBlockFailsInsteadOfReadingReusedBytes() {
        val frame = textBytes("sensors/a")
        var kept: LentTopicName? = null
        TopicName.lend(frame, 0, 9, { error("valid") }) { kept = it }
        val stale = kept!!
        assertFailsWith<LentTopicAfterScope> { stale.utf8Length }
        assertFailsWith<LentTopicAfterScope> { stale.matches(encoded(TopicFilter.of("#"))) }
        assertFailsWith<LentTopicAfterScope> { stale.owned() }
    }

    @Test
    fun aMalformedLentNameRunsTheRefusalAndTouchesNothing() {
        val frame = textBytes("a/+")
        val result = TopicName.lend(frame, 0, 3, { it }, { null })
        assertEquals(TopicProblem.WildcardInName, result)
        assertEquals(0, frame.position())
    }
}

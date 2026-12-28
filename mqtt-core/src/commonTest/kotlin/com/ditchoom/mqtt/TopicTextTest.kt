package com.ditchoom.mqtt

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.text.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A topic is the text it was given, and every operation on the text agrees with the same operation on its UTF-8 bytes: the
 * verdict, the hash and the ASCII flag of [TopicBytes.scanText] are [TopicBytes.scan]'s over the encoding, and the text
 * forms of matching, equality and prefix are the byte forms'.
 */
class TopicTextTest {
    private val corpus =
        listOf(
            "a",
            "a/b/c",
            "/",
            "//",
            "sensors/room1/temp",
            "sensors/é/temp",
            "日本/トピック",
            "emoji/😀/x",
            "\$SYS/broker/load",
            "+",
            "#",
            "a/+/c",
            "a/#",
            "a/b#",
            "a+/b",
            "#/a",
            "a/#/b",
            "+/+",
            "é/+/#",
            "a\u0000b",
            "",
            "lone" + charArrayOf(0xD83D.toChar()).concatToString() + "surrogate",
            "lone" + charArrayOf(0xDE00.toChar()).concatToString() + "low",
            "\$share/group/a/+",
        )

    private fun bytesOf(text: String): PlatformBuffer {
        val buffer = BufferFactory.managed().allocate(maxOf(1, text.encodeToByteArray().size).bytes)
        if (text.isNotEmpty()) buffer.writeText(text, Charset.UTF8)
        buffer.resetForRead()
        return buffer
    }

    @Test
    fun theTextScanAgreesWithTheByteScan() {
        for (text in corpus) {
            if (text.startsWith("lone")) {
                // A lone surrogate has no bytes to scan: the text scan refuses it as ill-formed.
                val verdict = TopicBytes.scanText(text, filter = true)
                assertEquals(TopicProblem.IllFormedUtf8, TopicBytes.problem(verdict), text)
                continue
            }
            for (filter in listOf(false, true)) {
                val expected = TopicBytes.scan(bytesOf(text), 0, text.encodeToByteArray().size, filter)
                val actual = TopicBytes.scanText(text, filter)
                assertEquals(TopicBytes.isValid(expected), TopicBytes.isValid(actual), "$text filter=$filter")
                if (TopicBytes.isValid(expected)) {
                    assertEquals(TopicBytes.hash(expected), TopicBytes.hash(actual), "$text hash")
                    assertEquals(TopicBytes.ascii(expected), TopicBytes.ascii(actual), "$text ascii")
                } else {
                    assertEquals(TopicBytes.problem(expected), TopicBytes.problem(actual), "$text filter=$filter")
                }
            }
        }
    }

    @Test
    fun theTextOfABytesRoundTripsAndComparesLikeTheBytes() {
        for (text in corpus.filter { it.isNotEmpty() && !it.startsWith("lone") && !it.contains('\u0000') }) {
            val buffer = bytesOf(text)
            val size = text.encodeToByteArray().size
            val ascii = text.all { it.code < 0x80 }
            assertEquals(text, TopicBytes.decode(buffer, 0, size, ascii), text)
            assertEquals(size, TopicBytes.utf8SizeOf(text), text)
            assertTrue(TopicBytes.equalsText(buffer, 0, size, text), text)
            assertTrue(TopicBytes.startsWithText(buffer, 0, size, text.take(1)), text)
            assertFalse(TopicBytes.equalsText(buffer, 0, size, text + "x"), text)
            assertFalse(TopicBytes.equalsText(buffer, 0, size, "x$text"), text)
        }
    }

    @Test
    fun textMatchingAgreesWithByteMatching() {
        val filters = corpus.filter { TopicBytes.isValid(TopicBytes.scanText(it, filter = true)) }
        val names = corpus.filter { TopicBytes.isValid(TopicBytes.scanText(it, filter = false)) }
        for (f in filters) {
            for (n in names) {
                val fb = bytesOf(f)
                val nb = bytesOf(n)
                assertEquals(
                    TopicBytes.matches(fb, 0, f.encodeToByteArray().size, nb, 0, n.encodeToByteArray().size),
                    TopicBytes.matchesText(f, n),
                    "$f vs $n",
                )
            }
        }
    }

    @Test
    fun anEncodedTopicMatchesLikeTheFilterItCameFromAndGivesItsMemoryBack() {
        val filter = TopicFilter.of("sensors/+/é/#")
        val name = TopicName.of("sensors/r1/é/x/y")
        context(BufferFactory.Default) {
            EncodedTopic.encode(filter).use { encoded ->
                assertEquals(filter.utf8Length, encoded.utf8Length)
                assertEquals(filter.hashCode(), encoded.hashCode())
                assertEquals("sensors/+/é/#", encoded.text())
                EncodedTopic.encode(name).use { encodedName ->
                    assertTrue(encoded.matches(encodedName))
                    assertTrue(filter.matches(name))
                }
                EncodedTopic.encode(TopicName.of("sensors/r1/e/x")).use { assertFalse(encoded.matches(it)) }
            }
        }
    }

    @Test
    fun closingAnEncodedTopicTwiceGivesItsMemoryBackOnce() {
        var freed = 0
        val counting =
            object : BufferFactory by BufferFactory.Default {
                override fun allocate(
                    size: com.ditchoom.buffer.ByteCount,
                    byteOrder: com.ditchoom.buffer.ByteOrder,
                ): PlatformBuffer {
                    val inner = BufferFactory.Default.allocate(size, byteOrder)
                    return object : PlatformBuffer by inner {
                        override fun freeNativeMemory() {
                            freed++
                            inner.freeNativeMemory()
                        }
                    }
                }
            }
        val encoded = context(counting) { EncodedTopic.encode(TopicFilter.of("a/#")) }
        encoded.close()
        encoded.close()
        assertEquals(1, freed)
    }

    @Test
    fun aTextTopicParsedFromBytesIsTheTextOfThoseBytes() {
        val buffer = bytesOf("xx" + "sensors/é/temp" + "yy")
        val length = "sensors/é/temp".encodeToByteArray().size
        val name = TopicName.parse(buffer, 2, length).fold({ it }, { error("valid") })
        assertEquals(TopicName.of("sensors/é/temp"), name)
        assertEquals("sensors/é/temp", name.toString())
        assertEquals(0, buffer.position())
    }
}

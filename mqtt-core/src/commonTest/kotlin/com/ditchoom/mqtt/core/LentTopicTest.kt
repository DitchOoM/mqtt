package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LentTopicTest {
    private fun frame(text: String): PlatformBuffer {
        val buffer = BufferFactory.managed().allocate(text.length * 4)
        buffer.writeString(text, Charset.UTF8)
        buffer.resetForRead()
        return buffer
    }

    private fun lend(text: String): LentTopicName {
        var kept: LentTopicName? = null
        val bytes = frame(text)
        TopicName.lend(bytes, 0, bytes.limit(), { error("valid: $it") }) { kept = it }
        return kept!!
    }

    @Test
    fun everyUsePathThrowsAfterTheBlock() {
        val stale = lend("sensors/room1/temp")
        val other = TopicName.of("sensors/room1/temp")
        assertFailsWith<LentTopicAfterScope> { stale.utf8Length }
        assertFailsWith<LentTopicAfterScope> { stale.matches(TopicFilter.of("sensors/#")) }
        assertFailsWith<LentTopicAfterScope> { stale.startsWith(other) }
        assertFailsWith<LentTopicAfterScope> { stale.hash() }
        assertFailsWith<LentTopicAfterScope> { stale.contentEquals(other) }
        assertFailsWith<LentTopicAfterScope> { stale.owned() }
        assertEquals("LentTopicName(over)", stale.toString())
    }

    @Test
    fun aBlockThatThrowsStillEndsTheLease() {
        var kept: LentTopicName? = null
        val bytes = frame("a/b")
        assertFailsWith<IllegalArgumentException> {
            TopicName.lend(bytes, 0, 3, { error("valid") }) {
                kept = it
                throw IllegalArgumentException("handler failed")
            }
        }
        assertFailsWith<LentTopicAfterScope> { kept!!.utf8Length }
    }

    @Test
    fun aStaleLeaseStaysStaleWhileItsSlotLendsOtherBytes() {
        val stale = lend("old/topic")
        // The slot the stale lease had is lent again, many times over: the stale number must never see those bytes.
        repeat(100) { n ->
            val bytes = frame("new/topic/$n")
            TopicName.lend(bytes, 0, bytes.limit(), { error("valid") }) { live ->
                assertEquals(bytes.limit(), live.utf8Length)
                assertFailsWith<LentTopicAfterScope> { stale.utf8Length }
            }
        }
        assertFailsWith<LentTopicAfterScope> { stale.owned() }
    }

    @Test
    fun nestedLendsEndIndependently() {
        val outer = frame("outer/name")
        val inner = frame("inner/name")
        var innerKept: LentTopicName? = null
        TopicName.lend(outer, 0, outer.limit(), { error("valid") }) { o ->
            TopicName.lend(inner, 0, inner.limit(), { error("valid") }) { innerKept = it }
            assertFailsWith<LentTopicAfterScope> { innerKept!!.utf8Length }
            assertEquals("outer/name", o.toString())
        }
    }

    @Test
    fun theLentViewReadsTheBytesWhereTheyAreWithoutMovingTheSource() {
        val bytes = frame("xxsensors/é/temp")
        val at = 2
        val length = bytes.limit() - 2
        TopicName.lend(bytes, at, length, { error("valid") }) { lent ->
            assertEquals("sensors/é/temp", lent.toString())
            assertEquals(length, lent.utf8Length)
        }
        assertEquals(0, bytes.position())
        assertTrue(bytes.limit() > length)
    }
}

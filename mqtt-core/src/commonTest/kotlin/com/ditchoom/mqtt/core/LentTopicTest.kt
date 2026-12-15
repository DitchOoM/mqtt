package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.text.writeString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LentTopicTest {
    private fun frame(text: String): PlatformBuffer {
        val buffer = BufferFactory.managed().allocate((text.length * 4).bytes)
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
        assertFailsWith<LentTopicAfterScope> { stale.matches(encoded(TopicFilter.of("sensors/#"))) }
        assertFailsWith<LentTopicAfterScope> { stale.startsWith(other) }
        assertFailsWith<LentTopicAfterScope> { stale.hash() }
        assertFailsWith<LentTopicAfterScope> { stale.contentEquals(other) }
        assertFailsWith<LentTopicAfterScope> { stale.owned() }
        assertFailsWith<LentTopicAfterScope> { stale.matchAll(arrayOf(encoded(TopicFilter.of("#"))), IntArray(1)) }
        assertFailsWith<LentTopicAfterScope> { stale.equalAll(arrayOf(encoded(other)), IntArray(1)) }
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

    // A use that is in the middle of its work while the block ends and the slot lends other bytes: the interleaving of
    // another thread's end + reuse, forced here on one thread (the work itself runs the other thread's steps).

    @Test
    fun aUseThatOverlapsTheEndAndTheReuseThrowsInsteadOfReturningTheOtherBytes() {
        val old = frame("old/topic/aaaa")
        val reused = frame("zzzzzzzzzzzzzzzz")
        val lease = LentTopics.lend(old, 0, old.limit())
        assertFailsWith<LentTopicAfterScope> {
            LentTopics.read(lease) { slot ->
                LentTopics.end(lease)
                val again = LentTopics.lend(reused, 0, reused.limit())
                assertEquals(LentTopics.indexOf(lease), LentTopics.indexOf(again), "the slot is lent again")
                val seen = slot.bytes[slot.at] // the reused bytes: wrong data, which must not get out
                LentTopics.end(again)
                seen
            }
        }
        assertEquals(0, LentTopics.openCount())
    }

    @Test
    fun aUseWhoseReadFailsBecauseTheSlotWasReusedIsTheSameRefusalNotAnIndexError() {
        val old = frame("old/topic/aaaa/long/name")
        val shorter = frame("zz")
        val lease = LentTopics.lend(old, 0, old.limit())
        assertFailsWith<LentTopicAfterScope> {
            LentTopics.read(lease) { slot ->
                val at = slot.at + slot.length - 1 // an index of the old bytes
                LentTopics.end(lease)
                val again = LentTopics.lend(shorter, 0, shorter.limit())
                try {
                    slot.bytes[at] // past the end of the reused bytes: an index error
                } finally {
                    LentTopics.end(again)
                }
            }
        }
    }

    @Test
    fun aUseThatRaisesWithoutAReuseKeepsItsOwnException() {
        val bytes = frame("a/b")
        val lease = LentTopics.lend(bytes, 0, bytes.limit())
        try {
            assertFailsWith<IllegalStateException> { LentTopics.read(lease) { error("the work's own failure") } }
        } finally {
            LentTopics.end(lease)
        }
    }

    @Test
    fun theBatchPassesAgreeWithTheSingleUses() {
        val filters =
            arrayOf(TopicFilter.of("sensors/+/temp"), TopicFilter.of("alerts/#"), TopicFilter.of("#"), TopicFilter.of("sensors/room1/temp"))
                .map { encoded(it) }
                .toTypedArray()
        val names = arrayOf(TopicName.of("sensors/room2/temp"), TopicName.of("sensors/room1/temp")).map { encoded(it) }.toTypedArray()
        val bytes = frame("sensors/room1/temp")
        TopicName.lend(bytes, 0, bytes.limit(), { error("valid") }) { lent ->
            val hits = IntArray(filters.size)
            val n = lent.matchAll(filters, hits)
            assertEquals(filters.indices.filter { lent.matches(filters[it]) }, hits.take(n))
            val named = IntArray(names.size)
            val m = lent.equalAll(names, named)
            assertEquals(listOf(1), named.take(m))
        }
    }
}

/** [topic] encoded once, in plain native memory: what a connection keeps to route by. */
internal fun encoded(topic: Topic): EncodedTopic = context(BufferFactory.Default) { EncodedTopic.encode(topic) }

package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.text.writeString
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A reader paused in the middle of its operation on one thread while the block ends and the slot is reused on another. */
class LentLeaseThreadedTest {
    private fun frame(text: String): PlatformBuffer {
        val buffer = BufferFactory.managed().allocate((text.length * 4).bytes)
        buffer.writeString(text, Charset.UTF8)
        buffer.resetForRead()
        return buffer
    }

    private fun overlap(
        reused: String,
        use: (LeaseTable.Slot, () -> Unit) -> Any? = { slot, pause ->
            val at = slot.at + slot.length - 1
            pause()
            slot.bytes[at] // the reused bytes, or past their end
        },
    ): Throwable {
        val old = frame("old/topic/aaaa/bbbb/cccc")
        val other = frame(reused)
        val lease = LentTopics.lend(old, 0, old.limit())
        val inside = CountDownLatch(1)
        val ended = CountDownLatch(1)
        val outcome = AtomicReference<Any?>()
        val reader =
            Thread {
                outcome.set(
                    runCatching {
                        LentTopics.read(lease) { slot ->
                            use(slot) {
                                inside.countDown()
                                assertTrue(ended.await(10, TimeUnit.SECONDS))
                            }
                        }
                    }.fold({ it }, { it }),
                )
            }
        reader.start()
        assertTrue(inside.await(10, TimeUnit.SECONDS))
        val writer =
            Thread {
                LentTopics.end(lease)
                val again = LentTopics.lend(other, 0, other.limit())
                assertEquals(LentTopics.indexOf(lease), LentTopics.indexOf(again))
                ended.countDown()
                reader.join(10_000)
                LentTopics.end(again)
            }
        writer.start()
        writer.join(15_000)
        return assertNotNull(outcome.get() as? Throwable, "the paused use returned ${outcome.get()}")
    }

    @Test
    fun aReaderPausedWhileTheBlockEndsAndTheSlotLendsLongerBytesThrows() {
        assertTrue(overlap("zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz") is LentTopicAfterScope)
    }

    @Test
    fun aReaderPausedWhileTheBlockEndsAndTheSlotLendsShorterBytesThrowsNotAnIndexError() {
        assertTrue(overlap("zz") is LentTopicAfterScope)
    }

    /** A batch pass paused between its filters, the block ending and the slot lent again with other bytes: the whole pass is refused. */
    @Test
    fun aBatchPassPausedBetweenFiltersWhileTheSlotIsReusedThrowsAndItsHitsAreDiscarded() {
        val filters = arrayOf(TopicFilter.of("old/#"), TopicFilter.of("z/#"), TopicFilter.of("#")).map { encoded(it) }.toTypedArray()
        val hits = IntArray(filters.size)
        val outcome =
            overlap("z/zzzzzzzzzzzzzzzzzzzzzzzzzzzzzz") { slot, pause ->
                val first = slot.matchAllInto(arrayOf(filters[0]), hits)
                pause()
                first + slot.matchAllInto(filters, hits)
            }
        assertTrue(outcome is LentTopicAfterScope)
    }
}

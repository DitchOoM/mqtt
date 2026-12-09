package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.managed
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
        val buffer = BufferFactory.managed().allocate(text.length * 4)
        buffer.writeString(text, Charset.UTF8)
        buffer.resetForRead()
        return buffer
    }

    private fun overlap(reused: String): Throwable {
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
                            val at = slot.at + slot.length - 1
                            inside.countDown()
                            assertTrue(ended.await(10, TimeUnit.SECONDS))
                            slot.bytes[at] // the reused bytes, or past their end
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
}

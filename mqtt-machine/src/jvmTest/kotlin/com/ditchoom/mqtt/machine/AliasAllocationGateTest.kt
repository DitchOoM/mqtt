package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.text.writeString
import com.ditchoom.buffer.toReadBuffer
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Resolving a mapped Topic Alias costs nothing per message: an alias-only PUBLISH, and a name with its alias again (the
 * mapping is kept, no copy). The least of 8 rounds of 10000, under C2 (`jvmTest`) and C1 (`jvmTestC1`).
 */
class AliasAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private fun name(text: String): ReadBuffer {
        val b = BufferFactory.Default.allocate(64.bytes)
        b.writeString(text, Charset.UTF8)
        b.resetForRead()
        return b
    }

    private inline fun least(round: () -> Unit): Long {
        repeat(24) { round() }
        var least = Long.MAX_VALUE
        repeat(8) {
            val before = threads.getCurrentThreadAllocatedBytes()
            round()
            least = minOf(least, threads.getCurrentThreadAllocatedBytes() - before)
        }
        return least
    }

    @Test
    fun aMappedAliasResolvesAndTheSameNameAgainKeepsItWithoutAllocating() {
        val aliases = InboundAliases(8)
        context(BufferFactory.Default) {
            val topic = name("sensors/room1/temp")
            val at = topic.position()
            val length = topic.remaining()
            aliases.topicOf(topic, at, length, 3)
            val empty = "".toReadBuffer()
            var sink = 0
            val named =
                least {
                    repeat(10_000) { if (aliases.topicOf(topic, at, length, 3) !== InboundTopic.InFrame) sink++ }
                }
            val aliasOnly =
                least {
                    repeat(10_000) { if (aliases.topicOf(empty, 0, 0, 3) !== InboundTopic.InFrame) sink++ }
                }
            assertEquals(0, named, "name + alias again, $sink")
            assertEquals(0, aliasOnly, "alias only")
        }
    }
}

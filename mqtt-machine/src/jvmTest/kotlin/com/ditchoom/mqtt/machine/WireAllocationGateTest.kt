package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.v311.Mqtt311Ack
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Publish
import com.ditchoom.mqtt.v5.AckProperties
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5PubAckKind
import com.ditchoom.mqtt.v5.Mqtt5Publish
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReasonCode
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The seam over the generated codecs allocates nothing on the machine's hot paths: a PUBLISH's delivery and an
 * acknowledgement read from the bytes, an acknowledgement and a built PUBLISH written. Each gate is the least of 8 rounds
 * of 10,000 operations; `jvmTest` runs them under C2, `jvmTestC1` under C1 only, where escape analysis does not help.
 */
class WireAllocationGateTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private var sink = 0L

    private fun gate(
        name: String,
        op: () -> Unit,
    ) {
        repeat(20_000) { op() }
        var least = Long.MAX_VALUE
        repeat(8) {
            val before = threads.getCurrentThreadAllocatedBytes()
            for (i in 0 until 10_000) op()
            val after = threads.getCurrentThreadAllocatedBytes()
            least = minOf(least, after - before)
        }
        println("ALLOC wire $name: least of 8 x 10000 = $least B")
        assertEquals(0L, least, "$name allocated $least B per 10,000 ops")
    }

    private fun bytes(write: (WriteBuffer) -> Unit): PlatformBuffer {
        val b = BufferFactory.Default.allocate(256.bytes)
        write(b)
        b.resetForRead()
        return b
    }

    private val delivery = Delivery.atLeastOnce(PacketId.of(5))
    private val payload = bytes { it.writeBytes(ByteArray(64), 0, 64) }

    private fun <C> readsAndWrites(
        version: String,
        wire: Wire<C>,
        publish: PlatformBuffer,
        pubAck: PlatformBuffer,
        body: PublishBody,
    ) {
        gate("$version PUBLISH peek + delivery") {
            wire.peek(publish, 1 shl 20).fold({ type, total -> sink += type.nibble + total }, { fail("needs $it") })
            sink += wire.publishDelivery(publish).fold({ 0 }, { id, _ -> id.value })
        }
        gate("$version PUBACK peek + ack") {
            wire.peek(pubAck, 1 shl 20).fold({ type, total -> sink += type.nibble + total }, { fail("needs $it") })
            val ack = wire.ack(pubAck)
            sink += ack.id + ack.reason
        }
        val out = BufferFactory.Default.allocate(1024.bytes)
        gate("$version PUBACK write") {
            out.position(0)
            if (out.remaining() >= wire.ackSize(0)) wire.writeAck(out, PacketType.PubAck, 5, 0)
        }
        gate("$version PUBREL write") {
            out.position(0)
            wire.writeAck(out, PacketType.PubRel, 5, 0)
        }
        gate("$version PUBLISH write, built body") {
            out.position(0)
            if (out.remaining() >= body.size) body.write(out, delivery)
        }
    }

    @Test
    fun mqtt5() =
        readsAndWrites(
            "5.0",
            Wire5(Mqtt5Connect("gate")),
            bytes {
                Mqtt5Publish.encodeInto(
                    it,
                    delivery,
                    Retain.NotRetained,
                    TopicName.of("sensors/a/b"),
                    PublishProperties.None,
                    payload,
                )
            },
            bytes { Mqtt5PubAckKind.PubAck.encodeInto(it, PacketId.of(5), ReasonCode.Success, AckProperties.None) },
            Publish5(TopicName.of("sensors/a/b"), payload, Retain.NotRetained, PublishProperties.None, delivery),
        )

    @Test
    fun mqtt311() =
        readsAndWrites(
            "3.1.1",
            Wire311(Mqtt311Connect("gate"), 16),
            bytes { Mqtt311Publish.encodeInto(it, delivery, Retain.NotRetained, TopicName.of("sensors/a/b"), payload) },
            bytes { Mqtt311Ack.PubAck.encodeInto(it, PacketId.of(5)) },
            Publish311(TopicName.of("sensors/a/b"), payload, Retain.NotRetained, delivery),
        )
}

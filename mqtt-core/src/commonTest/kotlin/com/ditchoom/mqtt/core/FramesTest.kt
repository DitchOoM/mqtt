package com.ditchoom.mqtt.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FramesTest {
    private val vbiTable =
        listOf(
            0 to "00",
            127 to "7f",
            128 to "8001",
            16_383 to "ff7f",
            16_384 to "808001",
            2_097_151 to "ffff7f",
            2_097_152 to "80808001",
            268_435_455 to "ffffff7f",
        )

    @Test
    fun variableByteIntegerSpecTable() {
        for ((value, bytes) in vbiTable) {
            val out = writable(4)
            VariableByteInteger.write(out, value)
            assertEquals(bytes, out.written().toHex(), "write $value")
            assertEquals(bytes.length / 2, VariableByteInteger.size(value), "size $value")
            val input = bufferOf(hex(bytes))
            val read = VariableByteInteger.read(input, 0, input.limit(), WireField.RemainingLength)
            assertEquals(value, VariableByteInteger.valueOf(read))
            assertEquals(bytes.length / 2, VariableByteInteger.lengthOf(read))
            assertEquals(0, input.position())
        }
    }

    @Test
    fun variableByteIntegerCutShortAsksForOneMore() {
        val input = bufferOf(hex("ffff"))
        assertEquals(-3L, VariableByteInteger.read(input, 0, 2, WireField.RemainingLength))
        assertEquals(-1L, VariableByteInteger.read(input, 0, 0, WireField.RemainingLength))
    }

    @Test
    fun variableByteIntegerFifthByteAndNonMinimalAreMalformed() {
        for (bad in listOf("ffffffff7f", "8080808000", "8000", "808000", "80808000")) {
            val input = bufferOf(hex(bad))
            val f =
                assertDecodeFails<DecodeFailure.InvalidVariableByteInteger> {
                    VariableByteInteger.read(input, 0, input.limit(), WireField.PropertyLength)
                }
            assertEquals(WireField.PropertyLength, f.field, bad)
        }
    }

    @Test
    fun peekAtEverySplitOffset() {
        // PUBLISH QoS 0, topic "a/b", 200-byte payload: remaining 205 needs a two-byte length
        val body = hex("0003612f62") + ByteArray(200) { it.toByte() }
        val packet = hex("30") + hex("cd01") + body
        assertEquals(208, packet.size)
        for (k in 0 until packet.size) {
            val need = MqttFrames.peek(bufferOf(packet.copyOf(k)), ProtocolVersion.V311, Int.MAX_VALUE).need()
            assertTrue(need > k, "split $k needs $need")
            val expected =
                if (k < 2) {
                    2
                } else if (k < 3) {
                    3
                } else {
                    208
                }
            assertEquals(expected, need, "split $k")
            val header = MqttFrames.peekHeader(bufferOf(packet.copyOf(k)), ProtocolVersion.V311, Int.MAX_VALUE)
            if (k >= 3) assertEquals(205, header.ready().remainingLength) else assertEquals(if (k < 2) 2 else 3, header.need())
        }
        val frame = MqttFrames.peek(bufferOf(packet), ProtocolVersion.V311, Int.MAX_VALUE).ready()
        assertEquals(PacketType.Publish, frame.type)
        assertEquals(3, frame.headerBytes)
        assertEquals(208, frame.totalBytes)
    }

    @Test
    fun peekDoesNotMovePositionAndReadsFromPosition() {
        val input = bufferOf(hex("ffff c000 d000"))
        input.position(2)
        assertEquals(PacketType.PingReq, MqttFrames.peek(input, ProtocolVersion.V311, 10).ready().type)
        assertEquals(2, input.position())
    }

    @Test
    fun tooLargeIsRefusedFromTheHeader() {
        val f =
            assertDecodeFails<DecodeFailure.TooLarge> {
                MqttFrames.peekHeader(bufferOf(hex("30ffff7f")), ProtocolVersion.V5, 1024)
            }
        assertEquals(PacketType.Publish, f.type)
        assertEquals(4L + 2_097_151, f.totalBytes)
        assertEquals(1024, f.limit)
        // exactly at the limit is fine
        assertEquals(4, MqttFrames.peek(bufferOf(hex("40020001")), ProtocolVersion.V311, 4).ready().totalBytes)
    }

    @Test
    fun reservedPacketTypes() {
        assertEquals(
            0,
            assertDecodeFails<DecodeFailure.ReservedPacketType> {
                MqttFrames.peek(bufferOf(hex("0000")), ProtocolVersion.V5, 10)
            }.nibble,
        )
        assertEquals(
            15,
            assertDecodeFails<DecodeFailure.ReservedPacketType> {
                MqttFrames.peek(bufferOf(hex("f000")), ProtocolVersion.V311, 10)
            }.nibble,
        )
        assertEquals(PacketType.Auth, MqttFrames.peek(bufferOf(hex("f000")), ProtocolVersion.V5, 10).ready().type)
    }

    @Test
    fun fixedFlagsPerType() {
        for (type in PacketType.entries) {
            if (type == PacketType.Publish) continue
            val good = (type.nibble shl 4) or (if (type in setOf(PacketType.PubRel, PacketType.Subscribe, PacketType.Unsubscribe)) 2 else 0)
            assertEquals(type, MqttFrames.peekHeader(bufferOf(byteArrayOf(good.toByte(), 0)), ProtocolVersion.V5, 10).ready().type)
            for (flags in 0..15) {
                val first = (type.nibble shl 4) or flags
                if (first == good) continue
                val f =
                    assertDecodeFails<DecodeFailure.InvalidFlags> {
                        MqttFrames.peekHeader(
                            bufferOf(byteArrayOf(first.toByte(), 0)),
                            ProtocolVersion.V5,
                            10,
                        )
                    }
                assertEquals(type, f.type)
                assertEquals(flags, f.flags)
            }
        }
    }

    @Test
    fun publishQoS3AndDupOnQoS0AreInvalidFlags() {
        for (first in listOf(0x36, 0x37, 0x3E, 0x38, 0x39)) {
            val f =
                assertDecodeFails<DecodeFailure.InvalidFlags> {
                    MqttFrames.peek(
                        bufferOf(byteArrayOf(first.toByte(), 0)),
                        ProtocolVersion.V311,
                        10,
                    )
                }
            assertEquals(PacketType.Publish, f.type)
            assertEquals(first and 0x0F, f.flags)
        }
        for (first in listOf(0x30, 0x31, 0x32, 0x33, 0x34, 0x35, 0x3A, 0x3B, 0x3C, 0x3D)) {
            MqttFrames.peekHeader(bufferOf(byteArrayOf(first.toByte(), 0)), ProtocolVersion.V311, 10).ready()
        }
    }

    @Test
    fun truncationCountsOnly() {
        val inHeader = assertIs<Truncation.InFixedHeader>(MqttFrames.truncation(bufferOf(hex("30")), ProtocolVersion.V311))
        assertEquals(1, inHeader.receivedBytes)
        val inLength = assertIs<Truncation.InFixedHeader>(MqttFrames.truncation(bufferOf(hex("30ff")), ProtocolVersion.V311))
        assertEquals(2, inLength.receivedBytes)
        val inPacket = assertIs<Truncation.InPacket>(MqttFrames.truncation(bufferOf(hex("3005 0003 61")), ProtocolVersion.V311))
        assertEquals(PacketType.Publish, inPacket.type)
        assertEquals(7, inPacket.expectedBytes)
        assertEquals(5, inPacket.receivedBytes)
        val malformed = assertIs<Truncation.InFixedHeader>(MqttFrames.truncation(bufferOf(hex("0005")), ProtocolVersion.V311))
        assertEquals(2, malformed.receivedBytes)
    }

    @Test
    fun encodeTotalBytesRefusesPastTheLimit() {
        @OptIn(MqttCodecInternals::class)
        val total = MqttFrames.totalBytes(PacketType.Publish, MqttFrames.MAX_REMAINING_LENGTH.toLong())
        assertEquals(5 + MqttFrames.MAX_REMAINING_LENGTH, total)
        val r =
            assertEncodeRefused<EncodeRefusal.PacketTooLarge> {
                @OptIn(MqttCodecInternals::class)
                MqttFrames.totalBytes(PacketType.Publish, MqttFrames.MAX_REMAINING_LENGTH + 1L)
            }
        assertEquals(MqttFrames.MAX_REMAINING_LENGTH + 1L, r.remainingLength)
    }

    @Test
    fun valuesAndTheirRanges() {
        assertEquals(1, PacketId.of(1).value)
        assertEquals(65535, PacketId.of(65535).value)
        assertEquals(0, assertFailsWith<PacketIdOutOfRange> { PacketId.of(0) }.value)
        assertEquals(65536, assertFailsWith<PacketIdOutOfRange> { PacketId.of(65536) }.value)
        assertEquals(0, KeepAlive.Off.seconds)
        assertEquals(65535, KeepAlive.seconds(65535).seconds)
        val e = assertFailsWith<ValueOutOfRange> { KeepAlive.seconds(65536) }
        assertEquals(ValueOutOfRange.Field.KeepAlive, e.field)
        assertEquals(65536L, e.value)
        assertFailsWith<ValueOutOfRange> { KeepAlive.seconds(-1) }

        val q0 = Delivery.AtMostOnce
        assertEquals(QoS.AtMostOnce, q0.qos)
        assertEquals(false, q0.duplicate)
        assertEquals(q0, q0.redelivered())
        assertEquals("none", q0.fold({ "none" }, { _, _ -> "acked" }))
        val q1 = Delivery.atLeastOnce(PacketId.of(7))
        assertEquals(QoS.AtLeastOnce, q1.qos)
        assertEquals(false, q1.duplicate)
        assertEquals(true, q1.redelivered().duplicate)
        assertEquals(QoS.AtLeastOnce, q1.redelivered().qos)
        assertEquals(7, q1.redelivered().fold({ -1 }, { id, _ -> id.value }))
        val q2 = Delivery.exactlyOnce(PacketId.of(65535))
        assertEquals(QoS.ExactlyOnce, q2.qos)
        assertEquals(65535, q2.fold({ -1 }, { id, qos -> if (qos == QoS.ExactlyOnce) id.value else -2 }))
    }
}

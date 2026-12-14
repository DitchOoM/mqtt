package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.DecodeFailure
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.EncodeRefusal
import com.ditchoom.mqtt.core.InvalidTopic
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.MqttDecodeException
import com.ditchoom.mqtt.core.MqttEncodeException
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.PacketType
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TextProblem
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.core.TopicProblem
import com.ditchoom.mqtt.core.ValueOutOfRange
import com.ditchoom.mqtt.core.WireField
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.fail

class Mqtt5MalformedTest {
    private fun failure(wire: String): DecodeFailure {
        val bytes = hex(wire)
        val decoded =
            try {
                decodeAny(bytes)
            } catch (e: MqttDecodeException) {
                return e.failure
            }
        fail("decoded $wire as $decoded")
    }

    private fun refusal(block: () -> Unit): EncodeRefusal = assertFailsWith<MqttEncodeException> { block() }.refusal

    private val connectHead = "00 04 4d 51 54 54"

    @Test
    fun unknownProperty() {
        assertEquals(0x7F, assertIs<DecodeFailure.UnknownProperty>(failure("40 05 00 01 00 01 7f")).identifier)
        assertIs<DecodeFailure.Malformed>(failure("40 05 00 01 00 01 7f"))
    }

    @Test
    fun propertyNotAllowed() {
        val alias = assertIs<DecodeFailure.PropertyNotAllowed>(failure("82 0a 00 0a 03 23 00 01 00 01 61 00"))
        assertEquals(PacketType.Subscribe, alias.type)
        assertEquals(0x23, alias.identifier)
        val willDelay = assertIs<DecodeFailure.PropertyNotAllowed>(failure("10 13 $connectHead 05 02 00 3c 05 18 00 00 00 01 00 01 63"))
        assertEquals(PacketType.Connect, willDelay.type)
        assertEquals(0x18, willDelay.identifier)
    }

    @Test
    fun duplicateProperty() {
        assertEquals(0x1F, assertIs<DecodeFailure.DuplicateProperty>(failure("40 0a 00 01 00 06 1f 00 00 1f 00 00")).identifier)
        assertEquals(0x0B, assertIs<DecodeFailure.DuplicateProperty>(failure("82 0b 00 0a 04 0b 01 0b 02 00 01 61 00")).identifier)
        // User Property may repeat anywhere; Subscription Identifier may repeat on PUBLISH.
        val ack = assertIs<AckView>(decodeAny(hex("40 0e 00 01 00 0a 26 00 00 00 00 26 00 00 00 00")))
        assertEquals(2, ack.properties.userProperties.size)
        val publish = assertIs<PublishView>(decodeAny(hex("30 09 00 01 61 04 0b 01 0b 02 68")))
        assertEquals(2, publish.properties.subscriptionIdentifiers.size)
        assertEquals(2, publish.properties.subscriptionIdentifiers[1])
    }

    @Test
    fun invalidPropertyValues() {
        fun check(
            wire: String,
            id: Int,
            value: Long,
        ) {
            val f = assertIs<DecodeFailure.InvalidPropertyValue>(failure(wire), wire)
            assertEquals(id, f.identifier, wire)
            assertEquals(value, f.value, wire)
        }
        check("10 11 $connectHead 05 02 00 3c 03 21 00 00 00 01 63", 0x21, 0) // Receive Maximum 0
        check("20 08 00 00 05 27 00 00 00 00", 0x27, 0) // Maximum Packet Size 0
        check("30 07 00 01 61 03 23 00 00", 0x23, 0) // Topic Alias 0
        check("30 06 00 01 61 02 0b 00", 0x0B, 0) // Subscription Identifier 0
        check("30 06 00 01 61 02 01 02", 0x01, 2) // Payload Format 2
        check("20 05 00 00 02 24 02", 0x24, 2) // Maximum QoS 2
    }

    @Test
    fun authenticationAndTopicPresence() {
        assertSame(DecodeFailure.AuthenticationDataWithoutMethod, failure("f0 05 18 03 16 00 00"))
        assertSame(DecodeFailure.TopicNameMissing, failure("30 03 00 00 00"))
    }

    @Test
    fun lengthMismatch() {
        val past = assertIs<DecodeFailure.LengthMismatch>(failure("40 04 00 01 00 05"))
        assertEquals(PacketType.PubAck, past.type)
        assertEquals(WireField.PropertyLength, past.field)
        assertEquals(4, past.declared)
        assertEquals(9, past.consumed)
        // A property that overruns the block is counted against the Property Length itself.
        val overrun = assertIs<DecodeFailure.LengthMismatch>(failure("40 06 00 01 00 02 1f 00"))
        assertEquals(WireField.ReasonString, overrun.field)
        assertEquals(2, overrun.declared)
        assertEquals(3, overrun.consumed)
        // AUTH carries its Property Length whenever it carries a reason (§3.15.2.1).
        val auth = assertIs<DecodeFailure.LengthMismatch>(failure("f0 01 18"))
        assertEquals(PacketType.Auth, auth.type)
        assertEquals(WireField.PropertyLength, auth.field)
        val longer = assertIs<DecodeFailure.LengthMismatch>(failure("20 04 00 00 00 ff"))
        assertEquals(PacketType.ConnAck, longer.type)
        assertEquals(4, longer.declared)
        assertEquals(3, longer.consumed)
        val trailing = assertIs<DecodeFailure.LengthMismatch>(failure("e0 03 00 00 ff"))
        assertEquals(PacketType.Disconnect, trailing.type)
        assertEquals(3, trailing.declared)
        assertEquals(2, trailing.consumed)
        val shortConnAck = assertIs<DecodeFailure.LengthMismatch>(failure("20 02 00 00"))
        assertEquals(PacketType.ConnAck, shortConnAck.type)
    }

    @Test
    fun subscriptionOptions() {
        assertSame(DecodeFailure.InvalidRetainHandling, failure("82 07 00 0a 00 00 01 61 30"))
        assertSame(DecodeFailure.NoLocalOnSharedSubscription, failure("82 10 00 0a 00 00 0a 24 73 68 61 72 65 2f 67 2f 61 04"))
        val reserved = assertIs<DecodeFailure.ReservedBitSet>(failure("82 07 00 0a 00 00 01 61 40"))
        assertEquals(WireField.SubscriptionOptions, reserved.field)
        assertEquals(0x40, reserved.value)
        assertEquals(WireField.SubscriptionOptions, assertIs<DecodeFailure.InvalidQoS>(failure("82 07 00 0a 00 00 01 61 03")).field)
    }

    @Test
    fun reservedBitsQoSAndPacketIds() {
        val connectFlags = assertIs<DecodeFailure.ReservedBitSet>(failure("10 0d $connectHead 05 03 00 3c 00 00 00"))
        assertEquals(WireField.ConnectFlags, connectFlags.field)
        assertEquals(3, connectFlags.value)
        val connAckFlags = assertIs<DecodeFailure.ReservedBitSet>(failure("20 03 02 00 00"))
        assertEquals(WireField.ConnAckFlags, connAckFlags.field)
        assertEquals(WireField.WillQoS, assertIs<DecodeFailure.InvalidQoS>(failure("10 0d $connectHead 05 1e 00 3c 00 00 00")).field)
        assertSame(DecodeFailure.WillFlagsWithoutWill, failure("10 0d $connectHead 05 0a 00 3c 00 00 00"))
        val publishQos3 = assertIs<DecodeFailure.InvalidFlags>(failure("36 06 00 01 61 00 01 00"))
        assertEquals(PacketType.Publish, publishQos3.type)
        assertEquals(6, publishQos3.flags)
        assertEquals(PacketType.PubAck, assertIs<DecodeFailure.ZeroPacketId>(failure("40 02 00 00")).type)
        assertEquals(PacketType.Publish, assertIs<DecodeFailure.ZeroPacketId>(failure("32 06 00 01 61 00 00 00")).type)
        assertEquals(PacketType.Subscribe, assertIs<DecodeFailure.ZeroPacketId>(failure("82 07 00 00 00 00 01 61 00")).type)
        assertEquals(PacketType.PubRel, assertIs<DecodeFailure.InvalidFlags>(failure("60 02 00 01")).type)
    }

    @Test
    fun protocolLevelAndName() {
        assertEquals(4, assertIs<DecodeFailure.UnsupportedProtocolLevel>(failure("10 0c $connectHead 04 02 00 3c 00 00")).level)
        assertSame(DecodeFailure.InvalidProtocolName, failure("10 0d 00 04 4d 51 49 54 05 02 00 3c 00 00 00"))
    }

    @Test
    fun wildcardInResponseTopic() {
        val f = assertIs<DecodeFailure.InvalidText>(failure("30 08 00 01 61 04 08 00 01 23"))
        assertEquals(WireField.ResponseTopic, f.field)
        assertEquals(TextProblem.WildcardInTopicName, f.problem)
        val topic = assertIs<DecodeFailure.InvalidText>(failure("30 04 00 01 2b 00"))
        assertEquals(WireField.TopicName, topic.field)
        assertEquals(TextProblem.WildcardInTopicName, topic.problem)
    }

    @Test
    fun emptyListsAndSessionPresentOnRefusal() {
        assertEquals(PacketType.Subscribe, assertIs<DecodeFailure.EmptyList>(failure("82 03 00 0a 00")).type)
        assertEquals(PacketType.SubAck, assertIs<DecodeFailure.EmptyList>(failure("90 03 00 0a 00")).type)
        assertEquals(PacketType.Unsubscribe, assertIs<DecodeFailure.EmptyList>(failure("a2 03 00 0a 00")).type)
        assertEquals(PacketType.UnsubAck, assertIs<DecodeFailure.EmptyList>(failure("b0 03 00 0a 00")).type)
        assertSame(DecodeFailure.SessionPresentOnRefusal, failure("20 03 01 87 00"))
    }

    @Test
    fun invalidVariableByteIntegerInPropertyLength() {
        assertEquals(
            WireField.PropertyLength,
            assertIs<DecodeFailure.InvalidVariableByteInteger>(failure("40 08 00 01 00 ff ff ff ff 01")).field,
        )
        assertEquals(WireField.PropertyLength, assertIs<DecodeFailure.InvalidVariableByteInteger>(failure("40 05 00 01 00 80 00")).field)
        assertEquals(
            WireField.PropertyLength,
            assertIs<DecodeFailure.InvalidVariableByteInteger>(failure("30 07 00 01 61 80 00 68 69")).field,
        )
    }

    @Test
    fun encodeRefusesEmptyLists() {
        val id = PacketId.of(1)
        assertEquals(PacketType.Subscribe, assertIs<EncodeRefusal.EmptyList>(refusal { Mqtt5Subscribe(id, emptyList()).wireSize() }).type)
        assertEquals(PacketType.SubAck, assertIs<EncodeRefusal.EmptyList>(refusal { Mqtt5SubAck(id, emptyList()).wireSize() }).type)
        assertEquals(
            PacketType.Unsubscribe,
            assertIs<EncodeRefusal.EmptyList>(refusal { Mqtt5Unsubscribe(id, emptyList()).wireSize() }).type,
        )
        assertEquals(PacketType.UnsubAck, assertIs<EncodeRefusal.EmptyList>(refusal { Mqtt5UnsubAck(id, emptyList()).wireSize() }).type)
    }

    @Test
    fun encodeRefusesNoLocalOnShared() {
        val sub =
            Mqtt5Subscribe(
                PacketId.of(1),
                listOf(
                    Mqtt5Subscription(
                        TopicFilter.of("\$share/g/a"),
                        SubscriptionOptions.of(QoS.AtMostOnce).withLocalDelivery(LocalDelivery.NoLocal),
                    ),
                ),
            )
        assertSame(EncodeRefusal.NoLocalOnSharedSubscription, refusal { sub.wireSize() })
        val out = BufferFactory.Default.allocate(64.bytes)
        assertSame(EncodeRefusal.NoLocalOnSharedSubscription, refusal { sub.encodeInto(out) })
        assertEquals(0, out.position())
    }

    @Test
    fun aTopicThatCannotBeSentCannotBeBuilt() {
        assertEquals(TopicProblem.Empty, problemOf(TopicName.parse("")))
        assertEquals(TopicProblem.WildcardInName, problemOf(TopicName.parse("a/#")))
        assertFailsWith<ValueOutOfRange> { PublishTopic.Aliased(TopicAlias.None) }
    }

    @Test
    fun noRoomWritesNothing() {
        fun check(
            size: Int,
            write: (com.ditchoom.buffer.WriteBuffer) -> Unit,
        ) {
            val out = BufferFactory.Default.allocate((size - 1).bytes)
            val r = assertIs<EncodeRefusal.NoRoom>(refusal { write(out) })
            assertEquals(size, r.needed)
            assertEquals(size - 1, r.remaining)
            assertEquals(0, out.position())
        }
        val id = PacketId.of(3)
        val payload = bytesOf("hello")
        check(Mqtt5Publish.wireSize(Delivery.atLeastOnce(id), TopicName.of("a/b"), Mqtt5Samples.fullPublishProperties, 5)) {
            Mqtt5Publish.encodeInto(
                it,
                Delivery.atLeastOnce(id),
                Retain.NotRetained,
                TopicName.of("a/b"),
                Mqtt5Samples.fullPublishProperties,
                payload,
            )
        }
        check(Mqtt5Publish.wireSize(Delivery.AtMostOnce, TopicName.of("a"), PublishProperties.None, 5)) {
            Mqtt5Publish.encodeInto(it, Delivery.AtMostOnce, Retain.NotRetained, TopicName.of("a"), PublishProperties.None, payload)
        }
        check(Mqtt5PubAckKind.PubAck.wireSize(ReasonCode.Success, AckProperties.None)) {
            Mqtt5PubAckKind.PubAck.encodeInto(it, id, ReasonCode.Success, AckProperties.None)
        }
        check(Mqtt5PubRelKind.PubRel.wireSize(ReasonCode.Success, Mqtt5Samples.ackProperties)) {
            Mqtt5PubRelKind.PubRel.encodeInto(it, id, ReasonCode.Success, Mqtt5Samples.ackProperties)
        }
        check(Mqtt5Empty.WIRE_SIZE) { Mqtt5Empty.PingReq.encodeInto(it) }
        for (c in Mqtt5Samples.connects()) check(c.wireSize()) { c.encodeInto(it) }
        val connAck = Mqtt5ConnAck.accepted(com.ditchoom.mqtt.core.SessionPresent.Present, Mqtt5Samples.fullConnAckProperties)
        check(connAck.wireSize()) { connAck.encodeInto(it) }
        val sub = Mqtt5Subscribe(id, Mqtt5Samples.subscriptions())
        check(sub.wireSize()) { sub.encodeInto(it) }
        val disconnect = Mqtt5Disconnect(ReasonCode.ServerMoved, DisconnectProperties.None.withServerReference(TextProperty.Present("x")))
        check(disconnect.wireSize()) { disconnect.encodeInto(it) }
    }

    @Test
    fun buildersRefuseOutOfRangeValues() {
        fun check(
            field: ValueOutOfRange.Field,
            value: Long,
            block: () -> Unit,
        ) {
            val e = assertFailsWith<ValueOutOfRange> { block() }
            assertEquals(field, e.field)
            assertEquals(value, e.value)
        }
        check(ValueOutOfRange.Field.KeepAlive, 65536) { KeepAlive.seconds(65536) }
        check(ValueOutOfRange.Field.TopicAlias, 0) { TopicAlias.of(0) }
        check(ValueOutOfRange.Field.TopicAlias, 65536) { TopicAlias.of(65536) }
        check(ValueOutOfRange.Field.SubscriptionIdentifier, 0) { SubscriptionIdentifier.of(0) }
        check(ValueOutOfRange.Field.SubscriptionIdentifier, 268_435_456) { SubscriptionIdentifier.of(268_435_456) }
        check(ValueOutOfRange.Field.ReceiveMaximum, 0) { ReceiveMaximum.of(0) }
        check(ValueOutOfRange.Field.MaximumPacketSize, 0) { MaximumPacketSize.bytes(0) }
        check(ValueOutOfRange.Field.Interval, -1) { Interval.seconds(-1) }
        check(ValueOutOfRange.Field.Interval, 0x1_0000_0000) { Interval.seconds(0x1_0000_0000) }
        check(ValueOutOfRange.Field.TopicAliasMaximum, 65536) { ConnectProperties.Default.withTopicAliasMaximum(65536) }
        check(ValueOutOfRange.Field.TopicAliasMaximum, -1) { ConnAckProperties.Default.withTopicAliasMaximum(-1) }
    }
}

private fun problemOf(outcome: com.ditchoom.outcome.Outcome<*>): TopicProblem =
    outcome.fold({
        error("accepted")
    }, { (it as InvalidTopic).problem })

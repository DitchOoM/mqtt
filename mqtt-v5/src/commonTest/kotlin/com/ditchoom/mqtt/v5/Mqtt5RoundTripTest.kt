package com.ditchoom.mqtt.v5

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.text.readText
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicFilter
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class Mqtt5RoundTripTest {
    @Test
    fun everySampleIsCanonical() {
        val all = Mqtt5Samples.all()
        assertTrue(all.size > 50, "samples: ${all.size}")
        for (bytes in all) assertCanonical(bytes)
    }

    @Test
    fun connectKeepsEveryField() {
        for (c in Mqtt5Samples.connects()) {
            val d = assertIs<Mqtt5Connect>(decodeAny(encodeAny(c)))
            assertEquals(c.clientId, d.clientId)
            assertEquals(c.keepAlive, d.keepAlive)
            assertEquals(c.sessionPolicy.first, d.sessionPolicy.first)
            assertEquals(c.will::class, d.will::class)
            assertEquals(c.credentials::class, d.credentials::class)
            assertEquals(c.properties.toString(), d.properties.toString().replace("client-first", "client-first"))
        }
        val full =
            Mqtt5Connect(
                "",
            ).withKeepAlive(KeepAlive.Off).withSessionStart(SessionStart.Resume).withProperties(Mqtt5Samples.fullConnectProperties)
        val d = assertIs<Mqtt5Connect>(decodeAny(encodeAny(full)))
        val p = d.properties
        assertEquals(Interval.seconds(3600), p.sessionExpiry)
        assertEquals(ReceiveMaximum.of(20), p.receiveMaximum)
        assertEquals(MaximumPacketSize.bytes(1L shl 20), p.maximumPacketSize)
        assertEquals(10, p.topicAliasMaximum)
        assertEquals(ResponseInformationRequest.Requested, p.responseInformation)
        assertEquals(ProblemInformationRequest.NotRequested, p.problemInformation)
        assertEquals(2, p.userProperties.size)
        assertEquals("2", p.userProperties.value(1))
        val auth = assertIs<Authentication.Method>(p.authentication)
        assertEquals("SCRAM-SHA-1", auth.method)
        assertContentEquals("client-first".encodeToByteArray(), assertIs<BinaryProperty.Present>(auth.data).bytes.remainingBytes())
        assertEquals(SessionPolicy.AlwaysResume, d.sessionPolicy)
        assertEquals(KeepAlive.Off, d.keepAlive)
    }

    @Test
    fun willPropertiesKeepEveryField() {
        val c = Mqtt5Samples.connects().first { (it.will as? Mqtt5Will.Message)?.properties === Mqtt5Samples.fullWillProperties }
        val w = assertIs<Mqtt5Will.Message>(assertIs<Mqtt5Connect>(decodeAny(encodeAny(c))).will)
        assertEquals(QoS.ExactlyOnce, w.qos)
        assertEquals(Retain.NotRetained, w.retain)
        val p = w.properties
        assertEquals(Interval.seconds(5), p.willDelay)
        assertEquals(PayloadFormat.Utf8, p.payloadFormat)
        assertEquals(Interval.seconds(60), p.messageExpiry)
        assertEquals("text/plain", assertIs<TextProperty.Present>(p.contentType).text)
        assertEquals("reply/here", assertIs<TextProperty.Present>(p.responseTopic).text)
        assertContentEquals("corr".encodeToByteArray(), assertIs<BinaryProperty.Present>(p.correlationData).bytes.remainingBytes())
        assertEquals("k", p.userProperties.name(0))
    }

    @Test
    fun passwordOnlyCredentials() {
        val c = Mqtt5Connect("x").withCredentials(Mqtt5Credentials.Password(bytesOf("pw")))
        val d = assertIs<Mqtt5Connect>(decodeAny(encodeAny(c)))
        val pw = assertIs<Mqtt5Credentials.Password>(d.credentials)
        assertContentEquals("pw".encodeToByteArray(), pw.password.remainingBytes())
    }

    @Test
    fun connAckKeepsEveryField() {
        val d =
            assertIs<Mqtt5ConnAck>(decodeAny(encodeAny(Mqtt5ConnAck.accepted(SessionPresent.Present, Mqtt5Samples.fullConnAckProperties))))
        assertEquals(SessionPresent.Present, d.sessionPresent)
        assertSame(ReasonCode.Success, d.reason)
        val p = d.properties
        assertEquals(Interval.seconds(0), p.sessionExpiry)
        assertEquals(ReceiveMaximum.of(100), p.receiveMaximum)
        assertEquals(QoS.AtLeastOnce, p.maximumQoS)
        assertEquals(Availability.NotAvailable, p.retainAvailable)
        assertEquals(MaximumPacketSize.bytes(65536), p.maximumPacketSize)
        assertEquals("auto-1", assertIs<TextProperty.Present>(p.assignedClientIdentifier).text)
        assertEquals(5, p.topicAliasMaximum)
        assertEquals("ok", assertIs<TextProperty.Present>(p.reasonString).text)
        assertEquals("y", p.userProperties.value(0))
        assertEquals(Availability.NotAvailable, p.wildcardSubscriptions)
        assertEquals(Availability.NotAvailable, p.subscriptionIdentifiers)
        assertEquals(Availability.NotAvailable, p.sharedSubscriptions)
        assertEquals(ServerKeepAlive.of(KeepAlive.seconds(30)), p.serverKeepAlive)
        assertEquals("resp/", assertIs<TextProperty.Present>(p.responseInformation).text)
        assertEquals("other:1883", assertIs<TextProperty.Present>(p.serverReference).text)
        assertEquals("SCRAM-SHA-1", assertIs<Authentication.Method>(p.authentication).method)
        val refused = assertIs<Mqtt5ConnAck>(decodeAny(encodeAny(Mqtt5ConnAck.refused(ReasonCode.Banned, ConnAckProperties.Default))))
        assertSame(ReasonCode.Banned, refused.reason)
        assertEquals(SessionPresent.Absent, refused.sessionPresent)
    }

    @Test
    fun publishKeepsEveryField() {
        val payload = ByteArray(300) { it.toByte() }
        val v =
            assertIs<PublishView>(
                decodeAny(
                    publishBytes(
                        Delivery.exactlyOnce(PacketId.of(7)).redelivered(),
                        Retain.Retained,
                        "s/t",
                        Mqtt5Samples.fullPublishProperties,
                        payload,
                    ),
                ),
            )
        assertEquals(QoS.ExactlyOnce, v.delivery.qos)
        assertTrue(v.delivery.duplicate)
        assertEquals(7, v.delivery.fold({ 0 }, { id, _ -> id.value }))
        assertEquals(Retain.Retained, v.retain)
        assertEquals("s/t", v.topic)
        assertContentEquals(payload, v.payload)
        val p = v.properties
        assertEquals(PayloadFormat.Utf8, p.payloadFormat)
        assertEquals(Interval.seconds(120), p.messageExpiry)
        assertEquals(TopicAlias.of(3), p.topicAlias)
        assertEquals("resp/topic", assertIs<TextProperty.Present>(p.responseTopic).text)
        assertContentEquals("cid".encodeToByteArray(), assertIs<BinaryProperty.Present>(p.correlationData).bytes.remainingBytes())
        assertEquals(2, p.userProperties.size)
        assertEquals(2, p.subscriptionIdentifiers.size)
        assertEquals(200_000, p.subscriptionIdentifiers[1])
        assertEquals("application/json", assertIs<TextProperty.Present>(p.contentType).text)
    }

    @Test
    fun publishWithoutPropertiesSharesNone() {
        val v =
            assertIs<PublishView>(
                decodeAny(publishBytes(Delivery.AtMostOnce, Retain.NotRetained, "a", PublishProperties.None, ByteArray(1))),
            )
        assertSame(PublishProperties.None, v.properties)
    }

    @Test
    fun anAliasedPublishRoundTripsAndDecodesWithAnEmptyName() {
        val delivery = Delivery.atLeastOnce(PacketId.of(9))
        val aliased = PublishTopic.Aliased(TopicAlias.of(300))
        val payload = "hi".encodeToByteArray()
        val size = Mqtt5Publish.wireSize(delivery, aliased, PublishProperties.None, payload.size)
        val bytes =
            encoded(size) { Mqtt5Publish.encodeInto(it, delivery, Retain.Retained, aliased, PublishProperties.None, bufferOf(payload)) }
        // On the wire: an empty name (00 00), the packet id, one property (0x23 alias), the payload.
        assertContentEquals(hex("33 0a 00 00 00 09 03 23 01 2c 68 69"), bytes)
        val input = bufferOf(bytes)
        val frame =
            com.ditchoom.mqtt.MqttFrames.peek(input, com.ditchoom.mqtt.ProtocolVersion.V5, 1000).fold({
                it
            }, { error("need $it") })
        val head = Mqtt5Publish.head(input, frame)
        assertEquals(Retain.Retained, head.retain)
        assertEquals(delivery, head.delivery)
        assertEquals(TopicAlias.of(300), head.withTopic(input, { it }, { error("the PUBLISH names no topic") }))
        assertEquals("hi", head.withPayload(input) { it.readText(it.remaining(), Charset.UTF8) })
        // The same bytes through the model the helpers decode into: no topic text, the alias in the properties.
        val view = decodeAny(bytes) as PublishView
        assertEquals("", view.topic)
        assertEquals(TopicAlias.of(300), view.properties.topicAlias)
        assertContentEquals(bytes, encodeAny(view))
        // A name that also carries an alias binds it: the name is sent, so the topic reads back.
        val named =
            PublishTopic.Named(
                com.ditchoom.mqtt.TopicName
                    .of("a/b"),
            )
        val bound = PublishProperties.None.withTopicAlias(TopicAlias.of(5))
        val boundBytes =
            encoded(Mqtt5Publish.wireSize(delivery, named, bound, 0)) {
                Mqtt5Publish.encodeInto(it, delivery, Retain.NotRetained, named, bound, bufferOf(ByteArray(0)))
            }
        val boundInput = bufferOf(boundBytes)
        val boundHead =
            Mqtt5Publish.head(
                boundInput,
                com.ditchoom.mqtt.MqttFrames
                    .peek(
                        boundInput,
                        com.ditchoom.mqtt.ProtocolVersion.V5,
                        1000,
                    ).fold({
                        it
                    }, { error("need $it") }),
            )
        assertEquals("a/b", boundHead.withTopic(boundInput, { error("named") }, { it.toString() }))
        assertEquals(TopicAlias.of(5), boundHead.topicAlias(boundInput))
    }

    @Test
    fun aliasedPublishHasEmptyTopicAndItsAlias() {
        val bytes =
            publishBytes(
                Delivery.AtMostOnce,
                Retain.NotRetained,
                "",
                PublishProperties.None.withTopicAlias(TopicAlias.of(7)),
                "x".encodeToByteArray(),
            )
        val input = bufferOf(bytes)
        val frame =
            com.ditchoom.mqtt.MqttFrames.peek(input, com.ditchoom.mqtt.ProtocolVersion.V5, 1000).fold({
                it
            }, { error("need $it") })
        val head = Mqtt5Publish.head(input, frame)
        assertEquals(0, head.topicLength)
        assertEquals("", head.withTopic(input, { "" }, { it.toString() }))
        assertEquals(TopicAlias.of(7), head.withTopic(input, { it }, { error("named") }))
        assertEquals(TopicAlias.of(7), head.topicAlias(input))
        assertEquals(1, head.payloadLength(input))
        val plain = bufferOf(publishBytes(Delivery.AtMostOnce, Retain.NotRetained, "t", PublishProperties.None, ByteArray(0)))
        val plainFrame =
            com.ditchoom.mqtt.MqttFrames.peek(plain, com.ditchoom.mqtt.ProtocolVersion.V5, 1000).fold({
                it
            }, { error("need $it") })
        assertEquals(TopicAlias.None, Mqtt5Publish.head(plain, plainFrame).topicAlias(plain))
    }

    @Test
    fun acksInTwoThreeAndPropertyForms() {
        val id = PacketId.of(1)
        val two =
            encoded(Mqtt5PubAckKind.PubAck.wireSize(ReasonCode.Success, AckProperties.None)) {
                Mqtt5PubAckKind.PubAck.encodeInto(it, id, ReasonCode.Success, AckProperties.None)
            }
        assertContentEquals(hex("40 02 00 01"), two)
        val three =
            encoded(Mqtt5PubAckKind.PubAck.wireSize(ReasonCode.NoMatchingSubscribers, AckProperties.None)) {
                Mqtt5PubAckKind.PubAck.encodeInto(it, id, ReasonCode.NoMatchingSubscribers, AckProperties.None)
            }
        assertContentEquals(hex("40 03 00 01 10"), three)
        val four =
            encoded(Mqtt5PubAckKind.PubAck.wireSize(ReasonCode.Success, Mqtt5Samples.ackProperties)) {
                Mqtt5PubAckKind.PubAck.encodeInto(it, id, ReasonCode.Success, Mqtt5Samples.ackProperties)
            }
        val view = assertIs<AckView>(assertCanonical(four))
        assertSame(ReasonCode.Success, view.ack.reason)
        assertEquals("why", assertIs<TextProperty.Present>(view.properties.reasonString).text)
        assertEquals("v", view.properties.userProperties.value(0))
        // A 4-byte body with an empty property block is legal and decodes to the 2-byte meaning.
        val explicitEmpty = assertIs<AckView>(decodeAny(hex("40 04 00 01 00 00")))
        assertSame(ReasonCode.Success, explicitEmpty.ack.reason)
        assertSame(AckProperties.None, explicitEmpty.properties)
        val rel = assertIs<RelView>(decodeAny(hex("62 03 00 05 92")))
        assertSame(ReasonCode.PacketIdentifierNotFound, rel.ack.reason)
        assertEquals(5, rel.ack.packetId.value)
        val comp = assertIs<RelView>(decodeAny(hex("70 02 00 05")))
        assertSame(ReasonCode.Success, comp.ack.reason)
        assertEquals(Mqtt5PubRelKind.PubComp, comp.kind)
        val rec = assertIs<AckView>(decodeAny(hex("50 03 00 05 97")))
        assertSame(ReasonCode.QuotaExceeded, rec.ack.reason)
    }

    @Test
    fun subscribeKeepsOptionsAndIdentifier() {
        val subs = Mqtt5Samples.subscriptions()
        val d = assertIs<Mqtt5Subscribe>(decodeAny(encodeAny(Mqtt5Subscribe(PacketId.of(9), subs))))
        assertEquals(subs.size, d.subscriptions.size)
        for (i in subs.indices) {
            assertEquals(subs[i].filter, d.subscriptions[i].filter)
            assertEquals(subs[i].options, d.subscriptions[i].options)
        }
        val o =
            SubscriptionOptions
                .of(
                    QoS.ExactlyOnce,
                ).withLocalDelivery(
                    LocalDelivery.NoLocal,
                ).withRetainAsPublished(RetainAsPublished.Kept)
                .withRetainHandling(RetainHandling.DoNotSend)
        assertEquals(QoS.ExactlyOnce, o.maximumQoS)
        assertEquals(LocalDelivery.NoLocal, o.localDelivery)
        assertEquals(RetainAsPublished.Kept, o.retainAsPublished)
        assertEquals(RetainHandling.DoNotSend, o.retainHandling)
        assertEquals(0b10_1110, o.raw)
        val withId =
            Mqtt5Subscribe(PacketId.of(9), listOf(Mqtt5Subscription(TopicFilter.of("a"), SubscriptionOptions.of(QoS.AtMostOnce))))
                .withProperties(SubscribeProperties.None.withSubscriptionIdentifier(SubscriptionIdentifier.of(42)))
        val decoded = assertIs<Mqtt5Subscribe>(decodeAny(encodeAny(withId)))
        assertEquals(SubscriptionIdentifier.of(42), decoded.properties.subscriptionIdentifier)
        val plain =
            assertIs<Mqtt5Subscribe>(
                decodeAny(
                    encodeAny(
                        Mqtt5Subscribe(
                            PacketId.of(9),
                            listOf(Mqtt5Subscription(TopicFilter.of("a"), SubscriptionOptions.of(QoS.AtMostOnce))),
                        ),
                    ),
                ),
            )
        assertSame(SubscribeProperties.None, plain.properties)
    }

    @Test
    fun subAckUnsubscribeUnsubAck() {
        val s =
            assertIs<Mqtt5SubAck>(
                decodeAny(
                    encodeAny(Mqtt5SubAck(PacketId.of(3), listOf(ReasonCode.GrantedQoS1, ReasonCode.WildcardSubscriptionsNotSupported))),
                ),
            )
        assertEquals(listOf<SubAckReason>(ReasonCode.GrantedQoS1, ReasonCode.WildcardSubscriptionsNotSupported), s.reasons)
        assertSame(AckProperties.None, s.properties)
        val u =
            assertIs<Mqtt5Unsubscribe>(
                decodeAny(
                    encodeAny(
                        Mqtt5Unsubscribe(PacketId.of(3), listOf(TopicFilter.of("a/b"))).withUserProperties(UserProperties.of("z", "")),
                    ),
                ),
            )
        assertEquals(listOf("a/b"), u.filters.map { it.toString() })
        assertEquals("", u.userProperties.value(0))
        val ua =
            assertIs<Mqtt5UnsubAck>(
                decodeAny(
                    encodeAny(
                        Mqtt5UnsubAck(PacketId.of(3), listOf(ReasonCode.NoSubscriptionExisted)).withProperties(Mqtt5Samples.ackProperties),
                    ),
                ),
            )
        assertEquals(listOf<UnsubAckReason>(ReasonCode.NoSubscriptionExisted), ua.reasons)
        assertEquals("why", assertIs<TextProperty.Present>(ua.properties.reasonString).text)
    }

    @Test
    fun disconnectForms() {
        assertSame(Mqtt5Disconnect.Normal, decodeAny(hex("e0 00")))
        val reasonOnly = assertIs<Mqtt5Disconnect>(decodeAny(hex("e0 01 04")))
        assertSame(ReasonCode.DisconnectWithWillMessage, reasonOnly.reason)
        assertSame(DisconnectProperties.None, reasonOnly.properties)
        // A reason of 0x00 with an empty property block is the long form of Normal.
        assertSame(Mqtt5Disconnect.Normal, decodeAny(hex("e0 02 00 00")))
        assertSame(Mqtt5Disconnect.Normal, decodeAny(hex("e0 01 00")))
        val withProps =
            Mqtt5Disconnect(
                ReasonCode.SessionTakenOver,
                DisconnectProperties.None
                    .withSessionExpiry(
                        Interval.seconds(1),
                    ).withServerReference(TextProperty.Present("s"))
                    .withReasonString(TextProperty.Present("r")),
            )
        val d = assertIs<Mqtt5Disconnect>(decodeAny(encodeAny(withProps)))
        assertSame(ReasonCode.SessionTakenOver, d.reason)
        assertEquals(Interval.seconds(1), d.properties.sessionExpiry)
        assertEquals("s", assertIs<TextProperty.Present>(d.properties.serverReference).text)
        assertEquals("r", assertIs<TextProperty.Present>(d.properties.reasonString).text)
    }

    @Test
    fun authForms() {
        assertSame(AuthProperties.None, assertIs<Mqtt5Auth>(decodeAny(hex("f0 02 18 00"))).properties)
        val empty = assertIs<Mqtt5Auth>(decodeAny(hex("f0 00")))
        assertSame(ReasonCode.Success, empty.reason)
        assertSame(AuthProperties.None, empty.properties)
        val cont =
            Mqtt5Auth(
                ReasonCode.ContinueAuthentication,
                AuthProperties.None.withAuthentication(Authentication.Method("M", BinaryProperty.Present(bytesOf("d")))),
            )
        val d = assertIs<Mqtt5Auth>(decodeAny(encodeAny(cont)))
        assertSame(ReasonCode.ContinueAuthentication, d.reason)
        val m = assertIs<Authentication.Method>(d.properties.authentication)
        assertEquals("M", m.method)
        assertContentEquals("d".encodeToByteArray(), assertIs<BinaryProperty.Present>(m.data).bytes.remainingBytes())
        val methodOnly = AuthProperties.None.withAuthentication(Authentication.Method("M", BinaryProperty.Absent))
        val d2 = assertIs<Mqtt5Auth>(decodeAny(encodeAny(Mqtt5Auth(ReasonCode.ReAuthenticate, methodOnly))))
        assertSame(BinaryProperty.Absent, assertIs<Authentication.Method>(d2.properties.authentication).data)
    }

    @Test
    fun pings() {
        assertSame(Mqtt5Empty.PingReq, decodeAny(hex("c0 00")))
        assertSame(Mqtt5Empty.PingResp, decodeAny(hex("d0 00")))
    }

    @Test
    fun defaultsAreOmittedSoExplicitDefaultsDecodeToThem() {
        // CONNECT with Receive Maximum 65535 written explicitly: decodes to the default, re-encodes shorter.
        val explicit = hex("10 11 00 04 4d 51 54 54 05 02 00 3c 03 21 ff ff 00 01 63")
        val d = assertIs<Mqtt5Connect>(decodeAny(explicit))
        assertEquals(ReceiveMaximum.Default, d.properties.receiveMaximum)
        assertContentEquals(hex("10 0e 00 04 4d 51 54 54 05 02 00 3c 00 00 01 63"), encodeAny(d))
    }
}

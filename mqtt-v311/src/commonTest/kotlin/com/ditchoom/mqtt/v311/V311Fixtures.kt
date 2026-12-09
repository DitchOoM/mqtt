package com.ditchoom.mqtt.v311

import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.KeepAlive
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.QoS
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.SessionPresent
import com.ditchoom.mqtt.core.SessionStart
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName

/** Every 3.1.1 packet shape worth a round trip, built by the encoders. */
object V311Fixtures {
    private fun payload(n: Int) = bufferOf(ByteArray(n) { (it * 31 + 7).toByte() })

    private fun publish(
        delivery: Delivery,
        retain: Retain,
        topic: TopicName,
        payloadBytes: Int,
    ): ByteArray {
        val p = payload(payloadBytes)
        return encoded(Mqtt311Publish.wireSize(delivery, topic, payloadBytes)) { Mqtt311Publish.encodeInto(it, delivery, retain, topic, p) }
    }

    private fun connect(c: Mqtt311Connect): ByteArray = encoded(c.wireSize()) { c.encodeInto(it) }

    fun all(): List<Pair<String, ByteArray>> {
        val out = ArrayList<Pair<String, ByteArray>>()
        val wills =
            listOf(
                Mqtt311Will.None,
                Mqtt311Will.Message(TopicName.of("will/t"), payload(0), QoS.AtMostOnce, Retain.NotRetained),
                Mqtt311Will.Message(TopicName.of("will/é"), payload(5), QoS.AtLeastOnce, Retain.Retained),
                Mqtt311Will.Message(TopicName.of("w"), payload(3), QoS.ExactlyOnce, Retain.NotRetained),
            )
        val credentials =
            listOf(
                Mqtt311Credentials.None,
                Mqtt311Credentials.Username("user"),
                Mqtt311Credentials.UsernameAndPassword("user", payload(8)),
                Mqtt311Credentials.UsernameAndPassword("", payload(0)),
            )
        for ((wi, w) in wills.withIndex()) {
            for ((ci, c) in credentials.withIndex()) {
                for (s in SessionStart.entries) {
                    out +=
                        "connect w$wi c$ci $s" to
                        connect(
                            Mqtt311Connect("client-$wi$ci").withWill(w).withCredentials(c).withSessionStart(s).withKeepAlive(
                                KeepAlive.seconds(
                                    wi * 1000 + ci,
                                ),
                            ),
                        )
                }
            }
        }
        out += "connect empty id" to connect(Mqtt311Connect("").withKeepAlive(KeepAlive.Off))
        out += "connack accepted" to encoded(4) { Mqtt311ConnAck.accepted(SessionPresent.Absent).encodeInto(it) }
        out += "connack accepted session" to encoded(4) { Mqtt311ConnAck.accepted(SessionPresent.Present).encodeInto(it) }
        for (code in listOf(
            ConnectReturnCode.UnacceptableProtocolVersion,
            ConnectReturnCode.IdentifierRejected,
            ConnectReturnCode.ServerUnavailable,
            ConnectReturnCode.BadUsernameOrPassword,
            ConnectReturnCode.NotAuthorized,
            ConnectReturnCode.of(6) as ConnectReturnCode.Refusal,
            ConnectReturnCode.of(255) as ConnectReturnCode.Refusal,
        )) {
            out += "connack refused ${code.raw}" to encoded(4) { Mqtt311ConnAck.refused(code).encodeInto(it) }
        }
        val id = PacketId.of(10)
        val deliveries =
            listOf(
                Delivery.AtMostOnce,
                Delivery.atLeastOnce(id),
                Delivery.atLeastOnce(PacketId.of(65535)).redelivered(),
                Delivery.exactlyOnce(PacketId.of(1)),
                Delivery.exactlyOnce(id).redelivered(),
            )
        for ((di, d) in deliveries.withIndex()) {
            for (r in Retain.entries) {
                out += "publish d$di $r" to publish(d, r, TopicName.of("a/b"), 16)
            }
        }
        out += "publish empty payload" to publish(Delivery.AtMostOnce, Retain.NotRetained, TopicName.of("t"), 0)
        out += "publish 2-byte length" to publish(Delivery.atLeastOnce(id), Retain.NotRetained, TopicName.of("sensors/1"), 300)
        out += "publish 3-byte length" to publish(Delivery.exactlyOnce(id), Retain.Retained, TopicName.of("big"), 20_000)
        out += "publish utf8 topic" to publish(Delivery.AtMostOnce, Retain.NotRetained, TopicName.of("日本/😀"), 4)
        for (ack in Mqtt311Ack.entries) {
            out += "ack $ack" to encoded(4) { ack.encodeInto(it, PacketId.of(0x1234)) }
            out += "ack $ack max" to encoded(4) { ack.encodeInto(it, PacketId.of(65535)) }
        }
        out +=
            "subscribe one" to
            Mqtt311Subscribe(id, listOf(Mqtt311Subscription(TopicFilter.of("a/b"), QoS.AtLeastOnce))).let { p ->
                encoded(p.wireSize()) { p.encodeInto(it) }
            }
        out += "subscribe many" to
            Mqtt311Subscribe(
                PacketId.of(2),
                listOf(
                    Mqtt311Subscription(TopicFilter.of("#"), QoS.AtMostOnce),
                    Mqtt311Subscription(TopicFilter.of("+/+/x"), QoS.AtLeastOnce),
                    Mqtt311Subscription(TopicFilter.of("a/é"), QoS.ExactlyOnce),
                ),
            ).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
        out +=
            "suback one" to Mqtt311SubAck(id, listOf(SubAckReturnCode.GrantedQoS1)).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
        out += "suback many" to
            Mqtt311SubAck(
                id,
                listOf(SubAckReturnCode.GrantedQoS0, SubAckReturnCode.GrantedQoS2, SubAckReturnCode.Failure, SubAckReturnCode.of(0x42)),
            ).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
        out +=
            "unsubscribe one" to
            Mqtt311Unsubscribe(id, listOf(TopicFilter.of("a/b"))).let { p -> encoded(p.wireSize()) { p.encodeInto(it) } }
        out +=
            "unsubscribe many" to
            Mqtt311Unsubscribe(PacketId.of(300), listOf(TopicFilter.of("a/b"), TopicFilter.of("c/+"), TopicFilter.of("#"))).let { p ->
                encoded(p.wireSize()) { p.encodeInto(it) }
            }
        for (e in Mqtt311Empty.entries) out += "empty $e" to encoded(2) { e.encodeInto(it) }
        return out
    }
}

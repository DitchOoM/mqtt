package com.ditchoom.mqtt.conformance

import com.ditchoom.sansio.testkit.conformance.Case

/**
 * MQTT 3.1.1 packets as a server or client must read them: what each statement of the control packets' sections requires
 * a receiver to accept or to close the connection over. Vectors are the specification's own examples and the malformed
 * forms of each rule.
 */
internal class Mqtt311DecodeTable : DecodeTable(v5 = false, name = "mqtt311-decode") {
    private fun connect(
        flags: String,
        rest: String,
        level: String = "04",
        name: String = "00044d515454",
    ): String {
        val body = (name + level + flags + rest).replace(" ", "")
        return "10" + remainingLength(body.length / 2) + body
    }

    override val cases: List<Case<Events>> =
        listOf(
            // 3.1 CONNECT
            ok("§3.1.2.1", "protocol name MQTT is accepted", connect("02", "003c 0001 61"), "Connect"),
            refused("MQTT-3.1.2-1", "protocol name MQTX", "100c 00044d515458 0402003c 000161", "InvalidProtocolName"),
            refused("MQTT-3.1.2-1", "protocol name MQIsdp (3.1)", "100e 00064d5149736470 0302003c 0000", "InvalidProtocolName"),
            refused(
                "MQTT-3.1.2-2",
                "protocol level 5 on a 3.1.1 connection",
                connect("02", "003c 0001 61", level = "05"),
                "UnsupportedProtocolLevel(5)",
            ),
            refused("MQTT-3.1.2-2", "protocol level 3", connect("02", "003c 0001 61", level = "03"), "UnsupportedProtocolLevel(3)"),
            refused("MQTT-3.1.2-3", "reserved connect flag bit set", connect("03", "003c 0001 61"), "ReservedBitSet(ConnectFlags, 3)"),
            ok("§3.1.2.4", "clean session off with a client id", connect("00", "003c 0001 61"), "Connect"),
            refused("MQTT-3.1.2-13", "will flag 0 with will QoS set", connect("0a", "003c 0001 61"), "WillFlagsWithoutWill"),
            refused("MQTT-3.1.2-13", "will flag 0 with will QoS 1", connect("0a", "003c 0001 61"), "WillFlagsWithoutWill"),
            refused("MQTT-3.1.2-15", "will flag 0 with will retain", connect("22", "003c 0001 61"), "WillFlagsWithoutWill"),
            refused("MQTT-3.1.2-14", "will QoS 3", connect("1e", "003c 0001 61 0001 77 0000"), "InvalidQoS(WillQoS)"),
            ok("MQTT-3.1.2-9", "will topic and will message present", connect("0e", "003c 0001 61 0001 77 0001 78"), "Connect"),
            refused("MQTT-3.1.2-22", "password flag without a user name", connect("42", "003c 0001 61 0001 70"), "PasswordWithoutUsername"),
            ok("§3.1.2.10", "keep alive 0 is accepted", connect("02", "0000 0001 61"), "Connect"),
            ok("§3.1.3.1", "zero length client id with clean session", connect("02", "003c 0000"), "Connect"),
            refused("MQTT-3.1.3-4", "client id that is not UTF-8", connect("02", "003c 0001 c0"), "InvalidText(ClientId, IllFormed)"),
            refused(
                "MQTT-3.1.3-10",
                "will topic with a wildcard",
                connect("06", "003c 0001 61 0001 23 0000"),
                "InvalidText(WillTopic, WildcardInTopicName)",
            ),
            refused("MQTT-3.1.3-10", "empty will topic", connect("06", "003c 0001 61 0000 0000"), "InvalidText(WillTopic, Empty)"),
            // fields present or absent as the flags say (3.1.2-11, -18 to -21), and the UTF-8 of every text field
            refused(
                "MQTT-3.1.2-11",
                "will flag 0 with a will topic present",
                connect("02", "003c 0001 61 0001 77"),
                "LengthMismatch(Connect, Password, declared=16, consumed=13)",
            ),
            refused(
                "MQTT-3.1.2-18",
                "user name flag 0 with a user name present",
                connect("02", "003c 0001 61 0001 75"),
                "LengthMismatch(Connect, Password, declared=16, consumed=13)",
            ),
            refused(
                "MQTT-3.1.2-19",
                "user name flag 1 with no user name",
                connect("82", "003c 0001 61"),
                "LengthMismatch(Connect, Username, declared=13, consumed=15)",
            ),
            refused(
                "MQTT-3.1.2-20",
                "password flag 0 with a password present",
                connect("82", "003c 0001 61 0001 75 0001 70"),
                "LengthMismatch(Connect, Password, declared=19, consumed=16)",
            ),
            refused(
                "MQTT-3.1.2-21",
                "password flag 1 with no password",
                connect("c2", "003c 0001 61 0001 75"),
                "LengthMismatch(Connect, Password, declared=16, consumed=18)",
            ),
            refused(
                "MQTT-3.1.3-11",
                "user name that is not UTF-8",
                connect("82", "003c 0001 61 0001 c0"),
                "InvalidText(Username, IllFormed)",
            ),
            ok(
                "§3.9.3",
                "SUBACK reserved return code 3 is passed on: the rule binds the sender, the receiver does not refuse it",
                "9003 000a 03",
                "SubAck",
            ),
            // 3.2 CONNACK
            ok("§3.2.2.2", "session present 0, accepted", "2002 0000", "ConnAck"),
            ok("§3.2.2.2", "session present 1, accepted", "2002 0100", "ConnAck"),
            ok("§3.2.2.3", "refused with not authorized", "2002 0005", "ConnAck"),
            refused("MQTT-3.2.2-4", "session present with a refusal", "2002 0105", "SessionPresentOnRefusal"),
            refused("§3.2.2.2", "reserved bit of the acknowledge flags", "2002 0200", "ReservedBitSet(ConnAckFlags, 2)"),
            // 3.3 PUBLISH
            ok("MQTT-3.3.2-1", "QoS 0 topic name and payload", "3007 0003 612f62 6869", "Publish"),
            ok("§3.3.2.2", "QoS 1 with a packet id", "3208 0003 612f62 0001 68", "Publish"),
            ok("§3.3.1", "retain flag set", "3105 0003 612f62", "Publish"),
            refused("MQTT-3.3.1-4", "both QoS bits set", "3605 0003 612f62", "InvalidFlags(Publish, 6)"),
            refused("MQTT-3.3.2-2", "topic name with a plus", "3003 0001 2b", "InvalidText(TopicName, WildcardInTopicName)"),
            refused("MQTT-3.3.2-2", "topic name with a hash", "3003 0001 23", "InvalidText(TopicName, WildcardInTopicName)"),
            refused("MQTT-1.5.3-2", "topic name with a null character", "3003 0001 00", "InvalidText(TopicName, NullCharacter)"),
            refused("MQTT-4.7.3-1", "empty topic name", "3002 0000", "InvalidText(TopicName, Empty)"),
            refused("MQTT-2.3.1-1", "QoS 1 with packet id 0", "3207 0003 612f62 0000", "ZeroPacketId(Publish)"),
            refused(
                "MQTT-3.3.2-1",
                "topic length runs past the packet",
                "3004 0005 6162",
                "LengthMismatch(Publish, PacketIdentifier, declared=4, consumed=7)",
            ),
            // 3.4 to 3.7 acknowledgements
            ok("§3.4", "PUBACK", "4002 0001", "PubAck"),
            ok("§3.5", "PUBREC", "5002 0001", "PubRec"),
            ok("§3.6", "PUBREL", "6202 0001", "PubRel"),
            ok("§3.7", "PUBCOMP", "7002 0001", "PubComp"),
            refused("MQTT-2.3.1-6", "PUBACK with packet id 0", "4002 0000", "ZeroPacketId(PubAck)"),
            refused("MQTT-2.3.1-6", "PUBREC with packet id 0", "5002 0000", "ZeroPacketId(PubRec)"),
            refused("MQTT-2.3.1-6", "PUBREL with packet id 0", "6202 0000", "ZeroPacketId(PubRel)"),
            refused("MQTT-2.3.1-6", "PUBCOMP with packet id 0", "7002 0000", "ZeroPacketId(PubComp)"),
            refused(
                "§3.4.1",
                "PUBACK one byte longer than 2",
                "4003 000102",
                "LengthMismatch(PubAck, PacketIdentifier, declared=3, consumed=2)",
            ),
            refused(
                "§3.4.1",
                "PUBACK one byte shorter than 2",
                "4001 00",
                "LengthMismatch(PubAck, PacketIdentifier, declared=1, consumed=2)",
            ),
            // 3.8 SUBSCRIBE
            ok("MQTT-3.8.3-1", "SUBSCRIBE one filter at QoS 1", "8206 000a 0001 61 01", "Subscribe"),
            ok("MQTT-3.8.3-1", "two filters", "820c 000a 0001 61 00 0003 612f23 02", "Subscribe"),
            refused("MQTT-3.8.3-3", "SUBSCRIBE no filters", "8202 000a", "EmptyList(Subscribe)"),
            refused("§3.8.3.2", "requested QoS 3", "8206 000a 0001 61 03", "InvalidQoS(SubscriptionOptions)"),
            refused(
                "§3.8.3.2",
                "reserved bits of the requested QoS byte",
                "8206 000a 0001 61 04",
                "ReservedBitSet(SubscriptionOptions, 4)",
            ),
            refused("MQTT-4.7.3-1", "empty filter", "8205 000a 0000 00", "InvalidText(TopicFilter, Empty)"),
            refused(
                "MQTT-4.7.1-2",
                "multi-level wildcard not last",
                "8208 000a 0003 232f61 00",
                "InvalidText(TopicFilter, MisplacedWildcard)",
            ),
            refused("MQTT-4.7.1-3", "wildcard joined to a level", "8207 000a 0002 6123 00", "InvalidText(TopicFilter, MisplacedWildcard)"),
            refused("MQTT-2.3.1-1", "SUBSCRIBE packet id 0", "8206 0000 0001 61 00", "ZeroPacketId(Subscribe)"),
            // 3.9 SUBACK
            ok("MQTT-3.9.3-1", "granted QoS 0 1 2 and failure", "9006 000a 00 01 02 80", "SubAck"),
            refused("§3.9.3", "no return codes", "9002 000a", "EmptyList(SubAck)"),
            // 3.10 UNSUBSCRIBE
            ok("MQTT-3.10.3-1", "UNSUBSCRIBE one filter", "a205 000a 0001 61", "Unsubscribe"),
            refused("MQTT-3.10.3-2", "UNSUBSCRIBE no filters", "a202 000a", "EmptyList(Unsubscribe)"),
            refused("MQTT-2.3.1-1", "UNSUBSCRIBE packet id 0", "a205 0000 0001 61", "ZeroPacketId(Unsubscribe)"),
            ok("§3.11", "UNSUBACK", "b002 000a", "UnsubAck"),
            // 3.12 to 3.14
            ok("§3.12", "PINGREQ", "c000", "PingReq"),
            ok("§3.13", "PINGRESP", "d000", "PingResp"),
            ok("§3.14", "DISCONNECT", "e000", "Disconnect"),
            refused("§3.12.1", "PINGREQ with a body", "c001 00", "LengthMismatch(PingReq, RemainingLength, declared=1, consumed=0)"),
            // streams: every packet is read whole, then the next
            ok("§2.2", "three packets in one stream", "c000 d000 4002 0001", "PingReq", "PingResp", "PubAck"),
        )
}

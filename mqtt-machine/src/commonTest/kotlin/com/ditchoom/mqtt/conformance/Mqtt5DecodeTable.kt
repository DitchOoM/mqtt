package com.ditchoom.mqtt.conformance

import com.ditchoom.sansio.testkit.conformance.Case

/**
 * MQTT 5.0 packets as a receiver must read them: the property rules (identifiers each packet may carry, the ones that
 * may not repeat, value ranges), the reason-code and flag rules, and the malformed forms of each. Vectors are written
 * from the specification's own tables.
 */
internal class Mqtt5DecodeTable : DecodeTable(v5 = true, name = "mqtt5-decode") {
    private fun connect(
        flags: String,
        rest: String,
        props: String = "00",
        level: String = "05",
        name: String = "00044d515454",
    ): String {
        val body = (name + level + flags + rest.replace(" ", "").let { "003c$props$it" }).replace(" ", "")
        return "10" + remainingLength(body.length / 2) + body
    }

    override val cases: List<Case<Events>> =
        listOf(
            // 3.1 CONNECT
            ok("§3.1.2.1", "protocol name MQTT is accepted", connect("02", "0001 61"), "Connect"),
            refused("MQTT-3.1.2-1", "protocol name MQIT", "100d 00044d514954 05 02 003c 00 0000", "InvalidProtocolName"),
            refused(
                "MQTT-3.1.2-2",
                "protocol level 4 on a 5.0 connection",
                connect("02", "0000", level = "04", props = ""),
                "UnsupportedProtocolLevel(4)",
            ),
            refused("MQTT-3.1.2-3", "reserved connect flag bit set", connect("03", "0000"), "ReservedBitSet(ConnectFlags, 3)"),
            refused("MQTT-3.1.2-11", "will flag 0 with will QoS set", connect("0a", "0000"), "WillFlagsWithoutWill"),
            refused("MQTT-3.1.2-13", "will flag 0 with will retain", connect("22", "0000"), "WillFlagsWithoutWill"),
            refused("MQTT-3.1.2-12", "will QoS 3", connect("1e", "0000"), "InvalidQoS(WillQoS)"),
            ok("MQTT-3.1.2-19", "user name and password present", connect("c2", "0001 61 0001 75 0001 70"), "Connect"),
            ok(
                "§3.1.2.8",
                "password flag requires a user name in 3.1.1 only; 5.0 allows a user name alone",
                connect("82", "0001 61 0001 75"),
                "Connect",
            ),
            ok(
                "MQTT-3.1.2-9",
                "will with properties, will delay interval",
                connect("06", "0001 61 05 18 00000001 0001 77 0001 78"),
                "Connect",
            ),
            refused(
                "§3.1.2.11",
                "will delay interval is not a CONNECT property",
                "1013 00044d515454 05 02 003c 05 18 00000001 000163",
                "PropertyNotAllowed(Connect, 24)",
            ),
            refused(
                "§3.1.2.11.10",
                "CONNECT authentication data without a method",
                connect("02", "0000", props = "0316 0000".replace(" ", "")),
                "AuthenticationDataWithoutMethod",
            ),
            refused("§3.1.2.11.3", "receive maximum 0", connect("02", "0001 63", props = "03210000"), "InvalidPropertyValue(33, 0)"),
            refused(
                "§3.1.2.11.4",
                "CONNECT maximum packet size 0",
                connect("02", "0001 63", props = "05270000 0000".replace(" ", "")),
                "InvalidPropertyValue(39, 0)",
            ),
            refused(
                "§3.1.2.11.7",
                "request problem information 2",
                connect("02", "0001 63", props = "0217 02".replace(" ", "")),
                "InvalidPropertyValue(23, 2)",
            ),
            refused(
                "§3.1.2.11.6",
                "request response information 2",
                connect("02", "0001 63", props = "0219 02".replace(" ", "")),
                "InvalidPropertyValue(25, 2)",
            ),
            refused(
                "§3.1.2.11.2",
                "session expiry interval twice",
                connect("02", "0001 63", props = "0a1100000001 1100000001".replace(" ", "")),
                "DuplicateProperty(17)",
            ),
            refused(
                "§2.2.2.2",
                "unknown property identifier 0x7f",
                connect("02", "0001 63", props = "027f00"),
                "UnknownProperty(127)",
            ),
            refused("MQTT-3.1.3-4", "client id that is not UTF-8", connect("02", "0001 c0"), "InvalidText(ClientId, IllFormed)"),
            refused(
                "MQTT-3.1.3-11",
                "will topic that is not UTF-8",
                connect("06", "0001 61 00 0001 c0 0000"),
                "InvalidText(WillTopic, IllFormed)",
            ),
            refused("MQTT-3.1.3-12", "user name that is not UTF-8", connect("82", "0001 61 0001 c0"), "InvalidText(Username, IllFormed)"),
            refused(
                "MQTT-3.1.2-16",
                "user name flag 0 with a user name present",
                connect("02", "0001 61 0001 75"),
                "LengthMismatch(Connect, Password, declared=17, consumed=14)",
            ),
            refused(
                "MQTT-3.1.2-17",
                "user name flag 1 with no user name",
                connect("82", "0001 61"),
                "LengthMismatch(Connect, Username, declared=14, consumed=16)",
            ),
            refused(
                "MQTT-3.1.2-18",
                "password flag 0 with a password present",
                connect("82", "0001 61 0001 75 0001 70"),
                "LengthMismatch(Connect, Password, declared=20, consumed=17)",
            ),
            refused(
                "MQTT-3.1.2-19",
                "password flag 1 with no password",
                connect("c2", "0001 61 0001 75"),
                "LengthMismatch(Connect, Password, declared=17, consumed=19)",
            ),
            refused("MQTT-3.3.2-1", "topic name that is not UTF-8", "3006 0001 c0 00 6869", "InvalidText(TopicName, IllFormed)"),
            refused(
                "MQTT-3.3.2-13",
                "response topic that is not UTF-8",
                "3008 0001 61 04 08 0001 c0",
                "InvalidText(ResponseTopic, IllFormed)",
            ),
            refused("MQTT-3.3.2-19", "content type that is not UTF-8", "3008 0001 61 04 03 0001 c0", "InvalidText(ContentType, IllFormed)"),
            // 3.2 CONNACK
            ok("§3.2.2.1", "success with no properties", "2003 0000 00", "ConnAck"),
            ok("§3.2.2.1", "session present 1", "2003 0100 00", "ConnAck"),
            refused("MQTT-3.2.2-6", "session present with a refusal", "2003 0187 00", "SessionPresentOnRefusal"),
            refused("MQTT-3.2.2-1", "reserved bit of the acknowledge flags", "2003 0200 00", "ReservedBitSet(ConnAckFlags, 2)"),
            refused("§3.2.2.3.4", "maximum QoS 2 is not a property value", "2005 0000 02 24 02", "InvalidPropertyValue(36, 2)"),
            refused("§3.1.2.11.4", "maximum packet size 0", "2008 0000 05 27 00000000", "InvalidPropertyValue(39, 0)"),
            refused(
                "§3.2.2",
                "ConnAck one byte longer than its fields",
                "2004 0000 00 ff",
                "LengthMismatch(ConnAck, PropertyLength, declared=4, consumed=3)",
            ),
            // 3.3 PUBLISH
            ok("§3.3.2.1", "QoS 0 topic, no properties", "3006 0001 61 00 6869", "Publish"),
            ok("§3.3.2.3.4", "QoS 1 with a packet id and a topic alias", "3209 0001 61 0001 03 23 0001 68", "Publish"),
            ok("§3.3.2.3.8", "two subscription identifiers on a PUBLISH", "3009 0001 61 04 0b01 0b02 68", "Publish"),
            ok("§3.3.2.3.7", "user properties may repeat", "3012 0001 61 0e 26 0001 61 0001 62 26 0001 63 0001 64", "Publish"),
            refused("MQTT-3.3.1-4", "both QoS bits set", "3606 0001 61 00 0001 00", "InvalidFlags(Publish, 6)"),
            refused("MQTT-3.3.2-2", "topic name with a plus", "3004 0001 2b 00", "InvalidText(TopicName, WildcardInTopicName)"),
            refused("MQTT-3.3.2-8", "topic alias 0", "3007 0001 61 03 23 0000", "InvalidPropertyValue(35, 0)"),
            refused(
                "MQTT-3.3.2-14",
                "response topic with a wildcard",
                "3008 0001 61 04 08 0001 23",
                "InvalidText(ResponseTopic, WildcardInTopicName)",
            ),
            refused("§3.3.2.3.8", "subscription identifier 0", "3006 0001 61 02 0b00", "InvalidPropertyValue(11, 0)"),
            refused("§3.3.2.3.2", "payload format indicator 2", "3006 0001 61 02 0102", "InvalidPropertyValue(1, 2)"),
            refused(
                "§3.3.2.3.3",
                "message expiry interval twice",
                "300e 0001 61 0a 0200000001 0200000001".replace(" ", ""),
                "DuplicateProperty(2)",
            ),
            refused("§3.3.2.3.4", "topic alias twice", "300a 0001 61 06 230001 230002".replace(" ", ""), "DuplicateProperty(35)"),
            refused("§3.3.2.1", "empty topic name and no alias", "3003 0000 00", "TopicNameMissing"),
            refused("MQTT-2.2.1-3", "QoS 1 with packet id 0", "3206 0001 61 00 0000", "ZeroPacketId(Publish)"),
            refused(
                "§2.2.2.1",
                "property length is a malformed varint",
                "3007 0001 61 80 00 6869",
                "InvalidVariableByteInteger(PropertyLength)",
            ),
            // 3.4 to 3.7
            ok("§3.4.2", "PUBACK, packet id only (success)", "4002 0001", "PubAck"),
            ok("§3.4.2", "PUBACK with reason code only", "4003 0001 10", "PubAck"),
            ok("§3.4.2", "PUBACK with reason code and empty properties", "4004 0001 10 00", "PubAck"),
            ok("§3.5.2", "PUBREC", "5002 0001", "PubRec"),
            ok("§3.6.2", "PUBREL, packet identifier not found", "6204 0001 92 00", "PubRel"),
            ok("§3.7.2", "PUBCOMP", "7002 0001", "PubComp"),
            ok("§3.4.2.2", "reason string and user properties", "400d 0001 00 09 1f000161 2600000000", "PubAck"),
            refused("MQTT-2.2.1-5", "PUBACK packet id 0", "4002 0000", "ZeroPacketId(PubAck)"),
            refused("MQTT-2.2.1-5", "PUBREC packet id 0", "5002 0000", "ZeroPacketId(PubRec)"),
            refused("MQTT-2.2.1-5", "PUBCOMP packet id 0", "7002 0000", "ZeroPacketId(PubComp)"),
            refused("MQTT-3.6.1-1", "PUBREL with flags 0", "6002 0001", "InvalidFlags(PubRel, 0)"),
            refused("§3.4.2.2", "reason string twice", "400a 0001 00 06 1f0000 1f0000".replace(" ", ""), "DuplicateProperty(31)"),
            refused(
                "§3.4.2.2",
                "property block longer than the packet",
                "4004 0001 00 05",
                "LengthMismatch(PubAck, PropertyLength, declared=4, consumed=9)",
            ),
            refused(
                "MQTT-1.5.5-1",
                "property length is an over-long varint",
                "4005 0001 00 80 00",
                "InvalidVariableByteInteger(PropertyLength)",
            ),
            // 3.8 SUBSCRIBE
            ok("MQTT-3.8.3-1", "SUBSCRIBE one filter, QoS 1", "8207 000a 00 0001 61 01", "Subscribe"),
            ok("§3.8.3.1", "no local, retain as published, retain handling 2", "8207 000a 00 0001 61 2d", "Subscribe"),
            ok("§3.8.2.1.2", "subscription identifier", "8209 000a 02 0b 01 0001 61 00", "Subscribe"),
            ok("MQTT-4.8.2-1", "shared subscription", "8210 000a 00 000a 2473686172652f672f61 00".replace(" ", ""), "Subscribe"),
            refused("MQTT-3.8.3-2", "SUBSCRIBE no filters", "8203 000a 00", "EmptyList(Subscribe)"),
            refused(
                "MQTT-3.8.3-5",
                "reserved bits of the options byte",
                "8207 000a 00 0001 61 40",
                "ReservedBitSet(SubscriptionOptions, 64)",
            ),
            refused("§3.8.3.1", "retain handling 3", "8207 000a 00 0001 61 30", "InvalidRetainHandling"),
            refused("§3.8.3.1", "requested QoS 3", "8207 000a 00 0001 61 03", "InvalidQoS(SubscriptionOptions)"),
            refused(
                "MQTT-3.8.3-4",
                "no local on a shared subscription",
                "8210 000a 00 000a 2473686172652f672f61 04".replace(" ", ""),
                "NoLocalOnSharedSubscription",
            ),
            refused(
                "§3.8.2.1",
                "topic alias is not a SUBSCRIBE property",
                "820a 000a 03 23 0001 0001 61 00",
                "PropertyNotAllowed(Subscribe, 35)",
            ),
            refused(
                "§3.8.2.1.2",
                "subscription identifier twice",
                "820b 000a 04 0b01 0b02 0001 61 00".replace(" ", ""),
                "DuplicateProperty(11)",
            ),
            refused("MQTT-2.2.1-3", "SUBSCRIBE packet id 0", "8207 0000 00 0001 61 00", "ZeroPacketId(Subscribe)"),
            refused("MQTT-4.7.3-1", "empty filter", "8206 000a 00 0000 00", "InvalidText(TopicFilter, Empty)"),
            refused(
                "MQTT-4.7.1-1",
                "multi-level wildcard not last",
                "8209 000a 00 0003 232f61 00".replace(" ", ""),
                "InvalidText(TopicFilter, MisplacedWildcard)",
            ),
            // 3.9 SUBACK, 3.10 UNSUBSCRIBE, 3.11 UNSUBACK
            ok("MQTT-3.9.3-1", "granted QoS 0 1 2 and failure", "9007 000a 00 00 01 02 87", "SubAck"),
            refused("§3.9.3", "SUBACK no reason codes", "9003 000a 00", "EmptyList(SubAck)"),
            ok("MQTT-3.10.3-1", "UNSUBSCRIBE one filter", "a206 000a 00 0001 61", "Unsubscribe"),
            refused("MQTT-3.10.3-2", "UNSUBSCRIBE no filters", "a203 000a 00", "EmptyList(Unsubscribe)"),
            refused("MQTT-2.2.1-3", "UNSUBSCRIBE packet id 0", "a206 0000 00 0001 61", "ZeroPacketId(Unsubscribe)"),
            ok("MQTT-3.11.3-1", "UNSUBACK success and no subscription existed", "b005 000a 00 00 11", "UnsubAck"),
            refused("§3.11.3", "UNSUBACK no reason codes", "b003 000a 00", "EmptyList(UnsubAck)"),
            // 3.12 to 3.15
            ok("§3.12", "PINGREQ", "c000", "PingReq"),
            ok("§3.13", "PINGRESP", "d000", "PingResp"),
            ok("§3.14.2", "DISCONNECT, normal, no reason byte", "e000", "Disconnect"),
            ok("MQTT-3.14.2-1", "DISCONNECT with a reason code", "e001 04", "Disconnect"),
            ok("§3.14.2", "DISCONNECT with a server reference", "e00a 9d 08 1c 0005 6578616d70".replace(" ", ""), "Disconnect"),
            refused(
                "§3.14.2",
                "DISCONNECT with a reason and a stray byte",
                "e003 00 00 ff",
                "LengthMismatch(Disconnect, PropertyLength, declared=3, consumed=2)",
            ),
            ok("§3.15.2", "AUTH success", "f000", "Auth"),
            ok("§3.15.2", "AUTH continue with method and data", "f00c 18 0a 15 0003 616263 16 0001 78".replace(" ", ""), "Auth"),
            refused(
                "§3.15.2",
                "AUTH authentication data without a method",
                "f005 18 03 16 0000".replace(" ", ""),
                "AuthenticationDataWithoutMethod",
            ),
            refused(
                "§3.15.2",
                "a reason with no property length",
                "f001 18",
                "LengthMismatch(Auth, PropertyLength, declared=1, consumed=2)",
            ),
            // streams
            ok("§2.1", "three packets in one stream", "c000 d000 4002 0001", "PingReq", "PingResp", "PubAck"),
        )
}

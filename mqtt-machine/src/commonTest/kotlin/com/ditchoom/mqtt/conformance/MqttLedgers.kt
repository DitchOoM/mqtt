package com.ditchoom.mqtt.conformance

import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.ExternalReason
import com.ditchoom.sansio.testkit.conformance.Ledger
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.NaReason
import com.ditchoom.sansio.testkit.conformance.ledger

/*
 * Where each normative statement of an OASIS MQTT specification is accounted for. A statement with rows in one of the
 * tables is `inProcess` (one row) or `inRows` (several): found by the statement id the rows carry, so a row removed or
 * renamed fails the ledger. The rest are named here, each with its reason:
 *
 *  - Tests:     the statement binds the client and an existing test (named as Class#method) shows it.
 *  - Server:    the statement binds the broker (or both ends where the half that is ours is covered above): this library plays
 *               the client, so the broker's half is NotApplicable (RoleNotPlayed).
 *  - WebSocket: MQTT over WebSocket is a transport this repository does not offer (FeatureNotOffered).
 *  - Live:      only a real broker shows it (ExternalOnly RealPeer); the reason is the string beside it.
 */
private sealed interface Plan {
    class Tests(
        vararg val tests: String,
    ) : Plan

    object Server : Plan

    object WebSocket : Plan

    class Live(
        val reason: String,
    ) : Plan
}

private fun mqttLedger(
    spec: String,
    pinned: List<com.ditchoom.sansio.testkit.conformance.CaseId.External>,
    tables: List<ConformanceTable<*>>,
    plan: Map<String, Plan>,
): Ledger =
    ledger(spec, pinned) {
        for (id in pinned) {
            val statement = (id as Oasis).statement
            val rows =
                tables.flatMap { t ->
                    t.cases.filter { (it.id as? OasisClause)?.clause == statement }.map { t.name to it.id }
                }
            if (rows.isNotEmpty()) {
                val (table, ids) = rows.groupBy({ it.first }, { it.second }).maxByOrNull { it.value.size }!!
                if (ids.size == 1) inProcess(table, id, ids[0]) else inRows(table, id, ids)
                continue
            }
            when (val p = plan[statement]) {
                is Plan.Tests -> inTests(id, *p.tests)
                Plan.Server -> notApplicable(id, NaReason.RoleNotPlayed)
                Plan.WebSocket -> notApplicable(id, NaReason.FeatureNotOffered)
                is Plan.Live -> externalOnly(id, ExternalReason.RealPeer)
                null -> Unit
            }
        }
    }

internal class Mqtt311LedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> =
        listOf(Mqtt311FramingTable(), Mqtt311DecodeTable(), Mqtt311TopicTable(), Mqtt311ClientTable())

    override val ledger: Ledger = mqttLedger(MQTT_311, mqtt311Statements, tables, plan311)
}

internal class Mqtt5LedgerTest : LedgerSuite() {
    override val tables: List<ConformanceTable<*>> =
        listOf(Mqtt5FramingTable(), Mqtt5DecodeTable(), Mqtt5TopicTable(), Mqtt5ClientTable(), Mqtt5SharedTable())

    override val ledger: Ledger = mqttLedger(MQTT_5, mqtt5Statements, tables, plan5)
}

private val plan311: Map<String, Plan> =
    mapOf(
        "MQTT-2.2.2-1" to Plan.Tests("Mqtt311RoundTripTest#everyPacketRoundTrips"),
        "MQTT-2.3.1-2" to Plan.Tests("MachineFlowTests#theIdentifierIsKnownAtReserveBeforeAnythingIsSent"),
        "MQTT-2.3.1-3" to Plan.Tests("MachineFlowTests#subscribeSettlesWithTheSubAckCodes"),
        "MQTT-2.3.1-4" to Plan.Server,
        "MQTT-2.3.1-5" to Plan.Tests("Mqtt311RoundTripTest#everyPacketRoundTrips"),
        "MQTT-2.3.1-7" to Plan.Server,
        "MQTT-3.1.0-1" to Plan.Tests("MachineFlowTests#connectIsWrittenFirstAndAQos1PublishWaitsOfflineForConnAck"),
        "MQTT-3.1.0-2" to Plan.Server,
        "MQTT-3.1.2-4" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-3.1.2-5" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-3.1.2-6" to Plan.Tests("MachineFlowTests#aCleanSessionDeliversARedeliveryAgainAtLeastOnce"),
        "MQTT-3.1.2-8" to Plan.Server,
        "MQTT-3.1.2-10" to Plan.Server,
        "MQTT-3.1.2-12" to Plan.Server,
        "MQTT-3.1.2-13" to Plan.Server,
        "MQTT-3.1.2-16" to Plan.Server,
        "MQTT-3.1.2-17" to Plan.Server,
        "MQTT-3.1.2-18" to Plan.Server,
        "MQTT-3.1.2-19" to Plan.Server,
        "MQTT-3.1.2-20" to Plan.Server,
        "MQTT-3.1.2-21" to Plan.Server,
        "MQTT-3.1.2-23" to Plan.Tests("MachineFlowTests#keepAlivePingsWhenIdleAndAMissingPingRespEndsTheLinkAtItsDeadline"),
        "MQTT-3.1.2-24" to Plan.Server,
        "MQTT-3.1.3-1" to Plan.Tests("Mqtt311RoundTripTest#everyPacketRoundTrips"),
        "MQTT-3.1.3-2" to Plan.Tests("MachineFlowTests#aPersistentSessionAcknowledgesARedeliveryOfAHandledMessageWithoutRunningItAgain"),
        "MQTT-3.1.3-3" to Plan.Tests("Mqtt311RoundTripTest#everyPacketRoundTrips"),
        "MQTT-3.1.3-5" to Plan.Server,
        "MQTT-3.1.3-6" to Plan.Server,
        "MQTT-3.1.3-7" to
            Plan.Live("a client that sends a zero-byte client id also sets clean session: only a live broker shows it is accepted"),
        "MQTT-3.1.3-8" to Plan.Server,
        "MQTT-3.1.3-9" to Plan.Server,
        "MQTT-3.1.3-11" to Plan.Server,
        "MQTT-3.1.4-1" to Plan.Server,
        "MQTT-3.1.4-2" to Plan.Server,
        "MQTT-3.1.4-3" to Plan.Server,
        "MQTT-3.1.4-4" to Plan.Server,
        "MQTT-3.1.4-5" to Plan.Server,
        "MQTT-3.2.0-1" to Plan.Server,
        "MQTT-3.2.2-1" to Plan.Server,
        "MQTT-3.2.2-2" to Plan.Server,
        "MQTT-3.2.2-3" to Plan.Server,
        "MQTT-3.2.2-4" to Plan.Server,
        "MQTT-3.2.2-5" to Plan.Server,
        "MQTT-3.2.2-6" to Plan.Server,
        "MQTT-3.3.1-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-3.3.1-2" to Plan.Tests("MachineFlowTests#qos0SettlesWritten"),
        "MQTT-3.3.1-3" to Plan.Server,
        "MQTT-3.3.1-5" to Plan.Server,
        "MQTT-3.3.1-6" to Plan.Server,
        "MQTT-3.3.1-7" to Plan.Server,
        "MQTT-3.3.1-8" to Plan.Server,
        "MQTT-3.3.1-9" to Plan.Server,
        "MQTT-3.3.1-10" to Plan.Server,
        "MQTT-3.3.1-11" to Plan.Server,
        "MQTT-3.3.1-12" to Plan.Server,
        "MQTT-3.3.2-3" to Plan.Server,
        "MQTT-3.3.5-1" to Plan.Server,
        "MQTT-3.3.5-2" to Plan.Server,
        "MQTT-3.8.3-2" to Plan.Server,
        "MQTT-3.8.4-1" to Plan.Server,
        "MQTT-3.8.4-2" to Plan.Server,
        "MQTT-3.8.4-3" to Plan.Server,
        "MQTT-3.8.4-4" to Plan.Server,
        "MQTT-3.8.4-5" to Plan.Server,
        "MQTT-3.8.4-6" to Plan.Server,
        "MQTT-3.9.3-2" to Plan.Server,
        "MQTT-3.10.4-1" to Plan.Server,
        "MQTT-3.10.4-2" to Plan.Server,
        "MQTT-3.10.4-3" to Plan.Server,
        "MQTT-3.10.4-4" to Plan.Server,
        "MQTT-3.10.4-5" to Plan.Server,
        "MQTT-3.10.4-6" to Plan.Server,
        "MQTT-3.12.4-1" to Plan.Server,
        "MQTT-3.14.4-1" to Plan.Tests("MachineFlowTests#ourDisconnectIsWrittenThenFinishesTheStream"),
        "MQTT-3.14.4-2" to Plan.Tests("MachineFlowTests#ourDisconnectIsWrittenThenFinishesTheStream"),
        "MQTT-3.14.4-3" to Plan.Server,
        "MQTT-4.1.0-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-4.1.0-2" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-4.3.1-1" to Plan.Tests("MachineFlowTests#qos0SettlesWritten"),
        "MQTT-4.3.2-1" to Plan.Tests("MachineFlowTests#theIdentifierIsKnownAtReserveBeforeAnythingIsSent"),
        "MQTT-4.3.2-2" to Plan.Server,
        "MQTT-4.3.3-1" to Plan.Tests("MachineFlowTests#theIdentifierIsKnownAtReserveBeforeAnythingIsSent"),
        "MQTT-4.3.3-2" to Plan.Server,
        "MQTT-4.4.0-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-4.5.0-1" to Plan.Server,
        "MQTT-4.5.0-2" to Plan.Tests("ClientFlowTests#anUnmatchedMessageIsAcknowledgedAndCountedWithNoCatchAll"),
        "MQTT-4.6.0-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-4.6.0-2" to Plan.Tests("MachineFlowTests#acksLeaveInArrivalOrderAndAStuckHandlerHoldsOnlyLaterAcksWithNoDefaultTimeout"),
        "MQTT-4.6.0-3" to Plan.Tests("MachineFlowTests#acksLeaveInArrivalOrderAndAStuckHandlerHoldsOnlyLaterAcksWithNoDefaultTimeout"),
        "MQTT-4.6.0-4" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-4.6.0-5" to Plan.Server,
        "MQTT-4.6.0-6" to Plan.Server,
        "MQTT-4.8.0-1" to Plan.Server,
        "MQTT-4.8.0-2" to Plan.Tests("MachineFlowTests#pastTheStoreBoundTheSessionEndsOverrunAndTheBrokerRedelivers"),
        "MQTT-6.0.0-1" to Plan.WebSocket,
        "MQTT-6.0.0-2" to Plan.WebSocket,
        "MQTT-6.0.0-3" to Plan.WebSocket,
        "MQTT-6.0.0-4" to Plan.WebSocket,
        "MQTT-7.0.0-1" to Plan.Server,
        "MQTT-7.0.0-2" to Plan.Tests("BrokerEndToEndTest#mqtt311", "BrokerEndToEndTest#mqtt5"),
        "MQTT-7.1.1-1" to Plan.Server,
        "MQTT-7.1.2-1" to Plan.Tests("BrokerEndToEndTest#mqtt311", "BrokerEndToEndTest#mqtt5"),
    )

private val plan5: Map<String, Plan> =
    mapOf(
        "MQTT-1.5.7-1" to
            Plan.Live(
                "a User Property pair is a library value (UserProperties) built from two strings; the wire refusal of ill-formed text is the MQTT-1.5.4-1 row, the pair itself needs a live broker",
            ),
        "MQTT-2.2.1-2" to Plan.Tests("Mqtt5RoundTripTest#everySampleIsCanonical"),
        "MQTT-2.2.1-4" to Plan.Server,
        "MQTT-2.2.1-6" to Plan.Tests("MachineFlowTests#subscribeSettlesWithTheSubAckCodes"),
        "MQTT-2.2.2-1" to Plan.Tests("Mqtt5RoundTripTest#everySampleIsCanonical"),
        "MQTT-3.1.0-1" to Plan.Tests("MachineFlowTests#connectIsWrittenFirstAndAQos1PublishWaitsOfflineForConnAck"),
        "MQTT-3.1.0-2" to Plan.Server,
        "MQTT-3.1.2-4" to Plan.Tests("MachineFlowTests#aCleanSessionDeliversARedeliveryAgainAtLeastOnce"),
        "MQTT-3.1.2-5" to Plan.Server,
        "MQTT-3.1.2-6" to Plan.Server,
        "MQTT-3.1.2-7" to Plan.Server,
        "MQTT-3.1.2-8" to Plan.Server,
        "MQTT-3.1.2-10" to Plan.Server,
        "MQTT-3.1.2-14" to Plan.Server,
        "MQTT-3.1.2-15" to Plan.Server,
        "MQTT-3.1.2-16" to Plan.Server,
        "MQTT-3.1.2-17" to Plan.Server,
        "MQTT-3.1.2-18" to Plan.Server,
        "MQTT-3.1.2-20" to Plan.Tests("MachineFlowTests#keepAlivePingsWhenIdleAndAMissingPingRespEndsTheLinkAtItsDeadline"),
        "MQTT-3.1.2-21" to
            Plan.Live("the client using the Server Keep Alive from CONNACK in place of its own: only a broker that sends one shows it"),
        "MQTT-3.1.2-22" to Plan.Server,
        "MQTT-3.1.2-23" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-3.1.2-24" to Plan.Server,
        "MQTT-3.1.2-25" to Plan.Server,
        "MQTT-3.1.2-26" to Plan.Server,
        "MQTT-3.1.2-27" to Plan.Server,
        "MQTT-3.1.2-28" to Plan.Server,
        "MQTT-3.1.2-29" to Plan.Server,
        "MQTT-3.1.2-30" to
            Plan.Live("sending nothing but AUTH or DISCONNECT between CONNECT and CONNACK needs an enhanced-authentication broker"),
        "MQTT-3.1.3-1" to Plan.Tests("Mqtt5RoundTripTest#everySampleIsCanonical"),
        "MQTT-3.1.3-2" to Plan.Tests("MachineFlowTests#aPersistentSessionAcknowledgesARedeliveryOfAHandledMessageWithoutRunningItAgain"),
        "MQTT-3.1.3-3" to Plan.Tests("Mqtt5RoundTripTest#everySampleIsCanonical"),
        "MQTT-3.1.3-4" to Plan.Server,
        "MQTT-3.1.3-5" to Plan.Server,
        "MQTT-3.1.3-6" to Plan.Server,
        "MQTT-3.1.3-7" to Plan.Server,
        "MQTT-3.1.3-8" to Plan.Server,
        "MQTT-3.1.3-9" to Plan.Server,
        "MQTT-3.1.3-10" to Plan.Server,
        "MQTT-3.1.3-11" to Plan.Server,
        "MQTT-3.1.3-12" to Plan.Server,
        "MQTT-3.1.4-1" to Plan.Server,
        "MQTT-3.1.4-2" to Plan.Server,
        "MQTT-3.1.4-3" to Plan.Server,
        "MQTT-3.1.4-4" to Plan.Server,
        "MQTT-3.1.4-5" to Plan.Server,
        "MQTT-3.1.4-6" to Plan.Server,
        "MQTT-3.2.0-1" to Plan.Server,
        "MQTT-3.2.0-2" to Plan.Server,
        "MQTT-3.2.2-2" to Plan.Server,
        "MQTT-3.2.2-3" to Plan.Server,
        "MQTT-3.2.2-4" to
            Plan.Live(
                "a client with no session state that receives Session Present 1 closes: the machine takes the CONNACK as given and the rule is on the session core",
            ),
        "MQTT-3.2.2-5" to Plan.Live("discarding session state when Session Present is 0: needs a live broker that forgot the session"),
        "MQTT-3.2.2-7" to Plan.Server,
        "MQTT-3.2.2-8" to Plan.Server,
        "MQTT-3.2.2-9" to Plan.Server,
        "MQTT-3.2.2-10" to Plan.Server,
        "MQTT-3.2.2-11" to Plan.Live("never sending above the Maximum QoS a server announces needs a broker that announces one"),
        "MQTT-3.2.2-12" to Plan.Server,
        "MQTT-3.2.2-13" to Plan.Server,
        "MQTT-3.2.2-14" to Plan.Live("never sending RETAIN 1 when Retain Available is 0 needs a broker that announces it"),
        "MQTT-3.2.2-15" to Plan.Live("never sending past the server Maximum Packet Size needs a broker that announces one"),
        "MQTT-3.2.2-16" to Plan.Server,
        "MQTT-3.2.2-17" to Plan.Live("the client sends no Topic Alias to the server (outbound aliasing is not offered)"),
        "MQTT-3.2.2-18" to Plan.Live("the client sends no Topic Alias to the server (outbound aliasing is not offered)"),
        "MQTT-3.2.2-19" to Plan.Server,
        "MQTT-3.2.2-20" to Plan.Server,
        "MQTT-3.2.2-21" to Plan.Live("the client using the Server Keep Alive: only a broker that sends one shows it"),
        "MQTT-3.2.2-22" to Plan.Server,
        "MQTT-3.3.1-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-3.3.1-2" to Plan.Tests("MachineFlowTests#qos0SettlesWritten"),
        "MQTT-3.3.1-3" to Plan.Server,
        "MQTT-3.3.1-5" to Plan.Server,
        "MQTT-3.3.1-6" to Plan.Server,
        "MQTT-3.3.1-7" to Plan.Server,
        "MQTT-3.3.1-8" to Plan.Server,
        "MQTT-3.3.1-9" to Plan.Server,
        "MQTT-3.3.1-10" to Plan.Server,
        "MQTT-3.3.1-11" to Plan.Server,
        "MQTT-3.3.1-12" to Plan.Server,
        "MQTT-3.3.1-13" to Plan.Server,
        "MQTT-3.3.2-1" to Plan.Server,
        "MQTT-3.3.2-3" to Plan.Server,
        "MQTT-3.3.2-4" to Plan.Server,
        "MQTT-3.3.2-5" to Plan.Server,
        "MQTT-3.3.2-6" to Plan.Server,
        "MQTT-3.3.2-7" to Plan.Tests("AliasTests#aMappingDoesNotCarryOverToTheNextConnection"),
        "MQTT-3.3.2-9" to Plan.Live("the client sends no Topic Alias to the server (outbound aliasing is not offered)"),
        "MQTT-3.3.2-10" to Plan.Tests("AliasTests#theHighestAliasWithinTheMaximumIsAccepted"),
        "MQTT-3.3.2-11" to Plan.Server,
        "MQTT-3.3.2-12" to Plan.Server,
        "MQTT-3.3.2-13" to Plan.Server,
        "MQTT-3.3.2-15" to Plan.Server,
        "MQTT-3.3.2-16" to Plan.Server,
        "MQTT-3.3.2-17" to Plan.Server,
        "MQTT-3.3.2-18" to Plan.Server,
        "MQTT-3.3.2-19" to Plan.Server,
        "MQTT-3.3.2-20" to Plan.Server,
        "MQTT-3.3.4-2" to Plan.Server,
        "MQTT-3.3.4-3" to Plan.Server,
        "MQTT-3.3.4-4" to Plan.Server,
        "MQTT-3.3.4-5" to Plan.Server,
        "MQTT-3.3.4-6" to Plan.Live("a client PUBLISH never carries a Subscription Identifier: the type has no field for it"),
        "MQTT-3.3.4-7" to Plan.Server,
        "MQTT-3.3.4-8" to Plan.Tests("MachineFlowTests#theServersReceiveMaximumBoundsOurUnackedPublishes"),
        "MQTT-3.3.4-9" to Plan.Server,
        "MQTT-3.3.4-10" to Plan.Server,
        "MQTT-3.4.2-1" to Plan.Tests("Mqtt5SpecBytesTest#everyNamedCodeRoundTripsThroughEachViewThatAllowsIt"),
        "MQTT-3.4.2-2" to Plan.Tests("MachineFlowTests#qos1ReachesWrittenAtItsFirstWriteAndSettlesAtPubAck"),
        "MQTT-3.4.2-3" to Plan.Tests("MachineFlowTests#qos1ReachesWrittenAtItsFirstWriteAndSettlesAtPubAck"),
        "MQTT-3.5.2-1" to Plan.Tests("Mqtt5SpecBytesTest#everyNamedCodeRoundTripsThroughEachViewThatAllowsIt"),
        "MQTT-3.5.2-2" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-3.5.2-3" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-3.6.2-1" to Plan.Tests("Mqtt5SpecBytesTest#everyNamedCodeRoundTripsThroughEachViewThatAllowsIt"),
        "MQTT-3.6.2-2" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-3.6.2-3" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-3.7.2-1" to Plan.Tests("Mqtt5SpecBytesTest#everyNamedCodeRoundTripsThroughEachViewThatAllowsIt"),
        "MQTT-3.7.2-2" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-3.7.2-3" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-3.8.3-3" to Plan.Server,
        "MQTT-3.8.4-1" to Plan.Server,
        "MQTT-3.8.4-2" to Plan.Server,
        "MQTT-3.8.4-3" to Plan.Server,
        "MQTT-3.8.4-4" to Plan.Server,
        "MQTT-3.8.4-5" to Plan.Server,
        "MQTT-3.8.4-6" to Plan.Server,
        "MQTT-3.8.4-7" to Plan.Server,
        "MQTT-3.8.4-8" to Plan.Server,
        "MQTT-3.9.2-1" to Plan.Server,
        "MQTT-3.9.2-2" to Plan.Server,
        "MQTT-3.9.3-2" to Plan.Server,
        "MQTT-3.10.4-1" to Plan.Server,
        "MQTT-3.10.4-2" to Plan.Server,
        "MQTT-3.10.4-3" to Plan.Server,
        "MQTT-3.10.4-4" to Plan.Server,
        "MQTT-3.10.4-5" to Plan.Server,
        "MQTT-3.10.4-6" to Plan.Server,
        "MQTT-3.11.2-1" to Plan.Server,
        "MQTT-3.11.2-2" to Plan.Server,
        "MQTT-3.11.3-2" to Plan.Server,
        "MQTT-3.12.4-1" to Plan.Server,
        "MQTT-3.14.0-1" to Plan.Server,
        "MQTT-3.14.2-2" to Plan.Server,
        "MQTT-3.14.2-3" to Plan.Tests("MachineFlowTests#ourDisconnectIsWrittenThenFinishesTheStream"),
        "MQTT-3.14.2-4" to Plan.Tests("MachineFlowTests#ourDisconnectIsWrittenThenFinishesTheStream"),
        "MQTT-3.14.4-1" to Plan.Tests("MachineFlowTests#ourDisconnectIsWrittenThenFinishesTheStream"),
        "MQTT-3.14.4-2" to Plan.Tests("MachineFlowTests#ourDisconnectIsWrittenThenFinishesTheStream"),
        "MQTT-3.14.4-3" to Plan.Server,
        "MQTT-3.15.2-1" to Plan.Tests("Mqtt5RoundTripTest#authForms"),
        "MQTT-3.15.2-2" to Plan.Tests("Mqtt5RoundTripTest#authForms"),
        "MQTT-3.15.2-3" to Plan.Tests("Mqtt5RoundTripTest#authForms"),
        "MQTT-4.1.0-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-4.1.0-2" to Plan.Server,
        "MQTT-4.2.0-1" to
            Plan.Live("the statement has no text of its own in the specification (an empty cell of the Network Connection section)"),
        "MQTT-4.3.1-1" to Plan.Tests("MachineFlowTests#qos0SettlesWritten"),
        "MQTT-4.3.2-1" to Plan.Tests("MachineFlowTests#theIdentifierIsKnownAtReserveBeforeAnythingIsSent"),
        "MQTT-4.3.2-2" to Plan.Tests("MachineFlowTests#qos1ReachesWrittenAtItsFirstWriteAndSettlesAtPubAck"),
        "MQTT-4.3.2-3" to Plan.Live("refers to section 4.4 (re-sending), which MQTT-4.4.0-1 covers"),
        "MQTT-4.3.2-4" to Plan.Server,
        "MQTT-4.3.2-5" to Plan.Live("a PUBLISH reusing an acknowledged id is a new message: needs a broker that reuses ids"),
        "MQTT-4.3.3-1" to Plan.Tests("MachineFlowTests#theIdentifierIsKnownAtReserveBeforeAnythingIsSent"),
        "MQTT-4.3.3-2" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-4.3.3-3" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-4.3.3-4" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-4.3.3-5" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-4.3.3-6" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-4.3.3-7" to Plan.Live("Message Expiry is not applied by the client"),
        "MQTT-4.3.3-8" to Plan.Server,
        "MQTT-4.3.3-9" to Plan.Live("a PUBREC with a failure code releases the id: needs a broker that refuses a QoS 2 publish"),
        "MQTT-4.3.3-10" to Plan.Tests("MachineFlowTests#aPersistentSessionAcknowledgesARedeliveryOfAHandledMessageWithoutRunningItAgain"),
        "MQTT-4.3.3-11" to Plan.Server,
        "MQTT-4.3.3-12" to Plan.Live("the id is free after PUBCOMP: needs a broker that reuses ids"),
        "MQTT-4.3.3-13" to Plan.Live("the client does not apply message expiry on received messages"),
        "MQTT-4.4.0-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-4.4.0-2" to Plan.Tests("MachineFlowTests#aFailureReasonOnPubAckSettlesRefused"),
        "MQTT-4.5.0-1" to Plan.Server,
        "MQTT-4.5.0-2" to Plan.Tests("ClientFlowTests#anUnmatchedMessageIsAcknowledgedAndCountedWithNoCatchAll"),
        "MQTT-4.6.0-1" to Plan.Tests("MachineFlowTests#aResumedSessionResendsUnackedPublishesWithDupAndPendingPubRels"),
        "MQTT-4.6.0-2" to Plan.Tests("MachineFlowTests#acksLeaveInArrivalOrderAndAStuckHandlerHoldsOnlyLaterAcksWithNoDefaultTimeout"),
        "MQTT-4.6.0-3" to Plan.Tests("MachineFlowTests#acksLeaveInArrivalOrderAndAStuckHandlerHoldsOnlyLaterAcksWithNoDefaultTimeout"),
        "MQTT-4.6.0-4" to Plan.Tests("MachineFlowTests#qos2ReachesWrittenThenReceivedAtPubRecSendsPubRelAndSettlesAtPubComp"),
        "MQTT-4.6.0-5" to Plan.Server,
        "MQTT-4.6.0-6" to Plan.Server,
        "MQTT-4.7.3-2" to Plan.Server,
        "MQTT-4.8.2-2" to
            Plan.Live(
                "the client builds shared filters from a typed value; the form after the group is the router row of the shared table",
            ),
        "MQTT-4.8.2-3" to Plan.Server,
        "MQTT-4.8.2-4" to Plan.Server,
        "MQTT-4.8.2-5" to Plan.Server,
        "MQTT-4.8.2-6" to Plan.Server,
        "MQTT-4.9.0-1" to Plan.Tests("MachineFlowTests#theServersReceiveMaximumBoundsOurUnackedPublishes"),
        "MQTT-4.9.0-2" to Plan.Tests("MachineFlowTests#theServersReceiveMaximumBoundsOurUnackedPublishes"),
        "MQTT-4.9.0-3" to Plan.Tests("MachineFlowTests#ourOwnAcksAreStillReadWhileTheInboundWindowIsFull"),
        "MQTT-4.12.0-1" to Plan.Server,
        "MQTT-4.12.0-2" to Plan.Server,
        "MQTT-4.12.0-3" to Plan.Live("enhanced authentication needs a broker that runs it"),
        "MQTT-4.12.0-4" to Plan.Server,
        "MQTT-4.12.0-5" to Plan.Live("enhanced authentication needs a broker that runs it"),
        "MQTT-4.12.0-6" to Plan.Server,
        "MQTT-4.12.0-7" to Plan.Live("enhanced authentication needs a broker that runs it"),
        "MQTT-4.12.1-1" to Plan.Live("re-authentication needs a broker that runs it"),
        "MQTT-4.12.1-2" to Plan.Live("re-authentication needs a broker that runs it"),
        "MQTT-4.13.1-1" to Plan.Server,
        "MQTT-4.13.2-1" to Plan.Tests("MachineFlowTests#aMalformedPacketIsDisconnectedWithItsReason"),
        "MQTT-6.0.0-1" to Plan.WebSocket,
        "MQTT-6.0.0-2" to Plan.WebSocket,
        "MQTT-6.0.0-3" to Plan.WebSocket,
        "MQTT-6.0.0-4" to Plan.WebSocket,
    )

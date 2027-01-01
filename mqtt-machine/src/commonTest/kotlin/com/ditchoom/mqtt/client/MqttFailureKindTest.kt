@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreLimit
import com.ditchoom.mqtt.v311.ConnectReturnCode
import com.ditchoom.mqtt.v311.SubAckReturnCode
import com.ditchoom.mqtt.v5.ConnAckReason
import com.ditchoom.mqtt.v5.ReasonCode
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Limit
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.transport.ScopeEnded
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The table of kinds, as decided (error-kinds-followers, mqtt): what each failure of this module says to an app that asks `failure.kind`.
 * [word] lists the eleven with no `else`, and [expected] lists every case of the sealed [MqttFailure] with none: a new case does not compile
 * until it has its row here.
 */
class MqttFailureKindTest {
    private fun word(kind: FailureKind): String =
        when (kind) {
            is FailureKind.Offline -> "Offline"
            is FailureKind.NoConnection -> "NoConnection"
            is FailureKind.TooSlow -> "TooSlow"
            is FailureKind.Busy -> "Busy"
            is FailureKind.NotSecure -> "NotSecure"
            is FailureKind.NeedsUser -> "NeedsUser"
            is FailureKind.Declined.LoginNeeded -> "LoginNeeded"
            is FailureKind.Declined -> "Declined"
            is FailureKind.PeerBroken -> "PeerBroken"
            is FailureKind.WrongCall -> "WrongCall"
            is FailureKind.Stopped -> "Stopped"
            is FailureKind.Unexpected -> "Unexpected"
        }

    /** The word each case must say. A case that holds another failure or a code says what that says. */
    private fun expected(failure: MqttFailure): String =
        when (failure) {
            is OfflineNow -> "NoConnection"
            is MessageExpired -> "Declined"
            is PublishCancelled -> "Stopped"
            is PublishRefused -> word(failure.code.refusalKind())
            is OwnerEnded -> word(failure.why.kind)
            is BadAddress -> word(failure.why.kind)
            is BadMqttAddress -> "WrongCall"
            is PublishQueueFull -> "Busy"
            is SubscribeRefused -> word(failure.code.refusalKind())
            is FilterHeldWithOtherOptions -> "WrongCall"
            is QosAboveServerMaximum -> "WrongCall"
            is RetainNotAvailable -> "Declined"
            is PacketAboveServerMaximum -> "WrongCall"
            is EncodingAboveServerMaximum -> "WrongCall"
            is TopicAliasAboveServerMaximum -> "WrongCall"
            is WildcardsNotAvailable -> "Declined"
            is SharedSubscriptionsNotAvailable -> "Declined"
            is PublishNotResent -> expected(failure.because)
            is ConnectRefused -> word(failure.code.refusalKind())
            is SessionDiscarded -> "Declined"
            is SessionOverfull -> "Busy"
            is ConnectRefusedForNow -> word(failure.code.refusalKind())
            is NoReplyTopic -> "WrongCall"
            is ReplyTopicRefused -> word(failure.code.refusalKind())
            is UndecodablePayload -> "PeerBroken"
            is InvalidTopicLevel -> "WrongCall"
            is EncodingFailed -> "WrongCall"
            is MqttStoreRefused ->
                when (failure.why) {
                    StoreFailure.InUse -> "Busy"
                    is StoreFailure.NewerFormat, is StoreFailure.OtherVersion -> "Declined"
                    is StoreFailure.Damaged, is StoreFailure.StorageFailed -> "Unexpected"
                    StoreFailure.SessionNotKept, StoreFailure.NoClientId, is StoreFailure.OverLimits -> "WrongCall"
                }
            is StoreIsFull -> "Busy"
            is StoreIsStopped ->
                when (failure.why) {
                    is StoreFailure.Damaged, is StoreFailure.StorageFailed -> "Unexpected"
                    StoreFailure.Closed -> "Stopped"
                }
            is NotAcked ->
                when (val result = failure.result) {
                    is PublishResult.Failed -> word(result.why.kind)
                    // It may have arrived, or the store has it: a kind that invites no second try.
                    is PublishResult.SentNoAck, is PublishResult.QueuedInStore -> "Declined"
                }
            is SessionEnded -> "Stopped"
            is IdentifiersNotReleased -> "NoConnection"
        }

    private val one: List<MqttFailure> =
        listOf(
            OfflineNow,
            MessageExpired,
            PublishCancelled,
            PublishQueueFull(Limit.InFlightOps, 10, 10, 1),
            SubscribeRefused(ReasonCode.NotAuthorized),
            FilterHeldWithOtherOptions(TopicFilter.of("a/#")),
            QosAboveServerMaximum(QoS.ExactlyOnce, QoS.AtLeastOnce),
            RetainNotAvailable,
            PacketAboveServerMaximum(100, 50, 0),
            EncodingAboveServerMaximum(50, 0),
            TopicAliasAboveServerMaximum(3, 2),
            WildcardsNotAvailable,
            SharedSubscriptionsNotAvailable,
            PublishNotResent(RetainNotAvailable),
            PublishNotResent(QosAboveServerMaximum(QoS.ExactlyOnce, QoS.AtMostOnce)),
            ConnectRefused(ReasonCode.Banned),
            SessionDiscarded,
            SessionOverfull(8),
            ConnectRefusedForNow(ReasonCode.ServerBusy),
            NoReplyTopic(ReplyTopicSource.ClientId),
            ReplyTopicRefused(ReasonCode.QuotaExceeded),
            UndecodablePayload(IllegalStateException("no")),
            InvalidTopicLevel("a/b"),
            EncodingFailed(IllegalStateException("no")),
            MqttStoreRefused(StoreFailure.InUse),
            OwnerEnded(ScopeEnded(ScopeEnd.BlockReturned)),
            BadAddress(BadMqttAddress.NoHost),
            BadMqttAddress.LoginInAddress,
            BadMqttAddress.NoScheme,
            BadMqttAddress.UnknownScheme("tcp"),
            BadMqttAddress.PathOrQuery,
            BadMqttAddress.UnbracketedIpv6,
            BadMqttAddress.BadHost(com.ditchoom.address.HostProblem.Empty),
            BadMqttAddress.BadPort(com.ditchoom.address.PortProblem.Zero),
            PublishRefused(ReasonCode.NotAuthorized),
            StoreIsFull(StoreLimit.Entries(1, 1)),
            StoreIsStopped(StoreFailure.Closed),
            NotAcked(PublishResult.failed(PublishRefused(ReasonCode.NotAuthorized)) as PublishResult.Unacked),
            NotAcked(PublishResult.sentNoAck(OfflineNow) as PublishResult.Unacked),
            NotAcked(PublishResult.failed(SessionOverfull(1)) as PublishResult.Unacked),
            MqttStoreRefused(StoreFailure.NoClientId),
            StoreIsStopped(StoreFailure.StorageFailed(IllegalStateException("disk"))),
            SessionEnded,
            IdentifiersNotReleased,
        )

    @Test
    fun everyFailureSaysItsDecidedKind() {
        val said =
            one.map {
                it::class.simpleName + (it as? PublishNotResent)?.let { n -> "(${n.because::class.simpleName})" }.orEmpty() to
                    word(it.kind)
            }
        val wanted =
            one.map {
                it::class.simpleName + (it as? PublishNotResent)?.let { n -> "(${n.because::class.simpleName})" }.orEmpty() to
                    expected(it)
            }
        assertEquals(wanted, said)
    }

    @Test
    fun theTableFixesTheWordsThatMatterMost() {
        assertEquals("Busy", word(PublishQueueFull(Limit.InFlightOps, 1, 1, 1).kind))
        assertEquals("LoginNeeded", word(ConnectRefused(ReasonCode.BadUserNameOrPassword).kind))
        // A banned client is refused for good: its kind passes nothing, so a plan that goes by the kind does not dial for ever.
        assertEquals("Declined", word(ConnectRefused(ReasonCode.Banned).kind))
        assertEquals("Busy", word(ConnectRefusedForNow(ReasonCode.ServerBusy).kind))
        assertEquals("NoConnection", word(ConnectRefusedForNow(ReasonCode.ServerUnavailable).kind))
        // Not sent again for a limit of the server: the kind of what it is because of, which invites no second try.
        assertEquals("WrongCall", word(PublishNotResent(QosAboveServerMaximum(QoS.ExactlyOnce, QoS.AtMostOnce)).kind))
    }

    @Test
    fun everyReasonCodeOfTheSpecReadsItsKind() {
        val table =
            mapOf(
                0x80 to "Declined",
                0x81 to "PeerBroken",
                0x82 to "PeerBroken",
                0x83 to "Declined",
                0x84 to "Declined",
                0x85 to "Declined",
                0x86 to "LoginNeeded",
                0x87 to "LoginNeeded",
                0x88 to "NoConnection",
                0x89 to "Busy",
                0x8A to "Declined",
                0x8B to "NoConnection",
                0x8C to "LoginNeeded",
                0x8D to "Declined",
                0x8E to "Declined",
                0x8F to "Declined",
                0x90 to "Declined",
                0x91 to "PeerBroken",
                0x92 to "PeerBroken",
                0x93 to "PeerBroken",
                0x94 to "PeerBroken",
                0x95 to "Declined",
                0x96 to "Busy",
                0x97 to "Busy",
                0x98 to "Declined",
                0x99 to "Declined",
                0x9A to "Declined",
                0x9B to "Declined",
                0x9C to "Declined",
                0x9D to "Declined",
                0x9E to "Declined",
                0x9F to "Busy",
                0xA0 to "Declined",
                0xA1 to "Declined",
                0xA2 to "Declined",
            )
        for ((raw, word) in table) assertEquals(word, word(ConnAckReason.of(raw).refusalKind()), "0x${raw.toString(16)}")
    }

    @Test
    fun everyReturnCodeOf311ReadsItsKind() {
        val table =
            mapOf(
                1 to "Declined",
                2 to "Declined",
                3 to "NoConnection",
                4 to "LoginNeeded",
                5 to "LoginNeeded",
                6 to "PeerBroken",
                255 to "PeerBroken",
            )
        for ((raw, word) in table) assertEquals(word, word(ConnectReturnCode.of(raw).refusalKind()), "$raw")
    }

    @Test
    fun aRefusedSubscriptionOf311IsANo() {
        for ((raw, word) in mapOf(0x80 to "Declined", 0x87 to "PeerBroken", 0x03 to "PeerBroken")) {
            assertEquals(word, word(SubAckReturnCode.of(raw).refusalKind()), "0x${raw.toString(16)}")
        }
    }
}

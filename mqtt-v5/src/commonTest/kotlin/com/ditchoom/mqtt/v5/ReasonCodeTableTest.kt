package com.ditchoom.mqtt.v5

import kotlin.test.Test
import kotlin.test.assertEquals

/** The spec's reason-code byte table (MQTT 5.0 section 2.4), carried over from the retired models-v5 ReasonCodeTests. */
class ReasonCodeTableTest {
    @Test
    fun everyReasonCodeHasItsSpecByte() {
        val table =
            listOf(
                ReasonCode.Success.raw to 0x00,
                ReasonCode.NormalDisconnection.raw to 0x00,
                ReasonCode.GrantedQoS0.raw to 0x00,
                ReasonCode.GrantedQoS1.raw to 0x01,
                ReasonCode.GrantedQoS2.raw to 0x02,
                ReasonCode.DisconnectWithWillMessage.raw to 0x04,
                ReasonCode.NoMatchingSubscribers.raw to 0x10,
                ReasonCode.NoSubscriptionExisted.raw to 0x11,
                ReasonCode.ContinueAuthentication.raw to 0x18,
                ReasonCode.ReAuthenticate.raw to 0x19,
                ReasonCode.UnspecifiedError.raw to 0x80,
                ReasonCode.MalformedPacket.raw to 0x81,
                ReasonCode.ProtocolError.raw to 0x82,
                ReasonCode.ImplementationSpecificError.raw to 0x83,
                ReasonCode.UnsupportedProtocolVersion.raw to 0x84,
                ReasonCode.ClientIdentifierNotValid.raw to 0x85,
                ReasonCode.BadUserNameOrPassword.raw to 0x86,
                ReasonCode.NotAuthorized.raw to 0x87,
                ReasonCode.ServerUnavailable.raw to 0x88,
                ReasonCode.ServerBusy.raw to 0x89,
                ReasonCode.Banned.raw to 0x8A,
                ReasonCode.ServerShuttingDown.raw to 0x8B,
                ReasonCode.BadAuthenticationMethod.raw to 0x8C,
                ReasonCode.KeepAliveTimeout.raw to 0x8D,
                ReasonCode.SessionTakenOver.raw to 0x8E,
                ReasonCode.TopicFilterInvalid.raw to 0x8F,
                ReasonCode.TopicNameInvalid.raw to 0x90,
                ReasonCode.PacketIdentifierInUse.raw to 0x91,
                ReasonCode.PacketIdentifierNotFound.raw to 0x92,
                ReasonCode.ReceiveMaximumExceeded.raw to 0x93,
                ReasonCode.TopicAliasInvalid.raw to 0x94,
                ReasonCode.PacketTooLarge.raw to 0x95,
                ReasonCode.MessageRateTooHigh.raw to 0x96,
                ReasonCode.QuotaExceeded.raw to 0x97,
                ReasonCode.AdministrativeAction.raw to 0x98,
                ReasonCode.PayloadFormatInvalid.raw to 0x99,
                ReasonCode.RetainNotSupported.raw to 0x9A,
                ReasonCode.QoSNotSupported.raw to 0x9B,
                ReasonCode.UseAnotherServer.raw to 0x9C,
                ReasonCode.ServerMoved.raw to 0x9D,
                ReasonCode.SharedSubscriptionsNotSupported.raw to 0x9E,
                ReasonCode.ConnectionRateExceeded.raw to 0x9F,
                ReasonCode.MaximumConnectTime.raw to 0xA0,
                ReasonCode.SubscriptionIdentifiersNotSupported.raw to 0xA1,
                ReasonCode.WildcardSubscriptionsNotSupported.raw to 0xA2,
            )
        assertEquals(45, table.size)
        for ((raw, spec) in table) assertEquals(spec, raw)
    }

    @Test
    fun failuresStartAt0x80() {
        assertEquals(false, ReasonCode.Success.isFailure)
        assertEquals(false, ReasonCode.ReAuthenticate.isFailure)
        assertEquals(true, ReasonCode.UnspecifiedError.isFailure)
        assertEquals(true, ReasonCode.WildcardSubscriptionsNotSupported.isFailure)
    }
}

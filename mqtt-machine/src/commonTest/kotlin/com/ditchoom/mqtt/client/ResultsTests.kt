package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.v5.ReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

/** The results can be made by an application (for a fake), compare by what they say, and have no copy or componentN. */
class ResultsTests {
    @Test
    fun aPublishResultIsMadeByItsFactoryAndComparesByWhatItSays() {
        assertEquals(
            PublishResult.failed(PublishRefused(ReasonCode.QuotaExceeded)),
            PublishResult.failed(PublishRefused(ReasonCode.QuotaExceeded)),
        )
        assertNotEquals(
            PublishResult.failed(PublishRefused(ReasonCode.QuotaExceeded)),
            PublishResult.failed(PublishRefused(ReasonCode.UnspecifiedError)),
        )
        assertEquals(PublishResult.acked(AckReason.NoCode), PublishResult.acked(AckReason.NoCode))
        assertNotEquals(PublishResult.acked(AckReason.NoCode), PublishResult.acked(AckReason.given(ReasonCode.Success)))
        assertEquals(PublishResult.sentNoAck(SessionDiscarded), PublishResult.sentNoAck(SessionDiscarded))
        assertNotEquals<PublishResult>(PublishResult.sentNoAck(SessionDiscarded), PublishResult.failed(SessionDiscarded))
    }

    @Test
    fun aThreeOneOneAckCarriesNoReasonCode() {
        val acked = assertIs<PublishResult.Acked>(PublishResult.acked(AckReason.NoCode))
        assertSame(AckReason.NoCode, acked.reason)
    }

    @Test
    fun aSubscribeResultSaysWhyTheBlockDidNotRun() {
        val low = assertIs<SubscribeResult.GrantedTooLow>(SubscribeResult.grantedTooLow(QoS.AtMostOnce, QoS.ExactlyOnce))
        assertEquals(QoS.AtMostOnce, low.granted)
        assertEquals(QoS.ExactlyOnce, low.needed)
        assertEquals(SubscribeResult.acked(QoS.AtLeastOnce, 5), SubscribeResult.acked(QoS.AtLeastOnce, 5))
        assertNotEquals(SubscribeResult.acked(QoS.AtLeastOnce, 5), SubscribeResult.acked(QoS.AtLeastOnce, 6))
    }

    @Test
    fun aRequestResultHoldsTheResponseOrTheReasonNoneCame() {
        assertEquals(RequestResult.response("x"), RequestResult.response("x"))
        assertSame(RequestResult.NoMatchingSubscribers, RequestResult.noMatchingSubscribers)
        assertEquals(Qos0RequestResult.noResponse(SessionDiscarded), Qos0RequestResult.noResponse(SessionDiscarded))
    }

    @Test
    fun aQos2PublishThatLostItsSessionBeforePubcompIsNotCompleted() {
        assertEquals(PublishCompletion.notCompleted(SessionDiscarded), PublishCompletion.notCompleted(SessionDiscarded))
        assertNotEquals<PublishCompletion>(PublishCompletion.Completed, PublishCompletion.notCompleted(SessionDiscarded))
    }
}

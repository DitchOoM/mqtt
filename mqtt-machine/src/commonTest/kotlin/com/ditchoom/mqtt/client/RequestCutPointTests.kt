package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A link that breaks between any two packets of a request (§4.10), and what its caller learns, as a table: SUBSCRIBE and SUBACK of the
 * reply topic, the question's PUBLISH, its PUBACK (QoS 1) or PUBREC and PUBCOMP (QoS 2), and the response. After the cut the broker kept
 * the session (§4.1), lost it, the client was closed, or the reconnect plan gives up. Where the link comes back, the broker does what it
 * owes and the responder answers every question that reaches it. "waits" is a request still open then.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RequestCutPointTests {
    private enum class Cut {
        /** No link was up yet. */
        BeforeAnyLink,

        /** SUBSCRIBE is written, its SUBACK did not come. */
        AfterSubscribe,

        /** The reply topic is held from an earlier request; the question was asked while no link was up. */
        QuestionQueued,

        /** The question is written; nothing came for it. */
        AfterQuestion,

        /** PUBACK, or PUBREC, came. */
        AfterFirstAck,

        /** QoS 2: PUBCOMP came. */
        AfterPubComp,
    }

    private enum class Fate { Kept, Lost, Closed, GivesUp }

    private class Row(
        val qos: QoS,
        val cut: Cut,
        val kept: String,
        val lost: String,
        val closed: String,
        val givesUp: String,
    ) {
        fun of(fate: Fate): String =
            when (fate) {
                Fate.Kept -> kept
                Fate.Lost -> lost
                Fate.Closed -> closed
                Fate.GivesUp -> givesUp
            }
    }

    private val lostLink = "Lost(why=Other)"
    private val table =
        listOf(
            // QoS 1. Closed before any link was up: the client ends as its last dial does.
            Row(QoS.AtLeastOnce, Cut.BeforeAnyLink, "Response", "Response", "NotSent($lostLink)", "NotSent($lostLink)"),
            Row(QoS.AtLeastOnce, Cut.AfterSubscribe, "Response", "Response", "NotSent(WeFinished)", "NotSent($lostLink)"),
            Row(QoS.AtLeastOnce, Cut.QuestionQueued, "Response", "Response", "NotSent(WeFinished)", "NotSent($lostLink)"),
            Row(
                QoS.AtLeastOnce,
                Cut.AfterQuestion,
                "Response",
                "SentNoAck(SessionDiscarded)",
                "SentNoAck(WeFinished)",
                "SentNoAck($lostLink)",
            ),
            Row(
                QoS.AtLeastOnce,
                Cut.AfterFirstAck,
                "Response",
                "NoResponse(SessionDiscarded)",
                "NoResponse(WeFinished)",
                "NoResponse($lostLink)",
            ),
            // QoS 2
            Row(QoS.ExactlyOnce, Cut.BeforeAnyLink, "Response", "Response", "NotSent($lostLink)", "NotSent($lostLink)"),
            Row(QoS.ExactlyOnce, Cut.AfterSubscribe, "Response", "Response", "NotSent(WeFinished)", "NotSent($lostLink)"),
            Row(QoS.ExactlyOnce, Cut.QuestionQueued, "Response", "Response", "NotSent(WeFinished)", "NotSent($lostLink)"),
            Row(
                QoS.ExactlyOnce,
                Cut.AfterQuestion,
                "Response",
                "SentNoAck(SessionDiscarded)",
                "SentNoAck(WeFinished)",
                "SentNoAck($lostLink)",
            ),
            Row(
                QoS.ExactlyOnce,
                Cut.AfterFirstAck,
                "Response",
                "NoResponse(SessionDiscarded)",
                "NoResponse(WeFinished)",
                "NoResponse($lostLink)",
            ),
            Row(
                QoS.ExactlyOnce,
                Cut.AfterPubComp,
                "Response",
                "NoResponse(SessionDiscarded)",
                "NoResponse(WeFinished)",
                "NoResponse($lostLink)",
            ),
            // QoS 0: never queued, so it can only be cut while it waits for the reply topic or once it is written.
            Row(QoS.AtMostOnce, Cut.AfterSubscribe, "Response", "Response", "NotSent(WeFinished)", "NotSent($lostLink)"),
            Row(
                QoS.AtMostOnce,
                Cut.AfterQuestion,
                "Response",
                "NoResponse(SessionDiscarded)",
                "NoResponse(WeFinished)",
                "NoResponse($lostLink)",
            ),
        )

    private suspend fun run(
        scope: TestScope,
        row: Row,
        fate: Fate,
    ): String {
        val settings =
            if (fate == Fate.GivesUp) {
                MqttSettings.Default.withReconnect(Reconnect.with { _, _, _ -> ReconnectDecision.GiveUp })
            } else {
                MqttSettings.Default
            }
        val r = RequestRig(scope, settings)
        if (row.cut == Cut.BeforeAnyLink) r.rig.start() else r.rig.live()
        if (row.cut == Cut.QuestionQueued) {
            r.asked()
            // With a plan that gives up the client is over as soon as the link is, so the question is queued behind a full window instead.
            if (fate != Fate.GivesUp) {
                r.rig.link.lose()
                r.rig.step()
            }
        }
        var result: String = "waits"
        val asking: suspend () -> Unit =
            if (row.qos == QoS.AtMostOnce) {
                { result = describe(r.mqtt.requestAtMostOnce(r.topic, payload("question"), RequestRig::text)) }
            } else {
                val qos = if (row.qos == QoS.AtLeastOnce) Confirmed.AtLeastOnce else Confirmed.ExactlyOnce
                { result = describe(r.mqtt.request(r.topic, payload("question"), qos, RequestRig::text)) }
            }
        if (row.cut == Cut.QuestionQueued && fate == Fate.GivesUp) r.rig.link.room(0)
        scope.backgroundScope.launchAnswer { asking() }
        r.rig.step()
        if (row.cut.ordinal >= Cut.AfterQuestion.ordinal) {
            r.answerSubscribe()
            val q = r.question()
            if (row.cut.ordinal >= Cut.AfterFirstAck.ordinal) {
                r.ack(q, if (row.qos == QoS.AtLeastOnce) PacketType.PubAck else PacketType.PubRec)
                if (row.cut == Cut.AfterPubComp) r.ack(q, PacketType.PubComp)
            }
            answerLater = q
        }
        when (fate) {
            Fate.GivesUp -> (if (row.cut == Cut.BeforeAnyLink) r.rig.dial() else r.rig.link).lose()
            Fate.Closed -> {
                if (row.cut != Cut.BeforeAnyLink && row.cut != Cut.QuestionQueued) r.rig.link.lose()
                r.rig.step()
                r.mqtt.close()
                // The scripted dial ends only when the test ends it.
                if (row.cut == Cut.BeforeAnyLink) {
                    r.rig.step()
                    r.rig.transport
                        .open()
                        .lose()
                }
            }
            Fate.Kept, Fate.Lost -> comeBack(r, row, fate)
        }
        r.rig.step()
        // QuestionQueued's set-up leaves the request before it, which ends with the session only.
        val others = if (row.cut == Cut.QuestionQueued && fate == Fate.Kept) 1 else 0
        assertEquals(
            others,
            r.mqtt.core.requests
                .openCount(),
            "open after ${row.qos} ${row.cut} $fate, which ended as $result",
        )
        return result
    }

    private var answerLater: Question? = null

    private fun comeBack(
        r: RequestRig,
        row: Row,
        fate: Fate,
    ) {
        if (row.cut == Cut.BeforeAnyLink) {
            r.rig.reconnect(SessionPresent.Absent)
        } else {
            if (row.cut != Cut.QuestionQueued) r.rig.link.lose()
            r.rig.step()
            r.rig.clock.advance(60_000_000_000)
            r.rig.step()
            r.rig.reconnect(if (fate == Fate.Kept) SessionPresent.Present else SessionPresent.Absent)
        }
        // The broker: every SUBSCRIBE is granted, and every question that reaches it is answered.
        var toAnswer = if (fate == Fate.Kept) answerLater else null
        repeat(2) {
            for (packet in r.rig.packets()) {
                when (packet[0]) {
                    '8' -> r.rig.feed(V5.subAckRaw(r.rig.listId(packet), 1))
                    '3' -> toAnswer = RequestRig.questionIn(packet)
                }
            }
        }
        toAnswer?.let { r.respond(it) }
    }

    private fun describe(r: Any): String =
        when (r) {
            is RequestResult.Response<*>, is Qos0RequestResult.Response<*> -> "Response"
            is RequestResult.NotSent -> "NotSent(${short(r.why)})"
            is RequestResult.SentNoAck -> "SentNoAck(${short(r.why)})"
            is RequestResult.NoResponse -> "NoResponse(${short(r.why)})"
            is Qos0RequestResult.NotSent -> "NotSent(${short(r.why)})"
            is Qos0RequestResult.NoResponse -> "NoResponse(${short(r.why)})"
            else -> "$r"
        }

    private fun short(why: Any): String = why.toString().substringAfterLast('/')

    @Test
    fun everyCutPointEndsTheRequestWithWhatIsKnown_4_1_and_4_10() =
        runTest {
            val wrong = ArrayList<String>()
            for (row in table) {
                for (fate in Fate.entries) {
                    answerLater = null
                    val got = run(this, row, fate)
                    if (got != row.of(fate)) wrong += "${row.qos} ${row.cut} $fate: expected '${row.of(fate)}', got '$got'"
                }
            }
            assertEquals("", wrong.joinToString("\n"))
        }
}

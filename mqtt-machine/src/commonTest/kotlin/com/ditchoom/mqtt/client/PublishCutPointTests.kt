package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A link that breaks between any two packets of a QoS 1 or 2 publish, and what the caller learns, as a table. The packets of the
 * exchange are PUBLISH, PUBACK (QoS 1) or PUBLISH, PUBREC, PUBREL, PUBCOMP (QoS 2). After the cut, the broker keeps the session
 * ([Fate.Kept]), starts a fresh one ([Fate.Lost]), or the client ends first ([Fate.ClientEnds]). `await()` is the answer of the
 * publish (the broker's first answer); `awaitCompletion()` is the end of the exchange. Virtual time: nothing here waits.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class PublishCutPointTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private val topic = TopicName.of("cut/t")

    enum class Cut { BeforeWrite, AfterPublish, AfterPubRec }

    /** [GivesUp]: the reconnect plan gives up, so the session ends. */
    enum class Fate { Kept, Lost, ClientEnds, GivesUp }

    /** What the caller learns: `await()` | `awaitCompletion()`. */
    private class Row(
        val qos: Confirmed,
        val cut: Cut,
        val fate: Fate,
        val learns: String,
    )

    private val table =
        listOf(
            // QoS 1
            Row(Confirmed.AtLeastOnce, Cut.BeforeWrite, Fate.Kept, "Acked | Completed"),
            Row(Confirmed.AtLeastOnce, Cut.BeforeWrite, Fate.Lost, "Acked | Completed"),
            Row(
                Confirmed.AtLeastOnce,
                Cut.BeforeWrite,
                Fate.GivesUp,
                "NotSent(Lost(why=Other)) | NotCompleted(NotAcked(NotSent(Lost(why=Other))))",
            ),
            Row(Confirmed.AtLeastOnce, Cut.AfterPublish, Fate.Kept, "Acked | Completed"),
            Row(
                Confirmed.AtLeastOnce,
                Cut.AfterPublish,
                Fate.Lost,
                "SentNoAck(SessionDiscarded) | NotCompleted(NotAcked(SentNoAck(SessionDiscarded)))",
            ),
            Row(
                Confirmed.AtLeastOnce,
                Cut.AfterPublish,
                Fate.ClientEnds,
                "SentNoAck(WeFinished) | NotCompleted(NotAcked(SentNoAck(WeFinished)))",
            ),
            // QoS 2
            Row(Confirmed.ExactlyOnce, Cut.BeforeWrite, Fate.Kept, "Acked | Completed"),
            Row(Confirmed.ExactlyOnce, Cut.BeforeWrite, Fate.Lost, "Acked | Completed"),
            Row(
                Confirmed.ExactlyOnce,
                Cut.BeforeWrite,
                Fate.GivesUp,
                "NotSent(Lost(why=Other)) | NotCompleted(NotAcked(NotSent(Lost(why=Other))))",
            ),
            Row(Confirmed.ExactlyOnce, Cut.AfterPublish, Fate.Kept, "Acked | Completed"),
            Row(
                Confirmed.ExactlyOnce,
                Cut.AfterPublish,
                Fate.Lost,
                "SentNoAck(SessionDiscarded) | NotCompleted(NotAcked(SentNoAck(SessionDiscarded)))",
            ),
            Row(
                Confirmed.ExactlyOnce,
                Cut.AfterPublish,
                Fate.ClientEnds,
                "SentNoAck(WeFinished) | NotCompleted(NotAcked(SentNoAck(WeFinished)))",
            ),
            Row(Confirmed.ExactlyOnce, Cut.AfterPubRec, Fate.Kept, "Acked | Completed"),
            Row(Confirmed.ExactlyOnce, Cut.AfterPubRec, Fate.Lost, "Acked | NotCompleted(SessionDiscarded)"),
            Row(Confirmed.ExactlyOnce, Cut.AfterPubRec, Fate.ClientEnds, "Acked | NotCompleted(WeFinished)"),
        )

    private fun describe(r: PublishResult): String =
        when (r) {
            is PublishResult.Acked -> "Acked"
            is PublishResult.Failed -> (r.why as? PublishRefused)?.let { "Refused(${it.code.name})" } ?: "NotSent(${r.why.short()})"
            is PublishResult.SentNoAck -> "SentNoAck(${r.why.short()})"
            is PublishResult.QueuedInStore -> "StillStored(${r.why.short()})"
        }

    private fun describe(c: PublishCompletion): String =
        when (c) {
            PublishCompletion.Completed -> "Completed"
            is PublishCompletion.NotCompleted -> "NotCompleted(${c.why.short()})"
        }

    private fun Any.short(): String =
        when (this) {
            is NotAcked -> "NotAcked(${describe(result)})"
            else -> toString().substringAfterLast('/').substringAfterLast('.')
        }

    private fun describe(r: PublishResult.Unacked): String = describe(r as PublishResult)

    private suspend fun run(
        scope: TestScope,
        row: Row,
    ): String {
        val settings =
            if (row.fate == Fate.GivesUp) {
                MqttSettings.Default.withReconnect(
                    com.ditchoom.sansio.Reconnect
                        .with { _, _, _ -> com.ditchoom.sansio.ReconnectDecision.GiveUp },
                )
            } else {
                MqttSettings.Default
            }
        val r = ClientRig(proto, scope, settings)
        if (row.cut == Cut.BeforeWrite) r.start() else r.live()
        val handle = r.mqtt.publishTracked(topic, payload("m"), row.qos)
        r.step()
        var id = 0
        when (row.cut) {
            Cut.BeforeWrite -> Unit
            Cut.AfterPublish -> id = r.publishId(r.packets().single(), "cut/t")
            Cut.AfterPubRec -> {
                id = r.publishId(r.packets().single(), "cut/t")
                r.feed(proto.ack(PacketType.PubRec, id, 0))
                r.packets()
            }
        }
        if (row.cut != Cut.BeforeWrite) {
            r.link.lose()
            r.step()
        }
        when (row.fate) {
            Fate.GivesUp -> {
                r.dial().lose()
                r.step()
            }
            Fate.ClientEnds -> {
                r.mqtt.close()
                r.step()
            }
            Fate.Kept, Fate.Lost -> {
                if (row.cut != Cut.BeforeWrite) {
                    r.clock.advance(60_000_000_000)
                    r.step()
                }
                val present = if (row.fate == Fate.Kept) SessionPresent.Present else SessionPresent.Absent
                r.reconnect(if (row.cut == Cut.BeforeWrite) SessionPresent.Absent else present)
                val sent = r.packets()
                // Whatever the client owes now goes out, and the broker finishes the exchange when it has the session.
                if (row.fate == Fate.Kept || row.cut == Cut.BeforeWrite) {
                    when (row.cut) {
                        Cut.BeforeWrite, Cut.AfterPublish -> {
                            val pub =
                                sent.single {
                                    it.startsWith(if (row.qos == Confirmed.AtLeastOnce) "32" else "34") ||
                                        it.startsWith(if (row.qos == Confirmed.AtLeastOnce) "3a" else "3c")
                                }
                            id = r.publishId(pub, "cut/t")
                            if (row.qos == Confirmed.AtLeastOnce) {
                                r.feed(proto.ack(PacketType.PubAck, id, 0))
                            } else {
                                r.feed(proto.ack(PacketType.PubRec, id, 0))
                                r.packets()
                                r.feed(proto.ack(PacketType.PubComp, id, 0))
                            }
                        }
                        Cut.AfterPubRec -> r.feed(proto.ack(PacketType.PubComp, id, 0))
                    }
                }
            }
        }
        return "${describe(handle.await())} | ${describe(handle.awaitCompletion())}"
    }

    @Test
    fun everyCutPointTellsTheCallerWhatHappened() =
        runTest {
            val wrong = ArrayList<String>()
            for (row in table) {
                val got = run(this, row)
                if (got != row.learns) wrong += "${row.qos} cut ${row.cut} fate ${row.fate}: expected '${row.learns}', got '$got'"
            }
            assertEquals(emptyList(), wrong)
        }
}

class Mqtt311PublishCutPointTest : PublishCutPointTests<Unit>(V311)

class Mqtt5PublishCutPointTest : PublishCutPointTests<com.ditchoom.mqtt.v5.DisconnectReason>(V5)

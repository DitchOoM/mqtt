@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.ClientRig.Companion.payload
import com.ditchoom.mqtt.client.ClientRig.Companion.q2
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.StoredSession
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.hex
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoreState
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a review of the client's store found, each forced. */
abstract class StoreReviewFindingsTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    /** A store may answer for several passes at once (a sync that finished), at the end of a pass of the lane: more notes than the window has places. */
    @Test
    fun everyPubRecLeavesOnceWhenManyNotesAreAnsweredTogether() =
        runTest {
            val unanswered = ArrayDeque<Place>()
            var answersAt = 1
            lateinit var records: Records.In
            val settler =
                PlaceSettler { place, _ ->
                    unanswered.addLast(place)
                    Settle.Settled
                }
            val memory = BufferFactory.managed()
            val inner = assertIs<StoreOpening.Opened>(InMemoryStore(memory).open(settler)).engine
            val engine =
                object : MqttStoreEngine by inner {
                    override fun endOfPass() {
                        inner.endOfPass()
                        if (unanswered.size < answersAt) return
                        while (unanswered.isNotEmpty()) {
                            val _ = records.settle(unanswered.removeFirst(), Settlement.Done)
                        }
                    }
                }
            records = Records.In(engine, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("client"), StoredSession.Empty)
            val settings = MqttSettings.Default.withLimits(Limits.Default.withMaxHeldMessages(2))
            val rig = ClientRig(proto, this, settings, automatic = true, memory = memory, records = records)
            rig.live()
            val got = ArrayList<String>()
            backgroundScope.launch {
                rig.mqtt.subscribe(TopicFilter.of("t"), QoS.ExactlyOnce) { readEach { got += StoredClient.letter(it.payload.hex()) } }
            }
            rig.step()
            for (p in rig.packets()) if (p.startsWith("8")) rig.feed(proto.subAck(rig.listId(p), QoS.ExactlyOnce))
            rig.step()
            rig.packets()
            answersAt = 3
            for ((at, text) in listOf("a", "b", "c").withIndex()) rig.publishIn(q2(at + 1), "t", text)
            answersAt = 1
            rig.step()
            assertEquals(listOf("a", "b", "c"), got)
            assertEquals((1..3).map { rig.ack(PacketType.PubRec, it) }, rig.packets())
        }

    /** How a store stops at the note that the server has a message. */
    internal enum class Stops { RefusesTheNote, TakesItAndAbandonsIt }

    /** Works until it is given [EntryNote.PeerHasIt]. */
    internal class StopsAtPubRec(
        private val engine: MqttStoreEngine,
        private val how: Stops,
    ) : MqttStoreEngine by engine {
        private val why = StoreFailure.Damaged("the test")
        override var state: StoreState = StoreState.Working
            private set

        override fun append(
            session: SessionKey,
            entry: EntryNumber,
            kind: EntryKind,
            bytes: ByteSegments,
            at: StoredAt,
            done: Place,
        ): Append = if (state is StoreState.Stopped) Append.Stopped(why) else engine.append(session, entry, kind, bytes, at, done)

        override fun note(
            session: SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted {
            if (state is StoreState.Stopped) return Noted.Stopped(why)
            if (note != EntryNote.PeerHasIt) return engine.note(session, entry, note, done)
            state = StoreState.Stopped(why)
            if (how == Stops.RefusesTheNote) return Noted.Stopped(why)
            abandoned = done
            return Noted.Taken
        }

        private var abandoned: Place? = null
        lateinit var settler: PlaceSettler

        override fun endOfPass() {
            engine.endOfPass()
            val place = abandoned ?: return
            abandoned = null
            val _ = settler.settle(place, Settlement.Abandoned)
        }
    }

    /** The server has the message, and PUBREL can never be sent in this run: its handle ends and its place is free. The next run finishes it. */
    @Test
    fun aPublishWhosePubRecCannotBeNotedEndsNotCompleted() =
        runTest {
            for (how in Stops.entries) {
                val disk = InMemoryRecords()
                lateinit var engine: StopsAtPubRec
                val limits = Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 1)
                val s =
                    StoredClient.open(proto, this, disk, settings = MqttSettings.Default.withLimits(limits), around = {
                        StopsAtPubRec(it, how).also { e -> engine = e }
                    })
                engine.settler = PlaceSettler { place, settlement -> s.settle(place, settlement) }
                s.rig.live()
                val handle = s.publish("m")
                s.answers()
                val id = s.rig.publishId(s.rig.packets().single(), "t")
                s.rig.feed(proto.ack(PacketType.PubRec, id, 0))
                s.answers()
                val end = assertIs<PublishState.Ended.NotCompleted>(handle.state.value, "$how: ${handle.state.value}")
                assertIs<StoreIsStopped>(end.why, "$how")
                assertEquals(
                    0,
                    s.rig.mqtt.core
                        .unsettled(),
                    "$how",
                )
                assertEquals(emptyList(), s.rig.packets(), "$how: PUBREL without its note could deliver the message twice")
                val sent = backgroundScope.launchAnswer { s.rig.mqtt.publishAtMostOnce(TopicName.of("t"), payload("q0")) }
                s.rig.step()
                assertSame(Qos0PublishResult.Sent, sent(), "$how: QoS 0 goes on, on the one place there is")
                s.rig.packets()

                val next = StoredClient.open(proto, this, disk)
                next.rig.live(SessionPresent.Present)
                next.answers()
                assertEquals(id, next.rig.publishId(next.rig.packets().single(), "t"), "$how: the next run finishes it")
            }
        }
}

class StoreReviewFindings311Test : StoreReviewFindingsTests<Unit>(V311)

class StoreReviewFindings5Test : StoreReviewFindingsTests<DisconnectReason>(V5) {
    private class Asked(
        val s: StoredClient<DisconnectReason>,
        val message: Int,
        val question: Int,
    ) {
        fun pubRec(id: Int) = s.rig.link.feed(V5.ack(PacketType.PubRec, id, 0))

        fun pubRels(vararg ids: Int) = ids.map { s.rig.ack(PacketType.PubRel, it) }
    }

    /** A message, which the store keeps, and a question, of which it keeps the identifier: both sent at QoS 2. */
    private suspend fun TestScope.asked(): Asked {
        val s = StoredClient.open(V5, this)
        s.rig.live()
        (s.rig.mqtt as Mqtt5<*>).requestTracked(TopicName.of("q/t"), payload("question"), Confirmed.ExactlyOnce, RequestRig::text)
        s.answers()
        s.rig.feed(V5.subAck(s.rig.listId(s.rig.packets().single()), QoS.AtLeastOnce))
        s.answers()
        val question = RequestRig.questionIn(s.rig.packets().single()).id
        s.publish("m")
        s.answers()
        return Asked(s, s.rig.publishId(s.rig.packets().single(), "t"), question)
    }

    /** [MQTT-4.6.0-4]: the message's PUBREL waits for the store, the question's has nothing to wait for but its turn. */
    @Test
    fun aQuestionsPubRelDoesNotOvertakeAMessagesThatWaitsForTheStore() =
        runTest {
            val a = asked()
            a.pubRec(a.message)
            a.pubRec(a.question)
            a.s.rig.step()
            assertEquals(emptyList(), a.s.rig.packets())
            a.s.answers()
            assertEquals(a.pubRels(a.message, a.question), a.s.rig.packets())
        }

    @Test
    fun aQuestionsPubRelWaitsForNothingThatCameAfterIt() =
        runTest {
            val a = asked()
            a.pubRec(a.question)
            a.pubRec(a.message)
            a.s.rig.step()
            assertEquals(a.pubRels(a.question), a.s.rig.packets())
            a.s.answers()
            assertEquals(a.pubRels(a.message), a.s.rig.packets())
        }

    /** What waited for its turn when the link ended is sent again on the next one, once. */
    @Test
    fun eachPubRelLeavesOnceOnTheNextLinkWhenItsLinkEndsWhileItWaits() =
        runTest {
            val a = asked()
            a.pubRec(a.message)
            a.pubRec(a.question)
            a.s.rig.link
                .lose()
            a.s.rig.step()
            a.s.rig.clock
                .advance(60_000_000_000)
            a.s.rig.reconnect(SessionPresent.Present)
            a.s.answers()
            assertEquals(a.pubRels(a.question, a.message), a.s.rig.packets())
        }

    /** The server still waits for PUBREL under that identifier: a question, which needs no store at QoS 1, is not sent under it. */
    @Test
    fun noQuestionIsSentUnderAnIdentifierWhosePubRelIsOwed() =
        runTest {
            lateinit var engine: StopsAtPubRec
            val limits = Limits.Default.withMaxInFlightOps(ClientCore.CONTROL_PLACES + 2)
            val s =
                StoredClient.open(V5, this, settings = MqttSettings.Default.withLimits(limits), around = {
                    StopsAtPubRec(it, Stops.RefusesTheNote).also { e -> engine = e }
                })
            engine.settler = PlaceSettler { place, how -> s.settle(place, how) }
            s.rig.live()

            fun ask() =
                (s.rig.mqtt as Mqtt5<*>)
                    .requestTracked(TopicName.of("q/t"), payload("question"), Confirmed.AtLeastOnce, RequestRig::text)
                    .also { s.answers() }

            fun written(): Int = RequestRig.questionIn(s.rig.packets().single()).id.also { s.rig.feed(V5.ack(PacketType.PubAck, it, 0)) }
            ask()
            s.rig.feed(V5.subAck(s.rig.listId(s.rig.packets().single()), QoS.AtLeastOnce))
            s.answers()
            val _ = written()
            s.publish("m")
            s.answers()
            val owed = s.rig.publishId(s.rig.packets().single(), "t")
            s.rig.feed(V5.ack(PacketType.PubRec, owed, 0))
            s.answers()
            // The session numbers its places in a ring of eight at most: each comes round.
            var refused = 0
            repeat(16) {
                val asked = ask()
                val state = asked.state.value
                if (state is RequestState.Ended) {
                    assertIs<StoreIsStopped>(assertIs<RequestResult.NotSent>(state.result).why)
                    refused++
                } else {
                    assertNotEquals(owed, written())
                }
            }
            assertTrue(refused > 0, "the identifier came round")
        }
}

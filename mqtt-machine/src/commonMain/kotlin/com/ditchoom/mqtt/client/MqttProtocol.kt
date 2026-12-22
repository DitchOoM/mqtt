@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.MqttText
import com.ditchoom.mqtt.PacketType
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.connection.CarriedIds
import com.ditchoom.mqtt.connection.DisconnectOp
import com.ditchoom.mqtt.connection.Inbound
import com.ditchoom.mqtt.connection.InboundTopic
import com.ditchoom.mqtt.connection.LaneEvents
import com.ditchoom.mqtt.connection.ListBody
import com.ditchoom.mqtt.connection.ListOp
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.mqtt.connection.MqttOp
import com.ditchoom.mqtt.connection.MqttOutcome
import com.ditchoom.mqtt.connection.PublishBody
import com.ditchoom.mqtt.connection.PublishOp
import com.ditchoom.mqtt.connection.SavedCall
import com.ditchoom.mqtt.connection.SessionAtBroker
import com.ditchoom.mqtt.connection.Standing
import com.ditchoom.mqtt.connection.Turn
import com.ditchoom.mqtt.connection.Wire
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.BytesEncoding
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkAttempt
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Op
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.Protocol
import com.ditchoom.sansio.ProtocolSession
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Reply
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.SessionStore
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Transport
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.call.rules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * MQTT client sessions as a sans-io [Protocol], to play a recording that [MqttSettings.withReplay] made: the client's own session over
 * the recorded packets and calls, on virtual time, with no network and no broker.
 *
 * ```
 * @Test fun theLostAcknowledgement() =
 *     replayTest(recordingFile("src/test/recordings/lost-ack.rec"), MqttProtocol(Mqtt5Connect("sensor-7"))) {
 *         it.assertSameAsRecorded()
 *     }
 * ```
 *
 * Give it the CONNECT and the settings the client had: both decide what is written. A user name, a password and authentication data are
 * not in the file, so any others of the same lengths do. What is replayed is the session: what it writes, when it dials again, what it
 * acknowledges, and how each call ended ([PlayedCall.answer][com.ditchoom.sansio.PlayedCall] is its text). The app's handlers are not
 * run again: the recording says which message was given back when.
 */
public class MqttProtocol private constructor(
    name: String,
    private val settings: MqttSettings,
    private val wire: () -> Wire<*>,
) : Protocol(name) {
    /** The sessions of a 3.1.1 client that connects as [connect]. */
    public constructor(connect: Mqtt311Connect, settings: MqttSettings = MqttSettings.Default) :
        this(V311, settings, { wire311(connect, settings) })

    /** The sessions of a 5.0 client that connects as [connect]. */
    public constructor(connect: Mqtt5Connect, settings: MqttSettings = MqttSettings.Default) :
        this(V5, settings, { wire5(connect, settings) })

    override val bytesEncoding: BytesEncoding get() = BytesEncoding.Plain

    /** [onMessage] gets the topic of each message that arrives, as text. */
    override fun newSession(onMessage: (Any) -> Unit): ProtocolSession = MqttReplays(wire(), settings, onMessage)

    override fun contentParts(call: CallParts): IntRange =
        if (call.kind == SavedCall.PUBLISH) SavedCall.PAYLOAD_PART..SavedCall.PAYLOAD_PART else IntRange.EMPTY

    public companion object {
        /** The name of a 3.1.1 client's sessions in a recording file. */
        public const val V311: String = "mqtt311-client/1"

        /** The name of a 5.0 client's sessions in a recording file. */
        public const val V5: String = "mqtt5-client/1"
    }
}

/** One session of a replay: the live client's machines, whose calls and given back messages come from the recording. */
internal class MqttReplays<C>(
    private val wire: Wire<C>,
    settings: MqttSettings,
    private val onMessage: (Any) -> Unit,
) : ProtocolSession,
    Inbound {
    private val memory = BufferFactory.managed()
    private val machines =
        MqttMachines(
            wire,
            settings.limits,
            this,
            settings.connAckWithin,
            settings.closeWithin,
            settings.peer.rules(Where.Session("replay")),
            memory,
        )
    private val events = LaneEvents.Again()
    private val published = HashMap<Long, ReplayedPublish>()
    private lateinit var clock: Clock

    override val limits: Limits = settings.limits
    override val reconnect: Reconnect = settings.reconnect
    override val store: SessionStore get() = machines.store

    init {
        // A link the session left goes on where the replay calls it: on the test's thread, at once.
        machines.runsLinksIn(CoroutineScope(Dispatchers.Unconfined))
    }

    override fun transport(to: Transport): Transport {
        clock = to.clock
        return machines.transport(to).also { machines.recall(events) }
    }

    override fun machine(
        session: Session,
        link: LinkAttempt,
    ): Machine = machines.machine(session, link)

    override fun verdict(end: Failure): Failure = machines.verdict(end)

    override fun told(event: CallParts) {
        when (event.kind) {
            "${LaneEvents.LAYER}/${LaneEvents.STANDING}" -> events.hear(event)
            "${LaneEvents.LAYER}/${LaneEvents.UNREAD}" -> {
                events.left(event.number(0))
                machines.lookAgain()
            }
            "${LaneEvents.LAYER}/${LaneEvents.TAKEN_BACK}" ->
                published[event.number(0)]?.let {
                    val _ = it.claimForTakeBack(it.generation())
                    machines.lookAgain()
                }
        }
    }

    override fun handled(
        session: Session,
        ring: Int,
        seq: Seq,
        how: Settlement,
    ): Settle = machines.settle(seq, how)

    override fun replay(
        call: CallParts,
        reply: Reply<Any>,
    ): Op = throw IllegalStateException("an MQTT call is placed in its session")

    override fun replay(
        session: Session,
        call: CallParts,
        reply: Reply<Any>,
    ): Op {
        machines.serve(session)
        val turn = Turn.entries[call.number(SavedCall.TURN).toInt()]
        val op: MqttOp =
            when (call.kind) {
                SavedCall.PUBLISH -> {
                    val packet = SavedCall.packetOf(call, memory)
                    val body = wire.publishAgain(packet)
                    ReplayedPublish(machines, body, qosOf(packet), reply).also {
                        it.placedAt = clock.now().raw - call.number(SavedCall.AGE)
                        published[call.number(SavedCall.PLACE)] = it
                    }
                }
                SavedCall.SUBSCRIBE, SavedCall.UNSUBSCRIBE -> {
                    val type = if (call.kind == SavedCall.SUBSCRIBE) PacketType.Subscribe else PacketType.Unsubscribe
                    val numbers = (SavedCall.NUMBERS_BEFORE_A_LISTS_OWN until call.numberCount).map { call.number(it).toInt() }
                    ReplayedList(machines, wire.listAgain(type, (0 until call.partCount).map { call.textOf(it) }, numbers), turn, reply)
                }
                else -> ReplayedDisconnect(machines, reply)
            }
        op.placed(session, Seq(call.number(SavedCall.PLACE)))
        return op
    }

    private fun qosOf(packet: ReadBuffer): QoS {
        wire.peek(packet, Int.MAX_VALUE)
        return wire.publishDelivery(packet).qos
    }

    // ── what arrives: told, and given back when the recording says so ───────────────────────────────────────────────

    override fun atMostOnce(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    ) = arrived(kept, topic)

    override fun ordered(
        seq: Seq,
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    ) = arrived(kept, topic)

    private fun arrived(
        kept: ByteSegments,
        topic: InboundTopic,
    ) {
        val text =
            when (topic) {
                InboundTopic.InFrame -> {
                    val packet = kept.onlyRun()
                    val view = wire.inbound(packet)
                    MqttText.read(packet, packet.position() + view.topicOffset, view.topicLength)
                }
                is InboundTopic.Resolved -> topic.name.toString().also { topic.release() }
            }
        kept.close()
        onMessage(text)
    }

    override fun connected(resumed: Boolean) = Unit

    override fun linkEnded() = Unit
}

/** Tells how a replayed call went: its milestones and its end, as text, so a test compares two runs. */
private class Told(
    private val reply: Reply<Any>,
) {
    private val milestones = ArrayList<String>()

    fun reached(outcome: MqttOutcome) {
        milestones += "$outcome"
    }

    fun settled(outcome: OpResult) {
        val _ = reply.ok((milestones + "${MqttOutcome.of(outcome)}").joinToString(", "))
    }

    fun ended(end: Failure) {
        val _ = reply.ok((milestones + "ended $end").joinToString(", "))
    }
}

internal class ReplayedPublish(
    machines: MqttMachines<*>,
    body: PublishBody,
    qos: QoS,
    reply: Reply<Any>,
) : PublishOp(machines, body, qos) {
    private val told = Told(reply)

    override fun milestone(outcome: MqttOutcome) = told.reached(outcome)

    override fun settled(outcome: OpResult) = told.settled(outcome)

    override fun ended(end: Failure) = told.ended(end)

    override fun cancelled(now: Nanos) = told.ended(PublishTakenBack)
}

private class ReplayedList(
    machines: MqttMachines<*>,
    body: ListBody,
    override val turn: Turn,
    reply: Reply<Any>,
) : ListOp(machines, body) {
    private val told = Told(reply)

    override fun standing(broker: SessionAtBroker): Standing = Standing.Wanted

    override fun settled(outcome: OpResult) = told.settled(outcome)

    override fun ended(end: Failure) = told.ended(end)
}

private class ReplayedDisconnect(
    machines: MqttMachines<*>,
    reply: Reply<Any>,
) : DisconnectOp(machines) {
    private val told = Told(reply)

    override fun settled(outcome: OpResult) = told.settled(outcome)

    override fun ended(end: Failure) = told.ended(end)
}

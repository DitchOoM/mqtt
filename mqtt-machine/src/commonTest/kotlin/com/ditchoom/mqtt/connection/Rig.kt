package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.KeepAlive
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.client.MqttViolation
import com.ditchoom.mqtt.client.onlyRun
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v311.Mqtt311Subscription
import com.ditchoom.mqtt.v311.SubAckReturnCode
import com.ditchoom.mqtt.v5.ConnectProperties
import com.ditchoom.mqtt.v5.DisconnectReason
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.Mqtt5Subscription
import com.ditchoom.mqtt.v5.PubAckReason
import com.ditchoom.mqtt.v5.PubRelReason
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReceiveMaximum
import com.ditchoom.mqtt.v5.SubAckReason
import com.ditchoom.mqtt.v5.SubscribeProperties
import com.ditchoom.mqtt.v5.SubscriptionOptions
import com.ditchoom.mqtt.wire.AckProperties
import com.ditchoom.mqtt.wire.ConnAckProperties
import com.ditchoom.mqtt.wire.Mqtt311AckKind
import com.ditchoom.mqtt.wire.Mqtt311ConnAck
import com.ditchoom.mqtt.wire.Mqtt311EmptyKind
import com.ditchoom.mqtt.wire.Mqtt311Publish
import com.ditchoom.mqtt.wire.Mqtt311SubAck
import com.ditchoom.mqtt.wire.Mqtt5ConnAck
import com.ditchoom.mqtt.wire.Mqtt5Disconnect
import com.ditchoom.mqtt.wire.Mqtt5PingKind
import com.ditchoom.mqtt.wire.Mqtt5PubAckKind
import com.ditchoom.mqtt.wire.Mqtt5PubRelKind
import com.ditchoom.mqtt.wire.Mqtt5Publish
import com.ditchoom.mqtt.wire.Mqtt5SubAck
import com.ditchoom.mqtt.wire.Mqtt5UnsubAck
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.OpResult
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Seq
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Settlement
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.testkit.MachineHarness
import com.ditchoom.sansio.testkit.VirtualClock
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.mqtt.wire.PublishProperties as WirePublishProperties

/** One MQTT version as the tests drive it: the client's wire, the server's packets, and what the client should write. */
internal interface Proto<C> {
    val name: String

    /** The client's wire: [keepAlive] seconds, a session to resume or a clean one, and an inbound window. */
    fun wire(
        keepAlive: Int,
        start: SessionStart,
        window: Int,
        topicAliasMaximum: Int = 0,
    ): Wire<C>

    fun connAck(
        present: SessionPresent,
        receiveMaximum: Int,
    ): ReadBuffer

    fun refusedConnAck(): ReadBuffer

    fun publish(
        delivery: Delivery,
        topic: String,
        payload: String,
    ): ReadBuffer

    /** PUBACK, PUBREC, PUBREL or PUBCOMP, as either side writes it. [reason] is dropped on 3.1.1. */
    fun ack(
        type: com.ditchoom.mqtt.PacketType,
        id: Int,
        reason: Int,
    ): ReadBuffer

    fun subAck(
        id: Int,
        granted: QoS,
    ): ReadBuffer

    fun pingResp(): ReadBuffer

    /** A SUBACK whose one entry is the byte [code], reserved or not. */
    fun subAckRaw(
        id: Int,
        code: Int,
    ): ReadBuffer

    fun unsubAck(id: Int): ReadBuffer

    fun pingReq(): ReadBuffer

    fun disconnect(reason: C): ReadBuffer

    fun publishBody(
        topic: String,
        payload: String,
        qos: QoS,
    ): PublishBody

    fun subscribeBody(
        filter: String,
        qos: QoS,
    ): ListBody
}

internal object V311 : Proto<Unit> {
    override val name = "3.1.1"

    override fun wire(
        keepAlive: Int,
        start: SessionStart,
        window: Int,
        topicAliasMaximum: Int,
    ) = Wire311(Mqtt311Connect("rig").withKeepAlive(KeepAlive.seconds(keepAlive)).withSessionPolicy(policy311(start)), window)

    override fun connAck(
        present: SessionPresent,
        receiveMaximum: Int,
    ) = bytes { Mqtt311ConnAck(present, com.ditchoom.mqtt.v311.ConnectReturnCode.Accepted).encodeInto(it) }

    override fun refusedConnAck() =
        bytes {
            Mqtt311ConnAck(SessionPresent.Absent, com.ditchoom.mqtt.v311.ConnectReturnCode.NotAuthorized).encodeInto(it)
        }

    override fun publish(
        delivery: Delivery,
        topic: String,
        payload: String,
    ) = bytes { Mqtt311Publish.encodeInto(it, delivery, Retain.NotRetained, topic, payload.toReadBuffer()) }

    override fun ack(
        type: com.ditchoom.mqtt.PacketType,
        id: Int,
        reason: Int,
    ) = bytes { Mqtt311AckKind.entries.first { k -> k.type == type }.encodeInto(it, PacketId.of(id)) }

    override fun subAck(
        id: Int,
        granted: QoS,
    ) = bytes {
        Mqtt311SubAck(PacketId.of(id), listOf(SubAckReturnCode.of(granted.level))).encodeInto(it)
    }

    override fun subAckRaw(
        id: Int,
        code: Int,
    ) = bytes { Mqtt311SubAck(PacketId.of(id), listOf(SubAckReturnCode.of(code))).encodeInto(it) }

    override fun pingResp() = bytes { Mqtt311EmptyKind.PingResp.encodeInto(it) }

    override fun unsubAck(id: Int) = bytes { Mqtt311AckKind.UnsubAck.encodeInto(it, PacketId.of(id)) }

    override fun pingReq() = bytes { Mqtt311EmptyKind.PingReq.encodeInto(it) }

    override fun disconnect(reason: Unit) = bytes { Mqtt311EmptyKind.Disconnect.encodeInto(it) }

    override fun publishBody(
        topic: String,
        payload: String,
        qos: QoS,
    ): PublishBody = Publish311(TopicName.of(topic), payload.toReadBuffer(), Retain.NotRetained, sample(qos))

    override fun subscribeBody(
        filter: String,
        qos: QoS,
    ): ListBody = Subscribe311(listOf(Mqtt311Subscription(TopicFilter.of(filter), qos)))
}

internal object V5 : Proto<DisconnectReason> {
    override val name = "5.0"

    override fun wire(
        keepAlive: Int,
        start: SessionStart,
        window: Int,
        topicAliasMaximum: Int,
    ): Wire<DisconnectReason> {
        val expiry = if (start == SessionStart.Resume) Interval.seconds(3600) else Interval.Absent
        return Wire5(
            Mqtt5Connect("rig")
                .withKeepAlive(KeepAlive.seconds(keepAlive))
                .withSessionPolicy(policy5(start))
                .withProperties(
                    ConnectProperties.Default
                        .withSessionExpiry(expiry)
                        .withReceiveMaximum(ReceiveMaximum.of(window))
                        .withTopicAliasMaximum(topicAliasMaximum),
                ),
        )
    }

    override fun connAck(
        present: SessionPresent,
        receiveMaximum: Int,
    ) = bytes {
        Mqtt5ConnAck(
            present,
            com.ditchoom.mqtt.v5.ReasonCode.Success,
            ConnAckProperties.None.withReceiveMaximum(ReceiveMaximum.of(receiveMaximum)),
        ).encodeInto(it)
    }

    override fun refusedConnAck() =
        bytes { Mqtt5ConnAck(SessionPresent.Absent, com.ditchoom.mqtt.v5.ReasonCode.NotAuthorized, ConnAckProperties.None).encodeInto(it) }

    override fun publish(
        delivery: Delivery,
        topic: String,
        payload: String,
    ) = bytes {
        Mqtt5Publish.encodeInto(
            it,
            delivery,
            Retain.NotRetained,
            topic,
            WirePublishProperties.None,
            payload.toReadBuffer(),
        )
    }

    override fun ack(
        type: com.ditchoom.mqtt.PacketType,
        id: Int,
        reason: Int,
    ) = bytes {
        val pid = PacketId.of(id)
        when (type) {
            com.ditchoom.mqtt.PacketType.PubAck ->
                Mqtt5PubAckKind.PubAck.encodeInto(it, pid, PubAckReason.of(reason), AckProperties.None)
            com.ditchoom.mqtt.PacketType.PubRec ->
                Mqtt5PubAckKind.PubRec.encodeInto(it, pid, PubAckReason.of(reason), AckProperties.None)
            com.ditchoom.mqtt.PacketType.PubRel ->
                Mqtt5PubRelKind.PubRel.encodeInto(it, pid, PubRelReason.of(reason), AckProperties.None)
            else -> Mqtt5PubRelKind.PubComp.encodeInto(it, pid, PubRelReason.of(reason), AckProperties.None)
        }
    }

    override fun subAck(
        id: Int,
        granted: QoS,
    ) = bytes {
        Mqtt5SubAck(PacketId.of(id), AckProperties.None, listOf(SubAckReason.of(granted.level))).encodeInto(it)
    }

    override fun subAckRaw(
        id: Int,
        code: Int,
    ) = bytes { Mqtt5SubAck(PacketId.of(id), AckProperties.None, listOf(SubAckReason.of(code))).encodeInto(it) }

    override fun pingResp() = bytes { Mqtt5PingKind.PingResp.encodeInto(it) }

    override fun unsubAck(id: Int) =
        bytes {
            Mqtt5UnsubAck(PacketId.of(id), AckProperties.None, listOf(com.ditchoom.mqtt.v5.ReasonCode.Success))
                .encodeInto(it)
        }

    override fun pingReq() = bytes { Mqtt5PingKind.PingReq.encodeInto(it) }

    override fun disconnect(reason: DisconnectReason) =
        bytes {
            Mqtt5Disconnect(reason, com.ditchoom.mqtt.wire.DisconnectProperties.None).encodeInto(it)
        }

    override fun publishBody(
        topic: String,
        payload: String,
        qos: QoS,
    ): PublishBody = Publish5(TopicName.of(topic), payload.toReadBuffer(), Retain.NotRetained, PublishProperties.None, sample(qos))

    override fun subscribeBody(
        filter: String,
        qos: QoS,
    ): ListBody =
        Subscribe5(
            listOf(Mqtt5Subscription(TopicFilter.of(filter), SubscriptionOptions.of(qos))),
            SubscribeProperties.None,
        )
}

/** 3.1.1: [SessionStart.Resume] is the app's own Clean Session = 0 on every CONNECT. */
internal fun policy311(start: SessionStart): SessionPolicy =
    if (start == SessionStart.Clean) SessionPolicy.AlwaysClean else SessionPolicy.AlwaysResume

/** 5.0: without a store, [SessionStart.Resume] is what the default does from the second CONNECT on. */
internal fun policy5(start: SessionStart): SessionPolicy.WithoutState =
    if (start == SessionStart.Clean) SessionPolicy.AlwaysClean else SessionPolicy.Automatic

private fun sample(qos: QoS): Delivery =
    when (qos) {
        QoS.AtMostOnce -> Delivery.AtMostOnce
        QoS.AtLeastOnce -> Delivery.atLeastOnce(PacketId.of(1))
        QoS.ExactlyOnce -> Delivery.exactlyOnce(PacketId.of(1))
    }

internal fun bytes(write: (WriteBuffer) -> Unit): ReadBuffer {
    val b = BufferFactory.managed().allocate((1 shl 15).bytes)
    write(b)
    b.resetForRead()
    return b
}

internal fun ReadBuffer.hex(): String {
    val sb = StringBuilder()
    for (i in position() until limit()) {
        val v = get(i).toInt() and 0xff
        sb.append("0123456789abcdef"[v ushr 4]).append("0123456789abcdef"[v and 0xf])
    }
    return sb.toString()
}

/** Records inbound deliveries; the test settles ordered ones when it chooses. */
internal class RecordingInbound : Inbound {
    val atMostOnce = ArrayList<String>()
    val ordered = ArrayList<Pair<Seq, String>>()

    /** The topic of every delivery, in arrival order. */
    val topics = ArrayList<InboundTopic>()

    /**
     * The name a resolved topic alias stood for when each delivery arrived (null for a name in the frame). A topic is the delivery's
     * only until its call returns, unless a holder retains it: a later remapping gives the memory back, so tests read the name now.
     */
    val resolvedNames = ArrayList<String?>()

    /** The Subscription Identifiers each delivery was handed, as the machine's one walk found them (null: [IDS_UNKNOWN]). */
    val carried = ArrayList<List<Int>?>()

    private fun record(carries: CarriedIds) {
        carried += if (carries.count < 0) null else carries.values.take(carries.count)
    }

    override fun atMostOnce(
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
    ) {
        record(carries)
        atMostOnce += kept.onlyRun().hex()
        topics += topic
        resolvedNames += (topic as? InboundTopic.Resolved)?.name?.text()
        kept.close()
    }

    override fun ordered(
        seq: Seq,
        kept: ByteSegments,
        topic: InboundTopic,
        carries: CarriedIds,
        from: From,
    ): Reception {
        if (readers.isModelled) {
            val wants = readers.of(kept)
            if (!readers.mayTake(wants)) return readers.waits(wants)
        } else if (reception == Reception.Waits) {
            return reception
        }
        record(carries)
        packets[seq] = PacketCopy.of(kept, BufferFactory.managed())
        ordered += seq to kept.onlyRun().hex()
        topics += topic
        resolvedNames += (topic as? InboundTopic.Resolved)?.name?.text()
        kept.close()
        return reception
    }

    // What each handler still has, until it is asked for: the test's handlers never let go of a packet.
    private val packets = HashMap<Seq, PacketCopy.Of>()

    override fun packetOf(seq: Seq): PacketCopy = packets.remove(seq) ?: PacketCopy.Gone

    /** What the application says to a QoS 1/2 message: whether its subscription is there. */
    var reception = Reception.Taken
        set(value) {
            field = value
            changed = true
        }
    private var changed = true

    override fun readersChanged(): Boolean = changed.also { changed = false }

    val releases = ArrayList<Int>()
    val releaseFailures = ArrayList<Int>()

    override fun identifiersReleased(count: Int) {
        releases += count
    }

    override fun releaseNotAnswered(tries: Int) {
        releaseFailures += tries
    }

    /** A model of readers for tests of what waits for whom: which each message waits for, which have room, and the order they keep. */
    val readers = ReadersModel { changed = true }

    override fun readersOf(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Readers = if (readers.isModelled) readers.of(kept) else Readers.None

    override fun tableChanged(): Boolean = !readers.isModelled || readers.isNewTable

    override fun handingOver() = readers.handingOver()

    override fun readersWithRoom(wanted: Readers): Readers = Readers(readers.room.bits and wanted.bits)

    override fun holdBack(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean = readers.holdBack(kept)

    override fun isRead(
        kept: ByteSegments,
        carries: CarriedIds,
    ): Boolean = reception != Reception.Waits

    var connects = ArrayList<Boolean>()

    override fun connected(resumed: Boolean) {
        connects += resumed
    }

    override fun linkEnded() = Unit
}

/** An operation that records how it settled. */
internal class Recorded {
    val milestones = ArrayList<MqttOutcome>()
    var settled: MqttOutcome? = null
    var ended: Failure? = null
}

internal class RecPublish(
    m: MqttMachines<*>,
    body: PublishBody,
    qos: QoS,
    val rec: Recorded = Recorded(),
) : PublishOp(m, body, qos) {
    override fun milestone(outcome: MqttOutcome) {
        rec.milestones += outcome
    }

    override fun settled(outcome: OpResult) {
        rec.settled = MqttOutcome.of(outcome)
    }

    override fun ended(end: Failure) {
        rec.ended = end
    }
}

internal class RecList(
    m: MqttMachines<*>,
    body: ListBody,
    val rec: Recorded = Recorded(),
) : ListOp(m, body) {
    override fun settled(outcome: OpResult) {
        rec.settled = MqttOutcome.of(outcome)
    }

    override fun ended(end: Failure) {
        rec.ended = end
    }
}

internal class RecDisconnect(
    m: MqttMachines<*>,
    val rec: Recorded = Recorded(),
) : DisconnectOp(m) {
    override fun settled(outcome: OpResult) {
        rec.settled = MqttOutcome.of(outcome)
    }

    override fun ended(end: Failure) {
        rec.ended = end
    }
}

/**
 * A session over a scripted link: the session core and its machines, driven one link at a time through the test kit's
 * harness on a virtual clock. No network, no coroutines.
 */
internal class Rig<C : Any>(
    val proto: Proto<C>,
    keepAlive: Int = 0,
    start: SessionStart = SessionStart.Resume,
    window: Int = 16,
    limits: Limits = Limits.Default,
    topicAliasMaximum: Int = 0,
    peer: PeerPolicy<MqttViolation> = PeerPolicy.strict(),
    memory: BufferFactory = BufferFactory.Default,
    records: Records = Records.None,
) {
    val clock = VirtualClock()
    val inbound = RecordingInbound()
    val wire: Wire<C> = proto.wire(keepAlive, start, window, topicAliasMaximum)
    val machines =
        MqttMachines(
            wire,
            limits,
            inbound,
            15.seconds,
            5.seconds,
            peer.rules(Where.Session("rig"), DrainStart { it.drain() }),
            memory,
            records,
        )
    val session = Session(machines, limits, Reconnect.Never, peer.observer, DrainStart { it.drain() })
    lateinit var link: MachineHarness
        private set
    val hasLink: Boolean get() = ::link.isInitialized && !link.isEnded

    init {
        machines.serve(session)
        machines.opened { false }
    }

    /** Opens a link: the first flush writes CONNECT, which is taken and checked. */
    fun open(): MachineHarness {
        val connect = bytes { wire.writeConnect(it, machines.atServer.connectStart) }.hex()
        val written = openRaw()
        if (written != connect) fail("expected CONNECT $connect, wrote $written")
        return link
    }

    /** Opens a link and answers what the first flush wrote (CONNECT), unchecked, as hex. */
    fun openRaw(): String {
        session.driven.opened(LinkInfo.ByteStream, LaneWake { }, clock.now())
        link = MachineHarness(session.driven, clock, 1 shl 16, 1 shl 16)
        link.room(1 shl 16)
        return link.writtenBytes().hex()
    }

    /** Opens a link and answers CONNACK. */
    fun live(
        present: SessionPresent = SessionPresent.Absent,
        receiveMaximum: Int = 0xFFFF,
    ): MachineHarness {
        open()
        link.feed(proto.connAck(present, receiveMaximum))
        return link
    }

    /** Reserves a place for [op], learns its packet identifier, then submits it: persist-before-send's order. */
    fun submit(op: MqttOp): PacketId {
        val id =
            session.reserve(op, { fail("full") }, { fail("ended: $it") }) { seq ->
                val id = op.placed(session, seq)
                session.submit(seq)
                id
            }
        if (hasLink) link.flush()
        return id
    }

    fun subscribe(filter: String = "a/b"): Pair<RecList, PacketId> {
        val op = RecList(machines, proto.subscribeBody(filter, QoS.AtLeastOnce))
        return op to submit(op)
    }

    fun publish(
        qos: QoS,
        topic: String = "t/a",
        payload: String = "p",
    ): Pair<RecPublish, PacketId> {
        val op = RecPublish(machines, proto.publishBody(topic, payload, qos), qos)
        return op to submit(op)
    }

    /** What the client wrote since the last take, as hex. */
    fun written(): String = link.writtenBytes().hex()

    fun settle(
        seq: Seq,
        how: Settlement = Settlement.Done,
    ) {
        machines.places.settle(seq, how)
        link.flush()
    }
}

/**
 * Readers as a client has them, for a test: [of] says which readers a message waits for (by its last character), [room] which of them take
 * a message now. A message that waits holds back every later one that shares a reader, until the next pass offers what waits again.
 */
internal class ReadersModel(
    private val changed: () -> Unit,
) {
    private var named: (Char) -> Readers = { Readers.None }

    var isModelled = false
        private set

    var isNewTable = true

    private var behind = 0L

    var room = Readers.None
        set(value) {
            field = value
            changed()
        }

    /** Says which readers each message waits for. The table is new until a pass has offered what waits to it. */
    fun name(readers: (Char) -> Readers) {
        named = readers
        isModelled = true
        isNewTable = true
    }

    fun of(kept: ByteSegments): Readers =
        named(
            kept
                .onlyRun()
                .hex()
                .takeLast(2)
                .toInt(16)
                .toChar(),
        )

    fun mayTake(wants: Readers): Boolean = wants.bits and behind == 0L && wants.bits and room.bits == wants.bits

    fun waits(wants: Readers): Reception {
        behind = behind or wants.bits
        return Reception.Waits
    }

    fun holdBack(kept: ByteSegments): Boolean {
        behind = behind or of(kept).bits
        return true
    }

    fun handingOver() {
        behind = 0L
        isNewTable = false
    }
}

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.PacketType
import com.ditchoom.sansio.CallBuilder
import com.ditchoom.sansio.CallParts
import com.ditchoom.sansio.LayerLane
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Where

/**
 * What the lane is told by nobody but the client's callers, so that no fact of the session says it: whether a filter still has a reader
 * when its SUBSCRIBE is about to be written, and that a message was taken back. A recording has both as events of the layer `mqtt`,
 * told on the lane when it learned them; a replay's lane is given them again. Off, each is one load and one call.
 */
internal sealed interface LaneEvents {
    fun standing(
        op: ListOp,
        broker: SessionAtBroker,
    ): Standing = op.standing(broker)

    /** [op], which its caller took back, is settled so. */
    fun takenBack(op: MqttOp) = Unit

    /** Whether nobody reads the filter of [op], which waits for its first write: asked when a caller said that one may be left. */
    fun isUnread(op: ListOp): Boolean = op.standing(SessionAtBroker.Kept) === Standing.Unwanted

    object Off : LaneEvents

    class On(
        val replaying: Replaying.On,
        private val session: () -> Where.Session,
    ) : LaneEvents {
        val lane: LayerLane by lazy(LazyThreadSafetyMode.PUBLICATION) { replaying.lane(session(), LAYER) }

        override fun standing(
            op: ListOp,
            broker: SessionAtBroker,
        ): Standing = op.standing(broker).also { lane.tell(STANDING, op.seq.raw, if (it === Standing.Wanted) WANTED else UNWANTED) }

        override fun takenBack(op: MqttOp) = lane.tell(TAKEN_BACK, op.seq.raw)

        override fun isUnread(op: ListOp): Boolean = super.isUnread(op).also { if (it) lane.tell(UNREAD, op.seq.raw) }
    }

    /**
     * A replay's: the answers the recorded lane got for each place, in order. What it answers is told to [kept] again, the replay's own
     * recording: a file made from that (a scrubbed one, a shorter one) has it too.
     */
    class Again : LaneEvents {
        private val standings = HashMap<Long, ArrayDeque<Standing>>()
        private val unread = HashSet<Long>()
        var kept: LaneEvents = Off

        fun hear(event: CallParts) {
            standings
                .getOrPut(event.number(0)) { ArrayDeque() }
                .addLast(if (event.number(1) == WANTED) Standing.Wanted else Standing.Unwanted)
        }

        /** Nobody reads the filter of the operation at [place] any more. */
        fun left(place: Long) {
            unread.add(place)
        }

        override fun standing(
            op: ListOp,
            broker: SessionAtBroker,
        ): Standing = (standings[op.seq.raw]?.removeFirstOrNull() ?: op.standing(broker)).also { tell(STANDING, op, it) }

        override fun takenBack(op: MqttOp) = kept.takenBack(op)

        override fun isUnread(op: ListOp): Boolean = unread.remove(op.seq.raw).also { if (it) tell(UNREAD, op) }

        private fun tell(
            event: String,
            op: MqttOp,
        ) {
            val on = kept
            if (on is On) on.lane.tell(event, op.seq.raw)
        }

        private fun tell(
            event: String,
            op: MqttOp,
            standing: Standing,
        ) {
            val on = kept
            if (on is On) on.lane.tell(event, op.seq.raw, if (standing === Standing.Wanted) WANTED else UNWANTED)
        }
    }

    companion object {
        const val LAYER = "mqtt"
        const val STANDING = "standing"
        const val TAKEN_BACK = "taken-back"
        const val UNREAD = "unread"
        private const val WANTED = 1L
        private const val UNWANTED = 0L
    }
}

/** A client's call as a recording has it: numbers and parts in one order, written here and read here. */
internal object SavedCall {
    const val PUBLISH = "publish"
    const val SUBSCRIBE = "subscribe"
    const val UNSUBSCRIBE = "unsubscribe"
    const val DISCONNECT = "disconnect"

    /** The parts of a PUBLISH that are the application's content: its payload. */
    const val PAYLOAD_PART = 1

    /** The numbers every call starts with: its place, then where it waits ([Turn]); a PUBLISH has its age when it was submitted after them. */
    const val PLACE = 0
    const val TURN = 1
    const val AGE = 2
    const val NUMBERS_BEFORE_A_LISTS_OWN = 2

    @Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops the builder on purpose
    fun save(
        op: MqttOp,
        into: CallBuilder,
    ) {
        when (op) {
            is PublishOp -> publish(op, into)
            is ListOp -> {
                val _ = into.kind(if (op.body.type == PacketType.Subscribe) SUBSCRIBE else UNSUBSCRIBE).places(op)
                op.body.save({ val _ = into.text(it) }, { val _ = into.number(it.toLong()) })
            }
            is DisconnectOp -> {
                val _ = into.kind(DISCONNECT).places(op)
            }
        }
    }

    private fun CallBuilder.places(op: MqttOp): CallBuilder = number(op.seq.raw).number(op.turn.ordinal.toLong())

    /** The whole packet, and its payload apart: a scrub overwrites the payload and leaves a packet that can be read. */
    @Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops the builder on purpose
    private fun publish(
        op: PublishOp,
        into: CallBuilder,
    ) {
        val on = op.machines.saving
        // Whoever asks for a call to be saved is this session's recording.
        if (on !is LaneEvents.On) return
        val age =
            on.replaying.clock
                .now()
                .raw - op.placedAt
        val packet = on.replaying.memory.allocate(op.body.size.bytes)
        try {
            op.body.write(packet, op.delivery(redelivery = false))
            packet.resetForRead()
            val payloadAt = packet.limit() - op.body.payloadBytes
            val _ =
                into
                    .kind(PUBLISH)
                    .places(op)
                    .number(age)
                    .content(packet.slice(0, payloadAt))
                    .content(packet.slice(payloadAt, op.body.payloadBytes))
        } finally {
            packet.freeNativeMemory()
        }
    }

    /** The packet of a saved PUBLISH, whole again, in [memory] of its own. */
    fun packetOf(
        call: CallParts,
        memory: com.ditchoom.buffer.BufferFactory,
    ): ReadBuffer {
        val packet = memory.allocate((call.partSize(0) + call.partSize(PAYLOAD_PART)).bytes)
        call.writePartTo(0, packet)
        call.writePartTo(PAYLOAD_PART, packet)
        packet.resetForRead()
        return packet
    }
}

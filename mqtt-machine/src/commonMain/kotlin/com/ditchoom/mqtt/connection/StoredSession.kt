@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.ProtocolVersion
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.PublishKey
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.Leaves
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord

/** What a session was when its process ended, read back from its store: the messages of both directions, oldest first, and its subscriptions. */
internal class StoredSession private constructor(
    val lastEntry: Long,
    val beginning: Beginning,
    val outbound: List<Message>,
    val inbound: List<Message>,
    /** Of the server's messages that were handled, and that it had not let go of. */
    val handled: List<Identifier>,
    /** Of messages of ours that nobody waits for any more, and that the server may hold. */
    val sent: List<Identifier>,
    val subscriptions: List<Subscribed>,
    /** Subscriptions the application dropped, and that the server may still hold: UNSUBSCRIBE is owed. */
    val dropped: List<Subscribed>,
    /** Entries of subscriptions that a later one for the same filter took the place of, and that the process did not live to put over. */
    val superseded: List<Long>,
) {
    /** Whether a server ever accepted the session. */
    sealed interface Beginning {
        object NotYet : Beginning

        class Accepted(
            val version: ProtocolVersion,
        ) : Beginning
    }

    /** One subscription and the number of its entry. */
    class Subscribed(
        val entry: Long,
        val what: StoredSubscription,
    )

    /** One stored PUBLISH, whole, and how far its exchange was. */
    class Message(
        val entry: Long,
        val at: StoredAt,
        val packet: PlatformBuffer,
        val progress: Progress,
        /** Ours: what the application named it. */
        val key: PublishKey = PublishKey.None,
    ) {
        private enum class Owner { Session, Client }

        private var owner = Owner.Session

        /** A client has the packet, and gives it back. */
        fun taken() {
            owner = Owner.Client
        }

        /** Gives the packet back, unless a client has it. */
        fun free() {
            if (owner == Owner.Session) packet.freeNativeMemory()
        }
    }

    enum class Progress {
        /** Nothing but the message is stored. Ours may have left. */
        Stored,

        /** Ours: it was stored while no link was up, and has never left. */
        NeverSent,

        /** Ours, QoS 2: the server has it. */
        ServerHasIt,

        /** The server's: the application is done with it. */
        Handled,

        /** The server's, QoS 2: it let go of the identifier, and the application is not done with it. */
        Released,
    }

    /** Packet identifier [id] of a QoS 2 message that is not stored itself. */
    class Identifier(
        val entry: Long,
        val id: Int,
    )

    /** Gives back the packets nobody will restore. */
    fun free() {
        for (message in outbound) message.free()
        for (message in inbound) message.free()
    }

    sealed interface Reading {
        class Read(
            val session: StoredSession,
        ) : Reading

        class Failed(
            val why: StoreFailure,
        ) : Reading
    }

    /** Whether a server may hold this session: only then the client may ask to resume it. */
    val exists: Boolean
        get() =
            beginning is Beginning.Accepted || outbound.isNotEmpty() || inbound.isNotEmpty() || handled.isNotEmpty() ||
                sent.isNotEmpty() || subscriptions.isNotEmpty() || dropped.isNotEmpty()

    companion object {
        /** A session nothing is stored for. */
        val Empty =
            StoredSession(0, Beginning.NotYet, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

        /** Reads what [engine] holds for [key]; the packets are copied into [memory]. */
        suspend fun read(
            engine: MqttStoreEngine,
            key: SessionKey,
            memory: BufferFactory,
        ): Reading {
            val outbound = ArrayList<Message>()
            val inbound = ArrayList<Message>()
            var reading: Reading = Reading.Failed(StoreFailure.Closed)
            try {
                reading = read(engine, key, memory, outbound, inbound)
                return reading
            } finally {
                // Not to its end, for whatever reason, a caller that left among them: what was copied by then belongs to nobody.
                if (reading !is Reading.Read) for (message in outbound + inbound) message.free()
            }
        }

        private suspend fun read(
            engine: MqttStoreEngine,
            key: SessionKey,
            memory: BufferFactory,
            outbound: MutableList<Message>,
            inbound: MutableList<Message>,
        ): Reading {
            val opened = ArrayList<StoredRecord.Opened>()
            val noted = HashMap<Long, Progress>()
            val droppedEntries = HashSet<Long>()
            val end =
                engine.recover(key) { record ->
                    when (record) {
                        is StoredRecord.Opened -> opened += record
                        is StoredRecord.Noted ->
                            when (record.note) {
                                EntryNote.Leaving -> noted[record.entry.raw] = Progress.Stored
                                EntryNote.PeerHasIt -> noted[record.entry.raw] = Progress.ServerHasIt
                                EntryNote.Handled -> noted[record.entry.raw] = Progress.Handled
                                EntryNote.Released -> noted[record.entry.raw] = Progress.Released
                                EntryNote.Dropped -> droppedEntries += record.entry.raw
                                EntryNote.Over -> Unit
                            }
                    }
                }
            if (end is Recovered.Failed) return Reading.Failed(end.why)
            val handled = ArrayList<Identifier>()
            val sent = ArrayList<Identifier>()
            val subscriptions = LinkedHashMap<String, Subscribed>()
            val superseded = ArrayList<Long>()
            var beginning: Beginning = Beginning.NotYet
            for (record in opened) {
                val into =
                    when (val kind = record.kind) {
                        is EntryKind.OutboundPublish -> {
                            val first = if (kind.leaves == Leaves.Later) Progress.NeverSent else Progress.Stored
                            engine.reading(key, record.entry, { return Reading.Failed(it) }, { copyOf(it, memory) }) { packet ->
                                outbound += Message(record.entry.raw, record.at, packet, noted[record.entry.raw] ?: first, kind.key)
                            }
                            continue
                        }
                        EntryKind.InboundPublish -> inbound
                        EntryKind.Subscription -> {
                            engine.reading(key, record.entry, { return Reading.Failed(it) }, { StoredSubscription.decode(it) }) { read ->
                                when (read) {
                                    is StoredSubscription.Decoded.Unreadable -> return Reading.Failed(read.why)
                                    // The last one of a filter is what the server was asked for last.
                                    is StoredSubscription.Decoded.Of -> {
                                        val last = Subscribed(record.entry.raw, read.subscription)
                                        subscriptions.put(read.subscription.filter.toString(), last)?.let { superseded += it.entry }
                                    }
                                }
                            }
                            continue
                        }
                        EntryKind.HandledIdentifier -> {
                            engine.reading(key, record.entry, { return Reading.Failed(it) }, { IdentifierRecord.decode(it) }) { id ->
                                handled += Identifier(record.entry.raw, id)
                            }
                            continue
                        }
                        EntryKind.SentIdentifier -> {
                            engine.reading(key, record.entry, { return Reading.Failed(it) }, { IdentifierRecord.decode(it) }) { id ->
                                sent += Identifier(record.entry.raw, id)
                            }
                            continue
                        }
                        EntryKind.Session -> {
                            engine.reading(key, record.entry, { return Reading.Failed(it) }, { SessionRecord.decode(it) }) { read ->
                                when (read) {
                                    is SessionRecord.Decoded.Unreadable -> return Reading.Failed(read.why)
                                    is SessionRecord.Decoded.Of -> beginning = Beginning.Accepted(read.version)
                                }
                            }
                            continue
                        }
                    }
                engine.reading(key, record.entry, { return Reading.Failed(it) }, { copyOf(it, memory) }) { packet ->
                    into += Message(record.entry.raw, record.at, packet, noted[record.entry.raw] ?: Progress.Stored)
                }
            }
            val last = opened.maxOfOrNull { it.entry.raw } ?: 0
            val (dropped, kept) = subscriptions.values.partition { it.entry in droppedEntries }
            return Reading.Read(StoredSession(last, beginning, outbound, inbound, handled, sent, kept, dropped, superseded))
        }

        private fun copyOf(
            bytes: ReadBuffer,
            memory: BufferFactory,
        ): PlatformBuffer {
            val copy = memory.allocate(bytes.remaining().bytes)
            try {
                copy.write(bytes)
            } catch (e: Throwable) {
                copy.freeNativeMemory()
                throw e
            }
            copy.resetForRead()
            return copy
        }

        private suspend inline fun <R> MqttStoreEngine.reading(
            key: SessionKey,
            entry: EntryNumber,
            failed: (StoreFailure) -> Unit,
            noinline block: (ReadBuffer) -> R,
            then: (R) -> Unit,
        ) = when (val read = read(key, entry, block)) {
            is StoreRead.Failed -> failed(read.why)
            StoreRead.Gone -> Unit
            is StoreRead.Read -> then(read.value)
        }
    }
}

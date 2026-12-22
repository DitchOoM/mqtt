@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.mqtt.store.StoreRead
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.store.StoredRecord

/** What a session owed when its process ended, read back from its store: the messages of both directions, oldest first. */
internal class StoredSession private constructor(
    val lastEntry: Long,
    val outbound: List<Message>,
    val inbound: List<Message>,
) {
    /** One stored PUBLISH, whole, and how far its exchange was. */
    class Message(
        val entry: Long,
        val at: StoredAt,
        val packet: PlatformBuffer,
        /** Our QoS 2 message: the server has it. The server's message: the application is done with it. */
        val progress: Progress,
    )

    enum class Progress { Stored, Noted }

    sealed interface Reading {
        class Read(
            val session: StoredSession,
        ) : Reading

        class Failed(
            val why: StoreFailure.AtWork,
        ) : Reading
    }

    val isEmpty: Boolean get() = outbound.isEmpty() && inbound.isEmpty()

    companion object {
        /** A session nothing is stored for. */
        val Empty = StoredSession(0, emptyList(), emptyList())

        /** Reads what [engine] holds for [key]; the packets are copied into [memory]. */
        suspend fun read(
            engine: MqttStoreEngine,
            key: SessionKey,
            memory: BufferFactory,
        ): Reading {
            val opened = ArrayList<StoredRecord.Opened>()
            val noted = HashSet<Long>()
            val end =
                engine.recover(key) { record ->
                    when (record) {
                        is StoredRecord.Opened -> opened += record
                        is StoredRecord.Noted ->
                            if (record.note == EntryNote.PeerHasIt || record.note == EntryNote.Handled) noted += record.entry.raw
                    }
                }
            if (end is Recovered.Failed) return Reading.Failed(end.why)
            val outbound = ArrayList<Message>()
            val inbound = ArrayList<Message>()
            for (record in opened) {
                val into =
                    when (record.kind) {
                        EntryKind.OutboundPublish -> outbound
                        EntryKind.InboundPublish -> inbound
                        EntryKind.Subscription -> continue
                    }
                val read =
                    engine.read(key, record.entry) { bytes ->
                        val copy = memory.allocate(bytes.remaining().bytes)
                        copy.write(bytes)
                        copy.resetForRead()
                        copy
                    }
                when (read) {
                    is StoreRead.Failed -> return Reading.Failed(read.why)
                    StoreRead.Gone -> Unit
                    is StoreRead.Read -> {
                        val progress = if (record.entry.raw in noted) Progress.Noted else Progress.Stored
                        into += Message(record.entry.raw, record.at, read.value, progress)
                    }
                }
            }
            return Reading.Read(StoredSession(opened.maxOfOrNull { it.entry.raw } ?: 0, outbound, inbound))
        }
    }
}

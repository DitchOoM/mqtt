@file:OptIn(MqttEngineApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.stored
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.EntryKind
import com.ditchoom.mqtt.store.EntryNote
import com.ditchoom.mqtt.store.EntryNumber
import com.ditchoom.mqtt.store.InMemoryRecords
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.Noted
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.mqtt.v5.DisconnectReason
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** One process: from moment [endsAt] on, nothing it does reaches the disk or the broker. */
private class Life(
    private val endsAt: Int,
) {
    var moments = 0
        private set
    private var armed = false

    /** From now on the moments are counted. */
    fun arm() {
        armed = true
    }

    /** The next moment; false when the process did not live to see it. */
    fun moment(): Boolean {
        if (!armed) return true
        if (moments < endsAt) moments++
        return moments < endsAt
    }

    val isArmed: Boolean get() = armed

    val isOver: Boolean get() = armed && moments >= endsAt
}

/** Once the end began, a pass is on the disk only when the test says that the storage has written ([writes]): a packet of the same pass may be faster. */
private class Disk(
    private val life: Life,
    private val engine: MqttStoreEngine,
) : MqttStoreEngine by engine {
    override fun append(
        session: SessionKey,
        entry: EntryNumber,
        kind: EntryKind,
        bytes: ByteSegments,
        at: StoredAt,
        done: Place,
    ): Append = if (life.moment()) engine.append(session, entry, kind, bytes, at, done) else Append.Taken

    override fun note(
        session: SessionKey,
        entry: EntryNumber,
        note: EntryNote,
        done: Place,
    ): Noted = if (life.moment()) engine.note(session, entry, note, done) else Noted.Taken

    override fun forget(
        session: SessionKey,
        done: Place,
    ): Noted = if (life.moment()) engine.forget(session, done) else Noted.Taken

    private var unwritten = 0

    override fun endOfPass() {
        if (!life.isArmed) return engine.endOfPass()
        unwritten++
    }

    /** The storage writes what it was given. */
    fun writes() {
        if (unwritten == 0) return
        unwritten = 0
        if (life.moment()) engine.endOfPass()
    }
}

/**
 * An app that ends its session, its process ended at every moment of it (before each call of the store, before what a pass gave it is on
 * the disk, and before the broker is told).
 * Whatever the moment: the disk holds the whole session or none of it, and when the broker was told to forget, the disk holds none.
 */
abstract class EndSessionCrashTests<C : Any> internal constructor(
    private val proto: Proto<C>,
) {
    private class Outcome(
        val moments: Int,
        val told: Boolean,
    )

    private suspend fun kotlinx.coroutines.test.TestScope.process(
        disk: InMemoryRecords,
        endsAt: Int,
    ): Outcome {
        val life = Life(endsAt)
        lateinit var storage: Disk
        val s = StoredClient.open(proto, this, disk, around = { Disk(life, it).also { d -> storage = d } })
        s.rig.live()
        backgroundScope.launch { s.rig.mqtt.subscribe(TopicFilter.of("t"), QoS.AtLeastOnce) { awaitCancellation() } }
        s.answers()
        val subscribe = s.rig.packets().single { it.startsWith("82") }
        s.rig.feed(proto.subAck(s.rig.listId(subscribe), QoS.AtLeastOnce))
        s.publish("a", Confirmed.AtLeastOnce)
        s.answers()
        s.rig.packets()
        val before = s.engine.stored().size
        assertTrue(before >= 2, "a subscription and a publish are stored")
        // From here on a process that is over reaches nothing: the moments are counted from the start of the end.
        life.arm()
        val start = 0
        val ended = backgroundScope.async { s.rig.mqtt.endSession() }
        var told = false
        repeat(30) {
            s.rig.step()
            val sent = s.rig.packets()
            if (sent.any { it.startsWith("e0") }) {
                if (!life.moment()) return Outcome(life.moments - start, told)
                if (proto === V5) {
                    told = true
                } else {
                    s.rig.link.finish()
                    s.rig.step()
                    val second = s.rig.transport.open()
                    if (life.moment()) {
                        second.feed(proto.connAck(com.ditchoom.mqtt.SessionPresent.Absent, 0xFFFF))
                        s.rig.step()
                        told = true
                        second.finish()
                        s.rig.step()
                    }
                }
            }
            // The broker is faster than the storage: whatever it was told is told before the pass is on the disk.
            storage.writes()
            s.settle { life.moment() }
            if (life.isOver) return Outcome(life.moments - start, told)
        }
        ended.cancel()
        return Outcome(life.moments - start, told)
    }

    @Test
    fun theDiskHoldsTheWholeSessionOrNoneAtEveryMomentAndIsEmptyOnceTheBrokerWasTold() =
        runTest {
            var endsAt = Int.MAX_VALUE
            var moments = Int.MAX_VALUE
            var step = 0
            while (true) {
                val disk = InMemoryRecords()
                val result = process(disk, endsAt)
                val engine = StoredClient.open(proto, this, disk).engine
                val left = engine.stored().size
                if (endsAt == Int.MAX_VALUE) {
                    moments = result.moments
                    assertTrue(moments >= 4, "the end has moments to end the process at: ${result.moments}")
                    assertTrue(left == 0, "an end that was not interrupted leaves nothing: $left")
                    assertTrue(result.told, "the broker was told")
                } else {
                    assertTrue(left == 0 || left >= 2, "ended at moment $endsAt: neither the whole session nor none ($left entries)")
                    assertTrue(
                        !result.told || left == 0,
                        "ended at moment $endsAt: the broker was told, and the store still has $left entries",
                    )
                }
                engine.close()
                step++
                if (step > moments + 40) break
                endsAt = step
            }
        }
}

class EndSessionCrash311Test : EndSessionCrashTests<Unit>(V311)

class EndSessionCrash5Test : EndSessionCrashTests<DisconnectReason>(V5)

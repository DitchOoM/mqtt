@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.store.Append
import com.ditchoom.mqtt.store.InMemoryStoreEngine
import com.ditchoom.mqtt.store.MqttStoreEngine
import com.ditchoom.mqtt.store.MqttStoreEngineFactory
import com.ditchoom.mqtt.store.Place
import com.ditchoom.mqtt.store.PlaceSettler
import com.ditchoom.mqtt.store.RecordKind
import com.ditchoom.mqtt.store.Recovered
import com.ditchoom.mqtt.store.RecoveredRecord
import com.ditchoom.sansio.Settlement

private fun good(settler: PlaceSettler): MqttStoreEngine = InMemoryStoreEngine(settler, BufferFactory.managed())

/** Each is a plausible bug in an engine, and the contract rule it must break. */
internal object BrokenStoreEngines {
    /** Forgets to settle. */
    val neverSettles = MqttStoreEngineFactory { good { _, _ -> com.ditchoom.sansio.Settle.Settled } }

    /** Settles every place twice. */
    val settlesTwice =
        MqttStoreEngineFactory { settler ->
            good { place, how ->
                settler.settle(place, how)
                settler.settle(place, how)
            }
        }

    /** Settles every place Abandoned although it stored it. */
    val abandonsWhatItStored = MqttStoreEngineFactory { settler -> good { place, _ -> settler.settle(place, Settlement.Abandoned) } }

    /** Settles the places of one pass in reverse. */
    val settlesInReverse =
        MqttStoreEngineFactory { settler ->
            val held = ArrayList<Pair<Place, Settlement>>()
            val inner = good { place, how -> held.add(place to how).let { com.ditchoom.sansio.Settle.Settled } }
            object : MqttStoreEngine by inner {
                override fun endOfPass() {
                    inner.endOfPass()
                    held.asReversed().forEach { (place, how) -> settler.settle(place, how) }
                    held.clear()
                }
            }
        }

    /** Keeps a share of the bytes it was handed and never closes it. */
    val leaksTheBytes =
        MqttStoreEngineFactory { settler ->
            val inner = good(settler)
            object : MqttStoreEngine by inner {
                override fun append(
                    session: SessionKey,
                    record: RecordKind,
                    bytes: ByteSegments,
                    done: Place,
                ): Append = inner.append(session, record, bytes.share(), done)
            }
        }

    /** Files every record under one session. */
    val mixesSessions =
        MqttStoreEngineFactory { settler ->
            val inner = good(settler)
            var first: SessionKey? = null
            object : MqttStoreEngine by inner {
                override fun append(
                    session: SessionKey,
                    record: RecordKind,
                    bytes: ByteSegments,
                    done: Place,
                ): Append {
                    val key = first ?: session.also { first = it }
                    return inner.append(key, record, bytes, done)
                }

                override suspend fun recover(
                    session: SessionKey,
                    each: RecoveredRecord.() -> Unit,
                ): Recovered = inner.recover(first ?: session, each)
            }
        }

    /** Replays a session's records newest first. */
    val replaysNewestFirst =
        MqttStoreEngineFactory { settler ->
            val inner = good(settler)
            object : MqttStoreEngine by inner {
                override suspend fun recover(
                    session: SessionKey,
                    each: RecoveredRecord.() -> Unit,
                ): Recovered {
                    val all = ArrayList<Pair<RecordKind, PlatformBuffer>>()
                    val result =
                        inner.recover(session) {
                            val copy = BufferFactory.managed().allocate(bytes.remaining().bytes)
                            copy.write(bytes)
                            copy.resetForRead()
                            all.add(kind to copy)
                        }
                    all.asReversed().forEach { (kind, copy) -> RecoveredRecord(kind, copy).each() }
                    return result
                }
            }
        }

    /** Answers Full, yet closes the bytes and settles the place as if it had taken them. */
    val fullButTakesIt =
        MqttStoreEngineFactory { settler ->
            val inner = InMemoryStoreEngine(settler, BufferFactory.managed(), maxPerPass = 3)
            object : MqttStoreEngine by inner {
                override fun append(
                    session: SessionKey,
                    record: RecordKind,
                    bytes: ByteSegments,
                    done: Place,
                ): Append =
                    when (val answer = inner.append(session, record, bytes, done)) {
                        Append.Full -> {
                            bytes.close()
                            settler.settle(done, Settlement.Done)
                            answer
                        }
                        Append.Taken -> answer
                    }
            }
        }

    /** Says nothing was stored when asked about an unknown session, but a count of zero replays otherwise: it always reports Replayed. */
    val alwaysReplayed =
        MqttStoreEngineFactory { settler ->
            val inner = good(settler)
            object : MqttStoreEngine by inner {
                override suspend fun recover(
                    session: SessionKey,
                    each: RecoveredRecord.() -> Unit,
                ): Recovered {
                    inner.recover(session, each)
                    return Recovered.Replayed(0)
                }
            }
        }
}

@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Settlement

/** Each is a plausible bug in an engine, and breaks one rule of the contract. */
internal object BrokenStoreEngines {
    val neverSettles = Around.engine({ PlaceSettler { _, _ -> Settle.Settled } }) { engine, _ -> engine }

    val settlesTwice =
        Around.engine({ s ->
            PlaceSettler { place, how ->
                s.settle(place, how)
                s.settle(place, how)
            }
        }) { engine, _ -> engine }

    val settlesInReverse: Around
        get() {
            val held = ArrayList<Pair<Place, Settlement>>()
            return Around.engine({
                PlaceSettler { place, how ->
                    held += place to how
                    Settle.Settled
                }
            }) { engine, settler ->
                object : MqttStoreEngine by engine {
                    override fun endOfPass() {
                        engine.endOfPass()
                        held.asReversed().forEach { (place, how) -> settler.settle(place, how) }
                        held.clear()
                    }
                }
            }
        }

    /** Says "stored" when it took the record, before the commit. */
    val settlesBeforeTheCommit =
        Around.engine({ PlaceSettler { _, _ -> Settle.Settled } }) { engine, settler ->
            object : Changed(engine) {
                override fun taken(place: Place) {
                    settler.settle(place, Settlement.Done)
                }
            }
        }

    /** Calls the records of a failed store stored. */
    val hidesAFailure = Around.engine({ s -> PlaceSettler { place, _ -> s.settle(place, Settlement.Done) } }) { engine, _ -> engine }

    val commitsEachRecord =
        Around.engine { engine, _ ->
            object : Changed(engine) {
                override fun taken(place: Place) = engine.endOfPass()
            }
        }

    val leaksTheBytes =
        Around.engine { engine, _ ->
            object : MqttStoreEngine by engine {
                override fun append(
                    session: SessionKey,
                    entry: EntryNumber,
                    kind: EntryKind,
                    bytes: ByteSegments,
                    at: StoredAt,
                    done: Place,
                ): Append = engine.append(session, entry, kind, bytes.share(), at, done)
            }
        }

    /** Says "stored" while it still reads the message's own memory. */
    val closesTooLate: Around
        get() {
            val held = ArrayList<ByteSegments>()
            return Around.engine { engine, _ ->
                object : MqttStoreEngine by engine {
                    override fun append(
                        session: SessionKey,
                        entry: EntryNumber,
                        kind: EntryKind,
                        bytes: ByteSegments,
                        at: StoredAt,
                        done: Place,
                    ): Append {
                        val reading = bytes.share()
                        return engine
                            .append(
                                session,
                                entry,
                                kind,
                                bytes,
                                at,
                                done,
                            ).also { if (it is Append.Taken) held += reading else reading.close() }
                    }

                    override fun endOfPass() {
                        engine.endOfPass()
                        held.forEach { it.close() }
                        held.clear()
                    }
                }
            }
        }

    /** Keeps the sessions of every broker and client id as one. */
    val mixesSessions =
        Around.engine { engine, _ ->
            val one = SessionKey(BrokerEndpoint("b"), ClientId("c"))
            object : MqttStoreEngine by engine {
                override suspend fun recover(
                    session: SessionKey,
                    each: (StoredRecord) -> Unit,
                ): Recovered = engine.recover(one, each)

                override fun append(
                    session: SessionKey,
                    entry: EntryNumber,
                    kind: EntryKind,
                    bytes: ByteSegments,
                    at: StoredAt,
                    done: Place,
                ): Append = engine.append(one, EntryNumber(entry.raw + session.hashCode()), kind, bytes, at, done)
            }
        }

    val replaysNewestFirst =
        Around.engine { engine, _ ->
            object : MqttStoreEngine by engine {
                override suspend fun recover(
                    session: SessionKey,
                    each: (StoredRecord) -> Unit,
                ): Recovered {
                    val all = ArrayList<StoredRecord>()
                    val end = engine.recover(session) { all += it }
                    all.asReversed().forEach(each)
                    return end
                }
            }
        }

    /** Drops one kind of note and says it is stored: the peer's PUBREC, PUBREL, or that the application is done. */
    fun forgetsTheNote(lost: EntryNote) =
        Around.engine { engine, _ ->
            object : MqttStoreEngine by engine {
                override fun note(
                    session: SessionKey,
                    entry: EntryNumber,
                    note: EntryNote,
                    done: Place,
                ): Noted = engine.note(session, if (note == lost) EntryNumber(-1) else entry, note, done)
            }
        }

    /** Refuses notes too when it is full. */
    val refusesNotesWhenFull =
        Around.engine { engine, _ ->
            var full = false
            object : MqttStoreEngine by engine {
                override fun append(
                    session: SessionKey,
                    entry: EntryNumber,
                    kind: EntryKind,
                    bytes: ByteSegments,
                    at: StoredAt,
                    done: Place,
                ): Append = engine.append(session, entry, kind, bytes, at, done).also { full = it is Append.StoreFull }

                override fun note(
                    session: SessionKey,
                    entry: EntryNumber,
                    note: EntryNote,
                    done: Place,
                ): Noted = if (full) Noted.PassFull else engine.note(session, entry, note, done)
            }
        }

    /** Refuses every kind of entry when it is full. */
    val refusesSmallRecordsWhenFull =
        Around.engine { engine, _ ->
            var full: Append = Append.Taken
            object : MqttStoreEngine by engine {
                override fun append(
                    session: SessionKey,
                    entry: EntryNumber,
                    kind: EntryKind,
                    bytes: ByteSegments,
                    at: StoredAt,
                    done: Place,
                ): Append =
                    if (full is Append.StoreFull) {
                        full
                    } else {
                        engine.append(session, entry, kind, bytes, at, done).also { full = it }
                    }
            }
        }

    /** Takes the identifiers when it is full, and refuses the subscription that would empty it. */
    val refusesSubscriptionsWhenFull =
        Around.engine { engine, _ ->
            var full: Append = Append.Taken
            object : MqttStoreEngine by engine {
                override fun append(
                    session: SessionKey,
                    entry: EntryNumber,
                    kind: EntryKind,
                    bytes: ByteSegments,
                    at: StoredAt,
                    done: Place,
                ): Append {
                    val before = full
                    if (kind == EntryKind.Subscription && before is Append.StoreFull) return before
                    return engine.append(session, entry, kind, bytes, at, done).also { if (it is Append.StoreFull) full = it }
                }
            }
        }

    /** Keeps the first note of each entry only. */
    val replaysOnlyTheFirstNote =
        Around.engine { engine, _ ->
            object : MqttStoreEngine by engine {
                override suspend fun recover(
                    session: SessionKey,
                    each: (StoredRecord) -> Unit,
                ): Recovered {
                    val noted = HashSet<EntryNumber>()
                    return engine.recover(session) { if (it !is StoredRecord.Noted || noted.add(it.entry)) each(it) }
                }
            }
        }

    /** Counts what it was given and never what is over. */
    val fillNeverFalls =
        Around.engine { engine, _ ->
            object : MqttStoreEngine by engine {
                private var most = engine.fill
                override val fill: StoreFill.Of get() = engine.fill.let { if (it.entries > most.entries) it.also { most = it } else most }
            }
        }

    /** Lets everybody in: no lock. */
    val opensForEverybody =
        Around { settler, store ->
            when (val opening = store.open(settler)) {
                is StoreOpening.Opened -> opening
                is StoreOpening.Refused ->
                    InMemoryStore(
                        com.ditchoom.sansio.testkit
                            .LiveBuffers(),
                    ).open(settler)
            }
        }

    private abstract class Changed(
        private val engine: MqttStoreEngine,
    ) : MqttStoreEngine by engine {
        abstract fun taken(place: Place)

        override fun append(
            session: SessionKey,
            entry: EntryNumber,
            kind: EntryKind,
            bytes: ByteSegments,
            at: StoredAt,
            done: Place,
        ): Append = engine.append(session, entry, kind, bytes, at, done).also { if (it is Append.Taken) taken(done) }

        override fun note(
            session: SessionKey,
            entry: EntryNumber,
            note: EntryNote,
            done: Place,
        ): Noted = engine.note(session, entry, note, done).also { if (it is Noted.Taken) taken(done) }

        override fun forget(
            session: SessionKey,
            done: Place,
        ): Noted = engine.forget(session, done).also { if (it is Noted.Taken) taken(done) }
    }
}

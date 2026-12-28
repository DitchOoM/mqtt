@file:OptIn(MqttEngineApi::class, InternalBufferApi::class)

package com.ditchoom.mqtt.store

import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.pool.byteSegmentsOfChunk
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.mqtt.BrokerEndpoint
import com.ditchoom.mqtt.ClientId
import com.ditchoom.mqtt.SessionKey
import com.ditchoom.mqtt.client.MqttStore
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.testkit.contract.StoreEngineContract
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.testkit.LiveBuffers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class InMemoryStoreContractTest : StoreEngineContract(InMemoryMedium.of())

/** A pass of three records: it answers PassFull, and one loop pass takes several commits. Full by bytes, not by entries. */
class InMemoryStoreWithSmallPassesContractTest :
    StoreEngineContract(InMemoryMedium.of(maxPerPass = 3, small = StoreBounds(Long.MAX_VALUE, bytes = 64)))

/** The suite accepts a store that settles after the pass, as one that writes on another thread does. */
class InMemoryStoreThatSettlesLaterContractTest : StoreEngineContract(InMemoryMedium.of(settles = InMemoryMedium.Settles.Later))

class InMemoryStoreMemoryTest {
    private val key = SessionKey(BrokerEndpoint("broker.test:1883"), ClientId("rig"))

    @Test
    fun bothWaysToMakeOneGiveItTheSameBounds() =
        runTest {
            val stores = listOf(InMemoryStore(LiveBuffers()), MqttStore.inMemory(key.broker).engine)
            for (store in stores) {
                val fill = assertIs<StoreOpening.Opened>(store.open { _, _ -> Settle.Settled }).engine.fill
                assertSame(StoreBounds.Default, fill.bounds)
            }
        }

    @Test
    fun anEntryThatIsOverOrForgottenGivesItsMemoryBack() =
        runTest {
            val memory = LiveBuffers()
            val opening = InMemoryStore(memory).open { _, _ -> Settle.Settled }
            val engine = assertIs<StoreOpening.Opened>(opening).engine
            for (i in 1L..3L) {
                engine.append(
                    key,
                    EntryNumber(i),
                    EntryKind.InboundPublish,
                    byteSegmentsOfChunk("m$i".toReadBuffer()),
                    StoredAt(0),
                    Place(i),
                )
            }
            engine.note(key, EntryNumber(1), EntryNote.Over, Place(4))
            engine.endOfPass()
            assertEquals(2, memory.live)
            engine.forget(key, Place(5))
            engine.endOfPass()
            memory.assertNoneLive()
        }
}

@file:OptIn(MqttEngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.connection.MqttEngineApi
import com.ditchoom.mqtt.connection.Records
import com.ditchoom.mqtt.connection.STORE_KEY
import com.ditchoom.mqtt.connection.StoredSession
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.store.InMemoryStore
import com.ditchoom.mqtt.store.StoreOpening
import com.ditchoom.mqtt.store.StoredAt
import com.ditchoom.sansio.Settle
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A stored message must hold its own topic, so a client with a store announces no Topic Alias Maximum, whatever CONNECT asked for. */
class AliasesWithAStoreTest {
    private fun TestScope.connect(
        aliases: Int,
        records: Records,
    ): String {
        val rig = ClientRig(V5, this, topicAliasMaximum = aliases, records = records)
        rig.start()
        return rig.transport.open().writtenHex()
    }

    @Test
    fun aClientWithAStoreAnnouncesNone() =
        runTest {
            val store = assertIs<StoreOpening.Opened>(InMemoryStore(BufferFactory.managed()).open { _, _ -> Settle.Settled }).engine

            fun records() = Records.In(store, STORE_KEY, { StoredAt(0) }, Watch.Off, Where.Session("client"), StoredSession.Empty)
            assertEquals(connect(0, records()), connect(4, records()))
            assertTrue("220004" in connect(4, Records.None), "without one it announces what was asked")
        }
}

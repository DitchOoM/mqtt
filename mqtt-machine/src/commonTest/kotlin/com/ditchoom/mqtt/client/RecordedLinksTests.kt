package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.connection.bytes
import com.ditchoom.sansio.LinkEnded
import com.ditchoom.sansio.LinkOpened
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ReconnectDecision
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.WhenFull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** A broken rule of 5.0 leaves the old link saying its last word while the plan's next link is up: what a recording says of the two. */
@OptIn(ExperimentalCoroutinesApi::class, com.ditchoom.sansio.RecordsRealBytes::class)
class RecordedLinksTests {
    @Test
    fun theOldLinksLastEventsAreNotTheNewLinks() =
        runTest {
            val again = Reconnect.with { _, _, now -> ReconnectDecision.retryAt(Nanos(now.raw + 1)) }
            val r = ClientRig(V5, this, MqttSettings.Default.withReconnect(again), automatic = true)
            val recorder = Recorder(1_000_000.bytes, WhenFull.Stop)
            r.transport.replaying = Replaying.of(recorder, r.clock, BufferFactory.managed())
            r.live()
            r.feed(
                bytes {
                    it.writeByte(0)
                    it.writeByte(0)
                },
            )
            val old = r.link
            r.clock.advance(1)
            r.step()
            r.reconnect(SessionPresent.Present)
            old.finish()
            r.step()
            val facts = recorder.recording().all.map { it.fact }
            assertEquals(0, facts.takeLastWhile { it !is LinkOpened }.count { it is LinkEnded }, "the new link did not end")
        }
}

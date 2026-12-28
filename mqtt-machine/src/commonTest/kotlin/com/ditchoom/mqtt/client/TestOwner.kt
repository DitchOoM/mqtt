@file:OptIn(EngineApi::class, InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.io.Clocks
import com.ditchoom.io.InternalIoApi
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.TransportConfig
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope

/**
 * The owner a test's client lives on: a [ConnectionScope] over the test's background scope, reading time on [clock] (the
 * virtual clock the client's transport reads) and doing its ending work on the test's dispatcher, so a shutdown's bounds and
 * the client's DISCONNECT are decided by virtual time, not by the machine's speed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TestOwner(
    private val test: TestScope,
    clock: Clock,
) {
    /** The dispatcher the test drives: the owner's ending work and the client's pump run on it. */
    val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)

    val config: TransportConfig =
        TransportConfig.Default
            .withClocks(Clocks(clock, kotlin.time.Clock.System))
            .withEndWork(dispatcher)

    val scope: ConnectionScope = ConnectionScope(test.backgroundScope, config)

    /** Opens [mqtt] on [scope] (the way `connectMqtt` does) in the background; [step] first, then the client is held and running. */
    fun start(
        mqtt: Mqtt,
        into: CoroutineScope = test.backgroundScope,
        onThrow: OnThrow = OnThrow.Cut,
        opened: (OwnedMqtt<Mqtt>) -> Unit = {},
    ) {
        into.launch {
            scope.open(mqtt, onThrow, dispatcher).fold({ opened(it) }, { error("the owner refused: $it") })
        }
    }
}

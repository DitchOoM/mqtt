package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.V311
import com.ditchoom.sansio.Observer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertNotEquals

/**
 * The Observer's contract: a fact reaches it on its own delivery job, never on the thread of the coroutine that made it. The
 * session-forgotten fact is told by the client core's coroutine when a 3.1.1 close ends, so it must not be told inline.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionLeftObserverThreadTest {
    @Test
    fun theSessionLeftFactIsToldOnTheObserversOwnJobNotTheClosersThread() =
        runTest {
            val closer = Thread.currentThread()
            val told = CompletableDeferred<Thread>()
            val observer = Observer { if (it is MqttSessionLeft) told.complete(Thread.currentThread()) }
            val r = ClientRig(V311, this, MqttSettings.Default.withObserver(observer), automatic = true, drains = ObserverDrains)
            r.live()
            r.link.lose()
            r.step()
            r.mqtt.close()
            r.step()
            val on = withContext(Dispatchers.Default) { told.await() }
            assertNotEquals(closer, on, "the observer was called on the closing coroutine's thread")
        }
}

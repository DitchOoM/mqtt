package com.ditchoom.mqtt.client

import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.play
import kotlinx.coroutines.job
import kotlinx.coroutines.test.TestScope

/**
 * Every test of a client on a [ClientRig] is a test of its replay too: when the test has passed, what its client was given is played to a
 * fresh session of the same CONNECT and settings, which must write the same bytes at the same times.
 */
internal object RigReplays {
    fun after(
        test: TestScope,
        rig: ClientRig<*>,
    ) {
        test.coroutineContext.job.invokeOnCompletion { failure ->
            if (failure == null) assertReplays(rig)
            rig.recorder.release()
        }
    }

    fun assertReplays(rig: ClientRig<*>) {
        val played = play(rig.recorder.recording(), rig.protocol)
        try {
            val result = played.result
            if (result == ReplayResult.Same) return
            // The test ended while a dial waited: the replay waits for the same one.
            if (result is ReplayResult.Stuck && rig.transport.waiting > 0 && "the session dialled again" in result.why) return
            throw AssertionError("the client's replay differs from what the test saw: $played")
        } finally {
            played.close()
        }
    }
}

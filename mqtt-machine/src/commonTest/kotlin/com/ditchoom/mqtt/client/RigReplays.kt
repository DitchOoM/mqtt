package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.sansio.RealBytesOnCi
import com.ditchoom.sansio.RecordsRealBytes
import com.ditchoom.sansio.encode
import com.ditchoom.sansio.testkit.ReplayResult
import com.ditchoom.sansio.testkit.play
import com.ditchoom.testkit.app.AppFiles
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
            if (failure == null) assertReplays(rig) else keep(rig, failure)
            rig.recorder.release()
        }
    }

    private var kept = 0

    /** The test failed: its recording is written, and what plays it is printed. The data of these tests is made up, so CI may have it. */
    @OptIn(RecordsRealBytes::class)
    private fun keep(
        rig: ClientRig<*>,
        failure: Throwable,
    ) {
        val file = rig.recorder.recording().encode(BufferFactory.managed(), rig.protocol.name, RealBytesOnCi.Allow)
        val path = "${AppFiles.Disk.rawDirectory}/client-${++kept}.replay.recording"
        val where = if (AppFiles.Disk.write(path, file)) path else "not written: this platform has no files"
        println("REPLAY of \"${failure.message.orEmpty().lineSequence().first()}\": $where")
        val with = "${rig.protocol.name}'s MqttProtocol(/* the rig's CONNECT and settings */)"
        println("  play it with: replayTest(recordingFile(\"$path\"), $with)")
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

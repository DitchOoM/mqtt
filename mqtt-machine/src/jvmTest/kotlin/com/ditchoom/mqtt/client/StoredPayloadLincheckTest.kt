package com.ditchoom.mqtt.client

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.mqtt.Delivery
import com.ditchoom.mqtt.PacketId
import com.ditchoom.mqtt.SessionStart
import com.ditchoom.mqtt.connection.StoredPublish
import com.ditchoom.mqtt.connection.V311
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/** A stored message ends on the lane while others look at it in the outgoing list: each sees the whole payload or that it is gone, never freed memory. */
internal class StoredPayloadModel {
    private class Checked(
        private val real: PlatformBuffer,
    ) : PlatformBuffer by real {
        @Volatile private var isFreed = false

        override fun get(index: Int): Byte = if (isFreed) throw IllegalStateException("read after it was given back") else real[index]

        override fun freeNativeMemory() {
            if (isFreed) throw IllegalStateException("given back twice")
            isFreed = true
        }
    }

    private val stored: StoredPublish
    private var isOver = false

    init {
        val packet = V311.publish(Delivery.atLeastOnce(PacketId.of(1)), "t", "abc") as PlatformBuffer
        val wire = V311.wire(0, SessionStart.Resume, 4)
        wire.peek(packet, Int.MAX_VALUE)
        stored = wire.stored(Checked(packet))
    }

    @Operation(nonParallelGroup = "lane")
    fun over() {
        if (isOver) return
        isOver = true
        stored.free()
    }

    /** Both answers are right: one who looks while another still does may see a message that is over. */
    @Operation
    fun look() {
        val seen = stored.payload({ "gone" }) { copy -> (0 until copy.limit()).map { copy[it].toInt().toChar() }.joinToString("") }
        check(seen == "gone" || seen == "abc") { "saw $seen" }
    }
}

class StoredPayloadLincheckTest {
    @Test
    fun aLookAtAMessageThatEndsSeesAllOfItOrNothing() =
        ModelCheckingOptions()
            .iterations(20)
            .invocationsPerIteration(1_000)
            .threads(3)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(1)
            .check(StoredPayloadModel::class.java)
}

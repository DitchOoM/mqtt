package com.ditchoom.mqtt.client

import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test

/** A handler ends while the lane copies its packet: the packet is closed once, and never while the lane reads it. */
internal class HeldPacketModel {
    private val packet = HeldPacket().also { it.put(7) }
    private var hasEnded = false

    @Volatile private var closed = 0

    private val close: (Long) -> Unit = {
        check(it == 7L) { "closed $it" }
        closed++
        check(closed == 1) { "closed twice" }
    }

    @Operation(nonParallelGroup = "handler")
    fun end() {
        if (hasEnded) return
        hasEnded = true
        packet.end(close)
    }

    @Operation(nonParallelGroup = "lane")
    fun copy(): String =
        packet.borrow(close, { "gone" }) {
            check(closed == 0) { "read after it was closed" }
            "copied"
        }
}

class HeldPacketLincheckTest {
    @Test
    fun aPacketIsClosedOnceByWhoeverIsDoneLast() =
        ModelCheckingOptions()
            .iterations(20)
            .invocationsPerIteration(1_000)
            .threads(2)
            .actorsPerThread(2)
            .actorsBefore(0)
            .actorsAfter(1)
            .check(HeldPacketModel::class.java)
}

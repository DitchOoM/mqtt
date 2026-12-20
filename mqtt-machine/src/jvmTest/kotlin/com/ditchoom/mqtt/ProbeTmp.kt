package com.ditchoom.mqtt

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadView
import com.ditchoom.buffer.bytes
import com.ditchoom.mqtt.core.LentTopicName
import com.ditchoom.mqtt.core.MqttCodecInternals
import java.lang.management.ManagementFactory
import kotlin.test.Test

@OptIn(MqttCodecInternals::class)
class ProbeTmp {
    private val t = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private fun m(name: String, f: () -> Unit) {
        repeat(20000) { f() }
        val b = t.getCurrentThreadAllocatedBytes()
        repeat(1000) { f() }
        println("PROBE $name: ${(t.getCurrentThreadAllocatedBytes() - b) / 1000.0} B/op")
    }

    @Test
    fun probe() {
        val base = BufferFactory.Default.allocate(256.bytes)
        repeat(100) { base.writeByte(0) }; base.resetForRead()
        val view = ReadView()
        var sink = 0
        m("over") { view.over(base, 0, 100) { sink += it.remaining() } }
        m("over+limit+pos") { view.over(base, 0, 100) { it.setLimit(100); it.position(5); sink += it.remaining() } }
        m("over+lent") { view.over(base, 0, 100) { val l = LentTopicName.open(it, 2, 10); sink += l.utf8Length; LentTopicName.close(l) } }
        m("lent on base") { val l = LentTopicName.open(base, 2, 10); sink += l.utf8Length; LentTopicName.close(l) }
        println(sink)
    }
}

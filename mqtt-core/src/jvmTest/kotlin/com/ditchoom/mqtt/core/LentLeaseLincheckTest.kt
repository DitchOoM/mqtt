package com.ditchoom.mqtt.core

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.text.writeString
import org.jetbrains.lincheck.datastructures.ModelCheckingOptions
import org.jetbrains.lincheck.datastructures.Operation
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private fun frame(text: String): PlatformBuffer {
    val buffer = BufferFactory.managed().allocate((text.length * 4).bytes)
    buffer.writeString(text, Charset.UTF8)
    buffer.resetForRead()
    return buffer
}

/**
 * One lent topic ([OLD], 5 bytes) whose lease is ended and whose slot is lent again with other, longer bytes ([NEW]) while a
 * use of the old lease runs. Linearizable: a use is either before the end (it sees the old topic whole) or after it (it
 * throws); it never sees the new bytes and never raises an index error. [read] is the use under test.
 */
internal abstract class LeaseModel {
    /** A table of this model's own: Lincheck replays invocations, and a process-wide table would carry state across them. */
    val table = LeaseTable()
    private val old = frame(OLD)
    private val new = frame(NEW)
    private var lease = table.lend(old, 0, old.limit())
    private var again = 0L

    /** The use: the topic's first byte and length, read in two steps so a reuse can land between them. */
    abstract fun read(lease: Long): String

    @Operation(nonParallelGroup = "use")
    fun use(): String =
        runCatching {
            read(lease)
        }.fold({ it }, { if (it is LentTopicAfterScope) "gone" else "BROKEN ${it::class.simpleName}" })

    /** The block ending, then the slot lent again with other bytes. */
    @Operation(nonParallelGroup = "end")
    fun endAndReuse(): String {
        if (again != 0L) return "done"
        table.end(lease)
        again = table.lend(new, 0, new.limit())
        return "reused"
    }

    @Operation(nonParallelGroup = "end")
    fun release(): String {
        if (again == 0L) return "none"
        table.end(again)
        again = 0L
        return "released"
    }

    companion object {
        const val OLD = "a/bcd"
        const val NEW = "zzzzzzzzzzzzzzzz/zzzzzzzzzzzzzzzz"
    }
}

/** The seqlock read the library does. */
internal class CheckedAround : LeaseModel() {
    override fun read(lease: Long): String =
        table.read(lease) { slot ->
            val length = slot.length
            "${slot.bytes[slot.at]}:$length:${slot.length}"
        }
}

/** The control: checks the lease before the read only. Reading across a reuse must fail the model. */
internal class CheckedBefore : LeaseModel() {
    override fun read(lease: Long): String {
        val slot = table.slot(lease)
        val length = slot.length
        return "${slot.bytes[slot.at]}:$length:${slot.length}"
    }
}

private val FILTERS =
    arrayOf(TopicFilter.of("a/bcd"), TopicFilter.of("#"), TopicFilter.of("a/+"), TopicFilter.of("zzzzzzzzzzzzzzzz/#"))
        .map {
            encoded(it)
        }.toTypedArray()
private val NAMES = arrayOf(TopicName.of("a/bcd"), TopicName.of(LeaseModel.NEW)).map { encoded(it) }.toTypedArray()

/** The batch pass the library does: one seqlock read around the whole pass over the filters and names. */
internal class BatchCheckedAround : LeaseModel() {
    override fun read(lease: Long): String {
        val hits = IntArray(FILTERS.size)
        val named = IntArray(NAMES.size)
        return table.read(lease) { slot ->
            val n = slot.matchAllInto(FILTERS, hits)
            val m = slot.equalAllInto(NAMES, named)
            hits.take(n).toString() + named.take(m).toString()
        }
    }
}

/** The control: the same batch pass checked before it only. A pass across a reuse must fail the model. */
internal class BatchCheckedBefore : LeaseModel() {
    override fun read(lease: Long): String {
        val hits = IntArray(FILTERS.size)
        val named = IntArray(NAMES.size)
        val slot = table.slot(lease)
        val n = slot.matchAllInto(FILTERS, hits)
        val m = slot.equalAllInto(NAMES, named)
        return hits.take(n).toString() + named.take(m).toString()
    }
}

class LentLeaseLincheckTest {
    private fun options() =
        ModelCheckingOptions()
            .iterations(50)
            .invocationsPerIteration(5_000)
            .threads(2)
            .actorsPerThread(3)
            .actorsBefore(0)
            .actorsAfter(0)

    @Test
    fun aUseAcrossTheEndAndTheReuseThrowsOrSeesTheOldTopicWhole() {
        options().check(CheckedAround::class.java)
    }

    @Test
    fun theControlThatChecksOnlyBeforeTheReadFailsTheModel() {
        val failure = assertFailsWith<Throwable> { options().check(CheckedBefore::class.java) }
        // Not an unrelated crash: an execution no sequential order explains (wrong data or an index error out of a stale read).
        println("CONTROL: ${failure::class.simpleName}: ${failure.message?.take(1500)}")
        assertTrue(failure.message.orEmpty().contains("Invalid execution"), failure.message)
    }

    @Test
    fun aBatchPassAcrossTheEndAndTheReuseThrowsOrSeesTheOldTopicWhole() {
        options().check(BatchCheckedAround::class.java)
    }

    @Test
    fun theBatchControlThatChecksOnlyBeforeThePassFailsTheModel() {
        val failure = assertFailsWith<Throwable> { options().check(BatchCheckedBefore::class.java) }
        assertTrue(failure.message.orEmpty().contains("Invalid execution"), failure.message)
    }
}

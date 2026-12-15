@file:Suppress("NoByteArrayInProd")

package bench

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.core.Delivery
import com.ditchoom.mqtt.core.EncodedTopic
import com.ditchoom.mqtt.core.MqttFrames
import com.ditchoom.mqtt.core.PacketId
import com.ditchoom.mqtt.core.ProtocolVersion
import com.ditchoom.mqtt.core.Retain
import com.ditchoom.mqtt.core.TopicFilter
import com.ditchoom.mqtt.core.TopicName
import com.ditchoom.mqtt.v5.Mqtt5Publish
import com.ditchoom.mqtt.v5.PublishProperties
import java.lang.management.ManagementFactory

/*
 * Broker-style routing of received PUBLISH topics: old (the String topic, parsed into a level tree per message, matched
 * against every subscription's tree: what the removed implementation did) against new (the lent topic bytes: one
 * validation pass, hash + byte compare for the 100 exact subscriptions, byte-wise match for the 20 wildcard ones).
 * Rounds interleave old, new, old again (the A/A arm) so drift shows. Per message: thread CPU ns and heap bytes.
 *   ./gradlew :mqtt-codec-bench:installDist && java -cp <installDist lib dir>/ bench.RoutingKt (all jars on the classpath) rounds=15 n=200000
 */
private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
private var sink = 0L

/** The removed String + level-tree implementation, kept here as the A/B baseline. */
private object OldTree {
    sealed class Level {
        open val next: Level? = null

        abstract fun matches(other: Level): Boolean

        class Str(val value: String, override val next: Level?) : Level() {
            override fun matches(other: Level): Boolean {
                val otherNext = other.next
                return when (other) {
                    Multi -> true
                    is Single -> next == null || (otherNext != null && next.matches(otherNext))
                    is Str ->
                        if (next == null && otherNext == null) {
                            value == other.value
                        } else if (next != null && otherNext != null) {
                            value == other.value && next.matches(otherNext)
                        } else {
                            (next is Multi && otherNext == null) || (otherNext is Multi && next == null)
                        }
                }
            }
        }

        object Multi : Level() {
            override fun matches(other: Level): Boolean =
                when (other) {
                    Multi -> true
                    is Single -> false
                    is Str -> other.matches(this)
                }
        }

        class Single(override val next: Level? = null) : Level() {
            override fun matches(other: Level): Boolean =
                when (other) {
                    Multi -> false
                    is Single -> true
                    is Str -> other.matches(this)
                }
        }
    }

    fun parse(topic: String): Level {
        var previous: Level? = null
        for (value in topic.split('/').reversed()) {
            previous =
                when (value) {
                    "+" -> Level.Single(previous)
                    "#" -> Level.Multi
                    else -> Level.Str(value, previous)
                }
        }
        return previous!!
    }
}

private val exactText = Array(100) { "sensors/room$it/temperature" }
private val wildText = Array(20) { if (it % 2 == 0) "alerts/zone$it/#" else "metrics/+/host$it/cpu" }
private val topics =
    arrayOf(
        "sensors/room7/temperature",
        "sensors/room93/temperature",
        "sensors/room50/temperature",
        "alerts/zone4/fire/floor2",
        "metrics/edge/host3/cpu",
        "unrouted/device/status/online",
    )

private fun frame(topic: String): ReadBuffer {
    val payload = BufferFactory.Default.allocate(64.bytes)
    payload.fill(7)
    payload.resetForRead()
    val delivery = Delivery.atLeastOnce(PacketId.of(5))
    val name = TopicName.of(topic)
    val out = BufferFactory.Default.allocate((Mqtt5Publish.wireSize(delivery, name, PublishProperties.None, 64)).bytes)
    Mqtt5Publish.encodeInto(out, delivery, Retain.NotRetained, name, PublishProperties.None, payload)
    out.resetForRead()
    return out
}

private val frames = Array(topics.size) { frame(topics[it]) }

private val oldSubs: Array<OldTree.Level> = Array(120) { OldTree.parse(if (it < 100) exactText[it] else wildText[it - 100]) }
// What a connection routes by: each subscription's bytes, encoded once into the connection's memory (here plain native memory).
private val newExact = context(BufferFactory.Default) { Array(100) { EncodedTopic.encode(TopicName.of(exactText[it])) } }
private val newWild = context(BufferFactory.Default) { Array(20) { EncodedTopic.encode(TopicFilter.of(wildText[it])) } }

private fun oldRound(n: Int): Int {
    var hits = 0
    for (i in 0 until n) {
        val input = frames[i % frames.size]
        val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { error("frame") })
        val head = Mqtt5Publish.head(input, frame)
        val name = OldTree.parse(head.withTopic(input, { error("aliased") }) { it.toString() })
        for (sub in oldSubs) if (sub.matches(name)) hits++
    }
    return hits
}

private val hitsExact = IntArray(newExact.size)
private val hitsWild = IntArray(newWild.size)

/** The batch route: one lease check around each pass over the subscriptions. */
private fun batchRound(n: Int): Int {
    var hits = 0
    for (i in 0 until n) {
        val input = frames[i % frames.size]
        val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { error("frame") })
        val head = Mqtt5Publish.head(input, frame)
        hits += head.withTopic(input, { error("aliased") }) { lent -> lent.equalAll(newExact, hitsExact) + lent.matchAll(newWild, hitsWild) }
    }
    return hits
}

private fun newRound(n: Int): Int {
    var hits = 0
    for (i in 0 until n) {
        val input = frames[i % frames.size]
        val frame = MqttFrames.peek(input, ProtocolVersion.V5, 1 shl 20).fold({ it }, { error("frame") })
        val head = Mqtt5Publish.head(input, frame)
        hits +=
            head.withTopic(input, { error("aliased") }) { lent ->
                var h = 0
                val hash = lent.hash()
                for (name in newExact) if (name.hashCode() == hash && lent.contentEquals(name)) h++
                for (filter in newWild) if (lent.matches(filter)) h++
                h
            }
    }
    return hits
}

private class Arm(val name: String, val round: (Int) -> Int)

fun main(args: Array<String>) {
    val opts = args.associate { it.substringBefore('=') to it.substringAfter('=') }
    val rounds = opts["rounds"]?.toInt() ?: 15
    val n = opts["n"]?.toInt() ?: 200_000
    val old = Arm("old (String + tree)") { oldRound(it) }
    val new = Arm("new (lent bytes)") { newRound(it) }
    val oldAgain = Arm("old again (A/A)") { oldRound(it) }
    val batch = Arm("new batch (1 check/pass)") { batchRound(it) }
    val expected = oldRound(frames.size * 10)
    check(expected == newRound(frames.size * 10)) { "old and new route differently: $expected vs ${newRound(frames.size * 10)}" }
    check(expected == batchRound(frames.size * 10)) { "batch routes differently" }
    val arms = listOf(old, new, batch, oldAgain)
    repeat(4) { for (a in arms) sink += a.round(n) } // warm-up, all arms
    val cpu = arms.associateWith { ArrayList<Double>() }
    val bytes = arms.associateWith { ArrayList<Double>() }
    repeat(rounds) {
        for (arm in arms) {
            val c0 = threads.currentThreadCpuTime
            val b0 = threads.getCurrentThreadAllocatedBytes()
            sink += arm.round(n)
            val b1 = threads.getCurrentThreadAllocatedBytes()
            val c1 = threads.currentThreadCpuTime
            cpu.getValue(arm).add((c1 - c0).toDouble() / n)
            bytes.getValue(arm).add((b1 - b0).toDouble() / n)
        }
    }
    fun summary(v: List<Double>): String {
        val s = v.sorted()
        return "%.1f [%.1f - %.1f]".format(s[s.size / 2], s.first(), s.last())
    }
    println("rounds=$rounds n=$n subscriptions=120 (100 exact, 20 wildcard) topics=${topics.size} sink=$sink")
    println("%-22s %-28s %s".format("arm", "CPU ns/msg median [range]", "heap B/msg median [range]"))
    for (a in arms) println("%-22s %-28s %s".format(a.name, summary(cpu.getValue(a)), summary(bytes.getValue(a))))
    val o = cpu.getValue(old).sorted()[rounds / 2]
    val nw = cpu.getValue(new).sorted()[rounds / 2]
    val oa = cpu.getValue(oldAgain).sorted()[rounds / 2]
    println("new / old CPU = %.3f   (A/A old again / old = %.3f)".format(nw / o, oa / o))
}

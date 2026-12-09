package com.ditchoom.mqtt.machine

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.mqtt.InvalidTopicAlias
import com.ditchoom.mqtt.MqttViolation
import com.ditchoom.mqtt.UnknownTopicAlias
import com.ditchoom.mqtt.core.TopicName

/** Where an inbound PUBLISH's topic name is: in its own bytes, or already owned because a Topic Alias named it. */
internal sealed interface InboundTopic {
    /** The name is in the PUBLISH's own bytes. Also what an alias table holds for an alias nothing set. */
    object InFrame : InboundTopic

    /** The name a Topic Alias stands for: owned, so it outlives the PUBLISH and a later remapping of the alias. */
    class Resolved(
        val name: TopicName,
    ) : InboundTopic
}

/** A PUBLISH's Topic Alias broke a rule of §3.3.2.3.4: the link is closed for [violation]. */
internal class TopicAliasRefused(
    val violation: MqttViolation,
) : RuntimeException() {
    override val message: String get() = violation.toString()
}

/**
 * The server's Topic Alias mappings on one link (§3.3.2.3.4): at most [maximum], the Topic Alias Maximum our CONNECT
 * announced. A PUBLISH with a name and an alias sets the alias; one with only an alias reads it. A machine makes one per
 * link, so nothing carries over to the next connection [MQTT-3.3.2-7]. Lane-confined. Resolving a mapped alias allocates
 * nothing; a mapping is allocated when it is set or changed.
 */
internal class InboundAliases(
    private val maximum: Int,
) {
    private val entries: Array<InboundTopic> = Array(maximum) { InboundTopic.InFrame }

    /**
     * The topic of the PUBLISH whose name is the [topicLength] bytes at [topicAt] of [bytes] (none when 0) and whose alias
     * is [alias] (0 for none): [InboundTopic.InFrame] for a plain name. @throws TopicAliasRefused for an alias past the
     * maximum (Topic Alias invalid) or one no name was ever set for (Protocol Error).
     */
    fun topicOf(
        bytes: ReadBuffer,
        topicAt: Int,
        topicLength: Int,
        alias: Int,
    ): InboundTopic {
        if (alias == 0) return InboundTopic.InFrame
        if (alias > maximum) throw TopicAliasRefused(InvalidTopicAlias(alias, maximum))
        val held = entries[alias - 1]
        if (topicLength == 0) {
            if (held === InboundTopic.InFrame) throw TopicAliasRefused(UnknownTopicAlias(alias))
            return held
        }
        // A name with its alias: the mapping is set. The same name again keeps the mapping, with no copy.
        if (held is InboundTopic.Resolved && sameName(held.name, bytes, topicAt, topicLength)) return held
        val owned =
            TopicName.parse(bytes, topicAt, topicLength).fold({ it }, { throw IllegalStateException("validated when decoded") })
        return InboundTopic.Resolved(owned).also { entries[alias - 1] = it }
    }

    private fun sameName(
        name: TopicName,
        bytes: ReadBuffer,
        at: Int,
        length: Int,
    ): Boolean = TopicName.lend(bytes, at, length, { false }) { it.contentEquals(name) }
}

package com.ditchoom.mqtt.controlpacket

import com.ditchoom.buffer.utf8Size

/**
 * The String-backed, level-tree topic implementation that the byte-backed one replaced (logic unchanged), kept as the
 * oracle for [TopicBytesTests]. Test-only.
 */
internal object OldTopicOracle {
    sealed class Level {
        abstract val value: String
        open val nextLevel: Level? = null

        abstract fun matches(other: Level): Boolean

        class Str(
            override val value: String,
            override val nextLevel: Level?,
        ) : Level() {
            override fun matches(other: Level): Boolean {
                val otherNext = other.nextLevel
                return when (other) {
                    Multi -> true
                    is Single -> nextLevel == null || (otherNext != null && nextLevel!!.matches(otherNext))
                    is Str ->
                        if (nextLevel == null && otherNext == null) {
                            value == other.value
                        } else if (nextLevel != null && otherNext != null) {
                            value == other.value && nextLevel.matches(otherNext)
                        } else {
                            (nextLevel is Multi && otherNext == null) || (otherNext is Multi && nextLevel == null)
                        }
                }
            }
        }

        object Multi : Level() {
            override val value: String = "#"

            override fun matches(other: Level): Boolean =
                when (other) {
                    Multi -> true
                    is Single -> false
                    is Str -> other.matches(this)
                }
        }

        class Single(
            override val nextLevel: Level? = null,
        ) : Level() {
            override val value: String = "+"

            override fun matches(other: Level): Boolean =
                when (other) {
                    Multi -> false
                    is Single -> true
                    is Str -> other.matches(this)
                }
        }
    }

    /** The tree for [topic], or null when the old parser refused it. */
    fun parseOrNull(
        topic: String,
        filter: Boolean,
    ): Level? {
        val size = topic.utf8Size()
        if (size !in 1..65535) return null
        if (!filter && (topic.contains('+') || topic.contains('#'))) return null
        val levels = topic.split('/')
        var previous: Level? = null
        for ((index, value) in levels.reversed().withIndex()) {
            if (value.length > 1 && (value.endsWith("+") || value.endsWith("#"))) return null
            previous =
                when (value) {
                    "+" -> Level.Single(previous)
                    "#" -> if (index > 0) return null else Level.Multi
                    else -> Level.Str(value, previous)
                }
        }
        return previous
    }

    fun matches(
        filter: String,
        name: String,
    ): Boolean = parseOrNull(filter, true)!!.matches(parseOrNull(name, false)!!)
}

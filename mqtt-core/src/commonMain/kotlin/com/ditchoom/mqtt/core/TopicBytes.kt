package com.ditchoom.mqtt.core

import com.ditchoom.buffer.ReadBuffer

/** Why a topic's bytes are not a topic name or filter (§1.5.4, §4.7). */
enum class TopicProblem {
    /** [MQTT-4.7.3-1]: at least one byte. */
    Empty,

    /** [MQTT-4.7.3-3]: at most 65535 bytes. */
    TooLong,

    /** [MQTT-1.5.4-2]: U+0000 is not allowed. */
    NullCharacter,

    /** [MQTT-1.5.4-1]: not well-formed UTF-8 (overlong, surrogate, truncated, out of range). */
    IllFormedUtf8,

    /** [MQTT-3.3.2-2]: a wildcard in a topic name. */
    WildcardInName,

    /** [MQTT-4.7.1-1], [MQTT-4.7.1-2]: `+` not a whole level, or `#` not a whole last level. */
    MisplacedWildcard,
    ;

    /** The same problem as the wire fields report it. */
    internal fun asText(): TextProblem =
        when (this) {
            Empty -> TextProblem.Empty
            TooLong -> TextProblem.TooLong
            NullCharacter -> TextProblem.NullCharacter
            IllFormedUtf8 -> TextProblem.IllFormed
            WildcardInName -> TextProblem.WildcardInTopicName
            MisplacedWildcard -> TextProblem.MisplacedWildcard
        }
}

/** The one pass over a topic's UTF-8 bytes and the byte-wise operations on them. '/', '+', '#' never occur inside a multi-byte sequence. */
@PublishedApi
internal object TopicBytes {
    const val MAX_BYTES: Int = 0xFFFF
    private const val SLASH = '/'.code
    private const val PLUS = '+'.code
    private const val HASH = '#'.code
    private const val DOLLAR = '$'.code
    private const val SLASH_BYTE = SLASH.toByte()
    private const val PLUS_BYTE = PLUS.toByte()
    private const val HASH_BYTE = HASH.toByte()
    private const val DOLLAR_BYTE = DOLLAR.toByte()

    private const val ASCII = 0L
    private const val NON_ASCII = 1L
    private const val FIRST_PROBLEM = 2L

    /**
     * One pass over [length] bytes at [at]: validates, and computes the hash and whether every byte is ASCII.
     * Returns a packed scan: [problem] is null when valid, then [hash] and [ascii] read the same value.
     * Allocation-free.
     */
    fun scan(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
        filter: Boolean,
    ): Long {
        if (length < 1) return failed(TopicProblem.Empty)
        if (length > MAX_BYTES) return failed(TopicProblem.TooLong)
        val end = at + length
        var i = at
        var hash = 0
        var ascii = true
        var levelStart = true // the previous byte was '/' or this is the first byte
        var sawHash = false
        // A wildcard fault waits for the rest of the bytes: a text fault (UTF-8, U+0000) anywhere is reported first, the
        // order the generated codecs check in.
        var wildcardFault = 0L
        while (i < end) {
            val b0 = bytes[i].toInt() and 0xFF
            if (sawHash && wildcardFault == 0L) wildcardFault = failed(TopicProblem.MisplacedWildcard) // anything after '#'
            if (b0 < 0x80) {
                when (b0) {
                    0 -> return failed(TopicProblem.NullCharacter)
                    PLUS, HASH -> {
                        if (wildcardFault == 0L) {
                            if (!filter) {
                                wildcardFault = failed(TopicProblem.WildcardInName)
                            } else if (!levelStart) {
                                wildcardFault = failed(TopicProblem.MisplacedWildcard)
                            } else if (b0 == HASH) {
                                sawHash = true
                            } else if (i + 1 < end && (bytes[i + 1].toInt() and 0xFF) != SLASH) {
                                wildcardFault = failed(TopicProblem.MisplacedWildcard)
                            }
                        }
                    }
                }
                levelStart = b0 == SLASH
                hash = 31 * hash + b0
                i++
                continue
            }
            ascii = false
            levelStart = false
            val need: Int
            var lo = 0x80
            var hi = 0xBF
            when (b0) {
                in 0xC2..0xDF -> need = 1
                0xE0 -> {
                    need = 2
                    lo = 0xA0
                }
                in 0xE1..0xEC, 0xEE, 0xEF -> need = 2
                0xED -> {
                    need = 2
                    hi = 0x9F
                }
                0xF0 -> {
                    need = 3
                    lo = 0x90
                }
                in 0xF1..0xF3 -> need = 3
                0xF4 -> {
                    need = 3
                    hi = 0x8F
                }
                else -> return failed(TopicProblem.IllFormedUtf8)
            }
            if (i + need >= end) return failed(TopicProblem.IllFormedUtf8)
            val b1 = bytes[i + 1].toInt() and 0xFF
            if (b1 < lo || b1 > hi) return failed(TopicProblem.IllFormedUtf8)
            hash = 31 * hash + b0
            hash = 31 * hash + b1
            for (k in 2..need) {
                val bk = bytes[i + k].toInt() and 0xFF
                if (bk and 0xC0 != 0x80) return failed(TopicProblem.IllFormedUtf8)
                hash = 31 * hash + bk
            }
            i += need + 1
        }
        if (wildcardFault != 0L) return wildcardFault
        return (hash.toLong() shl 32) or (if (ascii) ASCII else NON_ASCII)
    }

    private fun failed(problem: TopicProblem): Long = FIRST_PROBLEM + problem.ordinal

    fun isValid(scan: Long): Boolean = (scan and 0xFF) < FIRST_PROBLEM

    fun problem(scan: Long): TopicProblem = TopicProblem.entries[((scan and 0xFF) - FIRST_PROBLEM).toInt()]

    fun hash(scan: Long): Int = (scan ushr 32).toInt()

    fun ascii(scan: Long): Boolean = (scan and 0xFF) == ASCII

    /** The hash [scan] would have computed, without validating: for a view already known to be valid. */
    fun hashOf(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
    ): Int {
        var hash = 0
        for (i in at until at + length) hash = 31 * hash + (bytes[i].toInt() and 0xFF)
        return hash
    }

    fun startsWith(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
        prefix: ReadBuffer,
        prefixAt: Int,
        prefixLength: Int,
    ): Boolean {
        if (prefixLength > length) return false
        for (i in 0 until prefixLength) if (bytes[at + i] != prefix[prefixAt + i]) return false
        return true
    }

    /**
     * Whether filter [f] ([fLength] bytes at [fAt]) matches the topic name at [tAt] ([tLength] bytes of [t]) (§4.7).
     * A filter starting with a wildcard does not match a name starting with '$' (§4.7.2).
     */
    fun matches(
        f: ReadBuffer,
        fAt: Int,
        fLength: Int,
        t: ReadBuffer,
        tAt: Int,
        tLength: Int,
    ): Boolean {
        // Bytes are compared as signed values: '/', '+', '#', '$' are ASCII, so no mask is needed.
        if (tLength > 0 && t[tAt] == DOLLAR_BYTE && fLength > 0 && (f[fAt] == PLUS_BYTE || f[fAt] == HASH_BYTE)) return false
        var fi = 0
        var ti = 0
        while (true) {
            if (fi < fLength && f[fAt + fi] == HASH_BYTE) return true
            if (fi < fLength && f[fAt + fi] == PLUS_BYTE) {
                fi++
                while (ti < tLength && t[tAt + ti] != SLASH_BYTE) ti++
            } else {
                while (fi < fLength && f[fAt + fi] != SLASH_BYTE) {
                    if (ti >= tLength || t[tAt + ti] != f[fAt + fi]) return false
                    fi++
                    ti++
                }
                if (ti < tLength && t[tAt + ti] != SLASH_BYTE) return false
            }
            val filterDone = fi >= fLength
            val topicDone = ti >= tLength
            if (filterDone && topicDone) return true
            // "a/#" matches "a" too: the topic ended where the filter has only "/#" left.
            if (topicDone) return fi + 2 == fLength && f[fAt + fi + 1] == HASH_BYTE
            if (filterDone) return false
            fi++
            ti++
        }
    }
}

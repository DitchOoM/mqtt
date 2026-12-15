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

    /**
     * [scan] over the UTF-8 that [text] encodes to, without encoding it: the same verdict, hash (of the UTF-8 bytes) and
     * ASCII flag the byte scan gives for those bytes. Allocation-free.
     */
    fun scanText(
        text: String,
        filter: Boolean,
    ): Long {
        // A lone surrogate has no UTF-8 encoding: refuse it rather than let an encoder substitute for it.
        var k = 0
        var size = 0
        while (k < text.length) {
            val c = text[k]
            if (c.isHighSurrogate()) {
                if (k + 1 >= text.length || !text[k + 1].isLowSurrogate()) return failed(TopicProblem.IllFormedUtf8)
                size += 4
                k++
            } else if (c.isLowSurrogate()) {
                return failed(TopicProblem.IllFormedUtf8)
            } else {
                size +=
                    if (c.code < 0x80) {
                        1
                    } else if (c.code < 0x800) {
                        2
                    } else {
                        3
                    }
            }
            k++
        }
        if (size < 1) return failed(TopicProblem.Empty)
        if (size > MAX_BYTES) return failed(TopicProblem.TooLong)
        var i = 0
        var hash = 0
        var ascii = true
        var levelStart = true
        var sawHash = false
        var wildcardFault = 0L
        val n = text.length
        while (i < n) {
            val c = text[i].code
            if (sawHash && wildcardFault == 0L) wildcardFault = failed(TopicProblem.MisplacedWildcard)
            if (c < 0x80) {
                when (c) {
                    0 -> {
                        return failed(TopicProblem.NullCharacter)
                    }

                    PLUS, HASH -> {
                        if (wildcardFault == 0L) {
                            if (!filter) {
                                wildcardFault = failed(TopicProblem.WildcardInName)
                            } else if (!levelStart) {
                                wildcardFault = failed(TopicProblem.MisplacedWildcard)
                            } else if (c == HASH) {
                                sawHash = true
                            } else if (i + 1 < n && text[i + 1].code != SLASH) {
                                wildcardFault = failed(TopicProblem.MisplacedWildcard)
                            }
                        }
                    }
                }
                levelStart = c == SLASH
                hash = 31 * hash + c
                i++
                continue
            }
            ascii = false
            levelStart = false
            if (c < 0x800) {
                hash = 31 * hash + (0xC0 or (c shr 6))
                hash = 31 * hash + (0x80 or (c and 0x3F))
                i++
            } else if (c in 0xD800..0xDBFF) {
                val cp = 0x10000 + ((c - 0xD800) shl 10) + (text[i + 1].code - 0xDC00)
                hash = 31 * hash + (0xF0 or (cp shr 18))
                hash = 31 * hash + (0x80 or ((cp shr 12) and 0x3F))
                hash = 31 * hash + (0x80 or ((cp shr 6) and 0x3F))
                hash = 31 * hash + (0x80 or (cp and 0x3F))
                i += 2
            } else {
                hash = 31 * hash + (0xE0 or (c shr 12))
                hash = 31 * hash + (0x80 or ((c shr 6) and 0x3F))
                hash = 31 * hash + (0x80 or (c and 0x3F))
                i++
            }
        }
        if (wildcardFault != 0L) return wildcardFault
        return (hash.toLong() shl 32) or (if (ascii) ASCII else NON_ASCII)
    }

    /** The UTF-8 size of the (valid) [text]. */
    fun utf8SizeOf(text: String): Int {
        var size = 0
        var k = 0
        while (k < text.length) {
            val c = text[k].code
            if (c in 0xD800..0xDBFF) {
                size += 4
                k++
            } else {
                size +=
                    if (c < 0x80) {
                        1
                    } else if (c < 0x800) {
                        2
                    } else {
                        3
                    }
            }
            k++
        }
        return size
    }

    /** Whether the UTF-8 of the valid [text] is exactly the [length] bytes at [at] of [bytes]. */
    fun equalsText(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
        text: String,
    ): Boolean = textBytes(bytes, at, length, text, whole = true)

    /** Whether the [length] bytes at [at] of [bytes] begin with the UTF-8 of the valid [text]. */
    fun startsWithText(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
        text: String,
    ): Boolean = textBytes(bytes, at, length, text, whole = false)

    private fun textBytes(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
        text: String,
        whole: Boolean,
    ): Boolean {
        var bi = at
        val end = at + length
        var i = 0
        while (i < text.length) {
            val c = text[i].code
            if (c < 0x80) {
                if (bi >= end || (bytes[bi].toInt() and 0xFF) != c) return false
                bi++
                i++
                continue
            }
            val cp: Int
            if (c in 0xD800..0xDBFF) {
                cp = 0x10000 + ((c - 0xD800) shl 10) + (text[i + 1].code - 0xDC00)
                i += 2
            } else {
                cp = c
                i++
            }
            val need =
                if (cp < 0x800) {
                    2
                } else if (cp < 0x10000) {
                    3
                } else {
                    4
                }
            if (bi + need > end) return false
            val b0 =
                when (need) {
                    2 -> 0xC0 or (cp shr 6)
                    3 -> 0xE0 or (cp shr 12)
                    else -> 0xF0 or (cp shr 18)
                }
            if ((bytes[bi].toInt() and 0xFF) != b0) return false
            for (k in 1 until need) {
                val b = 0x80 or ((cp shr (6 * (need - 1 - k))) and 0x3F)
                if ((bytes[bi + k].toInt() and 0xFF) != b) return false
            }
            bi += need
        }
        return !whole || bi == end
    }

    /** The text of the valid UTF-8 [length] bytes at [at] of [bytes]; reads by absolute index, so no position moves. */
    fun decode(
        bytes: ReadBuffer,
        at: Int,
        length: Int,
        ascii: Boolean,
    ): String {
        val chars = CharArray(length)
        if (ascii) {
            for (i in 0 until length) chars[i] = bytes[at + i].toInt().toChar()
            return chars.concatToString()
        }
        var n = 0
        var i = at
        val end = at + length
        while (i < end) {
            val b0 = bytes[i].toInt() and 0xFF
            when {
                b0 < 0x80 -> {
                    chars[n++] = b0.toChar()
                    i++
                }

                b0 < 0xE0 -> {
                    chars[n++] = (((b0 and 0x1F) shl 6) or (bytes[i + 1].toInt() and 0x3F)).toChar()
                    i += 2
                }

                b0 < 0xF0 -> {
                    chars[n++] =
                        (((b0 and 0x0F) shl 12) or ((bytes[i + 1].toInt() and 0x3F) shl 6) or (bytes[i + 2].toInt() and 0x3F)).toChar()
                    i += 3
                }

                else -> {
                    val cp =
                        ((b0 and 0x07) shl 18) or ((bytes[i + 1].toInt() and 0x3F) shl 12) or
                            ((bytes[i + 2].toInt() and 0x3F) shl 6) or (bytes[i + 3].toInt() and 0x3F)
                    val v = cp - 0x10000
                    chars[n++] = (0xD800 + (v shr 10)).toChar()
                    chars[n++] = (0xDC00 + (v and 0x3FF)).toChar()
                    i += 4
                }
            }
        }
        return chars.concatToString(0, n)
    }

    /**
     * Whether filter text [f] matches topic name text [t] (§4.7), as [matches] does on their UTF-8 bytes: the separators
     * and wildcards are ASCII, which never occurs inside a multi-byte sequence, so comparing characters agrees with
     * comparing bytes. Allocation-free.
     */
    fun matchesText(
        f: String,
        t: String,
    ): Boolean {
        val fLength = f.length
        val tLength = t.length
        if (tLength > 0 && t[0] == '$' && fLength > 0 && (f[0] == '+' || f[0] == '#')) return false
        var fi = 0
        var ti = 0
        while (true) {
            if (fi < fLength && f[fi] == '#') return true
            if (fi < fLength && f[fi] == '+') {
                fi++
                while (ti < tLength && t[ti] != '/') ti++
            } else {
                while (fi < fLength && f[fi] != '/') {
                    if (ti >= tLength || t[ti] != f[fi]) return false
                    fi++
                    ti++
                }
                if (ti < tLength && t[ti] != '/') return false
            }
            val filterDone = fi >= fLength
            val topicDone = ti >= tLength
            if (filterDone && topicDone) return true
            if (topicDone) return fi + 2 == fLength && f[fi + 1] == '#'
            if (filterDone) return false
            fi++
            ti++
        }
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

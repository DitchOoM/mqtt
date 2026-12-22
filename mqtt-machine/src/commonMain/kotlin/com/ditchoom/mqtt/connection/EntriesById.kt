package com.ditchoom.mqtt.connection

/** The store's entry of each packet identifier the server may still name. Open addressing; allocates only when it grows. */
internal class EntriesById {
    private var ids = IntArray(INITIAL)
    private var entries = LongArray(INITIAL)
    private var size = 0

    /** The entry of [id], 0 when it has none. */
    operator fun get(id: Int): Long = entries[at(id)]

    operator fun set(
        id: Int,
        entry: Long,
    ) {
        val i = at(id)
        if (ids[i] == 0) {
            if ((size + 1) * 2 > ids.size) {
                grow()
                return set(id, entry)
            }
            ids[i] = id
            size++
        }
        entries[i] = entry
    }

    /** Takes [id] out; answers its entry, 0 when it had none. */
    fun remove(id: Int): Long {
        var hole = at(id)
        if (ids[hole] == 0) return 0L
        val entry = entries[hole]
        val mask = ids.size - 1
        var i = hole
        while (true) {
            i = (i + 1) and mask
            if (ids[i] == 0) break
            // Moved back only when its own start is not between the hole and where it is.
            val start = ids[i] and mask
            if (((i - start) and mask) < ((i - hole) and mask)) continue
            ids[hole] = ids[i]
            entries[hole] = entries[i]
            hole = i
        }
        ids[hole] = 0
        entries[hole] = 0L
        size--
        return entry
    }

    inline fun forEach(each: (id: Int, entry: Long) -> Unit) {
        for (i in ids.indices) if (ids[i] != 0) each(ids[i], entries[i])
    }

    fun clear() {
        ids.fill(0)
        entries.fill(0L)
        size = 0
    }

    private fun at(id: Int): Int {
        val mask = ids.size - 1
        var i = id and mask
        while (ids[i] != 0 && ids[i] != id) i = (i + 1) and mask
        return i
    }

    private fun grow() {
        val oldIds = ids
        val oldEntries = entries
        ids = IntArray(oldIds.size * 2)
        entries = LongArray(oldIds.size * 2)
        size = 0
        for (i in oldIds.indices) if (oldIds[i] != 0) set(oldIds[i], oldEntries[i])
    }

    private companion object {
        const val INITIAL = 16
    }
}

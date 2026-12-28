package com.ditchoom.mqtt.connection

/**
 * What waits for the store's word on an entry, by that entry's number. An entry has one waiter, and none is ever replaced: whoever adds a
 * second one for the same entry is handed the first and says what becomes of both. Lane only.
 */
internal class EntryWaiters<W : Any> {
    val waiting = LinkedHashMap<Long, W>()

    /** [waiter] waits for [entry]; or [held] gets the one that does already, and it goes on waiting. */
    inline fun add(
        entry: Long,
        waiter: W,
        held: (W) -> Unit,
    ) {
        val first = waiting[entry]
        if (first == null) waiting[entry] = waiter else held(first)
    }

    /** As the other, for an entry whose number was given out for [waiter] alone. */
    fun addOnly(
        entry: Long,
        waiter: W,
    ) = add(entry, waiter) { throw IllegalStateException("entry $entry has a waiter: $it") }

    /** Whatever waits for [entry] waits no more: [found] gets it, or [none] says that there was nothing. */
    inline fun <R> take(
        entry: Long,
        none: () -> R,
        found: (W) -> R,
    ): R {
        val waiter = waiting.remove(entry) ?: return none()
        return found(waiter)
    }

    inline fun forEach(each: (Long, W) -> Unit) {
        for ((entry, waiter) in waiting) each(entry, waiter)
    }

    /** Everything stops waiting, and [each] gets it. */
    inline fun takeAll(each: (W) -> Unit) {
        val all = waiting.values.toList()
        waiting.clear()
        for (waiter in all) each(waiter)
    }
}

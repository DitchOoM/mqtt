package com.ditchoom.mqtt.connection

import com.ditchoom.sansio.Nanos
import kotlin.time.Duration

/** This reading [wait] later, held at the latest reading instead of wrapping: an infinite or huge wait never falls due. */
internal fun Nanos.after(wait: Duration): Long {
    val delta = wait.inWholeNanoseconds
    val sum = raw + delta
    return if (delta >= 0 && sum < raw) Long.MAX_VALUE else sum
}

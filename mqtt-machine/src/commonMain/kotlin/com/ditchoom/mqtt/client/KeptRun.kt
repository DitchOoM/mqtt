package com.ditchoom.mqtt.client

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.pool.ByteSegments

/**
 * The one run of a kept PUBLISH, read in place on the lane that kept it: the inlet keeps a packet as one run over its
 * receive chunk. Valid until the segments are closed; allocates nothing.
 */
internal fun ByteSegments.onlyRun(): ReadBuffer {
    var only: ReadBuffer = ReadBuffer.EMPTY_BUFFER
    var runs = 0
    forEachRun {
        only = it
        runs++
    }
    check(runs <= 1) { "a kept PUBLISH is one run; this one has $runs" }
    return only
}

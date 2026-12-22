package com.ditchoom.mqtt.connection

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How much payload a refused PUBLISH could have carried: the limit counts the whole packet, and Remaining Length's width changes with the size. */
class PayloadRoomTests {
    private fun vbi(value: Long) =
        when {
            value < 128 -> 1
            value < 16_384 -> 2
            value < 2_097_152 -> 3
            else -> 4
        }

    /** The size of a PUBLISH whose variable header and properties take [fixed] bytes and whose payload takes [payload]. */
    private fun total(
        fixed: Long,
        payload: Long,
    ) = 1 + vbi(fixed + payload) + fixed + payload

    @Test
    fun theRoomIsTheLargestPayloadThatFitsAtEveryBorderOfRemainingLengthsWidth() {
        val borders = longArrayOf(127, 128, 16_383, 16_384, 2_097_151, 2_097_152)
        for (fixed in longArrayOf(4, 6, 9, 130, 20_000)) {
            for (border in borders) {
                for (shift in -4L..4L) {
                    val payload = (border + shift - fixed).coerceAtLeast(0)
                    val size = total(fixed, payload)
                    for (maximum in (size - 8)..(size + 2)) {
                        if (maximum >= size) continue
                        val room = LinkLimits.payloadRoom(size.toInt(), payload.toInt(), maximum).toLong()
                        if (total(fixed, 0) > maximum) {
                            assertEquals(0, room, "nothing fits: fixed=$fixed max=$maximum")
                        } else {
                            assertTrue(total(fixed, room) <= maximum, "room $room fits: fixed=$fixed payload=$payload max=$maximum")
                            assertTrue(total(fixed, room + 1) > maximum, "one more does not: fixed=$fixed payload=$payload max=$maximum")
                        }
                    }
                }
            }
        }
    }
}

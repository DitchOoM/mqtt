package guide

import com.ditchoom.mqtt.testkit.incomingFromOf
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class GuideTest {
    // region test
    @Test
    fun theHotRoomsAreTheOnesAboveTheLimit() =
        runTest {
            val incoming =
                incomingFromOf(
                    RoomId(1) to Reading(21f),
                    RoomId(2) to Reading(27f),
                    RoomId(3) to Reading(30f),
                )
            assertEquals(listOf(RoomId(2), RoomId(3)), incoming.hotRooms(25f))
        }
    // endregion
}

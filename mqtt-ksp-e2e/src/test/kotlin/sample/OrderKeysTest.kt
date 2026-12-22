package sample

import com.ditchoom.mqtt.client.KeyRead
import com.ditchoom.mqtt.client.MessageKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

/** A message's key made with a codec that buffer-codec generated. */
class OrderKeysTest {
    @Test
    fun aGeneratedCodecGivesTheSameBytesForTheSameValueAndTellsTheCasesApart() {
        val order = MessageKey.of(AppKey.Order(7, 4711), AppKeyCodec)
        assertEquals(order, MessageKey.of(AppKey.Order(7, 4711), AppKeyCodec))
        assertNotEquals(order, MessageKey.of(AppKey.Refund(7, 4711), AppKeyCodec))
        assertEquals(AppKey.Order(7, 4711), assertIs<KeyRead.Value<AppKey>>(order.read(AppKeyCodec)).value)
    }

    @Test
    fun aKeyOfAnotherTypeIsUnreadable() {
        assertIs<KeyRead.Unreadable>(MessageKey("order-4711").read(AppKeyCodec))
    }
}

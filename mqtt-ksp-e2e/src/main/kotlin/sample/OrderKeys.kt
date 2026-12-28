package sample

import com.ditchoom.buffer.codec.annotations.PacketType
import com.ditchoom.buffer.codec.annotations.ProtocolMessage

/** What this application names its publishes: one sealed type, so a key says of which case it is. */
@ProtocolMessage
sealed interface AppKey {
    @PacketType(1)
    @ProtocolMessage
    data class Order(
        val shop: Int,
        val order: Long,
    ) : AppKey

    @PacketType(2)
    @ProtocolMessage
    data class Refund(
        val shop: Int,
        val order: Long,
    ) : AppKey
}

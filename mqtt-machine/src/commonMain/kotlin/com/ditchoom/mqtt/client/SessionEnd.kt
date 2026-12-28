package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.store.StoreFailure
import com.ditchoom.outcome.FailureKind

/**
 * The call or message belongs to a session that its app ended with [Mqtt.endSession]. A publish that had not left was never sent
 * ([PublishResult.NotSent]); one that had been written and not answered may have arrived ([PublishResult.SentNoAck]). Neither is sent
 * again: the store forgot it. Publishing it again on a new client makes a new message.
 */
public object SessionEnded : MqttFailure {
    override val kind: FailureKind get() = FailureKind.stopped

    override fun toString(): String = "Failure/Mqtt/SessionEnded"
}

/**
 * What an app leaves behind when it ends its session: nothing of it is kept, and each of these was seen to exist at that moment.
 * Counted as the end went on; a message that came after is [SessionEnded] or was not acknowledged.
 */
public class LeftBehind internal constructor(
    /**
     * QoS 1 and 2 publishes of the app that had not finished when the store had forgotten the session. Each ended as [SessionEnded] through
     * its own result or handle.
     */
    public val unfinishedPublishes: Int,
    /** Received messages that no handler had taken yet, in the store or waiting for a reader. They are gone. */
    public val unreadMessages: Int,
    /** Subscriptions the session held. The broker drops them with the session, or may still hold them: see [SessionEnd.Ended.broker]. */
    public val subscriptions: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is LeftBehind &&
            other.unfinishedPublishes == unfinishedPublishes &&
            other.unreadMessages == unreadMessages &&
            other.subscriptions == subscriptions

    override fun hashCode(): Int = 31 * (31 * unfinishedPublishes + unreadMessages) + subscriptions

    override fun toString(): String = "LeftBehind(publishes=$unfinishedPublishes, unread=$unreadMessages, subscriptions=$subscriptions)"
}

/**
 * How [Mqtt.endSession] ended, a closed list. What the app tells its user depends on the case: "logged out" for [Ended] with
 * [ForgetOutcome.Forgotten], "logged out here, the server may still queue for you until it expires the session" for [Ended] with
 * [ForgetOutcome.MayRemain], and a failure message for [NotEnded].
 */
public sealed interface SessionEnd {
    /**
     * The client's session is gone from here: the store holds nothing of it (it is not resumed, ever), and the client is closed.
     * [broker] is what became of the session at the broker, as far as the client can know. Neither MQTT version answers a DISCONNECT, so
     * [ForgetOutcome.Forgotten] is "told", not "confirmed": 5.0 wrote DISCONNECT with Session Expiry Interval 0 on an accepted link; 3.1.1 has
     * no such field, so it was a short second connection with Clean Session = 1 (§3.1.2.4, [MQTT-3.1.2-6]), accepted and ended with DISCONNECT.
     * [ForgetOutcome.MayRemain] says why not (no link, the end's limit, the link was lost); the broker then keeps the session, and queues
     * QoS 1 and 2 messages for it, until it expires it by itself. A client that connects with this client id and an empty store ends it then.
     */
    public class Ended internal constructor(
        public val broker: ForgetOutcome,
        public val left: LeftBehind,
    ) : SessionEnd {
        override fun toString(): String = "SessionEnd.Ended($broker, $left)"
    }

    /** The session did not end here. Nothing was told to the broker. */
    public sealed interface NotEnded : SessionEnd

    /**
     * The store could not forget the session: it stopped, [why]. What it holds is as it left it, whole or as its last commit; the client is
     * closed, and the broker was told nothing. Open the client again to find what is left.
     */
    public class StoreStopped internal constructor(
        public val why: StoreFailure.AtWork,
    ) : NotEnded {
        override fun toString(): String = "SessionEnd.StoreStopped($why)"
    }

    /** The client was closed ("away") before, so it cannot end its session: nothing was changed. Open it again and end the session then. */
    public object AlreadyClosed : NotEnded {
        override fun toString(): String = "SessionEnd.AlreadyClosed"
    }
}

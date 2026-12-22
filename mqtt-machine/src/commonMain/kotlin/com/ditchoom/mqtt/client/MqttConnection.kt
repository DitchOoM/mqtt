package com.ditchoom.mqtt.client

import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Shown
import com.ditchoom.sansio.Where

/**
 * What the broker holds of this client's session, as its CONNACK said (Session Present, §3.2.2.2 in 3.1.1 and §3.2.2.1.1 in
 * 5.0). The subscription never reports missed messages: this is where a lost session shows.
 */
public sealed interface BrokerSession {
    /** The broker kept the session: what was queued for it while the link was away is delivered, and our unfinished publishes continue. */
    public object Kept : BrokerSession {
        override fun toString(): String = "BrokerSession.Kept"
    }

    /** The broker started a new session: it kept nothing. Messages published to this client while it was away are not coming. */
    public object Fresh : BrokerSession {
        override fun toString(): String = "BrokerSession.Fresh"
    }
}

/** How long the broker keeps a 5.0 session after the link ends (Session Expiry Interval, §3.1.2.11.2), as the CONNACK left it. */
public sealed interface SessionExpiry {
    /** 0: the session ends with the connection. */
    public object EndsWithConnection : SessionExpiry {
        override fun toString(): String = "SessionExpiry.EndsWithConnection"
    }

    /** 0xFFFFFFFF: the session does not expire. */
    public object DoesNotExpire : SessionExpiry {
        override fun toString(): String = "SessionExpiry.DoesNotExpire"
    }

    /** The session is kept [seconds] after the link ends (1 to 0xFFFFFFFE). */
    public class After(
        public val seconds: Long,
    ) : SessionExpiry {
        override fun equals(other: Any?): Boolean = other is After && other.seconds == seconds

        override fun hashCode(): Int = seconds.hashCode()

        override fun toString(): String = "SessionExpiry.After(${seconds}s)"

        public companion object
    }

    public companion object {
        /** The expiry that [seconds] (0 to 0xFFFFFFFF) names. */
        public fun ofSeconds(seconds: Long): SessionExpiry =
            when {
                seconds == 0L -> EndsWithConnection
                seconds == 0xFFFF_FFFFL -> DoesNotExpire
                else -> After(seconds)
            }
    }
}

/** The state of a client's link to its broker, with what the broker said about the session when the link came up. */
public sealed interface MqttConnection {
    /** No link is accepted now: before the first CONNACK, while the plan redials, and after the end. */
    public object NotConnected : MqttConnection {
        override fun toString(): String = "MqttConnection.NotConnected"
    }

    /** A link is accepted. */
    public sealed interface Connected : MqttConnection {
        /** What the broker holds of the session. */
        public val session: BrokerSession
    }

    /** A 3.1.1 link is up; 3.1.1 has no session expiry. */
    public class Connected311(
        override val session: BrokerSession,
    ) : Connected {
        override fun equals(other: Any?): Boolean = other is Connected311 && other.session == session

        override fun hashCode(): Int = session.hashCode()

        override fun toString(): String = "MqttConnection.Connected311($session)"
    }

    /** A 5.0 link is up; [expiry] is the one in force: the broker's when its CONNACK lowered it, else what CONNECT asked for. */
    public class Connected5(
        override val session: BrokerSession,
        public val expiry: SessionExpiry,
    ) : Connected {
        override fun equals(other: Any?): Boolean = other is Connected5 && other.session == session && other.expiry == expiry

        override fun hashCode(): Int = 31 * session.hashCode() + expiry.hashCode()

        override fun toString(): String = "MqttConnection.Connected5($session, $expiry)"
    }
}

/** Whether the broker was told to forget the session when the client closed. */
public sealed interface ForgetOutcome {
    /** The broker was told: 5.0 by the DISCONNECT's Session Expiry Interval 0 (not observed here), 3.1.1 by a short clean connection that said DISCONNECT. */
    public object Told : ForgetOutcome {
        override fun toString(): String = "ForgetOutcome.Told"
    }

    /** It was not (the link was gone when close was asked, no time was left, or the broker did not answer): the session stays until the broker drops it. */
    public object NotTold : ForgetOutcome {
        override fun toString(): String = "ForgetOutcome.NotTold"
    }
}

/**
 * What a 3.1.1 client's close did about the session it held at the broker: told to the observer after the close.
 * [Level.Info] when told, [Level.Warning] when not.
 */
public class MqttSessionForgotten internal constructor(
    public val outcome: ForgetOutcome,
    override val at: Where,
) : Fact() {
    override val level: Level get() = if (outcome === ForgetOutcome.Told) Level.Info else Level.Warning

    override fun write(out: FactWriter) = out.put("outcome", Shown(outcome.toString()))
}

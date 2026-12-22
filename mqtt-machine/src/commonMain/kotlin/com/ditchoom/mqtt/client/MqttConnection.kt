package com.ditchoom.mqtt.client

import com.ditchoom.outcome.Failure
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
    public object NotConnected : Mqtt5Connection {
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
    ) : Connected,
        Mqtt5Connection {
        override fun equals(other: Any?): Boolean = other is Connected5 && other.session == session && other.expiry == expiry

        override fun hashCode(): Int = 31 * session.hashCode() + expiry.hashCode()

        override fun toString(): String = "MqttConnection.Connected5($session, $expiry)"
    }
}

/** A [MqttConnection] as a 5.0 client has it: [MqttConnection.NotConnected] or [MqttConnection.Connected5]. */
public sealed interface Mqtt5Connection : MqttConnection

/** What became of the session at the broker when this client ended. */
public sealed interface ForgetOutcome {
    /**
     * The broker was made to drop it: on 5.0 our DISCONNECT with Session Expiry Interval 0 was written on the accepted link; on 3.1.1
     * a short clean connection was accepted and ended with our DISCONNECT. Also what it is when the broker can hold none (the session ended with
     * its connection). Neither version answers a DISCONNECT: this is "told", not "confirmed".
     */
    public object Forgotten : ForgetOutcome {
        override fun toString(): String = "ForgetOutcome.Forgotten"
    }

    /** The broker may still keep it, and queue QoS 1 and 2 messages for it, until its own limit removes it: [why]. */
    public class MayRemain(
        public val why: WhyRemains,
    ) : ForgetOutcome {
        override fun equals(other: Any?): Boolean = other is MayRemain && other.why == why

        override fun hashCode(): Int = why.hashCode()

        override fun toString(): String = "ForgetOutcome.MayRemain($why)"
    }
}

/** Why a session may still be at the broker after its client ended. */
public sealed interface WhyRemains {
    /** The app asked for a session that is kept: its own session policy or Session Expiry Interval. */
    public object KeptAsAsked : WhyRemains {
        override fun toString(): String = "WhyRemains.KeptAsAsked"
    }

    /** No link was up to say it on when the client was closed. */
    public object NoLink : WhyRemains {
        override fun toString(): String = "WhyRemains.NoLink"
    }

    /** The close's limit was over before the broker was told. */
    public object NotInTime : WhyRemains {
        override fun toString(): String = "WhyRemains.NotInTime"
    }

    /** The client was cut, not closed: an immediate end leaves no time to say anything. */
    public object Cut : WhyRemains {
        override fun toString(): String = "WhyRemains.Cut"
    }

    /** The client's last link, or 3.1.1's clean connection at close, ended with [last] before the broker was told. */
    public class Failed(
        public val last: Failure,
    ) : WhyRemains {
        override fun equals(other: Any?): Boolean = other is Failed && other.last == last

        override fun hashCode(): Int = last.hashCode()

        override fun toString(): String = "WhyRemains.Failed($last)"
    }
}

/**
 * What became of the session this client had at the broker, told to the observer once the client is over, however it ended. Not told
 * when there was none to forget. [Level.Info] when it is [ForgetOutcome.Forgotten] or was kept as asked, else [Level.Warning].
 */
public class MqttSessionLeft internal constructor(
    public val outcome: ForgetOutcome,
    override val at: Where,
) : Fact() {
    override val level: Level
        get() =
            when (val o = outcome) {
                ForgetOutcome.Forgotten -> Level.Info
                is ForgetOutcome.MayRemain -> if (o.why === WhyRemains.KeptAsAsked) Level.Info else Level.Warning
            }

    override fun write(out: FactWriter) = out.put("outcome", Shown(outcome.toString()))
}

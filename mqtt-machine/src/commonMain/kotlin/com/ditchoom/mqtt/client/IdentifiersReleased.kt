package com.ditchoom.mqtt.client

import com.ditchoom.outcome.FailureKind
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.FactWriter
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Where

/**
 * The QoS 2 publish was not sent: the client took over a session of which it holds nothing (3.1.1 `AlwaysResume`, no store or an emptied
 * one), and the server did not answer PUBREL for the packet identifiers that it may still hold, on [MqttReleaseNotAnswered.tries] links in
 * a row. A server that holds such an identifier takes a new PUBLISH under it for a repetition and drops it, so none is sent. The session
 * is kept as it is: what the server queued and the subscriptions stay, and QoS 0 and 1 publishes are not affected. A QoS 2 publish
 * made later tries the release again. Publishing at QoS 1 needs no release.
 */
public object IdentifiersNotReleased : MqttFailure {
    override val kind: FailureKind get() = FailureKind.noConnection

    override fun toString(): String = "Failure/Mqtt/IdentifiersNotReleased"
}

/**
 * The client took over a session of which it holds nothing, and every one of its [identifiers] packet identifiers is released at the
 * server (PUBREL answered with PUBCOMP, [MQTT-4.3.3-3]), so that the QoS 2 publishes that waited for it go out. Told once for each session.
 */
public class MqttIdentifiersReleased internal constructor(
    public val identifiers: Int,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Info

    override fun write(out: FactWriter) = out.put("identifiers", identifiers.toLong())
}

/**
 * The server did not answer the release of the packet identifiers on [tries] links in a row (it closed the link, or said nothing in
 * `connAckWithin`). The QoS 2 publishes that waited ended as [IdentifiersNotReleased]; the session was not wiped. A server that does
 * not support QoS 2 may do this.
 */
public class MqttReleaseNotAnswered internal constructor(
    public val tries: Int,
    override val at: Where,
) : Fact() {
    override val level: Level get() = Level.Problem

    override fun write(out: FactWriter) = out.put("tries", tries.toLong())
}

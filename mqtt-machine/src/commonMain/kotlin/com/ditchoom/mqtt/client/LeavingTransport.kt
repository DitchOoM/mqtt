package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.connection.LeavableLink
import com.ditchoom.mqtt.connection.MqttMachines
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Carrier
import com.ditchoom.sansio.Driven
import com.ditchoom.sansio.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * [to], where a dial of the session is over as soon as the session is done with its link: after a broken rule the callers are answered,
 * or the plan dials again, while the link's last word goes on in [links] ([LeavableLink]). [links] is the client's own run, so the
 * client is held by its owner until that link has ended too, and an immediate end cuts it.
 */
internal class LeavingTransport(
    private val to: Transport,
    private val machines: MqttMachines<*>,
    private val links: CoroutineScope,
) : Transport by to {
    override suspend fun run(session: Driven): Failure {
        val over = CompletableDeferred<Failure>()
        val leavable = Carrier { above, _ -> LeavableLink(above, machines) { over.complete(it) } }
        val link =
            links.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    over.complete(to.run(session.under(leavable)))
                } catch (e: Throwable) {
                    // The session's run throws it, as if it had run the link itself; after the session left, it is this scope's.
                    if (!over.completeExceptionally(e)) throw e
                }
            }
        try {
            return over.await()
        } catch (e: Throwable) {
            link.cancel()
            throw e
        }
    }
}

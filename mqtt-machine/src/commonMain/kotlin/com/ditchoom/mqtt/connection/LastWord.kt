package com.ditchoom.mqtt.connection

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.Inlet
import com.ditchoom.sansio.Machine
import com.ditchoom.sansio.Mark
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Next
import com.ditchoom.sansio.Outlet
import com.ditchoom.sansio.Want

/**
 * How a link we leave ends: DISCONNECT with [reason], the end of our stream, and nothing more is read. The server closes the link once
 * it has read it ([MQTT-3.14.4-1]); one that does not read, or does not close, is cut at [by]. The one way a last word leaves. Never cut
 * after the write: a cut can overtake the DISCONNECT, and the server then knows no reason and publishes the Will ([MQTT-3.1.2-8]).
 */
internal class LastWord<C>(
    private val wire: Wire<C>,
    private val reason: C,
    private val by: Long,
    private val session: SessionWord = SessionWord.Plan,
) {
    /** The same last word, saying that the session ends too. */
    fun endingTheSession(): LastWord<C> = LastWord(wire, reason, by, SessionWord.Ends)

    /** Writes it and finishes our stream; false while there is no room for it. Once. */
    fun say(
        buf: WriteBuffer,
        out: Outlet,
    ): Boolean {
        if (buf.remaining() < wire.disconnectSize(reason, session)) return false
        wire.writeDisconnect(buf, reason, session)
        out.cut(Mark.Finished)
        return true
    }

    /** What the link waits for, said or not: the server's end, until [by]. */
    fun next(now: Nanos): Next = if (now.raw >= by) Next.abort(EndCode.None) else Next.wakeAt(Nanos(by))

    companion object {
        /** Nothing more is read, and the host drops what still comes until the server closes: input left unread would make our close a cut. */
        val DoneReading = Want.stop(EndCode.None)
    }
}

/** What the session has left to do with the link that is up. */
internal sealed interface Leaving {
    /** Everything: it is the session's link. */
    object No : Leaving

    /** Nothing: the server broke a rule, no answer can come on it any more, and only [word] is still owed. */
    class With(
        val word: LastWord<*>,
    ) : Leaving
}

/**
 * [above] is the session on one link, until the machine says that the session is done with the link ([MqttMachines.leaving]): then the
 * session is told that its link has ended ([left]), and what is left of the link says the last word without it.
 */
internal class LeavableLink(
    private val above: Machine,
    private val machines: MqttMachines<*>,
    private val left: (Failure) -> Unit,
) : Machine {
    private var holder: Holder = Holder.Session

    private sealed interface Holder {
        object Session : Holder

        class Owed(
            val word: LastWord<*>,
        ) : Holder

        class Said(
            val word: LastWord<*>,
        ) : Holder
    }

    override fun onBytes(
        input: Inlet,
        mark: Mark,
        now: Nanos,
    ): Want {
        if (holder !== Holder.Session) {
            input.bytes.position(input.bytes.limit())
            return LastWord.DoneReading
        }
        val want = above.onBytes(input, mark, now)
        val leaving = machines.leaving
        if (leaving is Leaving.With) {
            holder = Holder.Owed(leaving.word)
            // The machine's own record says why; to the session this is the link's end.
            above.onEnd(End.WeFinished, now)
            left(End.WeFinished)
        }
        return want
    }

    override fun onFlush(
        out: Outlet,
        now: Nanos,
    ): Next =
        when (val h = holder) {
            Holder.Session -> above.onFlush(out, now)
            is Holder.Owed -> {
                if (h.word.say(out.buffer(), out)) holder = Holder.Said(h.word)
                h.word.next(now)
            }
            is Holder.Said -> h.word.next(now)
        }

    override fun onEnd(
        end: Failure,
        now: Nanos,
    ) {
        if (holder === Holder.Session) above.onEnd(end, now)
    }
}

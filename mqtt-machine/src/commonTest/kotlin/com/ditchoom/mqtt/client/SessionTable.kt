@file:OptIn(EngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.mqtt.SessionPolicy
import com.ditchoom.mqtt.SessionPresent
import com.ditchoom.mqtt.connection.Proto
import com.ditchoom.mqtt.connection.V311
import com.ditchoom.mqtt.connection.V5
import com.ditchoom.mqtt.v311.Mqtt311Connect
import com.ditchoom.mqtt.v5.ConnectProperties
import com.ditchoom.mqtt.v5.Interval
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher

/** What the app asks of the session in CONNECT. */
internal enum class Ask(
    val text: String,
    val proto: Proto<out Any>,
    val connect311: (Mqtt311Connect) -> Mqtt311Connect = { it },
    val connect5: (Mqtt5Connect) -> Mqtt5Connect = { it },
) {
    Default311("3.1.1 default", V311),
    Resume311("3.1.1 `AlwaysResume`", V311, { it.withSessionPolicy(SessionPolicy.AlwaysResume) }),
    Clean311("3.1.1 `AlwaysClean`", V311, { it.withSessionPolicy(SessionPolicy.AlwaysClean) }),
    NoName311("3.1.1 with an empty client id", V311, { Mqtt311Connect("").withKeepAlive(it.keepAlive) }),
    Default5("5.0 default", V5),
    Expiry5("5.0 default with your own expiry", V5, connect5 = { it.withProperties(HOUR) }),
    Clean5("5.0 `AlwaysClean`", V5, connect5 = { it.withSessionPolicy(SessionPolicy.AlwaysClean) }),
    CleanExpiry5(
        "5.0 `AlwaysClean` with your own expiry",
        V5,
        connect5 = { it.withSessionPolicy(SessionPolicy.AlwaysClean).withProperties(HOUR) },
    ),
    ;

    val closesWithASecondConnection: Boolean get() = this == Default311
}

private val HOUR = ConnectProperties.Default.withSessionExpiry(Interval.seconds(3600))

/** What the broker answers to the first CONNECT, and where the link breaks or how the client ends. */
internal enum class Story(
    val answer: String,
    val ends: String,
) {
    Refused("refuses", "ends by itself"),
    PresentThenClose("Session Present 1", "`close()` while up"),
    PresentThenCloseAtOnce("Session Present 1", "`close()` before the wipe is done"),
    FreshThenClose("Session Present 0", "`close()` while up"),
    SecondRefused("Session Present 0", "`close()` while up; the clean connection is refused"),
    SecondLost("Session Present 0", "`close()` while up; the clean connection breaks"),
    SecondNotReached("Session Present 0", "`close()` while up; the clean connection cannot be dialled"),
    SecondSilent("Session Present 0", "`close()` while up; the clean connection gets no CONNACK in time"),
    LostThenClose("Session Present 0", "the link breaks, then `close()`"),
    LostForGood("Session Present 0", "the link breaks and the reconnect plan gives up"),
    Cut("Session Present 0", "an immediate end of the owner"),
    SilentThenClose("nothing", "the link breaks, then `close()`"),
    SilentForGood("nothing", "the link breaks and the reconnect plan gives up"),
    SilentCut("nothing", "an immediate end of the owner"),
    ;

    /** Whether [ask] can come to this: only 3.1.1's default wipes, and only it makes a second connection at close. */
    fun appliesTo(ask: Ask): Boolean =
        when (this) {
            PresentThenCloseAtOnce, SecondRefused, SecondLost, SecondNotReached, SecondSilent -> ask.closesWithASecondConnection
            else -> true
        }
}

/** What the user sees: what `Mqtt.connection` showed, how the client ended, and what the observer was told of the session. */
internal class Seen(
    val connection: String,
    val end: String,
    val session: String,
) {
    override fun toString(): String = "$connection | $end | $session"
}

/** One row: every one of [asks] comes to [sees] in every one of [stories]. */
internal class SessionRow(
    val asks: List<Ask>,
    val stories: List<Story>,
    val sees: Seen,
) {
    /** The row as the docs page has it. */
    fun markdown(): String {
        val answers = stories.map { it.answer }.distinct().joinToString(" or ")
        val ends = stories.map { it.ends }.distinct().joinToString(" or ")
        return "| ${asks.joinToString("<br/>") { it.text }} | $answers | $ends | ${sees.connection} | ${sees.end} | ${sees.session} |"
    }
}

/** Every combination of what we ask, what the broker answers and where the link breaks, with what the user sees. */
internal object SessionTable {
    private val nothingKept = listOf(Ask.Clean311, Ask.NoName311, Ask.Clean5)
    private val keptByChoice = listOf(Ask.Resume311, Ask.Expiry5, Ask.CleanExpiry5)
    private val defaults = listOf(Ask.Default311, Ask.Default5)
    private const val VIOLATION = "closed: `SessionPresentAfterCleanStart`"
    private const val KEPT = "`MayRemain(KeptAsAsked)`"
    private const val NEVER = "never connected"

    val rows =
        listOf(
            row(Ask.entries, Story.Refused, NEVER, "closed: `ConnectRefused`", "not told"),
            row(Ask.Default311, Story.PresentThenClose, "`Fresh`, after the wipe", "closed", "`Forgotten`"),
            row(Ask.Default311, Story.PresentThenCloseAtOnce, NEVER, "closed", "`Forgotten`"),
            row(Ask.Resume311, Story.PresentThenClose, "`Kept`", "closed", KEPT),
            row(nothingKept + Ask.Default5, Story.PresentThenClose, NEVER, VIOLATION, "`MayRemain(Failed(SessionPresentAfterCleanStart))`"),
            row(listOf(Ask.Expiry5, Ask.CleanExpiry5), Story.PresentThenClose, NEVER, VIOLATION, KEPT),
            row(defaults, Story.FreshThenClose, "`Fresh`", "closed", "`Forgotten`"),
            row(Ask.Default311, Story.SecondRefused, "`Fresh`", "closed", "`MayRemain(Failed(ConnectRefused))`"),
            row(Ask.Default311, Story.SecondLost, "`Fresh`", "closed", "`MayRemain(Failed(Lost))`"),
            row(Ask.Default311, Story.SecondNotReached, "`Fresh`", "closed", "`MayRemain(Failed(the dial's failure))`"),
            row(Ask.Default311, Story.SecondSilent, "`Fresh`", "closed", "`MayRemain(NotInTime)`"),
            row(defaults, Story.LostThenClose, "`Fresh`", "closed", "`MayRemain(NoLink)`"),
            row(defaults, Story.LostForGood, "`Fresh`", "closed: `Lost`", "`MayRemain(Failed(Lost))`"),
            row(defaults, Story.Cut, "`Fresh`", "cut", "`MayRemain(Cut)`"),
            row(defaults, Story.SilentThenClose, NEVER, "closed", "`MayRemain(NoLink)`"),
            row(defaults, Story.SilentForGood, NEVER, "closed: `Lost`", "`MayRemain(Failed(Lost))`"),
            row(defaults, Story.SilentCut, NEVER, "cut", "`MayRemain(Cut)`"),
            row(keptByChoice, listOf(Story.FreshThenClose, Story.LostThenClose), "`Fresh`", "closed", KEPT),
            row(keptByChoice, Story.LostForGood, "`Fresh`", "closed: `Lost`", KEPT),
            row(keptByChoice, Story.Cut, "`Fresh`", "cut", KEPT),
            row(keptByChoice, Story.SilentThenClose, NEVER, "closed", KEPT),
            row(keptByChoice, Story.SilentForGood, NEVER, "closed: `Lost`", KEPT),
            row(keptByChoice, Story.SilentCut, NEVER, "cut", KEPT),
            row(nothingKept, listOf(Story.FreshThenClose, Story.LostThenClose), "`Fresh`", "closed", "not told"),
            row(nothingKept, Story.LostForGood, "`Fresh`", "closed: `Lost`", "not told"),
            row(nothingKept, Story.Cut, "`Fresh`", "cut", "not told"),
            row(nothingKept, Story.SilentThenClose, NEVER, "closed", "not told"),
            row(nothingKept, Story.SilentForGood, NEVER, "closed: `Lost`", "not told"),
            row(nothingKept, Story.SilentCut, NEVER, "cut", "not told"),
        )

    private fun row(
        asks: List<Ask>,
        stories: List<Story>,
        connection: String,
        end: String,
        session: String,
    ) = SessionRow(asks, stories, Seen(connection, end, session))

    private fun row(
        asks: List<Ask>,
        story: Story,
        connection: String,
        end: String,
        session: String,
    ) = row(asks, listOf(story), connection, end, session)

    private fun row(
        ask: Ask,
        story: Story,
        connection: String,
        end: String,
        session: String,
    ) = row(listOf(ask), listOf(story), connection, end, session)
}

/** Plays [story] to a client that asks [ask], the test being the broker, and answers what its user saw. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun TestScope.play(
    ask: Ask,
    story: Story,
): Seen = Player(this, ask, ask.proto, story).play()

@OptIn(ExperimentalCoroutinesApi::class)
private class Player<C : Any>(
    scope: TestScope,
    private val ask: Ask,
    private val proto: Proto<C>,
    private val story: Story,
) {
    private val told = ArrayList<ForgetOutcome>()
    private val shown = ArrayList<BrokerSession>()
    private val rig =
        ClientRig(
            proto,
            scope,
            MqttSettings.Default
                .withObserver(Observer { if (it is MqttSessionLeft) told += it.outcome })
                .withReconnect(if (story.ends.endsWith("gives up")) Reconnect.Never else MqttReconnect.Default),
            automatic = true,
            connect311 = ask.connect311,
            connect5 = ask.connect5,
        )

    init {
        scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
            rig.mqtt.connection.collect { if (it is MqttConnection.Connected) shown += it.session }
        }
    }

    suspend fun play(): Seen {
        rig.start()
        when (story) {
            Story.Refused -> answer(proto.refusedConnAck())
            Story.PresentThenClose -> {
                answer(SessionPresent.Present)
                if (ask.closesWithASecondConnection) {
                    rig.link.finish()
                    rig.step()
                    answer(SessionPresent.Absent)
                    rig.link.finish()
                    rig.step()
                    answer(SessionPresent.Absent)
                }
                if (rig.closed == null) closeWhileUp()
            }
            Story.PresentThenCloseAtOnce -> {
                rig.link = rig.transport.open()
                rig.mqtt.close()
                rig.feed(proto.connAck(SessionPresent.Present, 0xFFFF))
                rig.link.finish()
                rig.step()
                answerSecond()
            }
            Story.FreshThenClose, Story.SecondRefused, Story.SecondLost, Story.SecondNotReached, Story.SecondSilent -> {
                answer(SessionPresent.Absent)
                closeWhileUp()
            }
            Story.LostThenClose, Story.SilentThenClose -> {
                connectThenLose()
                rig.mqtt.close()
                rig.step()
            }
            Story.LostForGood, Story.SilentForGood -> connectThenLose()
            Story.Cut, Story.SilentCut -> {
                if (story == Story.Cut) answer(SessionPresent.Absent) else rig.link = rig.transport.open()
                val _ = rig.owned.endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate)
            }
        }
        rig.step()
        return Seen(connection(), end(), session())
    }

    private fun answer(connAck: com.ditchoom.buffer.ReadBuffer) {
        rig.link = rig.transport.open()
        rig.feed(connAck)
    }

    private fun answer(present: SessionPresent) = answer(proto.connAck(present, 0xFFFF))

    private fun connectThenLose() {
        if (story == Story.SilentThenClose ||
            story == Story.SilentForGood
        ) {
            rig.link = rig.transport.open()
        } else {
            answer(SessionPresent.Absent)
        }
        rig.link.lose()
        rig.step()
    }

    private fun closeWhileUp() {
        rig.mqtt.close()
        rig.step()
        rig.link.finish()
        rig.step()
        if (ask.closesWithASecondConnection) answerSecond()
    }

    /** The broker's side of the clean connection at close. */
    private fun answerSecond() {
        when (story) {
            Story.SecondNotReached -> rig.transport.refuse(OfflineNow)
            Story.SecondRefused -> answer(proto.refusedConnAck())
            Story.SecondLost -> {
                rig.link = rig.transport.open()
                rig.link.lose()
            }
            Story.SecondSilent -> {
                rig.link = rig.transport.open()
                rig.clock.advance(MqttSettings.Default.closeWithin.inWholeNanoseconds)
            }
            else -> {
                answer(SessionPresent.Absent)
                rig.link.finish()
            }
        }
        rig.step()
    }

    private fun connection(): String =
        when {
            shown.isEmpty() -> "never connected"
            ask == Ask.Default311 && story == Story.PresentThenClose -> "`${nameOf(shown.single())}`, after the wipe"
            else -> "`${nameOf(shown.single())}`"
        }

    private fun nameOf(session: BrokerSession) = if (session === BrokerSession.Kept) "Kept" else "Fresh"

    private fun end(): String {
        if (story == Story.Cut || story == Story.SilentCut) return "cut"
        val last = rig.closed?.last ?: return "still running"
        return if (last === End.WeFinished) "closed" else "closed: `${nameOf(last)}`"
    }

    private fun session(): String {
        if (told.isEmpty()) return "not told"
        return when (val o = told.single()) {
            ForgetOutcome.Forgotten -> "`Forgotten`"
            is ForgetOutcome.MayRemain ->
                when (val why = o.why) {
                    WhyRemains.KeptAsAsked -> "`MayRemain(KeptAsAsked)`"
                    WhyRemains.NoLink -> "`MayRemain(NoLink)`"
                    WhyRemains.NotInTime -> "`MayRemain(NotInTime)`"
                    WhyRemains.Cut -> "`MayRemain(Cut)`"
                    is WhyRemains.Failed -> "`MayRemain(Failed(${nameOf(why.last)}))`"
                }
        }
    }

    private fun nameOf(failure: Failure): String =
        when (failure) {
            is ConnectRefused -> "ConnectRefused"
            is UnexpectedPacket -> "UnexpectedPacket(${failure.type})"
            SessionPresentAfterCleanStart -> "SessionPresentAfterCleanStart"
            is End.Lost -> "Lost"
            OfflineNow -> "the dial's failure"
            else -> failure.toString()
        }
}

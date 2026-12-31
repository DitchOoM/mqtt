@file:OptIn(EngineApi::class)

package com.ditchoom.mqtt.client

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.mqtt.BinaryProperty
import com.ditchoom.mqtt.MqttCodecInternals
import com.ditchoom.mqtt.QoS
import com.ditchoom.mqtt.Retain
import com.ditchoom.mqtt.TextProperty
import com.ditchoom.mqtt.TopicFilter
import com.ditchoom.mqtt.TopicName
import com.ditchoom.mqtt.connection.Turn
import com.ditchoom.mqtt.connection.Wire5
import com.ditchoom.mqtt.v5.Mqtt5Connect
import com.ditchoom.mqtt.v5.PublishProperties
import com.ditchoom.mqtt.v5.ReplyTopic
import com.ditchoom.mqtt.v5.ResponseInformationRequest
import com.ditchoom.mqtt.v5.RetainHandling
import com.ditchoom.mqtt.v5.SubscriptionOptions
import com.ditchoom.mqtt.v5.properties5
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.WireCode
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.SystemEntropy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch

/** The first half of every Correlation Data a client sends: 64 secure random bits, so a response to another client, or to this one before a restart, is no response of ours. */
internal fun correlationPrefix(): Long = SystemEntropy.shared.nextLong()

/**
 * The asking side of 5.0's request and response (§4.10) of one client: the one reply topic with its one subscription, made by the first
 * request and kept until the client ends, and the requests that wait for a response on it.
 */
internal class RequestDesk(
    private val core: Core5,
    private val connect: Mqtt5Connect,
    private val prefix: Long,
) {
    private sealed interface Replies {
        /** Nobody asked yet, or the server refused the last time. */
        object Idle : Replies

        /** The SUBSCRIBE is asked for once; every request that comes meanwhile waits on [ready]. */
        class Starting(
            val ready: CompletableDeferred<Readiness>,
        ) : Replies

        class Subscribed(
            val ready: Readiness.Ready,
        ) : Replies

        class Over(
            val last: End,
        ) : Replies
    }

    /** What a question needs before it is sent. */
    private sealed interface Readiness {
        class Ready(
            val topic: TopicName,
            val key: String,
        ) : Readiness

        class No(
            val why: Failure,
        ) : Readiness
    }

    /** What the client's own coroutines do for callers that do not wait themselves. */
    private sealed interface Work {
        class Subscribe(
            val starting: Replies.Starting,
        ) : Work

        class Place(
            val request: OpenRequest<*>,
            val draft: ClientCore.Draft,
            val topic: TopicName,
        ) : Work
    }

    private val replies = AtomicReference<Replies>(Replies.Idle)
    private val open = OpenRequests()
    private val numbers = AtomicLong(0)
    private val work = Channel<Work>(Channel.UNLIMITED) { if (it is Work.Place) drop(it) }
    internal val stray = AtomicLong(0)

    /** How many requests are open: what a cancelled or ended one leaves is nothing. */
    internal fun openCount(): Int = open.count()

    // ── asking ──────────────────────────────────────────────────────────────────────────────────────────────────────

    suspend fun <T> request(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        decode: (ReadBuffer) -> T,
    ): RequestResult<T> = request(topic, core.draft(payload), qos, decode)

    /** As above, the question [drafted] already: a value, not a function that makes it, which would be one more object per request. */
    suspend fun <T> request(
        topic: TopicName,
        drafted: ClientCore.Drafted,
        qos: QoS,
        decode: (ReadBuffer) -> T,
    ): RequestResult<T> {
        val draft =
            when (drafted) {
                is ClientCore.Drafted.No -> return RequestResult.notSent(drafted.why)
                is ClientCore.Draft -> drafted
            }
        val request = OpenRequest(numbers.incrementAndFetch(), qos, decode, open)
        try {
            if (!placeNow(request, draft, topic)) place(request, draft, topic)
            return request.await()
        } finally {
            request.forget()
        }
    }

    fun <T> tracked(
        topic: TopicName,
        payload: ReadBuffer,
        qos: QoS,
        decode: (ReadBuffer) -> T,
    ): RequestHandle<T> = tracked(topic, core.draft(payload), qos, decode)

    /** As above, the question [drafted] already. */
    fun <T> tracked(
        topic: TopicName,
        drafted: ClientCore.Drafted,
        qos: QoS,
        decode: (ReadBuffer) -> T,
    ): RequestHandle<T> {
        val request = OpenRequest(numbers.incrementAndFetch(), qos, decode, open)
        when (drafted) {
            is ClientCore.Drafted.No -> request.end(RequestResult.notSent(drafted.why))
            is ClientCore.Draft ->
                if (!placeNow(request, drafted, topic)) {
                    val place = Work.Place(request, drafted, topic)
                    if (work.trySend(place).isFailure) drop(place)
                }
        }
        return RequestHandle(request)
    }

    /** [place] is not taken up: the client is over. */
    private fun drop(place: Work.Place) {
        core.dropDraft(place.draft)
        place.request.end(RequestResult.notSent(overWith()))
    }

    private fun overWith(): End = (replies.load() as? Replies.Over)?.last ?: End.WeFinished

    /**
     * Places [request]'s question if nothing has to be waited for: the reply topic is subscribed and a caller's place is free. False when
     * something has, and [draft] is then still the caller's. No coroutine: a request on a client that asked before costs little more than a
     * publish.
     */
    private fun placeNow(
        request: OpenRequest<*>,
        draft: ClientCore.Draft,
        topic: TopicName,
    ): Boolean {
        val now = replies.load()
        if (now !is Replies.Subscribed) return false
        open.add(request)
        // As in [heard]: its loss finds the request, or is seen here. One that it found is over, and so is its question.
        if (!request.isOver && replies.load() !== now) {
            open.unlist(request)
            return false
        }
        val placed =
            try {
                core.placeQuestionNow(draft, topic, request.qos, propertiesOf(draft, now.ready.topic, request), request, request)
            } catch (thrown: Throwable) {
                request.end(RequestResult.notSent(End.Threw(thrown)))
                return true
            }
        when (placed) {
            ClientCore.PlacedNow.Placed -> Unit
            is ClientCore.PlacedNow.Not -> request.moved(PublishState.Ended.Failed(placed.why.unacked()))
            ClientCore.PlacedNow.NoPlaceNow -> {
                open.unlist(request)
                return false
            }
        }
        return true
    }

    private fun propertiesOf(
        draft: ClientCore.Draft,
        replyTopic: TopicName,
        request: OpenRequest<*>,
    ): PublishProperties = draft.op.question.of(replyTopic, prefix, request.number)

    /** Sends [request]'s question once a response to it can come. Owns [draft]. Ends [request] when the question cannot be sent. */
    private suspend fun place(
        request: OpenRequest<*>,
        draft: ClientCore.Draft,
        topic: TopicName,
    ) {
        val ready =
            try {
                heard(request)
            } catch (left: CancellationException) {
                core.dropDraft(draft)
                throw left
            }
        if (ready is Readiness.No) {
            core.dropDraft(draft)
            request.end(RequestResult.notSent(ready.why))
            return
        }
        val properties = propertiesOf(draft, (ready as Readiness.Ready).topic, request)
        val failed =
            try {
                core.placeQuestion(draft, topic, request.qos, properties, request, request)
            } catch (left: CancellationException) {
                throw left
            } catch (thrown: Throwable) {
                // A question the codec cannot write (longer than any MQTT packet): nothing was sent.
                request.end(RequestResult.notSent(End.Threw(thrown)))
                return
            }
        if (failed != null) request.moved(PublishState.Ended.Failed(failed.unacked()))
    }

    /**
     * Waits until responses can come and lists [request] as open. A subscription lost in between is asked for again: either it is still
     * there after the request was listed, and its loss then finds the request, or this goes round once more.
     */
    private suspend fun heard(request: OpenRequest<*>): Readiness {
        while (true) {
            val ready = ready()
            if (ready !is Readiness.Ready) return ready
            open.add(request)
            val now = replies.load()
            if (request.isOver || (now is Replies.Subscribed && now.ready === ready)) return ready
            open.unlist(request)
        }
    }

    // ── the reply topic ─────────────────────────────────────────────────────────────────────────────────────────────

    /** Waits for the reply subscription, asking for it when nobody did. Whoever leaves takes nobody down: the client itself subscribes. */
    private suspend fun ready(): Readiness {
        while (true) {
            when (val now = replies.load()) {
                Replies.Idle -> {
                    val starting = Replies.Starting(CompletableDeferred())
                    // When the client is over by then, [over] answers it.
                    if (replies.compareAndSet(Replies.Idle, starting)) work.trySend(Work.Subscribe(starting))
                }
                is Replies.Starting -> return now.ready.await()
                is Replies.Subscribed -> return now.ready
                is Replies.Over -> return Readiness.No(now.last)
            }
        }
    }

    private suspend fun subscribe(starting: Replies.Starting) {
        val topic =
            when (val chosen = choose()) {
                is Chosen.No -> return answer(starting, Replies.Idle, Readiness.No(NoReplyTopic(chosen.from)))
                is Chosen.Topic -> chosen.topic
            }
        val request =
            MqttSubscribe(TopicFilter.of(topic.toString()), QoS.AtLeastOnce).withAtMostOnceQueue(QOS0_RESPONSES)
        // A retained message is no response to a question asked now (§3.8.3.1).
        val options = SubscriptionOptions.of(QoS.AtMostOnce).withRetainHandling(RetainHandling.DoNotSend)
        val route =
            core.subscribe(request, options.raw, ClientCore.Lasts.WithTheClient).fold({ it }, { failure ->
                val why = if (failure is SubscribeRefused) ReplyTopicRefused(failure.code) else failure
                return answer(starting, Replies.Idle, Readiness.No(why))
            })
        val subscribed = Replies.Subscribed(Readiness.Ready(topic, route.key))
        answer(starting, subscribed, subscribed.ready)
        val end = route.readEach { received(it) }
        // The server refused the topic when a fresh session asked for it again (or the client is over, and [over] says so).
        if (replies.compareAndSet(subscribed, Replies.Idle)) {
            val why = whyLost(end)
            open.each { it.unheard(why) }
        }
    }

    private fun answer(
        starting: Replies.Starting,
        next: Replies,
        ready: Readiness,
    ) {
        replies.compareAndSet(starting, next)
        starting.ready.complete(ready)
    }

    private sealed interface Chosen {
        class Topic(
            val topic: TopicName,
        ) : Chosen

        class No(
            val from: ReplyTopicSource,
        ) : Chosen
    }

    private suspend fun choose(): Chosen {
        val named = connect.replyTopic
        if (named is ReplyTopic.At) return checked(named.topic.toString(), ReplyTopicSource.Named)
        val wire = core.wire as Wire5
        val fromServer = connect.properties.responseInformation == ResponseInformationRequest.Requested
        // What only a CONNACK tells: the wire has it before the link is shown as accepted.
        if (fromServer || connect.clientId.isEmpty()) core.connection.first { it is MqttConnection.Connected5 }
        val information = wire.responseInformation
        if (information is TextProperty.Present) {
            return checked("${information.text.trimEnd('/')}/replies", ReplyTopicSource.ResponseInformation)
        }
        return checked("clients/${wire.clientId}/replies", ReplyTopicSource.ClientId)
    }

    private fun checked(
        text: String,
        from: ReplyTopicSource,
    ): Chosen =
        TopicName.parse(text).fold({ topic ->
            if (TopicFilter.of(text).isShared) Chosen.No(from) else Chosen.Topic(topic)
        }, { Chosen.No(from) })

    // ── responses ───────────────────────────────────────────────────────────────────────────────────────────────────

    /** On the reply subscription's reader: a response ends the request it names; any other message is counted. */
    @OptIn(MqttCodecInternals::class)
    private fun received(message: MqttMessage) {
        val number = message.properties5.correlationData({ NOT_OURS }, { numberIn(it) })
        val taken = number != NOT_OURS && open.find(number) { it.respondedWith(message.payload) }
        if (!taken) stray.incrementAndFetch()
    }

    /** The request number in [data], or [NOT_OURS]. */
    private fun numberIn(data: ReadBuffer): Long {
        if (data.remaining() != QuestionProperties.CORRELATION_BYTES) return NOT_OURS
        val at = data.position()
        return if (long(data, at) == prefix) long(data, at + Long.SIZE_BYTES) else NOT_OURS
    }

    private fun long(
        data: ReadBuffer,
        at: Int,
    ): Long {
        var value = 0L
        for (i in 0 until Long.SIZE_BYTES) value = (value shl 8) or (data[at + i].toLong() and 0xFF)
        return value
    }

    // ── the client's life ───────────────────────────────────────────────────────────────────────────────────────────

    /** Runs what callers left to the client, until the job is cancelled. */
    fun start(scope: CoroutineScope): Job =
        scope.launch {
            for (w in work) {
                // Started here and now: what it holds is its own to give back, also when the client ends in the next moment.
                launch(start = CoroutineStart.UNDISPATCHED) {
                    when (w) {
                        is Work.Subscribe -> subscribe(w.starting)
                        is Work.Place -> {
                            w.request.placedBy(currentCoroutineContext().job)
                            try {
                                place(w.request, w.draft, w.topic)
                            } catch (left: CancellationException) {
                                w.request.end(RequestResult.notSent(overWith()))
                                throw left
                            }
                        }
                    }
                }
            }
        }

    /** Lane: the broker kept nothing of the session: a response to a question it confirmed may be gone with the reply subscription. */
    fun freshSession() = open.each { it.sessionLost() }

    /** The client is over. */
    fun over(last: End) {
        val before = replies.exchange(Replies.Over(last))
        if (before is Replies.Starting) before.ready.complete(Readiness.No(last))
        open.each { it.clientOver(last) }
        work.cancel()
    }

    /** The reply topic is asked for again before any question that waits in the queue is written. */
    fun turnOf(key: String): Turn {
        val now = replies.load()
        return if (now is Replies.Subscribed && now.ready.key == key) Turn.First else Turn.InOrder
    }

    /** Why the reply topic's subscription is gone, from how its stream ended. */
    private fun whyLost(end: End): Failure =
        if (end is End.PeerReset) (end.code as? WireCode)?.let { ReplyTopicRefused(it) } ?: end else end

    private companion object {
        /** No request has it: they are numbered from 1. */
        const val NOT_OURS = 0L

        /** Responses sent at QoS 0 that may wait for the reader before the client drops them, as MQTT lets it. */
        const val QOS0_RESPONSES = 4096
    }
}

/**
 * What one pooled operation's questions carry: the reply topic, and the Correlation Data in 16 bytes that each question writes anew. The
 * operation is one question's until the session is done with it, so nobody reads the bytes of another.
 */
internal class QuestionProperties {
    private sealed interface Block {
        object NotMade : Block

        class Made(
            val replyTopic: TopicName,
            val correlation: PlatformBuffer,
            val properties: PublishProperties,
        ) : Block
    }

    private var block: Block = Block.NotMade

    fun of(
        replyTopic: TopicName,
        prefix: Long,
        number: Long,
    ): PublishProperties {
        val made = block.let { if (it is Block.Made && it.replyTopic === replyTopic) it else make(replyTopic) }
        put(made.correlation, 0, prefix)
        put(made.correlation, Long.SIZE_BYTES, number)
        return made.properties
    }

    private fun make(replyTopic: TopicName): Block.Made {
        val correlation = BufferFactory.managed().allocate(CORRELATION_BYTES.bytes)
        repeat(CORRELATION_BYTES) { correlation.writeByte(0) }
        correlation.resetForRead()
        val properties =
            PublishProperties.None
                .withResponseTopic(TextProperty.Present(replyTopic.toString()))
                .withCorrelationData(BinaryProperty.Present(correlation))
        return Block.Made(replyTopic, correlation, properties).also { block = it }
    }

    private fun put(
        into: PlatformBuffer,
        at: Int,
        word: Long,
    ) {
        for (i in 0 until Long.SIZE_BYTES) into[at + i] = (word ushr (56 - 8 * i)).toByte()
    }

    companion object {
        /** Correlation Data (§3.3.2.3.6): 8 bytes that are this client's, 8 that are the request's. */
        const val CORRELATION_BYTES = 2 * Long.SIZE_BYTES
    }
}

/** The answering side of one received request: where its response goes, and that it goes once. */
internal class Responder(
    private val core: Core5,
    private val topic: TopicName,
    correlation: BinaryProperty,
) {
    private val properties = PublishProperties.None.withCorrelationData(correlation)

    /** Whose turn it is to answer. */
    private sealed interface Turn {
        /** Nobody's: the request is unanswered. */
        object Open : Turn

        /**
         * One response's, which is followed to its end, with or without its caller: if nothing of it was sent the turn is given back, by this
         * response only and once. [Placing]: it waits for its place in the queue, and a caller that leaves now takes it along.
         */
        class Of(
            private val turn: AtomicReference<Turn>,
        ) : Turn,
            PublishTracker,
            PlacementClaim {
            private enum class Where { Placing, Placed }

            @Volatile private var where = Where.Placing

            override fun placed(
                from: Retractable,
                generation: Long,
            ): Boolean {
                where = Where.Placed
                return true
            }

            override fun moved(to: PublishState) {
                if (to is PublishState.Ended.Failed && to.result is PublishResult.Failed) giveBack()
            }

            fun giveBack() {
                val _ = turn.compareAndSet(this, Open)
            }

            /** Its caller left. A response in the queue goes on, and is the answer. */
            fun callerLeft() {
                if (where == Where.Placing) giveBack()
            }
        }
    }

    private val turn = AtomicReference<Turn>(Turn.Open)

    suspend fun respond(
        payload: ReadBuffer,
        qos: Confirmed,
    ): RespondResult {
        val mine = Turn.Of(turn)
        if (!turn.compareAndSet(Turn.Open, mine)) return RespondResult.AlreadyAnswered
        return when (val r = published(mine, payload, qos.qos, Until.Answered).confirmed()) {
            is PublishResult.Acked -> RespondResult.acked(r.reason)
            is PublishResult.SentNoAck -> RespondResult.sentNoAck(r.why)
            is PublishResult.QueuedInStore -> RespondResult.sentNoAck(NotAcked(r))
            is PublishResult.Failed -> {
                val why = r.why
                if (why is PublishRefused) RespondResult.refused(why.code) else RespondResult.notSent(why)
            }
        }
    }

    suspend fun respondAtMostOnce(payload: ReadBuffer): Qos0RespondResult {
        val mine = Turn.Of(turn)
        if (!turn.compareAndSet(Turn.Open, mine)) return Qos0RespondResult.AlreadyAnswered
        return when (val r = published(mine, payload, QoS.AtMostOnce, Until.Written).unconfirmed()) {
            Qos0PublishResult.Sent -> Qos0RespondResult.Sent
            is Qos0PublishResult.Failed -> Qos0RespondResult.notSent(r.why)
        }
    }

    private suspend fun published(
        mine: Turn.Of,
        payload: ReadBuffer,
        qos: QoS,
        until: Until,
    ): PublishAnswer =
        try {
            core.publishFollowed(topic, payload, qos, until, properties, mine, mine)
        } catch (left: CancellationException) {
            mine.callerLeft()
            throw left
        } catch (thrown: Throwable) {
            mine.giveBack()
            throw thrown
        }

    override fun toString(): String = "$topic"
}

/** The result of a QoS 0 request: nothing confirms the question, so the ends a broker's answer makes cannot come. */
internal fun <T> RequestResult<T>.unconfirmed(): Qos0RequestResult<T> =
    when (this) {
        is RequestResult.Response -> Qos0RequestResult.response(value)
        is RequestResult.NotSent -> Qos0RequestResult.notSent(why)
        is RequestResult.NoResponse -> Qos0RequestResult.noResponse(why)
        is RequestResult.SentNoAck -> Qos0RequestResult.noResponse(why)
        is RequestResult.Unreadable -> Qos0RequestResult.unreadable(why, bytes, size)
        is RequestResult.Refused, RequestResult.NoMatchingSubscribers -> throw IllegalStateException(
            "a QoS 0 question is never acknowledged, so it was not answered with $this",
        )
    }

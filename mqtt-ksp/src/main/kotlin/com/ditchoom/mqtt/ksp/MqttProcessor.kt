package com.ditchoom.mqtt.ksp

import com.ditchoom.api.ksp.ApiKit
import com.ditchoom.api.ksp.ApiProcessor
import com.ditchoom.api.ksp.BuiltInCodecs
import com.ditchoom.api.ksp.CallShape
import com.ditchoom.api.ksp.CodecLookupResult
import com.ditchoom.api.ksp.CodecRef
import com.ditchoom.api.ksp.FrontEnd
import com.ditchoom.api.ksp.LoopTemplate
import com.ditchoom.api.ksp.PartCode
import com.ditchoom.api.ksp.PartLookup
import com.ditchoom.api.ksp.PartPolicy
import com.ditchoom.api.ksp.PartRule
import com.ditchoom.api.ksp.PartRuntime
import com.ditchoom.api.ksp.RequestCodecsLookup
import com.ditchoom.api.ksp.partRuleOf
import com.ditchoom.api.ksp.signatureOf
import com.google.devtools.ksp.getDeclaredFunctions
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorEnvironment
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotation
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.google.devtools.ksp.symbol.KSFunctionDeclaration
import com.google.devtools.ksp.symbol.KSType
import com.google.devtools.ksp.symbol.KSValueParameter
import com.google.devtools.ksp.symbol.Modifier
import com.squareup.kotlinpoet.AnnotationSpec
import com.squareup.kotlinpoet.ClassName
import com.squareup.kotlinpoet.CodeBlock
import com.squareup.kotlinpoet.FileSpec
import com.squareup.kotlinpoet.FunSpec
import com.squareup.kotlinpoet.KModifier
import com.squareup.kotlinpoet.LambdaTypeName
import com.squareup.kotlinpoet.MemberName
import com.squareup.kotlinpoet.ParameterSpec
import com.squareup.kotlinpoet.ParameterizedTypeName
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.STAR
import com.squareup.kotlinpoet.TypeName
import com.squareup.kotlinpoet.TypeSpec
import com.squareup.kotlinpoet.TypeVariableName
import com.squareup.kotlinpoet.joinToCode
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.toTypeName

private const val CLIENT = "com.ditchoom.mqtt.client"
private const val MQTT_API = "$CLIENT.MqttApi"
private const val PUBLISH = "$CLIENT.Publish"
private const val SUBSCRIBE = "$CLIENT.Subscribe"
private const val REQUEST = "$CLIENT.Request"
private const val TOPIC_LEVEL = "$CLIENT.TopicLevel"

private val mqttClass = ClassName(CLIENT, "Mqtt")
private val mqtt5Class = ClassName(CLIENT, "Mqtt5")
private val requestResult = ClassName(CLIENT, "RequestResult")
private val qos0RequestResult = ClassName(CLIENT, "Qos0RequestResult")
private val requestHandle = ClassName(CLIENT, "RequestHandle")
private val publishResult = ClassName(CLIENT, "PublishResult")
private val settledResult = publishResult.nestedClass("Settled")
private val qos0Result = ClassName(CLIENT, "Qos0PublishResult")
private val topicParsed =
    ClassName(
        "com.ditchoom.outcome",
        "Outcome",
    ).parameterizedBy(ClassName("com.ditchoom.mqtt", "TopicName"), ClassName("com.ditchoom.mqtt", "InvalidTopic"))
private val publishHandle = ClassName(CLIENT, "PublishHandle")
private val subscribeResult = ClassName(CLIENT, "SubscribeResult")
private val incoming = ClassName(CLIENT, "Incoming")
private val incomingFrom = ClassName(CLIENT, "IncomingFrom")
private val invalidLevel = ClassName(CLIENT, "InvalidTopicLevel")
private val confirmed = ClassName(CLIENT, "Confirmed")
private val qosClass = ClassName("com.ditchoom.mqtt", "QoS")
private val topicName = ClassName("com.ditchoom.mqtt", "TopicName")
private val topicFilter = ClassName("com.ditchoom.mqtt", "TopicFilter")
private val decodeContext = ClassName("com.ditchoom.buffer.codec", "DecodeContext")
private val incomingExtension = MemberName(CLIENT, "incoming")
private val incomingFromExtension = MemberName(CLIENT, "incomingFrom")
private val orReturn = MemberName("com.ditchoom.outcome", "orReturn")

/** Whether this type is [of], or has it as a type argument. */
private fun TypeName.mentions(of: ClassName): Boolean = this == of || (this is ParameterizedTypeName && typeArguments.contains(of))

/** One piece of a topic template: text as written, `+`, `#`, or the level `{name}`. */
internal sealed interface Segment {
    class Literal(
        val text: String,
    ) : Segment

    object Plus : Segment

    object Hash : Segment

    class Level(
        val name: String,
    ) : Segment
}

/** The broker's QoS of a method: 0, 1 or 2 as the annotation's enum entry says. */
internal enum class Delivery(
    val entry: String,
) {
    AtMostOnce("AtMostOnce"),
    AtLeastOnce("AtLeastOnce"),
    ExactlyOnce("ExactlyOnce"),
}

internal class LevelParameter(
    val name: String,
    val rule: PartRule,
)

internal sealed interface Call {
    val fn: KSFunctionDeclaration
    val delivery: Delivery
    val segments: List<Segment>

    class Publishing(
        override val fn: KSFunctionDeclaration,
        override val delivery: Delivery,
        override val segments: List<Segment>,
        val levels: List<LevelParameter>,
        val message: KSValueParameter,
        val codec: CodecRef,
        val handle: Boolean,
        /** What the interface says the call answers: [PublishResult], [PublishResult.Settled] or a handle of one of them. */
        val answers: TypeName,
    ) : Call

    /** A question and its response: [handle] is the form that returns a RequestHandle at once. */
    class Requesting(
        override val fn: KSFunctionDeclaration,
        override val delivery: Delivery,
        override val segments: List<Segment>,
        val levels: List<LevelParameter>,
        val question: KSValueParameter,
        val questionCodec: CodecRef,
        val answerCodec: CodecRef,
        val answer: KSType,
        val handle: Boolean,
    ) : Call

    /** [free]: the levels the topic holds that the caller does not pass, read from each message ([from] is the type that holds them). */
    class Subscribing(
        override val fn: KSFunctionDeclaration,
        override val delivery: Delivery,
        override val segments: List<Segment>,
        val fixed: List<LevelParameter>,
        val block: KSValueParameter,
        val receiver: KSType,
        val result: KSType,
        val codec: CodecRef,
        val free: PartRule?,
        val freeNames: List<String>,
    ) : Call
}

internal class MqttModel(
    val api: KSClassDeclaration,
    val calls: List<Call>,
)

/** The MQTT front end of api-ksp. */
internal class MqttFront : FrontEnd<MqttModel> {
    override val tool = "mqtt-ksp"
    override val callAnnotations = listOf(PUBLISH, SUBSCRIBE, REQUEST)
    override val strayMessage = "@Publish, @Subscribe and @Request belong on a function of an interface marked @MqttApi"
    override val builtIns = BuiltInCodecs.None
    override val loopTemplate: LoopTemplate? = null

    override fun analyze(
        api: KSClassDeclaration,
        kit: ApiKit,
    ): MqttModel? {
        if (api.annotations.none {
                it.annotationType
                    .resolve()
                    .declaration.qualifiedName
                    ?.asString() == MQTT_API
            }
        ) {
            kit.diagnostics.error(
                "${api.simpleName.asString()} has @Publish, @Subscribe or @Request methods and must be marked @MqttApi",
                api,
            )
            return null
        }
        val calls = ArrayList<Call>()
        for (fn in api.getDeclaredFunctions()) {
            val note = fn.annotations.firstOrNull { it.fqName() in callAnnotations } ?: continue
            val call =
                when (note.fqName()) {
                    PUBLISH -> publish(api, fn, note, kit)
                    SUBSCRIBE -> subscribe(api, fn, note, kit)
                    else -> request(api, fn, note, kit)
                }
            if (call != null) calls += call
        }
        return MqttModel(api, calls)
    }

    private fun KSAnnotation.fqName(): String? =
        annotationType
            .resolve()
            .declaration.qualifiedName
            ?.asString()

    private fun KSAnnotation.argument(name: String): Any? = arguments.firstOrNull { it.name?.asString() == name }?.value

    private fun deliveryOf(
        note: KSAnnotation,
        kit: ApiKit,
        at: KSFunctionDeclaration,
    ): Delivery? {
        val value = note.argument("qos")
        val entry =
            when (value) {
                is KSType -> value.declaration.simpleName.asString()
                is KSClassDeclaration -> value.simpleName.asString()
                else -> value?.toString()?.substringAfterLast('.')
            }
        val found = Delivery.entries.firstOrNull { it.entry == entry }
        if (found ==
            null
        ) {
            kit.diagnostics.error(
                "${at.simpleName.asString()}: the QoS must be written: QoS.AtMostOnce, QoS.AtLeastOnce or QoS.ExactlyOnce",
                note,
            )
        }
        return found
    }

    /** The topic template as segments, or null after reporting what is wrong with it at the annotation. */
    private fun segmentsOf(
        note: KSAnnotation,
        wildcards: Boolean,
        kit: ApiKit,
    ): List<Segment>? {
        val topic = note.argument("topic") as? String
        if (topic.isNullOrEmpty()) {
            kit.diagnostics.error("the topic must be written as text and must not be empty", note)
            return null
        }
        val parts = topic.split('/')
        val out = ArrayList<Segment>()
        parts.forEachIndexed { index, part ->
            val segment =
                when {
                    part == "+" -> Segment.Plus
                    part == "#" -> Segment.Hash
                    part.startsWith("{") && part.endsWith("}") && part.count { it == '{' } == 1 && part.count { it == '}' } == 1 -> {
                        val name = part.substring(1, part.length - 1)
                        if (name.isEmpty() || !name.all { it.isLetterOrDigit() || it == '_' }) {
                            kit.diagnostics.error(
                                "\"$part\" in the topic \"$topic\" is not a level: write {name} with the name of a parameter",
                                note,
                            )
                            return null
                        }
                        Segment.Level(name)
                    }
                    '{' in part || '}' in part || '+' in part || '#' in part -> {
                        kit.diagnostics.error(
                            "\"$part\" in the topic \"$topic\" mixes text with a level or a wildcard: a level is a whole piece between slashes",
                            note,
                        )
                        return null
                    }
                    else -> Segment.Literal(part)
                }
            if (segment is Segment.Hash && index != parts.lastIndex) {
                kit.diagnostics.error("# in the topic \"$topic\" must be the last level", note)
                return null
            }
            if (!wildcards && (segment is Segment.Plus || segment is Segment.Hash)) {
                kit.diagnostics.error("the topic \"$topic\" of a publish has a wildcard: a topic name written to has none", note)
                return null
            }
            out += segment
        }
        val names = out.filterIsInstance<Segment.Level>().map { it.name }
        val repeated = names.groupBy { it }.filterValues { it.size > 1 }.keys
        if (repeated.isNotEmpty()) {
            kit.diagnostics.error("the level {${repeated.first()}} appears twice in the topic \"$topic\"", note)
            return null
        }
        return out
    }

    private fun KSValueParameter.isTopicLevel(): Boolean = annotations.any { it.fqName() == TOPIC_LEVEL }

    /** The `@TopicLevel` parameters, each matched to a `{name}` of the topic; null after reporting a mismatch. */
    private fun fixedLevels(
        fn: KSFunctionDeclaration,
        segments: List<Segment>,
        kit: ApiKit,
    ): List<LevelParameter>? {
        val placeholders = segments.filterIsInstance<Segment.Level>().map { it.name }.toSet()
        val out = ArrayList<LevelParameter>()
        var ok = true
        for (p in fn.parameters.filter { it.isTopicLevel() }) {
            val name = p.name?.asString().orEmpty()
            if (name !in placeholders) {
                kit.diagnostics.error("@TopicLevel $name matches no {$name} in the topic of ${fn.simpleName.asString()}", p)
                ok = false
                continue
            }
            when (val found = partRuleOf(p.type.resolve(), PartPolicy.Topic)) {
                is PartLookup.Found -> out += LevelParameter(name, found.rule)
                is PartLookup.Refused -> {
                    kit.diagnostics.error(found.why, p)
                    ok = false
                }
            }
        }
        return if (ok) out else null
    }

    private fun publish(
        api: KSClassDeclaration,
        fn: KSFunctionDeclaration,
        note: KSAnnotation,
        kit: ApiKit,
    ): Call? {
        val name = fn.simpleName.asString()
        val delivery = deliveryOf(note, kit, fn) ?: return null
        val segments = segmentsOf(note, wildcards = false, kit) ?: return null
        if (signatureOf(fn, CallShape.OneWay, kit.diagnostics, "") == null) return null
        if (Modifier.SUSPEND !in fn.modifiers) {
            kit.diagnostics.error(
                "$name: a publish waits for a place in the client's queue before it can be followed: write a suspend function " +
                    "(returning PublishResult, or PublishHandle to watch it)",
                fn,
            )
            return null
        }
        val returnedType = fn.returnType?.resolve()
        val handle = returnedType?.declaration?.qualifiedName?.asString() == publishHandle.canonicalName
        if (handle && delivery == Delivery.AtMostOnce) {
            kit.diagnostics.error("$name: a QoS 0 publish has no handle: it returns Qos0PublishResult", fn.returnType ?: fn)
            return null
        }
        val wanted =
            if (handle) {
                publishHandle
            } else if (delivery == Delivery.AtMostOnce) {
                qos0Result
            } else {
                publishResult
            }
        val returned = returnedType?.declaration?.qualifiedName?.asString()
        if (returned != wanted.canonicalName && !(wanted == publishResult && returned == settledResult.canonicalName)) {
            kit.diagnostics.error("$name is QoS.${delivery.entry}: it returns ${wanted.simpleName}", fn.returnType ?: fn)
            return null
        }
        // A handle says which results it ends in: PublishHandle<PublishResult> (a store may hold it), PublishHandle<PublishResult.Settled>, or <*>.
        val answers: TypeName =
            if (handle) {
                val argument =
                    returnedType.arguments
                        .singleOrNull()
                        ?.type
                        ?.resolve()
                        ?.declaration
                        ?.qualifiedName
                        ?.asString()
                if (argument ==
                    settledResult.canonicalName
                ) {
                    publishHandle.parameterizedBy(settledResult)
                } else {
                    publishHandle.parameterizedBy(publishResult)
                }
            } else if (returned == settledResult.canonicalName) {
                settledResult
            } else {
                wanted
            }
        val levels = fixedLevels(fn, segments, kit) ?: return null
        val missing = segments.filterIsInstance<Segment.Level>().map { it.name }.filter { n -> levels.none { it.name == n } }
        if (missing.isNotEmpty()) {
            kit.diagnostics.error(
                "{${missing.first()}} in the topic of $name has no @TopicLevel parameter of that name: a publish passes every level",
                fn,
            )
            return null
        }
        val rest = fn.parameters.filterNot { it.isTopicLevel() }
        if (rest.size != 1) {
            kit.diagnostics.error(
                "$name must take exactly one parameter that is the message (the others are @TopicLevel): it has ${rest.size}",
                fn,
            )
            return null
        }
        val message = rest.single()
        val codec = kit.codecs.find(message.type.resolve(), message, api, message)
        if (codec !is CodecLookupResult.Found) return null
        return Call.Publishing(fn, delivery, segments, levels, message, codec.codec, handle, answers)
    }

    private fun subscribe(
        api: KSClassDeclaration,
        fn: KSFunctionDeclaration,
        note: KSAnnotation,
        kit: ApiKit,
    ): Call? {
        val name = fn.simpleName.asString()
        val delivery = deliveryOf(note, kit, fn) ?: return null
        val segments = segmentsOf(note, wildcards = true, kit) ?: return null
        val signature =
            signatureOf(
                fn,
                CallShape.ServerStream,
                kit.diagnostics,
                "suspend Incoming<Message>.() -> R or suspend IncomingFrom<Levels, Message>.() -> R",
            )
                ?: return null
        val block = checkNotNull(signature.block)
        val receiver = block.receiver
        val kind = receiver.declaration.qualifiedName?.asString()
        val isFrom = kind == incomingFrom.canonicalName
        if (kind != incoming.canonicalName && !isFrom) {
            kit.diagnostics.error(
                "the block of $name must read Incoming<Message> or IncomingFrom<Levels, Message>, not ${receiver.declaration.simpleName.asString()}",
                block.parameter,
            )
            return null
        }
        val returned =
            fn.returnType
                ?.resolve()
                ?.declaration
                ?.qualifiedName
                ?.asString()
        if (returned != subscribeResult.canonicalName) {
            kit.diagnostics.error("$name returns SubscribeResult<R>", fn.returnType ?: fn)
            return null
        }
        val fixed = fixedLevels(fn, segments, kit) ?: return null
        val unfixed = segments.filterIsInstance<Segment.Level>().map { it.name }.filter { n -> fixed.none { it.name == n } }
        val arguments = receiver.arguments.mapNotNull { it.type?.resolve() }
        val messageType = arguments.last()
        var free: PartRule? = null
        if (isFrom) {
            if (unfixed.isEmpty()) {
                kit.diagnostics.error(
                    "$name reads IncomingFrom but its topic has no {level} for it to read: use Incoming, or write {name} for the level",
                    block.parameter,
                )
                return null
            }
            val levelsType = arguments.first()
            free =
                when (val found = partRuleOf(levelsType, PartPolicy.Topic)) {
                    is PartLookup.Refused -> {
                        kit.diagnostics.error(found.why, block.parameter)
                        return null
                    }
                    is PartLookup.Found -> found.rule
                }
            val written = if (free is PartRule.Levels) free.fields.map { it.name } else null
            if (written == null && unfixed.size != 1) {
                kit.diagnostics.error(
                    "the topic of $name has ${unfixed.size} levels to read ($unfixed): ${levelsType.declaration.simpleName.asString()} holds one. Use a data class with a property for each",
                    block.parameter,
                )
                return null
            }
            if (written != null && written.toSet() != unfixed.toSet()) {
                kit.diagnostics.error(
                    "the levels of the topic of $name are $unfixed but ${levelsType.declaration.simpleName.asString()} has $written: the names must be the same",
                    block.parameter,
                )
                return null
            }
        } else if (unfixed.isNotEmpty()) {
            kit.diagnostics.error(
                "{${unfixed.first()}} in the topic of $name is read from each message: take IncomingFrom<Levels, Message>, or pass it as a @TopicLevel parameter",
                block.parameter,
            )
            return null
        }
        val codec = kit.codecs.find(messageType, block.parameter, api, block.parameter)
        if (codec !is CodecLookupResult.Found) return null
        return Call.Subscribing(fn, delivery, segments, fixed, block.parameter, receiver, block.result, codec.codec, free, unfixed)
    }

    private fun request(
        api: KSClassDeclaration,
        fn: KSFunctionDeclaration,
        note: KSAnnotation,
        kit: ApiKit,
    ): Call? {
        val name = fn.simpleName.asString()
        val delivery = deliveryOf(note, kit, fn) ?: return null
        val segments = segmentsOf(note, wildcards = false, kit) ?: return null
        if (signatureOf(fn, CallShape.Unary, kit.diagnostics, "") == null) return null
        val handle = Modifier.SUSPEND !in fn.modifiers
        if (handle && delivery == Delivery.AtMostOnce) {
            kit.diagnostics.error("$name: a QoS 0 request has no handle: write a suspend function returning Qos0RequestResult", fn)
            return null
        }
        val levels = fixedLevels(fn, segments, kit) ?: return null
        val missing = segments.filterIsInstance<Segment.Level>().map { it.name }.filter { n -> levels.none { it.name == n } }
        if (missing.isNotEmpty()) {
            kit.diagnostics.error("{${missing.first()}} in the topic of $name has no @TopicLevel parameter of that name", fn)
            return null
        }
        val rest = fn.parameters.filterNot { it.isTopicLevel() }
        if (rest.size != 1) {
            kit.diagnostics.error(
                "$name must take exactly one parameter that is the question (the others are @TopicLevel): it has ${rest.size}",
                fn,
            )
            return null
        }
        val responseType = fn.returnType?.resolve()
        val wanted =
            when {
                handle -> "RequestHandle"
                delivery == Delivery.AtMostOnce -> "Qos0RequestResult"
                else -> "RequestResult"
            }
        val answer =
            responseType
                ?.arguments
                ?.singleOrNull()
                ?.type
                ?.resolve()
        if (responseType?.declaration?.qualifiedName?.asString() != "$CLIENT.$wanted" || answer == null) {
            kit.diagnostics.error(
                "$name is QoS.${delivery.entry}${if (handle) " without suspend" else ""}: it returns $wanted<Response>",
                fn.returnType ?: fn,
            )
            return null
        }
        // Both codecs, always: a request with a lookup for only one of them cannot be written.
        val question = rest.single()
        val both = kit.codecs.findRequest(question.type.resolve(), question, answer, api, fn)
        if (both !is RequestCodecsLookup.Found) return null
        return Call.Requesting(fn, delivery, segments, levels, question, both.codecs.request, both.codecs.response, answer, handle)
    }

    override fun file(
        model: MqttModel,
        kit: ApiKit,
    ): FileSpec {
        val api = model.api
        val apiName = api.toClassName()
        // A nested interface is named by its enclosing names too: Outer.Api is OuterApi(mqtt), so two of them never meet.
        val flat =
            generateSequence<KSClassDeclaration>(api) {
                it.parentDeclaration as? KSClassDeclaration
            }.toList().asReversed().joinToString("") { it.simpleName.asString() }
        val implName = flat + "Mqtt"
        val file = FileSpec.builder(api.packageName.asString(), implName)
        file.addAnnotation(
            AnnotationSpec
                .builder(
                    ClassName("kotlin", "OptIn"),
                ).addMember("%T::class", ClassName(CLIENT, "MqttGeneratedApi"))
                .useSiteTarget(AnnotationSpec.UseSiteTarget.FILE)
                .build(),
        )
        // The text helpers are the runtime's, once (mqtt-machine's TopicTexts), not copied into every file.
        val code =
            PartCode(
                runtime =
                    PartRuntime(
                        MemberName(CLIENT, "apiIsDecimal"),
                        MemberName(CLIENT, "apiParseDecimal"),
                        MemberName(CLIENT, "apiIsPartText"),
                    ),
            )
        val impl = TypeSpec.classBuilder(implName).addModifiers(KModifier.PRIVATE).addSuperinterface(apiName)
        // A request is MQTT 5.0's: an interface with one takes the 5.0 client, so the compiler refuses it on 3.1.1.
        val settled =
            model.calls
                .filterIsInstance<Call.Publishing>()
                .filter {
                    it.delivery != Delivery.AtMostOnce
                }.map { it.answers.mentions(settledResult) }
                .distinct()
        if (settled.size > 1) {
            kit.diagnostics.error(
                "${api.simpleName.asString()}: its publishes answer both PublishResult.Settled and PublishResult; one client type serves them, so use one of the two",
                api,
            )
        }
        // A client given no store answers Settled, which has no QueuedInStore: an interface that says Settled takes only such a client.
        val results: TypeName = if (settled.singleOrNull() == true) settledResult else STAR
        val client = (if (model.calls.any { it is Call.Requesting }) mqtt5Class else mqttClass).parameterizedBy(results)
        impl.primaryConstructor(FunSpec.constructorBuilder().addParameter("mqtt", client).build())
        impl.addProperty(
            com.squareup.kotlinpoet.PropertySpec
                .builder("mqtt", client, KModifier.PRIVATE)
                .initializer("mqtt")
                .build(),
        )
        for (call in model.calls) {
            // A topic with no level is the same text on every call: parsed once, when the API is made, not on each call.
            val fixedTopic =
                (call as? Call.Publishing)?.takeIf { it.levels.isEmpty() } != null ||
                    (call as? Call.Requesting)?.takeIf { it.levels.isEmpty() } != null
            if (fixedTopic) {
                impl.addProperty(
                    com.squareup.kotlinpoet.PropertySpec
                        .builder(preparedName(call), topicParsed, KModifier.PRIVATE)
                        .initializer("%T.parse(%L)", topicName, topicText(call.segments, emptyList(), code))
                        .build(),
                )
            }
            impl.addFunction(
                when (call) {
                    is Call.Publishing -> publishFunction(call, code)
                    is Call.Subscribing -> subscribeFunction(call, code)
                    is Call.Requesting -> requestFunction(call, code)
                },
            )
        }
        file.addType(impl.build())
        val visibility = if (Modifier.INTERNAL in api.modifiers) KModifier.INTERNAL else KModifier.PUBLIC
        file.addFunction(
            FunSpec
                .builder(flat)
                .addModifiers(visibility)
                .addParameter("mqtt", client)
                .returns(apiName)
                .addStatement("return %N(mqtt)", implName)
                .build(),
        )
        return file.build()
    }

    /** The topic as text: literals, each level's text, `+` for a level nobody passes. */
    private fun preparedName(call: Call): String =
        "topicOf" +
            call.fn.simpleName
                .asString()
                .replaceFirstChar { it.uppercase() }

    private fun topicText(
        segments: List<Segment>,
        levels: List<LevelParameter>,
        code: PartCode,
    ): CodeBlock {
        val pieces = ArrayList<CodeBlock>()
        segments.forEachIndexed { index, segment ->
            val text =
                when (segment) {
                    is Segment.Literal -> CodeBlock.of("%S", segment.text)
                    Segment.Plus -> CodeBlock.of("%S", "+")
                    Segment.Hash -> CodeBlock.of("%S", "#")
                    is Segment.Level -> {
                        val level = levels.firstOrNull { it.name == segment.name }
                        if (level == null) CodeBlock.of("%S", "+") else code.asText(level.rule, level.name)
                    }
                }
            if (index > 0) pieces += CodeBlock.of("%S", "/")
            pieces += text
        }
        return pieces.joinToCode(" + ")
    }

    private fun codecOf(ref: CodecRef): ClassName =
        when (ref) {
            is CodecRef.Named -> ref.className
            is CodecRef.Generated -> ref.className
            is CodecRef.BuiltIn -> error("mqtt-ksp has no built-in codec")
        }

    private fun overriding(
        call: Call,
        typeVariables: List<TypeVariableName>,
    ): FunSpec.Builder {
        val fn = call.fn
        val b = FunSpec.builder(fn.simpleName.asString()).addModifiers(KModifier.OVERRIDE)
        if (Modifier.SUSPEND in fn.modifiers) b.addModifiers(KModifier.SUSPEND)
        b.addTypeVariables(typeVariables)
        return b
    }

    private fun publishFunction(
        call: Call.Publishing,
        code: PartCode,
    ): FunSpec {
        val fn = call.fn
        val b = overriding(call, emptyList())
        val result =
            if (call.handle) {
                publishHandle
            } else if (call.delivery == Delivery.AtMostOnce) {
                qos0Result
            } else {
                publishResult
            }
        for (p in fn.parameters) b.addParameter(p.name!!.asString(), p.type.resolve().toTypeName())
        b.returns(call.answers)
        for (level in call.levels) {
            for (check in code.checks(level.rule, PartPolicy.Topic, level.name)) {
                b
                    .beginControlFlow(
                        "if (!%L)",
                        check,
                    ).addStatement("return %T.failed(%T(%S))", result, invalidLevel, level.name)
                    .endControlFlow()
            }
        }
        if (call.levels.isEmpty()) {
            b.addStatement("val topic = %N.%M { return %T.failed(it) }", preparedName(call), orReturn, result)
        } else {
            b.addStatement(
                "val topic = %T.parse(%L).%M { return %T.failed(it) }",
                topicName,
                topicText(call.segments, call.levels, code),
                orReturn,
                result,
            )
        }
        val message = call.message.name!!.asString()
        // The client encodes into its own memory and gives it back; a codec that throws is NotSent(EncodingFailed).
        if (call.handle) {
            b.addStatement("return mqtt.publishTracked(topic, %N, %T, %T.%N)", message, codecOf(call.codec), confirmed, call.delivery.entry)
        } else if (call.delivery == Delivery.AtMostOnce) {
            b.addStatement("return mqtt.publishAtMostOnce(topic, %N, %T)", message, codecOf(call.codec))
        } else {
            b.addStatement("return mqtt.publish(topic, %N, %T, %T.%N)", message, codecOf(call.codec), confirmed, call.delivery.entry)
        }
        return b.build()
    }

    private fun requestFunction(
        call: Call.Requesting,
        code: PartCode,
    ): FunSpec {
        val fn = call.fn
        val b = overriding(call, emptyList())
        for (p in fn.parameters) b.addParameter(p.name!!.asString(), p.type.resolve().toTypeName())
        val answer = call.answer.toTypeName()
        val kind =
            if (call.handle) {
                requestHandle
            } else if (call.delivery == Delivery.AtMostOnce) {
                qos0RequestResult
            } else {
                requestResult
            }
        b.returns(kind.parameterizedBy(answer))
        for (level in call.levels) {
            for (check in code.checks(level.rule, PartPolicy.Topic, level.name)) {
                b
                    .beginControlFlow(
                        "if (!%L)",
                        check,
                    ).addStatement("return %T.notSent(%T(%S))", kind, invalidLevel, level.name)
                    .endControlFlow()
            }
        }
        val failure = if (call.handle) requestHandle else kind
        if (call.levels.isEmpty()) {
            b.addStatement("val topic = %N.%M { return %T.notSent(it) }", preparedName(call), orReturn, failure)
        } else {
            b.addStatement(
                "val topic = %T.parse(%L).%M { return %T.notSent(it) }",
                topicName,
                topicText(call.segments, call.levels, code),
                orReturn,
                failure,
            )
        }
        val question = call.question.name!!.asString()
        val decode = CodeBlock.of("{ %T.decode(it, %T.Empty) }", codecOf(call.answerCodec), decodeContext)
        val asked = codecOf(call.questionCodec)
        when {
            call.handle ->
                b.addStatement(
                    "return mqtt.requestTracked(topic, %N, %T, %T.%N, %L)",
                    question,
                    asked,
                    confirmed,
                    call.delivery.entry,
                    decode,
                )
            call.delivery == Delivery.AtMostOnce ->
                b.addStatement(
                    "return mqtt.requestAtMostOnce(topic, %N, %T, %L)",
                    question,
                    asked,
                    decode,
                )
            else -> b.addStatement("return mqtt.request(topic, %N, %T, %T.%N, %L)", question, asked, confirmed, call.delivery.entry, decode)
        }
        return b.build()
    }

    private fun subscribeFunction(
        call: Call.Subscribing,
        code: PartCode,
    ): FunSpec {
        val fn = call.fn
        val result = TypeVariableName("R")
        val b = overriding(call, listOf(result))
        for (p in fn.parameters) {
            if (p == call.block) continue
            b.addParameter(p.name!!.asString(), p.type.resolve().toTypeName())
        }
        val receiver = call.receiver.toTypeName()
        b.addParameter(
            ParameterSpec(call.block.name!!.asString(), LambdaTypeName.get(receiver, emptyList(), result).copy(suspending = true)),
        )
        b.returns(subscribeResult.parameterizedBy(result))
        for (level in call.fixed) {
            for (check in code.checks(level.rule, PartPolicy.Topic, level.name)) {
                b
                    .beginControlFlow(
                        "if (!%L)",
                        check,
                    ).addStatement("return %T.notSubscribed(%T(%S))", subscribeResult, invalidLevel, level.name)
                    .endControlFlow()
            }
        }
        b.addStatement(
            "val filter = %T.parse(%L).%M { return %T.notSubscribed(it) }",
            topicFilter,
            topicText(call.segments, call.fixed, code),
            orReturn,
            subscribeResult,
        )
        val codec = codecOf(call.codec)
        val decode = CodeBlock.of("{ %T.decode(it, %T.Empty) }", codec, decodeContext)
        val blockName = call.block.name!!.asString()
        val free = call.free
        b.beginControlFlow("return mqtt.subscribe(filter, %T.%N)", qosClass, call.delivery.entry)
        if (free == null) {
            b.addStatement("%N(%M(%L))", blockName, incomingExtension, decode)
        } else {
            b.addCode("%N(%M(%L, %L))\n", blockName, incomingFromExtension, levelReader(call, free, code), decode)
        }
        b.endControlFlow()
        return b.build()
    }

    /** `LevelReader { levels -> ... }`: reads each free level from the topic's text and builds the level type, or says the topic is not that. */
    private fun levelReader(
        call: Call.Subscribing,
        free: PartRule,
        code: PartCode,
    ): CodeBlock {
        val reader = ClassName(CLIENT, "LevelReader")
        // The index in the topic of each level of the template, counted from its first level.
        val indexOf = call.segments.indexOfFirst { it is Segment.Level && it.name == call.freeNames.first() }
        val b = CodeBlock.builder().add("%T { levels, into ->\n", reader).indent()
        val needed = call.segments.size
        b.beginControlFlow("if (levels.count != %L)", needed).addStatement("return@%T into.invalid()", reader).endControlFlow()
        val onValue = CodeBlock.of("return@%T into.found(level)\n", reader)
        val onInvalid = CodeBlock.of("return@%T into.invalid()\n", reader)
        when (free) {
            is PartRule.Levels -> {
                val texts =
                    free.fields.map { field ->
                        val at = call.segments.indexOfFirst { it is Segment.Level && it.name == field.name }
                        "levels[$at]"
                    }
                b.add(code.readLevels(free, texts, "level", PartPolicy.Topic, onValue, onInvalid))
            }
            is PartRule.Readable -> b.add(code.read(free, "levels[$indexOf]", "level", PartPolicy.Topic, onValue, onInvalid))
            is PartRule.Display -> error("not a topic level")
        }
        return b.unindent().add("}").build()
    }
}

/** Registers the front end with KSP. */
public class MqttProcessorProvider : SymbolProcessorProvider {
    override fun create(environment: SymbolProcessorEnvironment): SymbolProcessor =
        ApiProcessor(MqttFront(), environment.codeGenerator, environment.logger)
}

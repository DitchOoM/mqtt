package com.ditchoom.mqtt.connection

/**
 * The contracts a third party implements to bring its own engine (a store, a client or broker machine) to MQTT.
 * Using one needs an explicit opt-in, because the owner of the engine, and not this library, upholds the engine contract:
 * run the `mqtt-testkit` contract suites over it before shipping.
 *
 * Opt in where the engine is written: `@OptIn(MqttEngineApi::class)`. An application that only connects never meets it.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message =
        "An MQTT engine contract: whoever implements it upholds it. " +
            "Opt in with @OptIn(MqttEngineApi::class) and run the mqtt-testkit contract suite over it.",
)
@Retention(AnnotationRetention.BINARY)
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.FUNCTION,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.CONSTRUCTOR,
    AnnotationTarget.TYPEALIAS,
)
annotation class MqttEngineApi

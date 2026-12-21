// Not published. The footprint probe of a 3.1.1-only app (decision M17): connects, publishes and subscribes with Mqtt (3.1.1) and
// nothing else. `:mqtt-footprint-v311:footprintCheck` shrinks it (R8 for the JVM/Android bytecode, Kotlin/JS production
// output) and fails if the 5.0 core is still in it. The rules and the tasks are gradle/footprint.gradle.kts.
plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jlleitschuh.gradle.ktlint")
}

extra["footprintMain"] = "fp.v311.MainKt"
// What a 3.1.1-only app must not carry: label to a regex over class names (JVM, with slashes) and over the JS bundle's text.
// `future` names have no class yet: a rule for a part that does not exist so far, kept so it binds the day it does.
extra["footprintForbidden"] =
    listOf(
        listOf("5.0 machine core", "Core5|client/Mqtt5[.$]"),
        listOf("5.0 wire seam", "Wire5|Publish5|Subscribe5|Unsubscribe5"),
        listOf("5.0 generated codecs", "Mqtt5[A-Za-z]*Wire"),
        // The 5.0 package is the shared vocabulary of the client's public failures and subscribe request until decision S1
        // finishes (reason codes, subscription options). Anything else in it, a Mqtt5Connect or the property wire code, is the
        // 5.0 core and must not come along: the list may only shrink, and ends empty.
        listOf(
            "5.0 settings and property wire code",
            "com/ditchoom/mqtt/v5/(?!(AuthReason|ConnAckReason|DisconnectReason|LocalDelivery|PubAckReason|" +
                "PubRelReason|ReasonCode|ReasonTables|RetainAsPublished|RetainHandling|SubAckReason|" +
                "SubscriptionOptions|UnsubAckReason)[.$])|Mqtt5Connect",
        ),
        listOf("server machine (future)", "com/ditchoom/mqtt/server/|MqttServerMachine", "future"),
    )

apply(from = rootProject.file("gradle/footprint.gradle.kts"))

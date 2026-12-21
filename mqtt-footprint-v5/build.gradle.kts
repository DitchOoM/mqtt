// Not published. The footprint probe of a 5.0-only app (decision M17): connects, publishes and subscribes with Mqtt5 and
// nothing else. `:mqtt-footprint-v5:footprintCheck` shrinks it (R8 for the JVM/Android bytecode, Kotlin/JS production
// output) and fails if the 3.1.1 core is still in it. The rules and the tasks are gradle/footprint.gradle.kts.
plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jlleitschuh.gradle.ktlint")
}

extra["footprintMain"] = "fp.v5.MainKt"
// What a 5.0-only app must not carry: label to a regex over class names (JVM, with slashes) and over the JS bundle's text.
// `future` names have no class yet: a rule for a part that does not exist so far, kept so it binds the day it does.
extra["footprintForbidden"] =
    listOf(
        listOf("3.1.1 machine core", "Core311|Mqtt311Client"),
        listOf("3.1.1 wire seam", "Wire311|Publish311|Subscribe311|Unsubscribe311"),
        listOf("3.1.1 settings types", "com/ditchoom/mqtt/v311/|Mqtt311Connect"),
        listOf("3.1.1 generated codecs", "Mqtt311[A-Za-z]*Wire"),
        listOf("server machine (future)", "com/ditchoom/mqtt/server/|MqttServerMachine", "future"),
    )

apply(from = rootProject.file("gradle/footprint.gradle.kts"))

// Not published. Old (models-v4/v5, KSP-generated, buffer-codec) vs new (mqtt-v311/v5, hand-written,
// in place) codecs over the same pre-encoded streams; interleaved rounds, median [range] per message.
//   ./gradlew :mqtt-codec-bench:run --args="rounds=21 n=10000"
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

repositories {
    // A sibling snapshot (-PditchoomSocketVersion=...) is in mavenLocal; without one everything comes from Maven Central.
    if (providers.gradleProperty("ditchoomSocketVersion").isPresent || providers.gradleProperty("ditchoomBufferVersion").isPresent) mavenLocal()
    google()
    mavenCentral()
}

kotlin { jvmToolchain(providers.gradleProperty("benchJdk").orNull?.toInt() ?: 21) }

dependencies {
    implementation(project(":mqtt-core"))
    implementation(project(":mqtt-v311"))
    implementation(project(":mqtt-v5"))
    // The hand-written codecs: the reference side of the comparison (compiled test classes of the model modules).
    implementation(project(mapOf("path" to ":mqtt-v311", "configuration" to "referenceClasses")))
    implementation(project(mapOf("path" to ":mqtt-v5", "configuration" to "referenceClasses")))
    implementation(libs.buffer)
    implementation(libs.buffer.codec)
}

application {
    mainClass.set("bench.MainKt")
    applicationDefaultJvmArgs = listOf("-Xms1g", "-Xmx1g", "-XX:+UseParallelGC")
}

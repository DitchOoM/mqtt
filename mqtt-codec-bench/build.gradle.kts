// Not published. Old (models-v4/v5, KSP-generated, buffer-codec) vs new (mqtt-v311/v5, hand-written,
// in place) codecs over the same pre-encoded streams; interleaved rounds, median [range] per message.
//   ./gradlew :mqtt-codec-bench:run --args="rounds=21 n=10000"
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

repositories {
    // models-base now exposes outcome (and the socket build it comes from may be a local one)
    if (System.getenv("GITHUB_ACTIONS") == null) mavenLocal()
    google()
    mavenCentral()
}

kotlin { jvmToolchain(providers.gradleProperty("benchJdk").orNull?.toInt() ?: 21) }

dependencies {
    implementation(project(":models-v4"))
    implementation(project(":models-v5"))
    implementation(project(":mqtt-v311"))
    implementation(project(":mqtt-v5"))
    implementation(libs.buffer)
    implementation(libs.buffer.codec)
}

application {
    mainClass.set("bench.MainKt")
    applicationDefaultJvmArgs = listOf("-Xms1g", "-Xmx1g", "-XX:+UseParallelGC")
}

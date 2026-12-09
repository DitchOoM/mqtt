// Not published. JMH: the generated codecs (mqtt-wire) against the hand-written ones (mqtt-v311 / mqtt-v5) on the same
// pre-encoded packets, decode and encode, PUBLISH (16 B and 1 KiB payloads) and PUBACK.
//   ./gradlew :mqtt-wire-bench:mainBenchmarkJar      (a runnable JMH jar under build/benchmarks/main/jars)
//   ./gradlew :mqtt-wire-bench:benchmark             (runs it here)
// -PbenchJdk=25 compiles and runs on JDK 25.
plugins {
    id("org.jetbrains.kotlin.jvm")
    alias(libs.plugins.kotlinx.benchmark)
}

repositories {
    google()
    mavenCentral()
    mavenLocal()
}

kotlin { jvmToolchain(providers.gradleProperty("benchJdk").orNull?.toInt() ?: 21) }

dependencies {
    implementation(project(":mqtt-wire"))
    implementation(project(":mqtt-v311"))
    implementation(project(":mqtt-v5"))
    // The hand-written codecs: the reference side of the comparison (compiled test classes of the model modules).
    implementation(project(mapOf("path" to ":mqtt-v311", "configuration" to "referenceClasses")))
    implementation(project(mapOf("path" to ":mqtt-v5", "configuration" to "referenceClasses")))
    implementation(libs.buffer)
    implementation(libs.kotlinx.benchmark.runtime)
}

benchmark {
    targets { register("main") }
    configurations {
        named("main") {
            warmups = 5
            iterations = 5
            iterationTime = 1
            iterationTimeUnit = "s"
            mode = "avgt"
            outputTimeUnit = "ns"
        }
    }
}

// The fat JMH jar must stay multi-release, as buffer's own jar is: without it a JDK 21+ loads buffer's JDK 8 classes,
// whose direct buffer has no address there, and every writeString pays the address-less fallback (it measured
// 56 B/op and ~40 % of a PUBLISH encode).
tasks.withType<org.gradle.jvm.tasks.Jar>().matching { it.name == "mainBenchmarkJar" }.configureEach {
    manifest { attributes("Multi-Release" to "true") }
}

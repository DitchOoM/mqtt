plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jlleitschuh.gradle.ktlint")
}

// :mqtt-ksp: the MQTT front end of api-ksp. It reads an interface marked @MqttApi, whose methods carry @Publish, @Subscribe or @Request, and writes
// `<Interface>Mqtt.kt`: SensorApi(mqtt). Build-time only: no app's runtime classpath depends on it. api-ksp holds everything that is not
// MQTT (the codec lookup, the text rule of a topic level, errors at the source line); this module names the topic, the QoS and the results.

repositories {
    // A locally published sibling (-PditchoomSocketVersion=..., -PditchoomBufferVersion=...) is in mavenLocal; without one everything comes from Maven Central.
    if (providers.gradleProperty("ditchoomSocketVersion").isPresent ||
        providers.gradleProperty("ditchoomBufferVersion").isPresent
    ) {
        mavenLocal()
    }
    google()
    mavenCentral()
}

// api-ksp is not on Central yet: -PapiKspVersion=<version> takes a local build until it is.
val apiKspVersion = providers.gradleProperty("apiKspVersion").orElse("5.0.0-alpha11")

kotlin {
    jvmToolchain(21)
    // A processor runs inside the consumer's build JVM, which may be as old as Java 17.
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    explicitApi()
}
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

dependencies {
    implementation("com.ditchoom:api-ksp:${apiKspVersion.get()}")
    implementation("com.google.devtools.ksp:symbol-processing-api:${libs.versions.ksp.get()}")
    implementation("com.squareup:kotlinpoet:2.4.0")
    implementation("com.squareup:kotlinpoet-ksp:2.4.0")
    testImplementation(kotlin("test"))
    testImplementation("dev.zacsweers.kctfork:ksp:0.13.0")
    testImplementation(project(":mqtt-machine"))
    testImplementation("com.ditchoom:buffer-codec:${libs.versions.buffer.get()}")
}

tasks.named<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>("compileTestKotlin") {
    compilerOptions.freeCompilerArgs.add("-opt-in=org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi")
}

tasks.test {
    useJUnitPlatform()
}

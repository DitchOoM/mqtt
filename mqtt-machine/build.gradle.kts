import com.ditchoom.gradle.AppleTarget
import com.ditchoom.gradle.appleTargets
import com.ditchoom.gradle.karma

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.library")
    id("org.jlleitschuh.gradle.ktlint")
    id("com.vanniktech.maven.publish")
    id("org.jetbrains.dokka")
    signing
    id("com.ditchoom.version")
    id("com.ditchoom.module")
}

// The MQTT 3.1.1 and 5.0 protocol machines on the sans-io contract: bytes and time in, bytes and wakes out, no I/O.
// Depends on sans-io and the generated codecs (mqtt-wire), reached through one internal seam (Wire.kt, Wire311.kt,
// Wire5.kt); mqtt-v311 / mqtt-v5 supply the settings types the machine is built from. Targets: those sans-io publishes that mqtt-core also has.
val nativeHost = com.ditchoom.gradle.NativeHost.current

kotlin {
    jvmToolchain(21)
    androidTarget {
        publishLibraryVariants("release")
    }
    jvm {
        // JUnit Platform, as the rest of this repo: sans-io-testkit forces no framework (its suites run on JUnit 4 or 5).
        testRuns["test"].executionTask.configure { useJUnitPlatform() }
    }
    js {
        browser {
            testTask {
                karma()
                // They bind a loopback TCP listener, and there are no sockets here.
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.ByAddressOverTheOperatingSystemTests")
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.TcpOverTheOperatingSystemTests")
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.WebSocketOverTheOperatingSystemTests")
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.QuicStreamTests")
            }
        }
        nodejs {
            testTask {
                useMocha { timeout = "120s" }
                // quic-quiche is there to compile and answers a refusal: this platform has no QUIC.
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.QuicStreamTests")
            }
        }
    }
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            testTask {
                karma()
                // They bind a loopback TCP listener, and there are no sockets here.
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.ByAddressOverTheOperatingSystemTests")
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.TcpOverTheOperatingSystemTests")
                // quic-quiche is there to compile and answers a refusal: this platform has no QUIC.
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.QuicStreamTests")
            }
        }
        nodejs {
            testTask {
                useMocha { timeout = "120s" }
                // They bind a loopback TCP listener, and there are no sockets here.
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.ByAddressOverTheOperatingSystemTests")
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.TcpOverTheOperatingSystemTests")
                // quic-quiche is there to compile and answers a refusal: this platform has no QUIC.
                filter.excludeTestsMatching("com.ditchoom.mqtt.transports.QuicStreamTests")
            }
        }
    }

    appleTargets(
        this,
        AppleTarget.MacosArm64,
        AppleTarget.IosArm64,
        AppleTarget.IosSimulatorArm64,
        AppleTarget.TvosArm64,
        AppleTarget.TvosSimulatorArm64,
        AppleTarget.WatchosSimulatorArm64,
    )

    if (nativeHost == com.ditchoom.gradle.NativeHost.LinuxX64) {
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        all {
            languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
            languageSettings.optIn("kotlin.concurrent.atomics.ExperimentalAtomicApi")
        }
        commonMain.dependencies {
            api(project(":mqtt-v311"))
            api(project(":mqtt-v5"))
            implementation(project(":mqtt-wire"))
            api(libs.sans.io)
            // StreamState, CallResult and the call vocabulary; brings kotlinx-coroutines.
            api(libs.sans.io.call)
            // Encoder: the publish that encodes a value with its codec into the client's own memory.
            api(libs.buffer.codec)
            // The owner of a client: connectMqtt* open on a ConnectionScope, which holds the client and ends it.
            api(libs.socket.transport)
            // MqttAddress: `mqtt://` and `mqtts://` are dialled over TCP and its TLS.
            api(libs.socket.tcp)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.sans.io.testkit)
            implementation(libs.kotlinx.coroutines.test)
            // withNetworkMonitor(): a network change redials at once instead of waiting out the backoff.
            implementation(libs.socket.network)
            implementation(libs.network.monitor)
            // A typed misbehaving broker on a FakeNetwork, and the recording observer (the consumer test kit).
            implementation(libs.testkit)
            // The engine contract suites, run over the existing client machines (ContractSuites.kt).
            implementation(project(":mqtt-testkit"))
            // MQTT over ONE QUIC stream (QuicStreamTests): the engine, the quic contract and the certificate types come with it. Tests only.
            implementation(libs.quic.quiche)
        }
        // Where the WebSocket client is published: every target but wasmJs. WebSocketTests run MQTT over `WebSocket.over(tcp, request)` here.
        val socketsTest by creating {
            dependsOn(commonTest.get())
            dependencies { implementation(libs.websocket) }
        }
        jvmTest.get().dependsOn(socketsTest)
        jsTest.get().dependsOn(socketsTest)
        // A host with no Kotlin/Native target of ours (Linux on arm64) has no such source set.
        findByName("nativeTest")?.dependsOn(socketsTest)
        getByName("androidUnitTest").dependsOn(socketsTest)
        // The host JVM of the Android unit tests cannot load the device libraries of quic-quiche-android, so it gets the desktop ones.
        getByName("androidUnitTest").dependencies { runtimeOnly(libs.quic.quiche.natives) }
        jvmTest.dependencies {
            // The hand-written codecs, the allocation gates' baseline (compiled test classes of the model modules).
            implementation(project(mapOf("path" to ":mqtt-v311", "configuration" to "referenceClasses")))
            implementation(project(mapOf("path" to ":mqtt-v5", "configuration" to "referenceClasses")))
            implementation(libs.lincheck)
            // The JVM backend's native libraries for every host, so QuicStreamTests finds the one of the machine it runs on.
            runtimeOnly(libs.quic.quiche.natives)
            implementation(libs.socket.sansio)
            // The compiler itself, to prove that tolerating a refused rule does not compile (OnlyLateDuplicateAckIsTolerableTest).
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }
    }
}

android {
    compileSdk = 37
    testOptions {
        unitTests.all {
            // quic-quiche on the host JVM of these tests reaches the buffers' native memory (QuicStreamTests).
            it.jvmArgs("--add-opens", "java.base/java.nio=ALL-UNNAMED")
        }
    }
    sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 23
    }
    namespace = "com.ditchoom.mqtt.machine"
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// The allocation gates must hold without C2 escape analysis too: the same JVM tests again under
// C1 only. Run with ./gradlew :mqtt-machine:jvmTestC1
val jvmTestC1 by tasks.registering(Test::class) {
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    useJUnitPlatform()
    jvmArgs("-XX:TieredStopAtLevel=1")
    filter { includeTestsMatching("*AllocationGate*") }
}

// Lincheck model checking runs in its own task, on a JVM of its own: ./gradlew :mqtt-machine:lincheckTest
val lincheckTest by tasks.registering(Test::class) {
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    useJUnitPlatform()
    maxHeapSize = "3g"
    filter { includeTestsMatching("*Lincheck*") }
}
tasks.named<Test>("jvmTest") {
    filter { excludeTestsMatching("*Lincheck*") }
    // A real broker for BrokerEndToEndTest: -PmqttBroker=host:port (skipped, loudly, without it).
    providers.gradleProperty("mqttBroker").orNull?.let { systemProperty("mqtt.broker", it) }
}

apply(from = rootProject.file("gradle/allocation-gates.gradle.kts"))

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

// The contract suites a third-party MQTT engine runs (decision M16): ClientContract over a client machine factory and
// StoreEngineContract over a store engine factory. Engines opt in with @OptIn(MqttEngineApi::class).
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
            testTask { karma() }
        }
        nodejs {
            testTask { useMocha { timeout = "120s" } }
        }
    }
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            testTask { karma() }
        }
        nodejs {
            testTask { useMocha { timeout = "120s" } }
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
            api(project(":mqtt-machine"))
            implementation(project(":mqtt-wire"))
            api(libs.sans.io.testkit)
            // recordApp, appReplayTest and recordedTest: the peer of an MQTT client is served on their network.
            api(libs.testkit)
            // The suites carry kotlin.test's @Test, as sans-io-testkit's do: the consumer's test runtime runs them.
            api(kotlin("test"))
            api(libs.kotlinx.coroutines.test)
        }
        // kotlin-test's @Test is an expect annotation and a main compilation gets no JUnit variant: compile against the
        // one the consumer's test runtime runs (JUnit 5 on the JVM, as this repo's suites; JUnit 4 on Android). Neither
        // is published as a dependency.
        jvmMain.dependencies {
            compileOnly(kotlin("test-junit5"))
        }
        androidMain.dependencies {
            compileOnly(kotlin("test-junit"))
        }
        // This module's own Android unit tests need the JUnit 4 variant at run time too.
        androidUnitTest.dependencies {
            implementation(kotlin("test-junit"))
        }
        jvmTest.dependencies {
            implementation(libs.junit.platform.launcher)
            // The compiler itself, to prove that using an engine contract without the opt-in does not compile.
            implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
        }
    }
}

android {
    compileSdk = 37
    sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 23
    }
    namespace = "com.ditchoom.mqtt.testkit"
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

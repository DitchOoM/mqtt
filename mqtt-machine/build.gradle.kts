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
// Depends on sans-io and the hand-written codecs only, reached through one internal seam (Wire.kt) so the generated
// codecs can replace them without touching the machine. Targets: those sans-io publishes that mqtt-core also has.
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
            testTask { useMocha { timeout = "120s" } }
        }
        nodejs {
            testTask { useMocha { timeout = "120s" } }
        }
    }
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            testTask { useMocha { timeout = "120s" } }
        }
        nodejs {
            testTask { useMocha { timeout = "120s" } }
        }
    }

    if (nativeHost == com.ditchoom.gradle.NativeHost.Apple) {
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        tvosArm64()
        tvosSimulatorArm64()
        watchosSimulatorArm64()
    }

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
            api(libs.sans.io)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.sans.io.testkit)
        }
    }
}

android {
    compileSdk = 37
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

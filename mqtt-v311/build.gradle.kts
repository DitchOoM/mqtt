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

// Hand-written, allocation-free MQTT packet codecs for the sans-io machines (socket 5.0 consumer
// API, work package P4). Depends on buffer only: no coroutines, no socket, no KSP.
val nativeHost = com.ditchoom.gradle.NativeHost.current

kotlin {
    jvmToolchain(21)
    androidTarget {
        publishLibraryVariants("release")
    }
    jvm {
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
        macosX64()
        macosArm64()
        iosArm64()
        iosSimulatorArm64()
        iosX64()
        tvosArm64()
        tvosSimulatorArm64()
        tvosX64()
        watchosArm64()
        watchosSimulatorArm64()
        watchosX64()
    }

    if (nativeHost == com.ditchoom.gradle.NativeHost.LinuxX64) {
        linuxX64()
        linuxArm64()
    }

    applyDefaultHierarchyTemplate()
    sourceSets {
        commonMain.dependencies {
            api(project(":mqtt-core"))
            // The reason and return codes are outcome's WireCode: what an end of the link carries.
            api(libs.outcome)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    compileSdk = 37
    sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 23
    }
    namespace = "com.ditchoom.mqtt.v311"
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// The allocation gates must hold without C2 escape analysis too: the same JVM tests again under
// C1 only. Run with ./gradlew :mqtt-v311:jvmTestC1
val jvmTestC1 by tasks.registering(Test::class) {
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    useJUnitPlatform()
    jvmArgs("-XX:TieredStopAtLevel=1")
    filter { includeTestsMatching("*AllocationGate*") }
}

// The deterministic fuzzer runs a short pass by default; -PfuzzIterations=N runs it longer.
tasks.withType<Test>().configureEach {
    providers.gradleProperty("fuzzIterations").orNull?.let { systemProperty("fuzzIterations", it) }
}

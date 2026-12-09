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
            api(libs.buffer)
            api(libs.outcome)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            implementation(libs.lincheck)
        }
    }
}

android {
    compileSdk = 37
    sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 23
    }
    namespace = "com.ditchoom.mqtt.core"
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// The allocation gates must hold without C2 escape analysis too: the same JVM tests again under
// C1 only. Run with ./gradlew :mqtt-core:jvmTestC1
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

// Lincheck model checking runs in its own task, on a JVM of its own: ./gradlew :mqtt-core:lincheckTest
val lincheckTest by tasks.registering(Test::class) {
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    useJUnitPlatform()
    filter { includeTestsMatching("*Lincheck*") }
}
tasks.named<Test>("jvmTest") {
    filter { excludeTestsMatching("*Lincheck*") }
}

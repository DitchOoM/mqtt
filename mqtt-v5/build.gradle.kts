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

// MQTT 5.0 model types (reason codes, properties, connection settings, subscription options). The packet codecs are
// generated in mqtt-wire; the hand-written ones are this module's test sources, the parity reference.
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
        AppleTarget.WatchosDeviceArm64,
        AppleTarget.WatchosSimulatorArm64,
    )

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
    namespace = "com.ditchoom.mqtt.v5"
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// The allocation gates must hold without C2 escape analysis too: the same JVM tests again under
// C1 only. Run with ./gradlew :mqtt-v5:jvmTestC1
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

// The hand-written packet codecs live in this module's test source set (src/commonTest/.../reference): the parity
// reference the generated codecs in mqtt-wire are held to. Never published. Other modules' JVM tests and benches take
// the compiled classes through this configuration.
val referenceClasses by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}
kotlin.jvm().compilations["test"].let { test ->
    artifacts.add(referenceClasses.name, layout.buildDirectory.dir("classes/kotlin/jvm/test")) {
        type = "directory"
        builtBy(test.compileTaskProvider)
    }
}

apply(from = rootProject.file("gradle/allocation-gates.gradle.kts"))

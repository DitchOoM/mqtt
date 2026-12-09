plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("com.android.library")
    id("org.jlleitschuh.gradle.ktlint")
    id("com.vanniktech.maven.publish")
    id("org.jetbrains.dokka")
    alias(libs.plugins.ksp)
    alias(libs.plugins.buffer.codec.schema)
    signing
    id("com.ditchoom.version")
    id("com.ditchoom.module")
}

// Wire-format snapshot gate. KSP emits a descriptor of every @ProtocolMessage/enum/sealed codec;
// `checkCodecSchema` (wired into `check`) diffs it against the committed baseline and classifies
// drift as safe/advisory/breaking. MQTT's wire format is externally fixed by the 3.1.1/5.0 spec, so
// it must never drift — `failOnBreaking` makes a breaking change fail the build. After an intentional
// wire change, run `./gradlew updateCodecSchema` and commit src/codecSchema/codec-schema.txt.
codecSchema {
    failOnBreaking.set(true)
}

val nativeHost = com.ditchoom.gradle.NativeHost.current

kotlin {
    jvmToolchain(21)
    androidTarget {
        publishLibraryVariants("release")
    }
    jvm()
    js {
        browser {
            testTask {
                useMocha { timeout = "120s" }
            }
        }
        nodejs {
            testTask {
                useMocha { timeout = "120s" }
            }
        }
    }
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            testTask {
                useMocha { timeout = "120s" }
            }
        }
        nodejs {
            testTask {
                useMocha { timeout = "120s" }
            }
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
            implementation(libs.buffer.codec)
            api(libs.outcome)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        // The allocation gate drives the real PUBLISH head from mqtt-v5 (the lent topic bytes the machine routes on).
        jvmTest.dependencies {
            implementation(project(":mqtt-v5"))
        }
    }
}

// KSP: generate codecs for commonMain (visible to all targets)
dependencies {
    add("kspCommonMainMetadata", libs.buffer.codec.processor)
}

// Wire KSP commonMain output into each target's source set
kotlin.sourceSets.commonMain {
    kotlin.srcDir("build/generated/ksp/metadata/commonMain/kotlin")
}

// Ensure KSP runs before compilation for all targets
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompilationTask<*>>().configureEach {
    if (name != "kspCommonMainKotlinMetadata") {
        dependsOn("kspCommonMainKotlinMetadata")
    }
}

android {
    compileSdk = 37
    sourceSets["main"].manifest.srcFile("src/androidMain/AndroidManifest.xml")
    defaultConfig {
        minSdk = 23
    }
    namespace = "com.ditchoom.mqtt"
    publishing {
        singleVariant("release") {
            withSourcesJar()
            withJavadocJar()
        }
    }
}

// Deterministic fuzz tests are opt-in so default test runs stay fast.
// Run with: ./gradlew :models-base:jvmTest -PfuzzTests
val fuzzTestPatterns =
    listOf(
        "com.ditchoom.mqtt.controlpacket.fuzz.RemainingLengthFuzzTest",
    )
val runFuzzTests = project.hasProperty("fuzzTests")

tasks.withType<Test>().configureEach {
    if (!runFuzzTests) {
        filter {
            fuzzTestPatterns.forEach { excludeTestsMatching(it) }
        }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
    if (!runFuzzTests) {
        fuzzTestPatterns.forEach { this.filter.excludeTestsMatching(it) }
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>().configureEach {
    if (!runFuzzTests) {
        fuzzTestPatterns.forEach { this.filter.excludeTestsMatching(it) }
    }
}

// Gradle strict-mode: sourcesJar / ktlint / dokka / per-target KSP tasks consume KSP-generated sources; declare the dep explicitly.
tasks
    .matching {
        it.name.endsWith("SourcesJar") ||
            it.name == "sourcesJar" ||
            it.name == "runKtlintCheckOverCommonMainSourceSet" ||
            it.name == "runKtlintFormatOverCommonMainSourceSet" ||
            it.name.startsWith("dokkaGenerate") ||
            (it.name.startsWith("ksp") && it.name != "kspCommonMainKotlinMetadata")
    }.configureEach { dependsOn("kspCommonMainKotlinMetadata") }

// The topic allocation gate must hold without C2 escape analysis too: the same JVM tests again under C1 only.
// Run with ./gradlew :models-base:jvmTestC1
val jvmTestC1 by tasks.registering(Test::class) {
    val jvmTest = tasks.named<Test>("jvmTest").get()
    testClassesDirs = jvmTest.testClassesDirs
    classpath = jvmTest.classpath
    jvmArgs("-XX:TieredStopAtLevel=1")
    filter { includeTestsMatching("*AllocationGate*") }
}

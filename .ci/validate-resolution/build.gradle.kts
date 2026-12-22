plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val mqttVersion: String by project
val mavenRepoPath: String by project

/** `codecs`: the modules without a dependency on socket; `client`: the two with one, which have fewer Apple targets. */
val modules: String by project
val codecs = modules == "codecs"

repositories {
    maven(url = uri(file(mavenRepoPath)))
    mavenCentral()
}

// The targets each group declares in this repository (`appleTargets(...)` in its build files).
kotlin {
    jvm()
    js {
        browser()
        nodejs()
    }
    @OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        nodejs()
    }

    linuxX64()
    linuxArm64()

    macosArm64()
    iosArm64()
    iosSimulatorArm64()
    tvosArm64()
    tvosSimulatorArm64()
    watchosSimulatorArm64()
    if (codecs) {
        iosX64()
        watchosDeviceArm64()
    }

    sourceSets {
        commonMain.dependencies {
            val names = if (codecs) listOf("mqtt-core", "mqtt-v311", "mqtt-v5", "mqtt-wire") else listOf("mqtt-machine", "mqtt-testkit")
            for (name in names) implementation("com.ditchoom:$name:$mqttVersion")
        }
    }
}

tasks.register("resolveAll") {
    description = "Resolves every resolvable configuration to verify Gradle module metadata"
    doLast {
        var resolved = 0
        configurations
            .filter { it.isCanBeResolved }
            .forEach { cfg ->
                try {
                    cfg.resolve()
                    resolved++
                } catch (e: Exception) {
                    throw GradleException("Failed to resolve configuration '${cfg.name}': ${e.message}", e)
                }
            }
        logger.lifecycle("Successfully resolved $resolved configurations")
    }
}

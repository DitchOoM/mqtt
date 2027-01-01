pluginManagement {
    repositories {
        // A buffer snapshot override (see dependencyResolutionManagement below) also moves the
        // codec-schema plugin, which is then only in mavenLocal. Without it everything comes from Maven Central.
        if (providers.gradleProperty("ditchoomBufferVersion").isPresent) mavenLocal()
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

rootProject.name = "mqtt"

// The DitchOoM siblings (buffer, socket, websocket) can be pointed at locally published snapshots
// without editing the catalog, e.g. `-PditchoomWebsocketVersion=2.1.0-SNAPSHOT` (or the
// ORG_GRADLE_PROJECT_ditchoomWebsocketVersion environment variable). CI's downstream canary uses
// this to build against each sibling's main branch; releases never set it.
dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            for ((alias, property) in listOf(
                "buffer" to "ditchoomBufferVersion",
                "sansio" to "ditchoomSocketVersion",
                "websocket" to "ditchoomWebsocketVersion",
            )) {
                val override = providers.gradleProperty(property)
                if (override.isPresent) version(alias, override.get())
            }
        }
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("com.gradle.develocity") version ("4.3")
}

develocity {
    buildScan {
        uploadInBackground.set(System.getenv("CI") != null)
        // Opt-in: a local build publishes nothing to gradle.com unless it is CI (build details leave the machine only on purpose).
        publishing.onlyIf { System.getenv("CI") != null }
        termsOfUseUrl.set("https://gradle.com/help/legal-terms-of-use")
        termsOfUseAgree.set("yes")
    }
}

include(
    "mqtt-core",
    "mqtt-v311",
    "mqtt-v5",
    "mqtt-machine",
    "mqtt-testkit",
    "mqtt-ksp",
    "mqtt-ksp-e2e",
    "mqtt-wire",
    "mqtt-codec-bench",
    "mqtt-footprint-v5",
    "mqtt-footprint-v311",
    "mqtt-wire-bench",
)

// Gradle's `latest.release` picks the highest version whose status is "release", and Maven Central has no notion of a
// prerelease, so the status in the published Gradle Module Metadata is what keeps an alpha from being anyone's default.
// Gradle writes "release" for every non-SNAPSHOT Maven publication and ignores `project.status` (gradle/gradle#12600), so a
// prerelease's metadata is rewritten to "milestone" right after it is generated, before signing. A plain x.y.z is untouched.
gradle.afterProject {
    if (Regex("""-(alpha|beta|rc)""", RegexOption.IGNORE_CASE).containsMatchIn(version.toString())) {
        tasks.withType(org.gradle.api.publish.tasks.GenerateModuleMetadata::class.java).configureEach {
            doLast {
                val metadata = outputFile.get().asFile
                val rewritten = metadata.readText().replace("\"org.gradle.status\": \"release\"", "\"org.gradle.status\": \"milestone\"")
                check(rewritten != metadata.readText()) { "no release status to rewrite in $metadata" }
                metadata.writeText(rewritten)
            }
        }
    }
}

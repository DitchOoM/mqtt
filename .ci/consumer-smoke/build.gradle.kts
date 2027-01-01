import org.jetbrains.kotlin.konan.target.HostManager

// A real downstream consumer of the PUBLISHED com.ditchoom:mqtt-* artifacts. `validate-artifacts` checks the shape of the
// repository and resolves every module; this project COMPILES the code of the Readme against the published API, on the JVM and (on
// a Mac) on Kotlin/Native, including SHARED Apple code (`appleMain`, compiled as metadata against the klibs' shared Apple
// metadata, which sees fewer APIs than a single target does) and LINKS and RUNS a test binary against the published klibs.
//
//   -PmavenRepoPath=<dir>  the merged repository an alpha run has just built (before anything is published);
//   -PcentralOnly=true     Maven Central and nothing else (after a release, and the proof that it arrived);
//   (neither)              the developer's own `publishToMavenLocal`.
// -PmqttVersion selects the version in every mode.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

val mqttVersion = (findProperty("mqttVersion") as String?) ?: error("-PmqttVersion is required")
val mavenRepoPath = findProperty("mavenRepoPath") as String?
val centralOnly = (findProperty("centralOnly") as String?)?.toBoolean() ?: false

require(!(centralOnly && mavenRepoPath != null)) {
    "-PcentralOnly and -PmavenRepoPath are mutually exclusive: centralOnly means Central is the ONLY source"
}

repositories {
    if (!centralOnly) {
        if (mavenRepoPath != null) maven(url = uri(file(mavenRepoPath))) else mavenLocal()
        google()
    }
    mavenCentral()
}

kotlin {
    jvmToolchain(21)
    jvm()

    // The targets of the host that published them: Linux builds the Linux klibs, a Mac the Apple ones.
    if (HostManager.hostIsLinux) {
        linuxX64()
    }
    if (HostManager.hostIsMac) {
        // Three Apple targets, so `appleMain` is a SHARED source set with its own metadata compilation, not one target's.
        macosArm64()
        iosSimulatorArm64()
        tvosSimulatorArm64()
    }

    sourceSets {
        commonMain.dependencies {
            // The coordinates an application writes down, declared directly, not left to a transitive edge.
            implementation("com.ditchoom:mqtt-machine:$mqttVersion")
            implementation("com.ditchoom:mqtt-core:$mqttVersion")
            implementation("com.ditchoom:mqtt-v311:$mqttVersion")
            implementation("com.ditchoom:mqtt-v5:$mqttVersion")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation("com.ditchoom:mqtt-testkit:$mqttVersion")
        }
    }
}

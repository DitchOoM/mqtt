package com.ditchoom.gradle

import org.gradle.api.Project
import org.gradle.kotlin.dsl.extra
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/** The Apple targets a module can have: how the Gradle metadata names each ([gradleName], [konanName]) and how the build declares it. */
enum class AppleTarget(
    val gradleName: String,
    val konanName: String,
    internal val declare: KotlinMultiplatformExtension.() -> Unit,
) {
    MacosArm64("macosArm64", "macos_arm64", { macosArm64() }),
    IosArm64("iosArm64", "ios_arm64", { iosArm64() }),
    IosSimulatorArm64("iosSimulatorArm64", "ios_simulator_arm64", { iosSimulatorArm64() }),
    IosX64("iosX64", "ios_x64", { iosX64() }),
    TvosArm64("tvosArm64", "tvos_arm64", { tvosArm64() }),
    TvosSimulatorArm64("tvosSimulatorArm64", "tvos_simulator_arm64", { tvosSimulatorArm64() }),
    WatchosDeviceArm64("watchosDeviceArm64", "watchos_device_arm64", { watchosDeviceArm64() }),
    WatchosSimulatorArm64("watchosSimulatorArm64", "watchos_simulator_arm64", { watchosSimulatorArm64() }),
}

private const val DECLARED = "ditchoom.appleTargets"

/**
 * The Apple targets of this module, said once: a Mac builds and publishes them, and the Linux host, which publishes the root module and
 * cannot build them, writes exactly these into its metadata ([AppleMetadataInjector]).
 */
fun Project.appleTargets(
    kotlin: KotlinMultiplatformExtension,
    vararg targets: AppleTarget,
) {
    extra.set(DECLARED, targets.toList())
    if (NativeHost.current == NativeHost.Apple) for (target in targets) target.declare(kotlin)
}

/** What [appleTargets] was told. */
@Suppress("UNCHECKED_CAST")
internal fun Project.declaredAppleTargets(): List<AppleTarget> {
    check(extra.has(DECLARED)) { "$path declares its Apple targets with appleTargets(...): its published metadata names them" }
    return extra.get(DECLARED) as List<AppleTarget>
}

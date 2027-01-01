package com.ditchoom.gradle

import com.vanniktech.maven.publish.MavenPublishBaseExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register
import org.gradle.plugins.signing.SigningExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation
import org.jetbrains.kotlin.konan.target.HostManager

class DitchoomModulePlugin : Plugin<Project> {
    override fun apply(project: Project) {
        val isRunningOnGithub = System.getenv("GITHUB_REPOSITORY")?.isNotBlank() == true
        val isMainBranchGithub = System.getenv("GITHUB_REF") == "refs/heads/main"

        @Suppress("UNCHECKED_CAST")
        val getNextVersion = project.extensions.extraProperties["getNextVersion"] as (Boolean) -> Any
        // A pinned version (`-Pversion=`, as an alpha run gives it) is used as it is: the artifacts carry exactly that version and
        // nothing is looked up on Maven Central. Without it the version is derived (the next release, or a SNAPSHOT off CI).
        val pinnedVersion = project.version.toString().takeIf { it != "unspecified" }
        project.version = pinnedVersion ?: getNextVersion(!isRunningOnGithub).toString()

        project.logger.lifecycle(
            "Version: ${project.version}, isRunningOnGithub: $isRunningOnGithub, isMainBranchGithub: $isMainBranchGithub",
        )

        project.repositories.google()
        project.repositories.mavenCentral()
        SiblingSource.of(project).addRepositories(project.repositories)
        registerCentralOnlyGuard(project)

        project.tasks.register<Jar>("javadocJar") {
            archiveClassifier.set("javadoc")
        }

        val publishedGroupId = project.property("publishedGroupId") as String
        val libraryName = project.property("libraryName") as String
        val artifactName = project.property("artifactName") as String
        val libraryDescription = project.property("libraryDescription") as String
        val siteUrl = project.property("siteUrl") as String
        val gitUrl = project.property("gitUrl") as String
        val licenseName = project.property("licenseName") as String
        val licenseUrl = project.property("licenseUrl") as String
        val developerOrg = project.property("developerOrg") as String
        val developerName = project.property("developerName") as String
        val developerEmail = project.property("developerEmail") as String
        val developerId = project.property("developerId") as String

        project.group = publishedGroupId

        val signingInMemoryKey = project.findProperty("signingInMemoryKey")
        val signingInMemoryKeyPassword = project.findProperty("signingInMemoryKeyPassword")
        val shouldSignAndPublish =
            isMainBranchGithub && signingInMemoryKey is String && signingInMemoryKeyPassword is String

        if (shouldSignAndPublish) {
            project.extensions.configure<SigningExtension> {
                useInMemoryPgpKeys(
                    signingInMemoryKey as String,
                    signingInMemoryKeyPassword as String,
                )
                sign(project.extensions.getByType(PublishingExtension::class.java).publications)
            }
        }

        project.extensions.configure<MavenPublishBaseExtension> {
            if (shouldSignAndPublish) {
                publishToMavenCentral()
                signAllPublications()
            }

            coordinates(publishedGroupId, artifactName, project.version.toString())

            pom {
                name.set(libraryName)
                description.set(libraryDescription)
                url.set(siteUrl)

                licenses {
                    license {
                        name.set(licenseName)
                        url.set(licenseUrl)
                    }
                }
                developers {
                    developer {
                        id.set(developerId)
                        name.set(developerName)
                        email.set(developerEmail)
                    }
                }
                organization {
                    name.set(developerOrg)
                }
                scm {
                    connection.set(gitUrl)
                    developerConnection.set(gitUrl)
                    url.set(siteUrl)
                }
            }
        }

        project.extensions.configure<org.jlleitschuh.gradle.ktlint.KtlintExtension> {
            // 1.5.0's parser refuses a context parameter (`context(memory: BufferFactory)`), which the engines now declare.
            version.set("1.8.0")
            verbose.set(true)
            outputToConsole.set(true)
            filter {
                exclude { element ->
                    element.file.path.contains("/build/")
                }
            }
        }

        // Binary-compatibility gate: `checkKotlinAbi` (part of `check`) compares the public ABI with
        // the dumps committed under each module's `api/` directory, and `updateKotlinAbi` rewrites
        // them after an intentional change. A klib dump records the exact target set it was taken
        // from, and only a macOS host declares the full set (JVM, Android, JS, Wasm and every Apple
        // target), so validation is configured there and nowhere else.
        if (HostManager.hostIsMac) {
            project.pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
                project.extensions.configure<KotlinMultiplatformExtension> {
                    @OptIn(ExperimentalAbiValidation::class)
                    abiValidation()
                }
            }
        }

        project.tasks.register("nextVersion") {
            doLast {
                println(pinnedVersion ?: getNextVersion(false))
            }
        }

        project.afterEvaluate {
            if (isRunningOnGithub) {
                if (HostManager.hostIsLinux) {
                    val targets = declaredAppleTargets()
                    tasks.named("generateMetadataFileForKotlinMultiplatformPublication") {
                        doLast {
                            val moduleFile = outputs.files.singleFile
                            AppleMetadataInjector.inject(moduleFile, project.version.toString(), artifactName, targets)
                        }
                    }
                }
                if (HostManager.hostIsMac) {
                    tasks
                        .matching {
                            it.name.startsWith("publishKotlinMultiplatformPublication")
                        }.configureEach { enabled = false }
                }
            }
        }
    }
}

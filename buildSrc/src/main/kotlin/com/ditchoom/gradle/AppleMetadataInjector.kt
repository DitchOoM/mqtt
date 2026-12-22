package com.ditchoom.gradle

import java.io.File

/** Names the Apple targets a Mac publishes in the root module's metadata, which the Linux host writes. */
object AppleMetadataInjector {
    @Suppress("UNCHECKED_CAST")
    fun inject(
        moduleFile: File,
        version: String,
        artifactId: String,
        targets: List<AppleTarget>,
    ) {
        val json = groovy.json.JsonSlurper().parseText(moduleFile.readText()) as MutableMap<String, Any>
        val variants = json["variants"] as MutableList<Any>

        targets.forEach { target ->
            val gradleName = target.gradleName
            val konanName = target.konanName
            val moduleName = "$artifactId-${gradleName.lowercase()}"
            val availableAt =
                mapOf(
                    "url" to "../../$moduleName/$version/$moduleName-$version.module",
                    "group" to "com.ditchoom",
                    "module" to moduleName,
                    "version" to version,
                )
            variants.add(
                mapOf(
                    "name" to "${gradleName}ApiElements-published",
                    "attributes" to
                        mapOf(
                            "org.gradle.category" to "library",
                            "org.gradle.jvm.environment" to "non-jvm",
                            "org.gradle.usage" to "kotlin-api",
                            "org.jetbrains.kotlin.native.target" to konanName,
                            "org.jetbrains.kotlin.platform.type" to "native",
                        ),
                    "available-at" to availableAt,
                ),
            )
            variants.add(
                mapOf(
                    "name" to "${gradleName}SourcesElements-published",
                    "attributes" to
                        mapOf(
                            "org.gradle.category" to "documentation",
                            "org.gradle.dependency.bundling" to "external",
                            "org.gradle.docstype" to "sources",
                            "org.gradle.jvm.environment" to "non-jvm",
                            "org.gradle.usage" to "kotlin-runtime",
                            "org.jetbrains.kotlin.native.target" to konanName,
                            "org.jetbrains.kotlin.platform.type" to "native",
                        ),
                    "available-at" to availableAt,
                ),
            )
        }

        moduleFile.writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(json)))
    }
}

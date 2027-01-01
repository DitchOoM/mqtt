package com.ditchoom.gradle

import java.net.URL

data class Version(
    val major: UInt,
    val minor: UInt,
    val patch: UInt,
    val snapshot: Boolean,
) : Comparable<Version> {
    constructor(string: String, snapshot: Boolean) :
        this(
            string.split('.')[0].toUInt(),
            string.split('.')[1].toUInt(),
            string.split('.')[2].toUInt(),
            snapshot,
        )

    fun incrementMajor() = Version(major + 1u, 0u, 0u, snapshot)

    fun incrementMinor() = Version(major, minor + 1u, 0u, snapshot)

    fun incrementPatch() = Version(major, minor, patch + 1u, snapshot)

    fun snapshot() = Version(major, minor, patch, true)

    fun isVersionZero() = major == 0u && minor == 0u && patch == 0u

    /** Release order only; the snapshot flag does not take part. */
    override fun compareTo(other: Version): Int = compareValuesBy(this, other, Version::major, Version::minor, Version::patch)

    override fun toString(): String =
        if (snapshot) {
            "$major.$minor.$patch-SNAPSHOT"
        } else {
            "$major.$minor.$patch"
        }
}

object VersionCalculator {
    private var cachedVersion: Version? = null

    private val stable = Regex("""\d+\.\d+\.\d+""")

    /**
     * The highest STABLE version of [artifact] on Maven Central: an alpha, beta or release candidate is not a release, and
     * Central's own `<latest>` names whatever was uploaded last, a prerelease included. An artifact Central has never seen
     * (HTTP 404) has no release: 0.0.0, so the floor decides.
     */
    fun getLatestVersion(artifact: String): Version {
        cachedVersion?.let { if (!it.isVersionZero()) return it }
        val xml =
            try {
                URL("https://repo1.maven.org/maven2/com/ditchoom/$artifact/maven-metadata.xml").readText()
            } catch (e: java.io.FileNotFoundException) {
                return Version(0u, 0u, 0u, false)
            }
        val result =
            Regex("<version>([^<]+)</version>")
                .findAll(xml)
                .map { it.groupValues[1].trim() }
                .filter { stable.matches(it) }
                .map { Version(it, false) }
                .maxOrNull() ?: Version(0u, 0u, 0u, false)
        cachedVersion = result
        return result
    }

    /**
     * The release after the latest one on Maven Central, bumped as the PR's label asks, and never
     * below [floor]: a planned release line (gradle.properties `releaseVersionFloor`) is published
     * at that version whatever label its merge carries. Once a release at or above [floor] exists,
     * the floor has no effect.
     */
    fun getNextVersion(
        artifact: String,
        snapshot: Boolean,
        incrementMajor: Boolean,
        incrementMinor: Boolean,
        floor: Version,
    ): Version {
        val latest = getLatestVersion(artifact)
        val bumped =
            when {
                incrementMajor -> latest.incrementMajor()
                incrementMinor -> latest.incrementMinor()
                else -> latest.incrementPatch()
            }
        return maxOf(bumped, floor).copy(snapshot = snapshot)
    }
}

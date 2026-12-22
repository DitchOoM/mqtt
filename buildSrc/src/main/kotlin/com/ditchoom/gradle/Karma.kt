package com.ditchoom.gradle

import org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest

/**
 * Browser tests, js and wasmJs: headless Chrome through Karma, with this repository's Karma settings (`gradle/karma`, Mocha's time limit
 * among them). `useMocha` does not belong in a `browser` block: the js tests then run on Node and not in a browser, and the wasmJs ones run
 * in Chrome with Mocha's own limit of 2 s.
 */
fun KotlinJsTest.karma() {
    val settings = project.rootProject.file("gradle/karma")
    useKarma {
        useChromeHeadless()
        useConfigDirectory(settings)
    }
}

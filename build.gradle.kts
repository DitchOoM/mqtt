plugins {
    alias(libs.plugins.sqldelight) apply false
    id("org.jetbrains.dokka")
}

repositories {
    mavenCentral()
}

apply(from = "gradle/no-socket-internals.gradle.kts")

// Aggregate tasks for convenience
tasks.register("allTests") {
    description = "Run tests for all modules and platforms"
    group = "verification"
    dependsOn(":mqtt-core:allTests", ":mqtt-v311:allTests", ":mqtt-v5:allTests", ":mqtt-machine:allTests", ":mqtt-testkit:allTests")
}

tasks.register("buildAll") {
    description = "Build all modules"
    group = "build"
    dependsOn(":mqtt-core:build", ":mqtt-v311:build", ":mqtt-v5:build", ":mqtt-machine:build", ":mqtt-testkit:build")
}

tasks.register<Copy>("copyDokkaToDocusaurus") {
    description = "Generate and copy API documentation to Docusaurus"
    group = "documentation"
    dependsOn("dokkaGeneratePublicationHtml")
    from(layout.buildDirectory.dir("dokka/html"))
    into(layout.projectDirectory.dir("docs/static/api"))
}

// Kotlin 2.5 wraps the continuation of every tail-call suspend function (one with no state machine of its own) in an
// async-stack-trace entry for debuggers: an Object[] of its arguments, boxed, on every call. The call is an identity at
// run time, but the array is allocated wherever the JIT does not remove it (C1, Android): 64 B a QoS 0 publish on the
// C1 allocation lane. Every JVM compilation opts out, as socket's do; a debugger loses a frame on a tail-call function.
allprojects {
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
        compilerOptions.freeCompilerArgs.add("-XXLanguage:-WrapContinuationForTailCallFunctions")
    }
}

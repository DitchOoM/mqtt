plugins {
    alias(libs.plugins.sqldelight) apply false
    id("org.jetbrains.dokka")
}

repositories {
    mavenCentral()
}

// Aggregate tasks for convenience
tasks.register("allTests") {
    description = "Run tests for all modules and platforms"
    group = "verification"
    dependsOn(":models-base:allTests", ":models-v4:allTests", ":models-v5:allTests", ":mqtt-client:allTests", ":mqtt-core:allTests", ":mqtt-v311:allTests", ":mqtt-v5:allTests", ":mqtt-machine:allTests")
}

tasks.register("buildAll") {
    description = "Build all modules"
    group = "build"
    dependsOn(":models-base:build", ":models-v4:build", ":models-v5:build", ":mqtt-client:build", ":mqtt-core:build", ":mqtt-v311:build", ":mqtt-v5:build", ":mqtt-machine:build")
}

tasks.register<Copy>("copyDokkaToDocusaurus") {
    description = "Generate and copy API documentation to Docusaurus"
    group = "documentation"
    dependsOn("dokkaGeneratePublicationHtml")
    from(layout.buildDirectory.dir("dokka/html"))
    into(layout.projectDirectory.dir("docs/static/api"))
}

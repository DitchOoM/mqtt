// The footprint probe rig (decision M17), applied by mqtt-footprint-v5 and mqtt-footprint-v311. Each is a tiny app that
// uses one protocol version of the client and nothing else. footprintCheck shrinks it and fails if a class the other
// version (or a server machine) owns survives:
//   JVM / Android  R8 (the one AGP uses), twice: to class files without renaming, which the check reads, and to dex
//                  with renaming, whose size is the Android cost (minSdk 23).
//   JS             the Kotlin/JS production bundle (dead-code elimination, minified); its text is searched, since class
//                  names survive in the metadata strings.
// Sizes are recorded in build/footprint/sizes.txt and in the CI job summary.
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipFile

@Suppress("UNCHECKED_CAST")
val forbidden = extra["footprintForbidden"] as List<List<String>>
val probeMain = extra["footprintMain"] as String

repositories {
    // The sibling libraries (sans-io, buffer) the way the other modules find them: a developer's mavenLocal, or what CI built.
    if (System.getenv("GITHUB_ACTIONS") == null ||
        System.getenv("DITCHOOM_UPSTREAM_FROM_SOURCE") == "true" ||
        providers.gradleProperty("ditchoomBufferVersion").isPresent ||
        providers.gradleProperty("ditchoomSocketVersion").isPresent
    ) {
        mavenLocal()
    }
    google()
    mavenCentral()
}

val socketTcp = extensions.getByType<VersionCatalogsExtension>().named("libs").findLibrary("socket-tcp").get()
extensions.configure<KotlinMultiplatformExtension> {
    jvmToolchain(21)
    jvm()
    js {
        nodejs()
        binaries.executable()
    }
    sourceSets.getByName("commonMain").dependencies {
        implementation(project(":mqtt-machine"))
        // A real transport: without an implementation in the app R8 sees no Transport to cast to and drops the whole call.
        implementation(socketTcp)
    }
    sourceSets.all {
        languageSettings.optIn("com.ditchoom.sansio.ExperimentalSansIoApi")
    }
}

val r8 by configurations.creating { isCanBeConsumed = false }
dependencies { add("r8", "com.android.tools:r8:9.1.31") }

val outDir = layout.buildDirectory.dir("footprint")
val jvmJar = tasks.named<Jar>("jvmJar")
val runtimeClasspath = configurations.named("jvmRuntimeClasspath")

fun androidJar(): File {
    val home = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: error("set ANDROID_HOME for the footprint probe's dex size")
    return File(home).resolve("platforms").listFiles { f -> f.resolve("android.jar").isFile }.orEmpty()
        .maxByOrNull { it.name.substringAfter("android-").substringBefore('-').toIntOrNull() ?: 0 }
        ?.resolve("android.jar") ?: error("no platforms/android-*/android.jar under $home")
}

// R8 over the probe and its runtime classpath. Roots: the probe's main only.
fun registerR8(
    name: String,
    dex: Boolean,
) = tasks.register<JavaExec>(name) {
    val keep = outDir.map { it.file("keep.pro") }
    val out = outDir.map { it.file(if (dex) "dex" else "classes.jar") }
    dependsOn(jvmJar)
    inputs.files(jvmJar, runtimeClasspath)
    outputs.dir(outDir.map { it.dir(if (dex) "dex" else "classes-jar") })
    classpath(r8)
    mainClass.set("com.android.tools.r8.R8")
    doFirst {
        val dir = outDir.get().asFile.apply { mkdirs() }
        dir.resolve("keep.pro").writeText(
            "-keep class $probeMain { public static void main(java.lang.String[]); }\n" +
                "-dontwarn **\n" +
                (if (dex) "" else "-dontobfuscate\n"),
        )
        val target = if (dex) dir.resolve("dex").apply { deleteRecursively(); mkdirs() } else dir.resolve("classes-jar").apply { deleteRecursively(); mkdirs() }.resolve("classes.jar")
        val inputs = listOf(jvmJar.get().archiveFile.get().asFile) + runtimeClasspath.get().files.filter { it.name.endsWith(".jar") }
        val jdk = File(System.getProperty("java.home"))
        val a = mutableListOf("--release", "--pg-conf", dir.resolve("keep.pro").path, "--output", target.path)
        if (dex) a += listOf("--min-api", "23", "--lib", androidJar().path) else a += listOf("--classfile", "--lib", jdk.path)
        a += inputs.map { it.path }
        args = a
    }
}
val r8Classes = registerR8("footprintR8Classes", dex = false)
val r8Dex = registerR8("footprintR8Dex", dex = true)

val jsBundle = layout.buildDirectory.dir("compileSync/js/main/productionExecutable/kotlin")
val jsCompile = tasks.named("jsProductionExecutableCompileSync")

tasks.register("footprintCheck") {
    group = "verification"
    description = "Shrinks the probe (R8 and Kotlin/JS DCE), fails if a class of the other protocol version survives, records the sizes."
    dependsOn(r8Classes, r8Dex, jsCompile)
    val classesJar = outDir.map { it.dir("classes-jar").file("classes.jar") }
    val dexDir = outDir.map { it.dir("dex") }
    val unshrunk = runtimeClasspath.map { cp -> cp.files.filter { it.name.endsWith(".jar") } + jvmJar.get().archiveFile.get().asFile }
    val report = outDir.map { it.file("sizes.txt") }
    val projectName = project.name
    doLast {
        val rules = forbidden.map { Triple(it[0], Regex(it[1]), it.getOrNull(2) == "future") }
        fun classNames(jar: File) = ZipFile(jar).use { z -> z.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toList() }
        val all = unshrunk.get().flatMap(::classNames).toSet()
        val kept = classNames(classesJar.get().asFile)
        val js = jsBundle.get().asFile.listFiles { f -> f.extension == "js" || f.extension == "mjs" }.orEmpty().sortedBy { it.name }
        val jsText = js.joinToString("\n") { it.readText() }
        val problems = mutableListOf<String>()
        for ((label, re, future) in rules) {
            // A rule that matches nothing even before shrinking guards nothing (a rename would pass it silently).
            if (!future && all.none(re::containsMatchIn)) problems += "rule '$label' ($re) matches no class before shrinking: stale, update it"
            val jvmHits = kept.filter(re::containsMatchIn)
            if (jvmHits.isNotEmpty()) problems += "JVM/R8: '$label' survived: ${jvmHits.take(8).joinToString()}${if (jvmHits.size > 8) " (+${jvmHits.size - 8})" else ""}"
            val jsHits = re.findAll(jsText).map { it.value }.distinct().toList()
            if (jsHits.isNotEmpty()) problems += "JS: '$label' survived: ${jsHits.take(8).joinToString()}"
        }
        val dexBytes = dexDir.get().asFile.listFiles { f -> f.extension == "dex" }.orEmpty().sumOf { it.length() }
        val jsBytes = js.sumOf { it.length() }
        val jsGzip = java.io.ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(jsText.toByteArray()) } }.size()
        val line =
            "$projectName: r8 classes=${kept.size} (of ${all.size}) classJar=${classesJar.get().asFile.length()} B | android dex=$dexBytes B | " +
                "js bytes=$jsBytes gzip=$jsGzip"
        report.get().asFile.writeText(line + "\n")
        println("footprint $line")
        System.getenv("GITHUB_STEP_SUMMARY")?.let { File(it).appendText("- footprint $line\n") }
        if (problems.isNotEmpty()) throw GradleException("footprint probe $projectName carries what it must not:\n  " + problems.joinToString("\n  "))
    }
}

tasks.named("check") { dependsOn("footprintCheck") }

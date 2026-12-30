// `checkNoSocketInternals` (part of `check`) fails when production code opts in to an internal marker of socket. This library is built as
// anybody outside socket would build it: on the public API, the `Experimental…Api` markers and `EngineApi`. The compiler refuses a use without
// the opt-in; this refuses the opt-in. What is missing is asked for at socket, under `EngineApi`.
//
// Looked at: the Kotlin of every production source set, and every build script, since an opt-in there is for every source set. A test that
// needs a marker says so in its own file. The same file stands in DitchOoM/mqtt and DitchOoM/websocket.

/** One use, as the build prints it. */
data class InternalUse(val at: String, val word: String)

/** Every marker of socket is named `Internal…Api`; `InternalBufferApi` is buffer's. A suppressed opt-in error is an opt-in without its name. */
val internalMarker = Regex("""\bInternal\w*Api\b|\bOPT_IN_\w+""")
val notSockets = setOf("InternalBufferApi")

/** Comments may name a marker. A string is code here (build scripts opt in by one), and is matched first: a path in it may hold a comment's sign. */
val stringOrComment =
    Regex("\"\"\".*?\"\"\"|\"(?:\\\\.|[^\"\\\\\n])*\"|'(?:\\\\.|[^'\\\\\n])'|/\\*.*?\\*/|//[^\\n]*", RegexOption.DOT_MATCHES_ALL)

fun internalUses(name: String, text: String): List<InternalUse> {
    val code =
        stringOrComment.replace(text) { found ->
            if (found.value.startsWith("/")) "\n".repeat(found.value.count { it == '\n' }) else found.value
        }
    return code.lines().flatMapIndexed { index, line ->
        internalMarker.findAll(line).map { it.value }.filter { it !in notSockets }.map { InternalUse("$name:${index + 1}", it) }.toList()
    }
}

val checkNoSocketInternals by tasks.registering {
    group = "verification"
    description = "Fails if production code opts in to an internal marker of socket."
    val root = layout.projectDirectory.asFile
    val production =
        fileTree(root) {
            include("**/src/*Main/**/*.kt", "**/src/main/**/*.kt", "**/*.gradle.kts", "**/*.gradle", "**/*.init.gradle.kts")
            exclude("**/build/**", "**/.gradle/**", "**/node_modules/**", "gradle/no-socket-internals.gradle.kts")
        }
    inputs.files(production).withPathSensitivity(PathSensitivity.RELATIVE)
    doLast {
        // The rule itself first: a rule that finds nothing any more looks like clean code.
        val found =
            listOf(
                "@file:OptIn(InternalIoApi::class)",
                "optIn.add(\"com.ditchoom.http.InternalHttpApi\")",
                "@Suppress(\"OPT_IN_USAGE_ERROR\")",
                "include(\"**/a/**\"); optIn(\"x.InternalIoApi\"); include(\"**/b/**\") /* */",
            )
        val passed = listOf("@OptIn(EngineApi::class, InternalBufferApi::class)", "/** not [InternalIoApi] */", "// InternalSocketApi")
        check(found.all { internalUses("sample", it).size == 1 } && passed.all { internalUses("sample", it).isEmpty() }) { "the rule is broken" }

        val files = production.files
        check(files.any { it.path.contains("commonMain") }) { "no production source was found under $root" }
        val uses = files.sorted().flatMap { internalUses(it.relativeTo(root).path, it.readText()) }
        if (uses.isNotEmpty()) {
            throw GradleException("${uses.size} use(s) of an internal marker of socket:\n" + uses.joinToString("\n") { "  ${it.at}  ${it.word}" })
        }
        logger.lifecycle("checkNoSocketInternals: ${files.size} files, no internal marker of socket")
    }
}

allprojects {
    tasks.matching { it.name == "check" }.configureEach { dependsOn(checkNoSocketInternals) }
}

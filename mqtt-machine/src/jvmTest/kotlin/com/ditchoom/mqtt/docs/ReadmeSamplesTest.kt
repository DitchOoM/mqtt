package com.ditchoom.mqtt.docs

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The Kotlin that the Readme and the pages of docs/docs show is the Kotlin that compiled: every ```kotlin block is written
 * `kotlin region=NAME` and is, line for line, the region NAME of a file in `src/socketsTest/.../docs` (without its indentation). A block that
 * names no region, a region that does not exist, a region no page shows and a page that differs from its region each fail. Text that is no
 * Kotlin (a build script, a shell line) uses another fence (`kts`, `bash`). The page of the generated APIs has its own check, in `mqtt-ksp-e2e`
 * (`GuideDocTest`), with the same fence.
 */
class ReadmeSamplesTest {
    private val module =
        File(".").absoluteFile.canonicalFile.let {
            if (File(it, "src/socketsTest").isDirectory) it else it.resolve("mqtt-machine")
        }
    private val root = module.parentFile

    private fun pages(): List<File> =
        listOf(root.resolve("Readme.md")) +
            root
                .resolve("docs/docs")
                .walkTopDown()
                .filter { it.extension == "md" && it.name != "generated-apis.md" }
                .toList()

    private fun regions(): Map<String, String> {
        val out = HashMap<String, String>()
        module
            .resolve("src/socketsTest")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && "/docs/" in it.path }
            .forEach { file ->
                var name: String? = null
                val lines = ArrayList<String>()
                for (line in file.readLines()) {
                    val start = Regex("""\s*// region (\w+)""").matchEntire(line)
                    when {
                        start != null -> {
                            name = start.groupValues[1]
                            assertTrue(name !in out, "region $name is in two places")
                            lines.clear()
                        }
                        line.trim() == "// endregion" -> {
                            val indent = lines.filter { it.isNotBlank() }.minOf { l -> l.length - l.trimStart().length }
                            out[name!!] = lines.joinToString("\n") { it.drop(indent) }
                            name = null
                        }
                        name != null -> lines += line
                    }
                }
            }
        return out
    }

    @Test
    fun everyKotlinBlockOfAPageIsARegionThatCompiled() {
        val regions = regions()
        assertTrue(regions.isNotEmpty(), "no sample regions were found under $module")
        val used = HashSet<String>()
        for (page in pages()) {
            val text = page.readText()
            for (block in Regex("""```kotlin region=(\w+)\n(.*?)\n```""", RegexOption.DOT_MATCHES_ALL).findAll(text)) {
                val name = block.groupValues[1]
                assertEquals(
                    regions[name],
                    block.groupValues[2],
                    "${page.name}: block $name differs from its compiled region (or has none)",
                )
                used += name
            }
            assertEquals(
                0,
                Regex("""```kotlin\n""").findAll(text).count(),
                "${page.name}: a kotlin block without region=NAME is not compiled",
            )
        }
        assertTrue(used.isNotEmpty(), "no page shows any Kotlin")
        assertEquals(emptySet(), regions.keys - used, "regions that no page shows")
    }
}

package guide

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every `kotlin region=NAME` block of the reader's guide is, line for line, the region of that name in the compiled guide code. */
class GuideDocTest {
    private val page = File("../docs/docs/recipes/generated-apis.md")
    private val sources = listOf(File("src/main/kotlin/guide/Guide.kt"), File("src/test/kotlin/guide/GuideTest.kt"))

    private fun regions(): Map<String, String> {
        val out = HashMap<String, String>()
        for (file in sources) {
            var name: String? = null
            val lines = ArrayList<String>()
            for (line in file.readLines()) {
                val start = Regex("""\s*// region (\w+)""").matchEntire(line)
                when {
                    start != null -> {
                        name = start.groupValues[1]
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
    fun everyBlockOfThePageIsCompiledCode() {
        val regions = regions()
        val text = page.readText()
        val blocks = Regex("""```kotlin region=(\w+)\n(.*?)\n```""", RegexOption.DOT_MATCHES_ALL).findAll(text).toList()
        assertTrue(blocks.size >= 6, "the page has ${blocks.size} compiled blocks")
        for (block in blocks) {
            val name = block.groupValues[1]
            assertEquals(regions[name], block.groupValues[2], "block $name differs from its compiled region")
        }
        // No block is left uncompiled: every kotlin fence names its region.
        assertEquals(0, Regex("""```kotlin\n""").findAll(text).count(), "a kotlin block without region=NAME is not compiled")
    }
}

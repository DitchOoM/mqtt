package com.ditchoom.mqtt.client

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Text rules on the production sources (`*Main`) of every published module, the cheap half of what socket's CoreDefaultsCheck holds:
 *
 * - no `ByteArray` unless the line (or one of the two before it) carries `@Suppress("NoByteArrayInProd")` (CLAUDE.md, enforced here);
 * - no random generator (a published artifact must not draw its own randomness: nothing could seed or pin it in a test);
 * - no wall or monotonic clock read: every time the machine and the client read is the transport's clock or a store's calendar, so a test
 *   holds it. The default of that calendar is the one line that may name the system's (`@Suppress("SystemClockInProd")`);
 * - no `delay(`, `Thread.sleep`, `runBlocking`, `GlobalScope`: a wait is a deadline of the machine, never a sleep.
 *
 * Comments and string literals are stripped first, so prose does not trip a rule. A scan that found no file fails: it must not look clean.
 */
class ProductionSourceRulesTest {
    private class Rule(
        val name: String,
        val pattern: Regex,
        val allowedBy: Regex? = null,
    )

    private val rules =
        listOf(
            Rule("ByteArray in production", Regex("""\bByteArray\b|\bByteArrayOf\b"""), Regex("""NoByteArrayInProd""")),
            Rule("random generator", Regex("""\bRandom\b|SecureRandom|kotlin\.random""")),
            Rule(
                "clock read",
                Regex("""Clock\.System|currentTimeMillis|nanoTime|TimeSource|Instant\.now|System\.currentTime"""),
                Regex("""SystemClockInProd"""),
            ),
            Rule("sleep or blocking", Regex("""\bdelay\(|Thread\.sleep|\brunBlocking\b|\bGlobalScope\b""")),
        )

    private fun strip(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> while (i < source.length && source[i] != '\n') i++
                source.startsWith("/*", i) -> {
                    val end = source.indexOf("*/", i + 2).let { if (it < 0) source.length else it + 2 }
                    for (k in i until end) if (source[k] == '\n') out.append('\n')
                    i = end
                }
                c == '"' -> {
                    val triple = source.startsWith("\"\"\"", i)
                    val close = if (triple) "\"\"\"" else "\""
                    var j = i + close.length
                    while (j < source.length && !source.startsWith(close, j)) {
                        if (!triple && source[j] == '\\') j++
                        if (j < source.length && source[j] == '\n') out.append('\n')
                        j++
                    }
                    out.append("\"\"")
                    i = j + close.length
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    /** The findings of [rules] in [source] as `line: rule`. An allowed-by mark counts on the line or the two before it, as written (not stripped). */
    internal fun findings(source: String): List<String> {
        val raw = source.lines()
        val lines = strip(source).lines()
        val found = ArrayList<String>()
        for ((n, line) in lines.withIndex()) {
            for (rule in rules) {
                if (!rule.pattern.containsMatchIn(line)) continue
                val allowed =
                    rule.allowedBy != null && (maxOf(0, n - 2)..n).any { rule.allowedBy.containsMatchIn(raw.getOrElse(it) { "" }) }
                if (!allowed) found += "${n + 1}: ${rule.name}"
            }
        }
        return found
    }

    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return checkNotNull(dir) { "no settings.gradle.kts above ${System.getProperty("user.dir")}" }
    }

    @Test
    fun theProductionSourcesBreakNoRule() {
        val published = listOf("mqtt-core", "mqtt-v311", "mqtt-v5", "mqtt-machine", "mqtt-wire", "mqtt-testkit")
        val files =
            published
                .flatMap { module ->
                    File(root(), "$module/src").listFiles().orEmpty().filter { it.isDirectory && it.name.endsWith("Main") }
                }.flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        assertTrue(files.size > 100, "the scan found ${files.size} files: a scan that matched nothing must not look clean")
        val all = files.flatMap { f -> findings(f.readText()).map { "${f.relativeTo(root())}:$it" } }
        assertEquals(emptyList(), all, "production source rules")
        assertEquals(1, files.count { "SystemClockInProd" in it.readText() }, "the system's calendar is named in one place")
    }

    @Test
    fun everyRuleSeesItsPlantedCaseAndLeavesTheCleanOne() {
        val planted =
            mapOf(
                "val b = ByteArray(4)" to "ByteArray",
                "val r = kotlin.random.Random(1)" to "random",
                "val t = System.nanoTime()" to "clock",
                "val t = TimeSource.Monotonic.markNow()" to "clock",
                "delay(10)" to "sleep",
                "Thread.sleep(5)" to "sleep",
                "GlobalScope.launch { }" to "sleep",
            )
        for ((text, rule) in planted) assertTrue(findings(text).any { it.contains(rule, ignoreCase = true) }, "missed: $text")
        val clean =
            listOf(
                "// ByteArray and Random in a comment",
                "val s = \"delay( in a string, ByteArray too\"",
                "/* Thread.sleep in a block\n comment */ val x = 1",
                "@Suppress(\"NoByteArrayInProd\") // JDBC setBytes\nval b = ByteArray(4)",
                "@Suppress(\"SystemClockInProd\")\nval c = Clock.System",
                "val unrandom = randomness + delayed",
            )
        for (text in clean) assertEquals(emptyList(), findings(text), "flagged correct code: $text")
    }
}

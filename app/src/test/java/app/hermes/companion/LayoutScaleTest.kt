package app.hermes.companion

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Keeps spacing on the CompanionSpace scale. Literal dp values inside padding(), spacedBy() and Spacer() calls must be one
 * of the scale steps (or 2.dp, the title-to-subtitle stack). The offenders that already existed are recorded per file in
 * layout-offscale-baseline.txt and may not grow; fixing one lowers its count, and the baseline is then updated to match.
 */
class LayoutScaleTest {
    private val scale = setOf(0.0, 1.0, 2.0, 4.0, 8.0, 12.0, 16.0, 20.0, 24.0, 32.0, 40.0, 48.0)
    private val calls = Regex("""\b(padding|spacedBy|Spacer)\(""")
    private val literal = Regex("""(?<![\w.])(\d+(?:\.\d+)?)\.dp\b""")

    private fun root(): File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    /** Off-scale literal count per source file (repo-relative path), counting only values inside the three calls. */
    private fun offScale(): Map<String, Int> {
        val out = sortedMapOf<String, Int>()
        val repo = root()
        repo.listFiles { f -> File(f, "src/main").isDirectory }.orEmpty().forEach { module ->
            File(module, "src/main").walkTopDown().filter { it.extension == "kt" }.forEach { file ->
                val text = file.readText()
                var count = 0
                calls.findAll(text).forEach { m ->
                    var depth = 1; var i = m.range.last + 1
                    while (i < text.length && depth > 0) { when (text[i]) { '(' -> depth++; ')' -> depth-- }; i++ }
                    val args = text.substring(m.range.last + 1, (i - 1).coerceAtLeast(m.range.last + 1))
                    literal.findAll(args).forEach { l -> val v = l.groupValues[1].toDouble(); if (v <= 48.0 && v !in scale) count++ }
                }
                if (count > 0) out[file.relativeTo(repo).path] = count
            }
        }
        return out
    }

    @Test fun spacingStaysOnTheScale() {
        val current = offScale()
        File("build/reports/layout").apply { mkdirs() }
            .resolve("offscale-current.txt").writeText(current.entries.joinToString("\n") { "${it.key}=${it.value}" } + "\n")
        val baseline = javaClass.getResourceAsStream("/layout-offscale-baseline.txt")!!.bufferedReader().readLines()
            .filter { it.contains('=') }.associate { it.substringBefore('=') to it.substringAfter('=').trim().toInt() }
        val grew = current.filter { (file, n) -> n > (baseline[file] ?: 0) }
        assertTrue(
            "Spacing literals off the scale (use CompanionSpace.Xs/Sm/Md/Lg/Tight/Xl/Xxl or a shared component; see Layout rules in AGENTS.md):\n" +
                grew.entries.joinToString("\n") { "${it.key}: ${it.value} (baseline ${baseline[it.key] ?: 0})" },
            grew.isEmpty(),
        )
    }

    /** Every sheet goes through CompanionSheet (it keeps content below the status bar and above the keyboard); the Desk app has its own theme. */
    @Test fun sheetsUseTheSharedWrapper() {
        val offenders = mutableListOf<String>()
        root().listFiles { f -> File(f, "src/main").isDirectory && f.name != "feature-desk" && f.name != "desk-app" }.orEmpty().forEach { module ->
            File(module, "src/main").walkTopDown().filter { it.extension == "kt" && it.name != "CompanionSheet.kt" }.forEach { file ->
                if (Regex("""(?<![\w])ModalBottomSheet\(""").containsMatchIn(file.readText())) offenders += file.relativeTo(root()).path
            }
        }
        assertTrue("Use CompanionSheet instead of ModalBottomSheet in: $offenders", offenders.isEmpty())
    }
}

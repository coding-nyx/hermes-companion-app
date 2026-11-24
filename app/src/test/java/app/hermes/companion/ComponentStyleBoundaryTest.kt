package app.hermes.companion

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Components consume semantic tokens; style identity belongs only to the theme boundary. */
class ComponentStyleBoundaryTest {
    @Test fun companionComponentsDoNotSelectVisualsByStyleName() {
        val root = generateSequence(File(System.getProperty("user.dir"))) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val allowed = setOf(
            "core-design/src/main/java/app/hermes/companion/design/Tokens.kt",
            "core-design/src/main/java/app/hermes/companion/design/Theme.kt",
            // The selector may identify choices; it does not implement their visual styles.
            "app/src/main/java/app/hermes/companion/settings/AppearanceScreen.kt",
        )
        val files = root.listFiles().orEmpty()
            .filter { it.name in setOf("app", "core-design") ||
                (it.name.startsWith("feature-") && it.name != "feature-desk") }
            .flatMap { File(it, "src/main").walkTopDown().filter { file -> file.isFile && file.extension == "kt" }.toList() }
        assertTrue("Companion component sources must be found", files.isNotEmpty())
        val violations = files.filter { it.relativeTo(root).invariantSeparatorsPath !in allowed }
            .filter { hasStyleIdentityBranch(it.readText()) }
            .map { it.relativeTo(root).invariantSeparatorsPath }
        assertTrue("Visual style identity leaked outside the token/theme/choice boundary: $violations", violations.isEmpty())
    }

    @Test fun detectorRejectsEquivalentEnumAndStringBranches() {
        listOf(
            "if (style == InterfaceStyle.CLASSIC) signal()",
            "if (style == Classic) signal()",
            "when (style) { InterfaceStyle.DEFAULT -> rounded() }",
            "import app.hermes.companion.model.InterfaceStyle.CLASSIC as OldStyle\nif (style == OldStyle) signal()",
            "import app.hermes.companion.model.InterfaceStyle.DEFAULT as CalmStyle\nif (style == CalmStyle) rounded()",
            "import app.hermes.companion.model.InterfaceStyle as UiStyle\nif (style == UiStyle.DEFAULT) rounded()",
            "if (\"classic\" == style) signal()",
            "if (style.equals(\"CLASSIC\", ignoreCase = true)) signal()",
            "when (styleName) { \"classic\" -> signal() }",
            "if (interfaceStyle.wireValue == \"default\") rounded()",
            "if (\"default\" == styleName) rounded()",
            "when (styleName) { \"default\" -> rounded() }",
            "if (isClassic) signal()",
        ).forEach { assertTrue("Missed style identity branch: $it", hasStyleIdentityBranch(it)) }
    }

    @Test fun detectorAllowsSemanticTokensAndUnrelatedProfileDefaults() {
        listOf(
            "when (tokens.loadingIndicator) { LoadingIndicator.SIGNAL -> signal() }",
            "if (tokens.decorativeLoops) animate()",
            "if (profile == \"default\") hermes()",
            "if (sort == ThreadSort.DEFAULT) chronological()",
            "NotificationPolicy.Importance.DEFAULT -> normalPriority()",
            "// if (style == InterfaceStyle.CLASSIC) old()\nText(\"Current style\")",
            "/* Classic used to branch here. */ Text(\"Current style\")",
        ).forEach { assertFalse("Rejected token use or unrelated default: $it", hasStyleIdentityBranch(it)) }
    }

    private fun hasStyleIdentityBranch(source: String): Boolean {
        val code = withoutComments(source)
        // Forbid enum imports/references (including aliased imports) anywhere in components.
        if (Regex("\\bInterfaceStyle\\s*\\.\\s*(CLASSIC|DEFAULT)\\b|\\bInterfaceStyle\\s+as\\s+\\w+|\\b(CLASSIC|Classic|isClassic|useClassic|classicStyle)\\b").containsMatchIn(code)) return true
        // A Classic wire-name or label must not become a visual selector by another spelling.
        if (Regex("(?i)\"classic\"").containsMatchIn(code)) return true
        val styleExpression = "[A-Za-z_][A-Za-z0-9_.]*(?:style|Style)[A-Za-z0-9_.]*|(?:style|Style)[A-Za-z0-9_.]*"
        val defaultName = "\"(?:default|DEFAULT|Default)\""
        return Regex("(?:$styleExpression)\\s*(?:==|!=|===|!==)\\s*$defaultName|$defaultName\\s*(?:==|!=|===|!==)\\s*(?:$styleExpression)")
            .containsMatchIn(code) ||
            Regex("(?:$styleExpression)\\s*\\.\\s*equals\\s*\\(\\s*$defaultName").containsMatchIn(code) ||
            Regex("when\\s*\\(\\s*(?:$styleExpression)\\s*\\)\\s*\\{[^}]*$defaultName\\s*->").containsMatchIn(code)
    }

    /** Preserve string literals while removing comments, so a URL cannot hide following code. */
    private fun withoutComments(source: String): String {
        val result = StringBuilder()
        var index = 0
        while (index < source.length) {
            when {
                source.startsWith("//", index) -> {
                    while (index < source.length && source[index] != '\n') index++
                    result.append('\n')
                }
                source.startsWith("/*", index) -> {
                    index += 2
                    var depth = 1
                    while (index < source.length && depth > 0) {
                        when {
                            source.startsWith("/*", index) -> { depth++; index += 2 }
                            source.startsWith("*/", index) -> { depth--; index += 2 }
                            else -> index++
                        }
                    }
                    result.append(' ')
                }
                source.startsWith("\"\"\"", index) -> {
                    val end = source.indexOf("\"\"\"", index + 3).let { if (it < 0) source.length else it + 3 }
                    result.append(source, index, end)
                    index = end
                }
                source[index] == '"' || source[index] == '\'' -> {
                    val quote = source[index]
                    result.append(source[index++])
                    while (index < source.length) {
                        val char = source[index++]
                        result.append(char)
                        if (char == '\\' && index < source.length) result.append(source[index++])
                        else if (char == quote) break
                    }
                }
                else -> result.append(source[index++])
            }
        }
        return result.toString()
    }
}

package app.hermes.companion.design

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SymbolPathsTest {
    @Test fun everySymbolHasParseablePathData() {
        assertEquals(64, symbolNames.size)
        symbolNames.forEach { name ->
            val vector = symbolVector(name)
            assertEquals(name, 960f, vector.viewportWidth)
            assertTrue(name, SymbolPaths.getValue(name).first() in "Mm")
        }
    }

    @Test fun onlyTheThreeDeliberateFilledVariantsExist() {
        assertEquals(listOf("mic_filled", "error_filled", "check_circle_filled"), symbolNames.filter { it.endsWith("_filled") })
    }

    @Test fun noSymbolFontResourceRemains() {
        assertFalse(File("src/main/res/font/material_symbols_outlined.ttf").exists())
        assertTrue(File("src/main/res/font").listFiles().orEmpty().none { "symbol" in it.name })
    }

    @Test fun everySymbolNamedInSourceIsBundled() {
        val call = Regex("""(?:Studio|Material)Symbol\(\s*"([a-z_]+)"""")
        val repo = File("..").canonicalFile
        val used = repo.walkTopDown()
            .onEnter { it.name != "build" && !it.name.startsWith(".") && it.name != "third_party" }
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> call.findAll(f.readText()).map { it.groupValues[1] to f.path } }
            .toList()
        assertTrue("expected to find symbol call sites", used.isNotEmpty())
        val missing = used.filter { (name, _) -> name !in SymbolPaths }
        assertTrue("Symbols used but not bundled: $missing", missing.isEmpty())
    }
}

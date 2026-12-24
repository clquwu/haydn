package chat.haydn.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppCopyTest {
    private val mobile = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { it.resolve("androidApp/src/main").isDirectory && it.resolve("designSystem/src/main").isDirectory }

    /** Haydn is light or dark like the phone, on every screen. */
    @Test
    fun noScreenIsAlwaysLightOrDark() {
        val fixed = Regex("""\bdarkTheme(\s*:\s*Boolean)?\s*=\s*(true|false)\b""")
        for (module in listOf("androidApp", "designSystem")) {
            val sources = mobile.resolve("$module/src/main").walkTopDown().filter { it.extension == "kt" }.toList()
            assertTrue("No files scanned in $module", sources.isNotEmpty())
            for (file in sources) assertTrue("${file.name} doesn't follow the phone", !fixed.containsMatchIn(file.readText()))
        }
    }

    @Test
    fun noEmDashesInAndroidOrDesignSystemCopy() {
        val forbidden = listOf("\u2014", "\\u2014", "&#x2014;", "&#8212;", "&mdash;")
        val violations = mutableListOf<String>()
        for (module in listOf("androidApp", "designSystem")) {
            val sources = mobile.resolve("$module/src/main").walkTopDown()
                .filter { it.isFile && it.extension in setOf("kt", "java", "xml", "html", "txt", "json") }.toList()
            assertTrue("No files scanned in $module", sources.isNotEmpty())
            for (file in sources) {
                file.useLines { lines ->
                    lines.forEachIndexed { index, line ->
                        if (forbidden.any { line.contains(it, ignoreCase = true) }) {
                            violations += "${file.relativeTo(mobile)}:${index + 1}"
                        }
                    }
                }
            }
        }
        assertTrue("Remove em dashes from $violations", violations.isEmpty())
    }
}

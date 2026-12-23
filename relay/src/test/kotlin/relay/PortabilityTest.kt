package relay

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `relay` is reused by the Android application, where these packages are missing or useless. */
class PortabilityTest {
    private val forbidden = listOf("java.awt", "javax.sound", "java.net.http", "com.sun", "org.java_websocket")

    // Gradle runs tests from the module directory. Qualified names count too, not only imports.
    @Test
    fun sourcesUseNoDesktopPackage() {
        val sources = listOf("src/main", "src/testFixtures")
            .flatMap { File(it).walk().filter { file -> file.extension in setOf("kt", "java") } }
        assertTrue(sources.isNotEmpty(), "no source found")
        val found = sources.flatMap { file ->
            val text = file.readText()
            forbidden.filter { "$it." in text }.map { "${file.path}: $it" }
        }
        assertEquals(emptyList(), found)
    }
}

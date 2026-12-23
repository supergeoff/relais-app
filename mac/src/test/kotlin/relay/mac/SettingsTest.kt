package relay.mac

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SettingsTest {
    private val directory = Files.createTempDirectory("relay-settings")
    private val file = directory.resolve("reglages.json")

    @AfterTest
    fun clean() {
        directory.toFile().deleteRecursively()
    }

    @Test
    fun anAbsentFileIsCreatedWithTheDefaultsForTheOwnerAlone() {
        assertEquals(Settings(null, 20), settings(directory))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertEquals(Settings(null, 20), settings(directory))
    }

    @Test
    fun theFileIsRead() {
        Files.writeString(file, """{"modele":"m","inactivite_secondes":45}""")
        assertEquals(Settings("m", 45), settings(directory))
    }

    @Test
    fun anInvalidFileIsLeftAsItIs() {
        for (text in listOf(
            "", "{", "[]", """{"modele":3}""", """{"inactivite_secondes":0}""",
            """{"inactivite_secondes":"20"}""", """{"modele":""}""", """{"inactivite":5}""",
        )) {
            Files.writeString(file, text)
            assertNull(settings(directory), text)
            assertEquals(text, Files.readString(file))
        }
    }
}

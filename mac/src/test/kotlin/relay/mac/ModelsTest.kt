package relay.mac

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import relay.account.Stored

private const val LIST = """{"data":[{"id":"agent:m:p:x"},{"id":"ghost","info":{"meta":{"hidden":true}}},{"id":"first"},{"id":"second","info":{"meta":{}}}]}"""

class ModelsTest {
    private val directory: Path = Files.createTempDirectory("relay-test")
    private val server = MockWebServer()
    private val asked = mutableListOf<String>()
    private var settings = "null"
    private var config = "{}"
    private var list = LIST
    private val out = mutableListOf<String>()

    @AfterTest
    fun stop() {
        server.close()
        directory.toFile().deleteRecursively()
    }

    private fun relay(vararg args: String): Int {
        if (!server.started) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    asked += request.target
                    assertEquals("Bearer access", request.headers["Authorization"])
                    val body = when (request.target) {
                        "/api/v1/users/user/settings" -> settings
                        "/api/config" -> config
                        "/api/models" -> list
                        else -> "{}"
                    }
                    return MockResponse.Builder().body(body).build()
                }
            }
            server.start()
            val address = server.url("/").toString().trimEnd('/')
            FileStore(directory).save(Stored(address, "s", "access", 4_102_444_800, "refresh"))
        }
        out.clear()
        return command(args.toList(), directory, { out.add(it) }) { true }
    }

    private fun chosen() = out.single { it.endsWith("(choix par défaut)") }.substringBefore(' ')

    @Test
    fun theUsableModelsAreListedAndTheAccountsDefaultIsMarked() {
        settings = """{"ui":{"models":["second"]}}"""
        config = """{"default_models":"first"}"""
        assertEquals(0, relay("modeles"))
        assertEquals(listOf("first", "second  (choix par défaut)"), out)
    }

    @Test
    fun aDefaultThatCannotBeUsedIsNamedWithItsReason() {
        settings = """{"ui":{"models":["gone","agent:m:p:x","ghost"]}}"""
        config = """{"default_models":"also-gone,second"}"""
        assertEquals(0, relay("modeles"))
        assertEquals("second", chosen())
        val text = out.joinToString("\n")
        listOf(
            "gone : absent de la liste",
            "agent:m:p:x : agent",
            "ghost : caché",
            "also-gone : absent de la liste",
        ).forEach { assertTrue("Choix par défaut écarté, $it" in text, "$it\n$text") }
    }

    @Test
    fun withoutAnyDefaultTheFirstUsableOneIsChosen() {
        settings = """{"ui":{"models":["gone"]}}"""
        assertEquals(0, relay("modeles"))
        assertEquals("first", chosen())
    }

    @Test
    fun noUsableModelIsSaid() {
        list = """{"data":[]}"""
        assertEquals(1, relay("modeles"))
        assertTrue("--modele" in out.last(), out.joinToString())
    }

    @Test
    fun anUnknownModelOpensNoCall() {
        val sound = directory.resolve("a.wav")
        val header = java.nio.ByteBuffer.allocate(48).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt(40).put("WAVEfmt ".toByteArray()).putInt(16)
        header.putShort(1).putShort(1).putInt(16_000).putInt(32_000).putShort(2).putShort(16)
        header.put("data".toByteArray()).putInt(4)
        Files.write(sound, header.array())
        assertEquals(1, relay("essai", "--modele", "gone", sound.toString()))
        assertTrue("Le modèle gone n'est pas dans la liste du serveur." in out.joinToString("\n"), out.joinToString())
        assertEquals(listOf("/api/models"), asked)
    }
}

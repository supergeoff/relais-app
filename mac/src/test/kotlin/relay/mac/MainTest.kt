package relay.mac

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

class MainTest {
    private val directory: Path = Files.createTempDirectory("relay-test")
    private val server = MockWebServer()
    private val output = StringBuilder()
    private var callback = ""
    private val address get() = "http://127.0.0.1:${server.port}"

    @BeforeTest
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val body = when (request.url.encodedPath) {
                    "/api/v1/auths/sessions/requests" -> {
                        val text = request.body!!.utf8()
                        val redirect = text.substringAfter("\"redirect_uri\":\"").substringBefore('"')
                        callback = "$redirect?code=c&state=" + text.substringAfter("\"state\":\"").substringBefore('"')
                        """{"session_id":"0b6f7c2e-3d1a-4f57-9a0e-2c5d8b1e4a90"}"""
                    }
                    "/api/v1/auths/sessions/exchange" ->
                        """{"session_id":"s","token":"secret-access","expires_at":4102444800,"refresh_token":"secret-refresh"}"""
                    "/api/v1/auths/" -> """{"name":"Ada"}"""
                    "/api/version" -> """{"version":"0.15.0"}"""
                    else -> """{"status":true}"""
                }
                return MockResponse.Builder().body(body).build()
            }
        }
        server.start()
    }

    @AfterTest
    fun stop() {
        server.close()
        directory.toFile().deleteRecursively()
    }

    private fun relay(vararg args: String): Int {
        output.clear()
        return command(args.toList(), directory, { output.appendLine(it) }) { url ->
            assertEquals("/auth/sessions/0b6f7c2e-3d1a-4f57-9a0e-2c5d8b1e4a90", url.toHttpUrl().encodedPath)
            Thread { OkHttpClient().newCall(Request.Builder().url(callback).build()).execute().close() }.start()
        }
    }

    @Test
    fun signInShowStateAndSignOut() {
        assertEquals(0, relay("connexion", address), output.toString())
        assertTrue("Ada" in output)

        assertEquals(0, relay("etat"))
        assertTrue("Ada" in output)
        assertTrue("0.15.0" in output)
        assertTrue("plus récent" in output)
        assertFalse("secret" in output)

        assertEquals(0, relay("deconnexion"))
        assertNull(FileStore(directory).load())
    }

    @Test
    fun withoutSessionEtatSaysHowToSignIn() {
        assertEquals(1, relay("etat"))
        assertTrue("connexion <adresse>" in output)
    }

    @Test
    fun aBadAddressGivesOneSentence() {
        assertEquals(1, relay("connexion", "http://example.invalid"))
        assertTrue("HTTPS" in output)
        assertFalse("example.invalid" in output)
    }

    @Test
    fun deconnexionForgetsTheSessionWhenTheServerIsGone() {
        assertEquals(0, relay("connexion", address), output.toString())
        server.close()
        assertEquals(1, relay("deconnexion"))
        assertTrue("effacée" in output)
        assertNull(FileStore(directory).load())
    }

    @Test
    fun aRunningRelayBlocksTheCommands() {
        lock(directory)!!.use {
            assertEquals(1, relay("etat"))
            assertTrue("déjà" in output)
        }
    }

    @Test
    fun newerVersionsAreRecognized() {
        assertTrue(isNewer("0.14.3"))
        assertTrue(isNewer("1.0.0"))
        assertFalse(isNewer("0.14.2"))
        assertFalse(isNewer("0.9.9"))
    }

    @Test
    fun aTrialRefusesAnotherSoundFormatBeforeAnyCall() {
        val file = directory.resolve("music.wav")
        Files.write(file, "not a WAV".toByteArray())
        assertEquals(1, relay("essai", file.toString()))
        assertTrue("music.wav n'est pas un fichier WAV PCM 16 bits mono à 16 kHz." in output)
        assertFalse(directory.toString() in output)
        assertEquals(2, relay("essai"))
        assertEquals(2, relay("essai", "--modele", "m"))
    }
}

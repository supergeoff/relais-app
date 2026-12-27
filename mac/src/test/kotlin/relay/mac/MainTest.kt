package relay.mac

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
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
import relay.isNewer

class MainTest {
    private val directory: Path = Files.createTempDirectory("relay-test")
    private val server = MockWebServer()
    private val output = StringBuilder()
    private var callback = ""
    private val address get() = "http://127.0.0.1:${server.port}"
    private var signIns = 0
    private var expiresAt = 4102444800
    private var rejected = false
    private var onExchange = {}
    private var opens = true
    private var sessionEnd = ""
    private var rejectRevocation = false
    private val revoked = CopyOnWriteArrayList<String>()
    private val page = CompletableFuture<String>()

    @BeforeTest
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                if (request.method == "DELETE") revoked.add(path.substringAfterLast('/') + " " + request.headers["Authorization"])
                if (rejected && (path == "/api/v1/auths/" || request.method == "DELETE")) {
                    return MockResponse.Builder().code(401).body("{}").build()
                }
                if (rejectRevocation && request.method == "DELETE") return MockResponse.Builder().code(500).build()
                val body = when (path) {
                    "/api/v1/auths/sessions/requests" -> {
                        val text = request.body!!.utf8()
                        val redirect = text.substringAfter("\"redirect_uri\":\"").substringBefore('"')
                        callback = "$redirect?code=c&state=" + text.substringAfter("\"state\":\"").substringBefore('"')
                        """{"session_id":"0b6f7c2e-3d1a-4f57-9a0e-2c5d8b1e4a90"}"""
                    }
                    "/api/v1/auths/sessions/exchange" -> {
                        onExchange()
                        val n = ++signIns
                        """{"session_id":"s$n","token":"secret-access-$n","expires_at":$expiresAt,"refresh_token":"secret-refresh-$n"$sessionEnd}"""
                    }
                    "/api/v1/auths/sessions/refresh" ->
                        """{"session_id":"s1","token":"secret-renewed","expires_at":4102444800,"refresh_token":"secret-refresh-renewed"}"""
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
            Thread {
                OkHttpClient().newCall(Request.Builder().url(callback).build()).execute().use { page.complete(it.body.string()) }
            }.start()
            opens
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
    fun aNewSignInRevokesThePreviousSessionWithoutOverwritingTheNewOne() {
        expiresAt = 1 // the first session has to be renewed before it can be revoked
        relay("connexion", address)
        expiresAt = 4102444800
        assertEquals(0, relay("connexion", address), output.toString())
        assertEquals(listOf("s1 Bearer secret-renewed"), revoked)
        assertEquals("s2", FileStore(directory).load()!!.sessionId)
        assertEquals("secret-refresh-2", FileStore(directory).load()!!.refreshToken)
    }

    @Test
    fun aRevocationThatFailsDoesNotFailTheNewSignIn() {
        assertEquals(0, relay("connexion", address), output.toString())
        rejectRevocation = true
        assertEquals(0, relay("connexion", address), output.toString())
        assertTrue("ancienne session" in output, output.toString())
        assertEquals("s2", FileStore(directory).load()!!.sessionId)
    }

    @Test
    fun aFailedSignInLeavesThePreviousSession() {
        assertEquals(0, relay("connexion", address), output.toString())
        val before = FileStore(directory).load()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(500).build()
        }
        assertEquals(1, relay("connexion", address))
        assertEquals(before, FileStore(directory).load())
    }

    @Test
    fun aSessionThatCannotBeSavedIsRevokedAndNotAnnounced() {
        // A directory in the place of the file makes the save fail.
        onExchange = { Files.createDirectories(directory.resolve("session.json").resolve("x")) }
        assertEquals(1, relay("connexion", address), output.toString())
        assertEquals(listOf("s1 Bearer secret-access-1"), revoked)
        assertFalse("Connexion réussie" in page.get(5, TimeUnit.SECONDS))
    }

    @Test
    fun aRejectedSessionIsSaidExpiredAndCountsAsClosed() {
        assertEquals(0, relay("connexion", address), output.toString())
        rejected = true
        assertEquals(1, relay("etat"))
        assertTrue("plus valable" in output && "connexion <adresse>" in output, output.toString())
        assertEquals(0, relay("deconnexion"), output.toString())
        assertNull(FileStore(directory).load())
    }

    @Test
    fun theAddressIsShownOnlyWhenTheBrowserDoesNotOpen() {
        assertEquals(0, relay("connexion", address), output.toString())
        assertFalse("/auth/sessions/" in output)
        opens = false
        assertEquals(0, relay("connexion", address), output.toString())
        assertTrue("/auth/sessions/" in output)
        assertTrue(succeeds(listOf("true")))
        assertFalse(succeeds(listOf("false")))
        assertFalse(succeeds(listOf("sleep", "5"), seconds = 0))
        assertFalse(succeeds(listOf("/no/such/program")))
    }

    @Test
    fun etatShowsTheEndOfTheSessionWhenItIsKnown() {
        assertEquals(0, relay("connexion", address), output.toString())
        assertEquals(0, relay("etat"))
        assertTrue("Accès valable" in output)
        sessionEnd = ""","refresh_expires_at":4102444800"""
        assertEquals(0, relay("connexion", address), output.toString())
        assertEquals(0, relay("etat"))
        assertTrue("Session valable jusqu'au" in output && "Accès valable" !in output, output.toString())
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

    @Test
    fun theAlertCommandsAreListedAndNeedASession() {
        assertEquals(0, relay("--help"))
        assertTrue("alertes" in output && "repondre" in output)
        assertEquals(2, relay("repondre"))
        assertEquals(2, relay("repondre", "oui"))
        assertEquals(2, relay("alertes", "--repondre"))
        assertEquals(2, relay("alertes", "--repondre", "oui"))
        assertEquals(1, relay("alertes"))
        assertTrue("connexion <adresse>" in output)
        assertEquals(1, relay("repondre", "premier"))
        assertTrue("connexion <adresse>" in output)
        assertEquals(0, relay("connexion", address), output.toString())
        assertEquals(1, relay("repondre", "premier"))
        assertTrue("aucune demande" in output, output.toString())
        lock(directory)!!.use {
            assertEquals(1, relay("alertes"))
            assertTrue("déjà" in output)
        }
    }
}

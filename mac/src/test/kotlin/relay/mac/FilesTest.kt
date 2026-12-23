package relay.mac

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import relay.account.Session
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import relay.account.Stored

class FilesTest {
    private val root: Path = Files.createTempDirectory("relay-test")
    private val directory = root.resolve("badge-relais")
    private val value = Stored("https://example.invalid", "id", "access", 1, "refresh")

    @AfterTest
    fun remove() {
        root.toFile().deleteRecursively()
    }

    private fun mode(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    @Test
    fun theSessionIsWrittenForTheOwnerOnly() {
        val store = FileStore(directory)
        assertNull(store.load())
        store.save(value)
        store.save(value.copy(refreshToken = "next"))
        assertEquals("next", store.load()!!.refreshToken)
        assertEquals("rwx------", mode(directory))
        assertEquals("rw-------", mode(directory.resolve("session.json")))
        assertEquals(listOf("session.json"), directory.listDirectoryEntries().map { it.name })
        store.clear()
        assertNull(store.load())
    }

    @Test
    fun anOpenDirectoryIsClosedToOthers() {
        Files.createDirectory(directory)
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwxr-xr-x"))
        FileStore(directory).save(value)
        assertEquals("rwx------", mode(directory))
    }

    @Test
    fun aLeftoverTemporaryFileIsReplacedOrErased() {
        val store = FileStore(directory)
        store.save(value)
        val leftover = directory.resolve("session.tmp")
        Files.write(leftover, "half".toByteArray())
        Files.setPosixFilePermissions(leftover, PosixFilePermissions.fromString("rw-r--r--"))
        store.save(value.copy(refreshToken = "next"))
        assertEquals("next", store.load()!!.refreshToken)
        assertEquals("rw-------", mode(directory.resolve("session.json")))
        assertEquals(listOf("session.json"), directory.listDirectoryEntries().map { it.name })
        Files.write(leftover, "half".toByteArray())
        store.clear()
        assertEquals(emptyList(), directory.listDirectoryEntries())
    }

    @Test
    fun aRestartReplaysThePendingRefreshFromTheFile() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .body("""{"session_id":"id","token":"access-2","expires_at":4102444800,"refresh_token":"refresh-2"}""")
                    .build(),
            )
            val address = server.url("/").toString().trimEnd('/')
            FileStore(directory).save(value.copy(server = address, pendingRequestId = "sent-before-the-stop"))
            val session = Session(FileStore(directory), OkHttpClient(), Clock.systemUTC())
            assertEquals("access-2", runBlocking { session.token(5.minutes) })
            val body = server.takeRequest().body!!.utf8()
            assertTrue("\"request_id\":\"sent-before-the-stop\"" in body)
            assertTrue("\"refresh_token\":\"refresh\"" in body)
            assertNull(FileStore(directory).load()!!.pendingRequestId)
        }
    }

    @Test
    fun anotherProcessIsRefusedByTheLock() {
        fun otherProcess(): String {
            val process = ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                "relay.mac.LockProbeKt",
                directory.toString(),
            ).redirectErrorStream(true).start()
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            return process.inputStream.bufferedReader().readText().trim()
        }
        lock(directory)!!.use { assertEquals("refused", otherProcess()) }
        assertEquals("taken", otherProcess())
    }

    @Test
    fun aSecondRelayIsRefusedUntilTheFirstEnds() {
        val first = assertNotNull(lock(directory))
        assertNull(lock(directory))
        assertEquals("rw-------", mode(directory.resolve("relay.lock")))
        first.close()
        assertNotNull(lock(directory)).close()
    }
}

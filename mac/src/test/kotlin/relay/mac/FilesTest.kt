package relay.mac

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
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
    fun aSecondRelayIsRefusedUntilTheFirstEnds() {
        val first = assertNotNull(lock(directory))
        assertNull(lock(directory))
        assertEquals("rw-------", mode(directory.resolve("relay.lock")))
        first.close()
        assertNotNull(lock(directory)).close()
    }
}

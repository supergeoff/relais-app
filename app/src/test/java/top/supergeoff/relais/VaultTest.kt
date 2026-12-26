package top.supergeoff.relais

import java.io.File
import java.io.IOException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import relay.account.Stored

class VaultTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val key = newKey()
    private val session = Stored("https://webui.example.test", "session-1", "access-secret", 100, "refresh-secret")

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private val file get() = File(folder.root, "session")

    private fun vault(with: SecretKey = key) = Vault(file) { with }

    @Test
    fun keepsTheSession() {
        assertNull(vault().load())
        vault().save(session)
        assertEquals(session, vault().load())
        val renewed = session.copy(refreshToken = "next", pendingRequestId = "request")
        vault().save(renewed)
        assertEquals(renewed, vault().load())
        assertEquals(listOf("session"), folder.root.list()!!.toList())
    }

    @Test
    fun fileHoldsNoSecret() {
        vault().save(session)
        val bytes = String(file.readBytes(), Charsets.ISO_8859_1)
        for (secret in listOf(session.accessToken, session.refreshToken, session.sessionId, "webui.example.test")) {
            assertFalse(secret in bytes)
        }
    }

    @Test
    fun anotherKeyGivesNoSession() {
        vault().save(session)
        assertNull(vault(newKey()).load())
    }

    @Test
    fun aCutFileGivesNoSession() {
        vault().save(session)
        val whole = file.readBytes()
        for (size in listOf(0, 5, 12, 27, whole.size - 1)) {
            file.writeBytes(whole.copyOf(size))
            assertNull(vault().load())
        }
    }

    @Test
    fun aBrokenKeystoreIsNotAMissingSession() {
        vault().save(session)
        for (failure in listOf(ProviderException("x"), KeyStoreException("x"))) {
            assertThrows(IOException::class.java) { Vault(file) { throw failure }.load() }
            assertThrows(IOException::class.java) { Vault(file) { throw failure }.save(session) }
        }
    }

    @Test
    fun anUnreadableKeyIsReplaced() {
        val made = newKey()
        assertEquals(made, keyOrNew({ throw UnrecoverableKeyException() }) { made })
        assertEquals(made, keyOrNew({ null }) { made })
        assertEquals(key, keyOrNew({ key }) { made })
    }

    @Test
    fun clearRemovesTheFile() {
        vault().save(session)
        File(folder.root, "session.tmp").writeText("left by a stop")
        vault().clear()
        assertEquals(emptyList<String>(), folder.root.list()!!.toList())
        assertNull(vault().load())
    }
}

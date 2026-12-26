package top.supergeoff.relais

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import relay.account.SessionStore
import relay.account.Stored

private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val IV_BYTES = 12
private const val TAG_BITS = 128

/** The session in [file], encrypted: the IV, then the AES-GCM output. */
class Vault(private val file: File, private val key: () -> SecretKey) : SessionStore {
    // A fixed name: what a stop leaves behind is found and removed.
    private val temporary = File(file.path + ".tmp")

    /**
     * Null without a session, and also when the file is cut, damaged or written with another key.
     * A failure of the Keystore is an [IOException]: it never passes for a missing session.
     */
    override fun load(): Stored? {
        if (!file.exists()) return null
        val bytes = file.readBytes()
        if (bytes.size < IV_BYTES + TAG_BITS / 8) return null
        return keystore {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES))
            try {
                Stored.fromJson(String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES)))
            } catch (_: AEADBadTagException) {
                null
            }
        }
    }

    override fun save(value: Stored) {
        val encrypted = keystore {
            // The Keystore refuses an IV chosen by the caller: the cipher draws it.
            val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
            cipher.iv + cipher.doFinal(value.toJson().toByteArray())
        }
        val directory = file.absoluteFile.parentFile!!
        directory.mkdirs()
        try {
            FileOutputStream(temporary).use {
                it.write(encrypted)
                it.fd.sync()
            }
            Files.move(temporary.toPath(), file.toPath(), ATOMIC_MOVE)
            // The rename itself lasts only once the directory is on the disk.
            FileChannel.open(directory.toPath(), READ).use { it.force(true) }
        } finally {
            temporary.delete()
        }
    }

    private fun <T> keystore(use: () -> T): T = try {
        use()
    } catch (failure: GeneralSecurityException) {
        throw IOException("keystore", failure)
    } catch (failure: ProviderException) {
        throw IOException("keystore", failure)
    }

    override fun clear() {
        Files.deleteIfExists(file.toPath())
        Files.deleteIfExists(temporary.toPath())
    }
}

/** The key that [read] gives, or a new one when there is none or it cannot be read any more. */
internal fun keyOrNew(read: () -> SecretKey?, make: () -> SecretKey): SecretKey =
    try {
        read()
    } catch (_: UnrecoverableKeyException) {
        null
    } ?: make()

/** The key of the session, made once in the Android Keystore, which never gives its bytes. */
fun keystoreKey(): SecretKey {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    return keyOrNew({ store.getKey("session", null) as SecretKey? }) {
        val spec = KeyGenParameterSpec.Builder("session", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply { init(spec) }
            .generateKey()
    }
}

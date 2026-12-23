package relay.mac

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import relay.account.SessionStore
import relay.account.Stored

private val OWNER_DIRECTORY = PosixFilePermissions.fromString("rwx------")
private val OWNER_FILE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

private fun prepare(directory: Path) {
    Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(OWNER_DIRECTORY))
    Files.setPosixFilePermissions(directory, OWNER_DIRECTORY)
}

/** The session in `session.json`, replaced as a whole so that a stop never leaves half a file. */
class FileStore(private val directory: Path) : SessionStore {
    private val file = directory.resolve("session.json")

    override fun load(): Stored? = if (Files.exists(file)) Stored.fromJson(Files.readString(file)) else null

    override fun save(value: Stored) {
        prepare(directory)
        val temporary = Files.createTempFile(directory, "session", ".tmp", OWNER_FILE)
        try {
            FileChannel.open(temporary, WRITE).use {
                val bytes = ByteBuffer.wrap(value.toJson().toByteArray())
                while (bytes.hasRemaining()) it.write(bytes)
                it.force(true)
            }
            Files.move(temporary, file, ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    override fun clear() {
        Files.deleteIfExists(file)
    }
}

/**
 * Null when another relay holds the session. The system releases the lock when the process ends,
 * so the file stays and is never stale.
 */
fun lock(directory: Path): Closeable? {
    prepare(directory)
    val channel = FileChannel.open(directory.resolve("relay.lock"), setOf(CREATE, WRITE), OWNER_FILE)
    val lock = try {
        channel.tryLock()
    } catch (_: OverlappingFileLockException) {
        null
    }
    if (lock == null) channel.close()
    return if (lock == null) null else channel
}

package relay.mac

import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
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

    // A fixed name: what a stop leaves behind, with its tokens, is found and removed.
    private val temporary = directory.resolve("session.tmp")

    override fun load(): Stored? = if (Files.exists(file)) Stored.fromJson(Files.readString(file)) else null

    override fun save(value: Stored) {
        prepare(directory)
        Files.deleteIfExists(temporary)
        try {
            FileChannel.open(temporary, setOf(CREATE_NEW, WRITE), OWNER_FILE).use {
                val bytes = ByteBuffer.wrap(value.toJson().toByteArray())
                while (bytes.hasRemaining()) it.write(bytes)
                it.force(true)
            }
            Files.move(temporary, file, ATOMIC_MOVE)
            // The rename itself lasts only once the directory is on the disk.
            FileChannel.open(directory, READ).use { it.force(true) }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    override fun clear() {
        Files.deleteIfExists(file)
        Files.deleteIfExists(temporary)
    }
}

/**
 * Null when another relay holds the session. The system releases the lock when the process ends,
 * so the file stays and is never stale. Closing a second channel on it in the same process releases
 * the system lock: take it only once per process.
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

/** What the owner may set in `reglages.json`. A null [model] leaves the choice to the account. */
data class Settings(val model: String?, val idleSeconds: Int)

private val DEFAULTS = Settings(null, 20)

/** Creates the file when it is absent. Null when it is invalid: it is then left as it is. */
fun settings(directory: Path): Settings? {
    prepare(directory)
    val file = directory.resolve("reglages.json")
    if (!Files.exists(file)) {
        Files.createFile(file, OWNER_FILE)
        Files.writeString(file, "{\n  \"modele\": null,\n  \"inactivite_secondes\": ${DEFAULTS.idleSeconds}\n}\n")
        return DEFAULTS
    }
    val json = runCatching { Json.parseToJsonElement(Files.readString(file)) as? JsonObject }.getOrNull() ?: return null
    // An unknown key is most often a misspelled one.
    if (!setOf("modele", "inactivite_secondes").containsAll(json.keys)) return null
    val model = when (val value = json["modele"]) {
        null, JsonNull -> null
        else -> (value as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: return null
    }
    val idle = when (val value = json["inactivite_secondes"]) {
        null -> DEFAULTS.idleSeconds
        else -> (value as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull?.takeIf { it > 0 } ?: return null
    }
    return Settings(model, idle)
}

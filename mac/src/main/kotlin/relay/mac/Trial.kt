package relay.mac

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Clock
import java.util.Locale
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.call.BridgeFailed
import relay.call.Call
import relay.call.CallEvent
import relay.call.Take

/** 40 ms of PCM 16 bit mono at 16 kHz. */
private const val CHUNK = 1_280
private const val REFUSAL = "This is a test call: the request was not sent to the chat model."

/** The samples of a PCM 16 bit mono 16 kHz WAV file, null for anything else. */
internal fun readWav(file: ByteArray): ByteArray? {
    fun tag(at: Int) = String(file, at, 4, Charsets.US_ASCII)
    if (file.size < 12 || tag(0) != "RIFF" || tag(8) != "WAVE") return null
    val bytes = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN)
    var at = 12
    var accepted = false
    while (at + 8 <= file.size) {
        val name = tag(at)
        val size = bytes.getInt(at + 4)
        if (size < 0) return null
        val start = at + 8
        if (name == "fmt ") {
            if (size < 16 || start + 16 > file.size) return null
            // 1 is PCM, 0xFFFE its extensible form.
            val format = bytes.getShort(start).toInt() and 0xffff
            accepted = (format == 1 || format == 0xfffe) && bytes.getShort(start + 2).toInt() == 1 &&
                bytes.getInt(start + 4) == 16_000 && bytes.getShort(start + 14).toInt() == 16
        }
        if (name == "data") {
            val length = minOf(size, file.size - start) / 2 * 2
            return if (accepted) file.copyOfRange(start, start + length) else null
        }
        at = start + size + size % 2
    }
    return null
}

/** [listed] is all the server has; [usable] leaves out what a call cannot or should not take. */
internal class Models(
    val listed: Set<String>,
    val usable: List<String>,
    val chosen: String?,
    /** The default choices that were passed over, with why. */
    val discarded: List<Pair<String, String>>,
)

/**
 * The server's models, and the default choice: the account's first default, else the server's, else
 * the first one listed. As in the web page (`resolveDefaultModelIds`), a default must be listed and
 * not hidden. An `agent:` model needs a machine.
 */
internal suspend fun models(http: OkHttpClient, server: String, token: String, choose: Boolean = true): Models {
    val client = http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    suspend fun get(path: String): JsonElement = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("$server$path").header("Authorization", "Bearer $token").build()
        val (status, body) = try {
            client.newCall(request).execute().use { it.code to it.body.string() }
        } catch (_: IOException) {
            throw ServerUnreachable()
        }
        if (status != 200) throw ServerError(status)
        runCatching { Json.parseToJsonElement(body) }.getOrElse { throw ServerError(status) }
    }
    fun JsonElement?.field(name: String) = (this as? JsonObject)?.get(name)
    fun JsonElement?.items() = (this as? JsonArray).orEmpty()
    fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }

    val entries = get("/api/models").field("data").items().mapNotNull { model ->
        val hidden = model.field("info").field("meta").field("hidden") as? JsonPrimitive
        model.field("id").text()?.let { it to (hidden?.booleanOrNull == true) }
    }.toMap()
    val usable = entries.filter { (id, hidden) -> !hidden && !id.startsWith("agent:") }.keys.toList()

    val discarded = linkedMapOf<String, String>()
    fun first(preferences: List<String>): String? = preferences.firstOrNull { id ->
        val reason = when {
            id.startsWith("agent:") -> "agent"
            id !in entries -> "absent de la liste"
            entries[id] == true -> "caché"
            else -> null
        }
        if (reason != null) discarded[id] = reason
        reason == null
    }

    // With a model given by the user, the defaults are not even asked for.
    val chosen = if (!choose) null else first(get("/api/v1/users/user/settings").field("ui").field("models").items().mapNotNull { it.text() })
        ?: first(get("/api/config").field("default_models").text().orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() })
        ?: usable.firstOrNull()
    return Models(entries.keys, usable, chosen, discarded.toList())
}

private class Seen {
    var segments = 0
    /** The input that the take was answered with. */
    var itemId: String? = null
    /** The response that answers the take, then the one that says why the request was refused. */
    var answer: String? = null
    var followUp: String? = null
    var delegated: String? = null
    var finished = false
    var sentAt: Long? = null
    var voiceSeen = false
}

/**
 * Sends each file as one take at its real pace and waits for the voice's answer. Nothing is written
 * to the account or to disk, and nothing is played. Returns the exit status.
 */
internal suspend fun trial(call: Call, files: List<Pair<String, ByteArray>>, clock: Clock, out: (String) -> Unit): Int =
    coroutineScope {
        val start = clock.millis()
        var seen = Seen()
        var closed: CallEvent.Closed? = null
        val changed = Channel<Unit>(Channel.CONFLATED)
        var type = ""
        var count = 0
        var firstAt = 0L
        var lastAt = 0L
        var status = 0
        val audio = mutableMapOf<String, Long>()

        fun seconds(at: Long) = String.format(Locale.FRANCE, "%.2f s", (at - start) / 1000.0)
        fun print(text: String, at: Long = clock.millis()) = out("${seconds(at).padStart(9)}  $text")
        fun flushTypes() {
            if (count > 0) {
                val group = if (count > 1) " ×$count, dernier à ${seconds(lastAt)}" else ""
                print("événement $type$group", firstAt)
            }
            count = 0
        }
        fun say(text: String) {
            flushTypes()
            print(text)
        }

        fun receive(event: CallEvent) {
            when (event) {
                is CallEvent.Received -> {
                    if (event.type != type) flushTypes()
                    type = event.type
                    lastAt = clock.millis()
                    if (count++ == 0) firstAt = lastAt
                }
                is CallEvent.Opened -> say("Appel ouvert.")
                is CallEvent.SegmentStarted -> seen.segments++
                is CallEvent.ResponseStarted -> {
                    if (!event.requested) say("Réponse arrivée sans demande.")
                    if (event.itemId != null && event.itemId == seen.itemId && event.callId == null) {
                        seen.answer = event.responseId
                    }
                    if (event.callId != null && event.callId == seen.delegated) seen.followUp = event.responseId
                }
                is CallEvent.Said -> say("Texte dit : ${event.text}")
                is CallEvent.Audio -> {
                    audio[event.responseId] = (audio[event.responseId] ?: 0) + event.pcm.size
                    val sentAt = seen.sentAt
                    if (!seen.voiceSeen && sentAt != null && event.responseId == seen.answer) {
                        seen.voiceSeen = true
                        say("Début de la voix ${clock.millis() - sentAt} ms après la fin de la prise.")
                    }
                }
                is CallEvent.FunctionRequested -> {
                    say("La voix demande le modèle de chat : la demande est annulée.")
                    if (event.responseId == seen.answer) seen.delegated = event.callId
                    call.result(event.callId, "cancelled", REFUSAL)
                }
                is CallEvent.ResponseDone -> {
                    val millis = (audio[event.responseId] ?: 0) / 48
                    say("Réponse finie (${event.status}), $millis ms de son.")
                    call.playbackIdle(event.responseId)
                    if (event.status == "failed") status = 1
                    val last = if (seen.delegated == null) seen.answer else seen.followUp
                    if (event.responseId == last && !event.continues) seen.finished = true
                }
                CallEvent.Warning -> say("Le serveur signale une erreur non fatale.")
                is CallEvent.Closed -> {
                    closed = event
                    flushTypes()
                    event.cause?.let { print("Appel fermé : ${describe(it)}") }
                }
            }
            changed.trySend(Unit)
        }

        val collector = launch { call.events.collect(::receive) }
        for ((name, pcm) in files) {
            seen = Seen()
            say("Prise : $name, ${pcm.size / 32} ms")
            call.startTake()
            val begin = clock.millis()
            for ((index, offset) in (pcm.indices step CHUNK).withIndex()) {
                delay(begin + index * 40L - clock.millis())
                call.audio(pcm.copyOfRange(offset, minOf(offset + CHUNK, pcm.size)))
            }
            seen.sentAt = clock.millis()
            val take = call.endTake()
            say("Morceaux : ${seen.segments}")
            when (take) {
                is Take.Understood -> {
                    say("Transcription : ${take.text}")
                    seen.itemId = take.lastItemId
                    if (!call.respond(take)) {
                        say("L'appel est fermé : la prise reste sans réponse.")
                        status = 1
                        break
                    }
                    withTimeoutOrNull(90.seconds) { while (!seen.finished && closed == null) changed.receive() }
                        ?: run {
                            say("Aucune réponse complète après 90 s.")
                            status = 1
                        }
                }
                Take.NotUnderstood -> {
                    say("Rien n'a été compris.")
                    status = 1
                }
                Take.Unavailable -> {
                    say("La voix est indisponible.")
                    // The reason comes with the closing of the call, which may still be on its way.
                    withTimeoutOrNull(1.seconds) { while (closed == null) changed.receive() }
                    status = 1
                }
            }
            if (closed?.cause != null) status = 1
            if (closed != null || take == Take.Unavailable || (take is Take.Understood && !seen.finished)) break
        }
        call.close()
        flushTypes()
        collector.cancel()
        status
    }

/** The class and the code alone: a message often names the server. */
private fun describe(cause: Throwable): String {
    val failed = cause as? BridgeFailed
    return listOfNotNull(
        cause.javaClass.simpleName,
        failed?.code?.let { "code $it" },
        failed?.refusal?.let { "refus ${it.name}" },
        (cause as? ServerError)?.let { "HTTP ${it.status}" },
    ).joinToString(", ")
}

package relay.webui

import java.net.URLEncoder
import java.time.Clock
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.account.Session
import relay.account.SessionExpired
import relay.account.forCredentials
import relay.account.long
import relay.account.post
import relay.account.send
import relay.account.string

/** [listed] is all the server has; [usable] leaves out what a call cannot or should not take. */
class Models(
    val listed: Set<String>,
    val usable: List<String>,
    val chosen: String?,
    /** The default choices that were passed over, with why. */
    val discarded: List<Pair<String, String>>,
)

/** [lastReadAt] is 0 for a chat never read. */
data class ChatSummary(val id: String, val title: String, val updatedAt: Long, val lastReadAt: Long) {
    override fun toString() = "ChatSummary(updatedAt=$updatedAt)"
}

data class Added(val chatId: String, val messageId: String)

/** What a voice call is made with. */
data class CallTarget(val model: String, val machine: String?)

sealed interface AskResult

/** [messageId] is the message of the assistant, to be followed. */
data class Asked(val chatId: String, val messageId: String) : AskResult

/** Another answer is in progress in this chat. */
data object Busy : AskResult

/** The chat answers with several models: see [hasSeveralModels]. */
data object Unsupported : AskResult

/** The message of the assistant as it stands. */
data class Progress(val text: String, val state: AnswerState) {
    override fun toString() = "Progress($state)"
}

private const val POLL = 700L
private const val SLOW_POLL = 2_000L
private const val PATIENCE = 30_000L
/** The pauses before each reading of a write that got no reply. */
private val READ_BACK = longArrayOf(1_000, 2_000, 2_000)
/** The title the page gives a chat before it has one. */
internal const val NEW_TITLE = "New Chat"

/**
 * The HTTP requests to Open WebUI. The methods throw [ServerUnreachable] without network,
 * [SessionExpired] when [Session] says so, and [ServerError] for a refusal of the server:
 * a chat that does not exist answers 401.
 */
class WebUi(
    private val session: Session,
    http: OkHttpClient,
    private val clock: Clock,
    private val newId: () -> String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val http = http.forCredentials()

    /** A non-empty session id makes the answer run in the background. */
    private val sessionId by lazy { newId() }

    /** The answers stopped by [cancel]: the server does not record it. */
    private val stopped: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private suspend fun exchange(path: String, body: JsonObject? = null): JsonElement {
        val token = session.token(30.seconds)
        val url = "${session.server()}$path"
        val request = (if (body == null) Request.Builder().url(url) else post(url, body).newBuilder())
            .header("Authorization", "Bearer $token").build()
        val (status, text) = withContext(io) { http.send(request) }
        if (status != 200) throw ServerError(status)
        return try {
            Json.parseToJsonElement(text)
        } catch (_: IllegalArgumentException) {
            throw ServerError(status)
        }
    }

    /**
     * A write whose reply is lost may have arrived. [find] reads it back; when it is not there, [post] is
     * sent once more, the same. When [find] cannot read, nothing is sent again.
     */
    private suspend fun <T : Any> delivered(find: suspend () -> T?, post: suspend () -> T): T {
        val lost = try {
            return post()
        } catch (failure: Exception) {
            if (!failure.isPassing()) throw failure
            failure
        }
        suspend fun found(failure: Exception): T? = try {
            find()
        } catch (_: ServerUnreachable) {
            throw failure
        } catch (_: ServerError) {
            throw failure
        }
        found(lost)?.let { return it }
        return try {
            post()
        } catch (again: ServerUnreachable) {
            found(again) ?: throw again
        } catch (again: ServerError) {
            // Refused when the first one arrived after the reading.
            found(again) ?: throw again
        }
    }

    /**
     * A write that must not happen twice. Only one that never left is sent again. Without a reply,
     * [find] reads the server back a few times: the first request may still be on its way.
     */
    private suspend fun <T : Any> once(find: suspend () -> T?, post: suspend () -> T): T {
        val lost = try {
            try {
                return post()
            } catch (refused: ServerUnreachable) {
                if (!refused.unsent) throw refused
            }
            return post()
        } catch (failure: Exception) {
            if (!failure.isPassing() || (failure is ServerUnreachable && failure.unsent)) throw failure
            failure
        }
        for (pause in READ_BACK) {
            delay(pause)
            try {
                find()?.let { return it }
            } catch (_: ServerUnreachable) {
            } catch (_: ServerError) {
            }
        }
        throw lost
    }

    private fun Exception.isPassing() = this is ServerUnreachable || (this is ServerError && status >= 500)

    private fun segment(id: String) = URLEncoder.encode(id, "UTF-8")

    suspend fun config(): JsonObject = exchange("/api/config").obj()

    /** The interface settings of the account. */
    suspend fun settings(): JsonObject = exchange("/api/v1/users/user/settings").field("ui").obj()

    private suspend fun entries(): Map<String, JsonObject> = exchange("/api/models").field("data").objects()
        .mapNotNull { model -> model["id"].word()?.let { it to model } }.toMap()

    /**
     * The server's models, and the default choice: the account's first default, else the server's, else
     * the first one listed. As in the web page (`resolveDefaultModelIds`), a default must be listed and
     * not hidden. An `agent:` model needs a machine. Without [choose], the defaults are not asked for.
     */
    suspend fun models(choose: Boolean = true): Models = models(entries(), choose)

    private suspend fun models(entries: Map<String, JsonObject>, choose: Boolean): Models {
        fun hidden(id: String) = entries[id]?.get("info").field("meta").field("hidden").flag() == true
        val usable = entries.keys.filter { !hidden(it) && !it.startsWith("agent:") }
        val discarded = linkedMapOf<String, String>()
        fun first(preferences: List<String>): String? = preferences.firstOrNull { id ->
            val reason = when {
                id.startsWith("agent:") -> "agent"
                id !in entries -> "absent de la liste"
                hidden(id) -> "caché"
                else -> null
            }
            if (reason != null) discarded[id] = reason
            reason == null
        }
        val chosen = if (!choose) {
            null
        } else {
            first(settings()["models"].items().mapNotNull { it.word() })
                ?: first(config()["default_models"].word().orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() })
                ?: usable.firstOrNull()
        }
        return Models(entries.keys, usable, chosen, discarded.toList())
    }

    /** The last chats, with the pinned ones and those in a folder. */
    suspend fun recent(limit: Int = 10): List<ChatSummary> =
        exchange("/api/v1/chats/?page=1&limit=$limit&include_pinned=true&include_folders=true").objects().mapNotNull {
            val id = it.string("id") ?: return@mapNotNull null
            ChatSummary(id, it.string("title").orEmpty(), it.long("updated_at") ?: 0, it.long("last_read_at") ?: 0)
        }

    /** The chat as the server returns it, for [branch] and [answerState]. */
    suspend fun chat(id: String): JsonObject = exchange("/api/v1/chats/${segment(id)}").obj()

    /** The chats that wait for a permission or an answer, newest first. */
    suspend fun waiting(): List<String> =
        exchange("/api/v1/activity/waiting?limit=50").field("items").objects().mapNotNull { it.string("id") }

    /**
     * Answers what a chat waits for. False when it was already handled. Sent once: a decision whose
     * reply is lost is never sent again by itself.
     */
    suspend fun resolve(request: WaitingRequest, reply: Reply): Boolean {
        val body = buildJsonObject {
            put("call_id", request.callId)
            when (reply) {
                Reply.Approve -> put("action", "approve")
                Reply.Reject -> put("action", "reject")
                is Reply.Answers -> {
                    put("action", "answer")
                    putJsonObject("answers") { reply.values.forEach { (id, answer) -> put(id, json(answer)) } }
                }
            }
        }
        return try {
            exchange("/api/v1/chats/${segment(request.chatId)}/messages/${segment(request.messageId)}/resolve", body)
            true
        } catch (failure: ServerError) {
            if (failure.status != 409) throw failure
            false
        }
    }

    private fun json(answer: Answer) = buildJsonObject {
        when (answer) {
            is Answer.Choice -> {
                put("type", "option")
                put("option_index", answer.index)
                put("label", answer.option.label)
                put("description", answer.option.description)
            }
            is Answer.Other -> {
                put("type", "other")
                put("text", answer.text)
            }
        }
    }

    private fun message(
        id: String,
        parentId: String?,
        role: String,
        content: String,
        voice: JsonObject,
        children: List<String> = emptyList(),
    ) = buildJsonObject {
        put("id", id)
        put("parentId", parentId)
        putJsonArray("childrenIds") { children.forEach { add(it) } }
        put("role", role)
        put("content", content)
        put("done", true)
        put("timestamp", clock.instant().epochSecond)
        putJsonObject("meta") { put("voice", voice) }
        if (role == "assistant") {
            voice["model"]?.let {
                put("model", it)
                put("modelName", it)
            }
            put("modelIdx", 0)
        }
    }

    /** Creates a chat with a first question of the user, for [model]. */
    suspend fun create(content: String, voice: JsonObject, model: String): Added {
        val entry = entries()[model]
        val machine = defaultMachine(entry, config()["features"].obj())
        val system = settings()["system"].text()?.takeIf { it.isNotEmpty() }
        val id = newId()
        val first = message(id, null, "user", content, voice)
        val body = buildJsonObject {
            putJsonObject("chat") {
                put("title", NEW_TITLE)
                putJsonArray("models") { add(model) }
                put("machine_id", machine)
                put("working_directory", "")
                system?.let { put("system", it) }
                putJsonObject("params") {}
                putJsonObject("history") {
                    put("currentId", id)
                    putJsonObject("messages") { put(id, first) }
                }
                putJsonArray("messages") { add(first) }
                putJsonArray("files") {}
                putJsonArray("tags") {}
                put("timestamp", clock.millis())
            }
            put("folder_id", JsonNull)
            put("variables", JsonNull)
            put("task_id", JsonNull)
        }
        return once(find = { recent().firstOrNull { id in chatMessages(chat(it.id)) }?.let { Added(it.id, id) } }) {
            val chatId = exchange("/api/v1/chats/new", body).field("id").word() ?: throw ServerError(200)
            Added(chatId, id)
        }
    }

    private suspend fun defaultMachine(model: JsonObject?, features: JsonObject): String? {
        val meta = model?.get("info").field("meta")
        val wanted = (meta.field("machineId") ?: meta.field("terminalId")).word() ?: return null
        return wanted.takeIf { acceptsMachine(model, features) && isListed(it) }
    }

    private fun acceptsMachine(model: JsonObject?, features: JsonObject) =
        features["enable_tool_servers"].flag() == true &&
            model?.get("info").field("meta").field("capabilities").field("terminal").flag() != false

    private suspend fun isListed(machine: String) = list("/api/v1/machines/").any { it.string("id") == machine }

    private fun machineOf(chat: JsonObject) = (chat["machine_id"] ?: chat["terminal_id"]).word()

    /** The first model of the chat, when the server still has it. An agent is not in the list. */
    private fun ownModel(chat: JsonObject, entries: Map<String, JsonObject>) =
        chat["models"].items().firstNotNullOfOrNull { it.word() }?.takeIf { it.startsWith("agent:") || it in entries }

    /**
     * The model and the machine of a call, as the page takes them: those of the chat, else [fallback].
     * Without a chat, those that [create] would give it. Null when the chat answers with several models.
     */
    suspend fun callTarget(chatId: String?, fallback: String): CallTarget? {
        val chat = chatId?.let { chat(it) }
        if (chat != null && hasSeveralModels(chat)) return null
        val entries = entries()
        val features = config()["features"].obj()
        if (chat == null) return CallTarget(fallback, defaultMachine(entries[fallback], features))
        val content = chat["chat"].obj()
        val machine = machineOf(content)?.takeIf { features["enable_tool_servers"].flag() == true && isListed(it) }
        // An agent only exists on a machine.
        val model = ownModel(content, entries)?.takeIf { !it.startsWith("agent:") || machine != null } ?: fallback
        return CallTarget(model, machine?.takeIf { acceptsMachine(entries[model], features) })
    }

    /** A list the account may not be allowed to read: the page then offers nothing from it. */
    private suspend fun list(path: String): List<JsonObject> = try {
        exchange(path).objects()
    } catch (_: ServerError) {
        emptyList()
    }

    /**
     * Adds a message after [parentId], else after the current message, as the page does for the voice:
     * a reply goes after the answers already there, and before the next question. Returns its id.
     */
    suspend fun addMessage(chatId: String, role: String, content: String, voice: JsonObject, parentId: String? = null): String {
        // Read just before: the PWA may have written meanwhile.
        var chat = chat(chatId)
        val id = newId()
        return delivered(find = { chat = chat(chatId); id.takeIf { it in chatMessages(chat) } }) {
            exchange("/api/v1/chats/${segment(chatId)}", insertion(chat, id, role, content, voice, parentId))
            id
        }
    }

    private fun insertion(
        chat: JsonObject,
        id: String,
        role: String,
        content: String,
        voice: JsonObject,
        parentId: String?,
    ): JsonObject {
        val current = currentId(chat)
        val branch = branch(chat, current)
        var parent = parentId ?: current
        var at = branch.indexOfFirst { it.string("id") == parent }
        if (role == "assistant" && at >= 0) {
            while (branch.getOrNull(at + 1)?.string("role") == "assistant") at++
            parent = branch[at].string("id")
        }
        val next = if (at >= 0 && role == "assistant") branch.getOrNull(at + 1)?.takeIf { it.string("role") == "user" } else null
        val nextId = next?.string("id")
        return buildJsonObject {
            putJsonObject("chat") {
                putJsonObject("history") {
                    put("currentId", if (current == parent) id else current)
                    putJsonObject("messages") {
                        put(id, message(id, parent, role, content, voice, listOfNotNull(nextId)))
                        if (next != null && nextId != null) put(nextId, JsonObject(next + ("parentId" to JsonPrimitive(id))))
                    }
                }
            }
        }
    }

    /** Merges [voice] into what the message holds, its speech by `item_id`: the server replaces the value. */
    suspend fun saveVoice(chatId: String, messageId: String, voice: JsonObject) {
        var message = voiced(chatId, messageId) ?: return
        // The server keeps what was sent: a message that holds it needs nothing more.
        val find: suspend () -> Unit? = {
            voiced(chatId, messageId)?.let {
                message = it
                val kept = it["meta"].field("voice").obj()
                Unit.takeIf { merged(kept, voice) == kept }
            }
        }
        delivered(find) {
            exchange(
                "/api/v1/chats/${segment(chatId)}/messages/${segment(messageId)}",
                buildJsonObject { put("voice", merged(message["meta"].field("voice").obj(), voice)) },
            )
            Unit
        }
    }

    private suspend fun voiced(chatId: String, messageId: String) = chatMessages(chat(chatId))[messageId] as? JsonObject

    private fun merged(previous: JsonObject, voice: JsonObject): JsonObject {
        val speech = LinkedHashMap<String?, JsonObject>()
        (previous["speech"].objects() + voice["speech"].objects()).forEach { speech[it.string("item_id")] = it }
        val values = previous + voice
        return JsonObject(if (speech.isEmpty()) values else values + ("speech" to JsonArray(speech.values.toList())))
    }

    /** Asks the chat model to answer a message already in the chat, as `sendMessageSocket` does. */
    suspend fun ask(chatId: String, userMessageId: String): AskResult {
        val chat = chat(chatId)
        if (hasSeveralModels(chat)) return Unsupported
        val question = chatMessages(chat)[userMessageId] as? JsonObject ?: throw ServerError(404)
        val thread = branch(chat, userMessageId)
        val expected = expectedAnswers(chat)
        if ((thread + branch(chat)).any { it.string("id") in expected }) return Busy
        val content = chat["chat"].obj()
        val entries = entries()
        val model = ownModel(content, entries)
            ?: models(entries, choose = true).chosen
            ?: throw ServerError(404)
        val session = sessionId
        val responseId = newId()
        val body = completion(chatId, content, thread, question, model, entries[model], responseId, session)
        return once(find = { Asked(chatId, responseId).takeIf { responseId in chatMessages(chat(chatId)) } }) {
            submit(chatId, responseId, body)
        }
    }

    private suspend fun submit(chatId: String, responseId: String, body: JsonObject): AskResult {
        val reply = exchange("/api/chat/completions", body).obj()
        if (reply["queued"].flag() == true) return Busy
        if (reply["error"] != null && reply["error"] != JsonNull) throw ServerError(200)
        return Asked(chatId, responseId)
    }

    private suspend fun completion(
        chatId: String,
        chat: JsonObject,
        thread: List<JsonObject>,
        question: JsonObject,
        model: String,
        entry: JsonObject?,
        responseId: String,
        session: String,
    ): JsonObject {
        val ui = settings()
        val config = config()
        val features = config["features"].obj()
        val user = exchange("/api/v1/auths/").obj()
        val info = entry?.get("info").obj()
        val meta = info["meta"].obj()
        val chatParams = chat["params"].obj().filterValues { it != JsonNull }
        val accountParams = ui["params"].obj()

        fun supports(feature: String) = meta["capabilities"].field(feature).flag() ?: true
        fun allowed(feature: String) = features["enable_$feature"].flag() == true &&
            (user.string("role") == "admin" || user["permissions"].field("features").field(feature).flag() == true)
        fun byDefault(feature: String) = allowed(feature) && supports(feature) &&
            meta["defaultFeatureIds"].items().any { it.text() == feature }
        fun media(feature: String, modelKey: String): JsonElement = when {
            !byDefault(feature) -> JsonPrimitive(false)
            else -> meta[modelKey].word()?.let { buildJsonObject { put("model", it) } } ?: JsonPrimitive(true)
        }

        val toolIds = if (meta["toolIds"] is JsonArray) {
            val known = list("/api/v1/tools/").mapNotNull { it.string("id") }.toSet()
            meta["toolIds"].items().mapNotNull { it.text() }.filter { it in known }
        } else {
            ui["tools"].items().mapNotNull { it.text() }
        }.distinct().filter { features[if (it.startsWith("server:")) "enable_tool_servers" else "enable_tools"].flag() == true }
        val wantedSkills = meta["skillIds"].items().mapNotNull { it.text() }.distinct()
        val skillIds = if (wantedSkills.isEmpty()) {
            emptyList()
        } else {
            val active = list("/api/v1/skills/").filter { it["is_active"].flag() == true }.mapNotNull { it.string("id") }.toSet()
            wantedSkills.filter { it in active }
        }
        val offeredFilters = entry?.get("filters").objects().mapNotNull { it.string("id") }.toSet()
        val filterIds = meta["defaultFilterIds"].items().mapNotNull { it.text() }.distinct().filter { it in offeredFilters }
        // Where the page asks to confirm a web search, nobody can: it stays off.
        val webSearch = features["enable_web_search_confirmation"].flag() != true && allowed("web_search") &&
            (byDefault("web_search") || (supports("web_search") && ui["webSearch"].text() == "always"))
        val system = chatParams["system"].text()?.takeIf { it.isNotEmpty() }
            ?: ui["system"].text()?.takeIf { it.isNotEmpty() }
        val stop = stopTokens(chatParams["stop"] ?: accountParams["stop"])
        val machine = machineOf(chat)?.takeIf { acceptsMachine(entry, features) }
        val files = files(chat, thread, question)
        // With a machine, its own tools run the code. The other engine runs it in the page, and none is there.
        val interpreter = byDefault("code_interpreter") && machine == null &&
            config["code"].field("interpreter_engine").text() == "jupyter"
        val parentId = question["parentId"] ?: JsonNull
        val stream = info["params"].field("stream_response").flag() ?: chatParams["stream_response"].flag()
            ?: accountParams["stream_response"].flag() ?: true

        return buildJsonObject {
            put("stream", stream)
            put("model", model)
            if (system != null) {
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "system")
                        put("content", system)
                    }
                }
            }
            val params = (accountParams + chatParams).toMutableMap()
            params["model_controls"] = accountParams["model_controls"].obj()
            if (stop == null) params.remove("stop") else params["stop"] = stop
            put("params", JsonObject(params))
            if (files.isNotEmpty()) put("files", JsonArray(files))
            if (features["enable_functions"].flag() == true && filterIds.isNotEmpty()) put("filter_ids", strings(filterIds))
            put("tool_ids", strings(toolIds))
            if (skillIds.isNotEmpty()) put("skill_ids", strings(skillIds))
            put("machine_id", machine)
            putJsonObject("features") {
                put("voice", true)
                put("image_generation", media("image_generation", "imageModelId"))
                put("video_generation", media("video_generation", "videoModelId"))
                put("code_interpreter", interpreter)
                put("web_search", webSearch)
                if (ui["memory"].flag() ?: (features["enable_memories"].flag() == true)) put("memory", true)
            }
            put("variables", variables(user))
            put("session_id", session)
            put("chat_id", chatId)
            put("id", responseId)
            putJsonArray("message_ids") {
                addJsonObject {
                    put("model_id", model)
                    put("message_id", responseId)
                    put("modelIdx", 0)
                }
            }
            put("parent_id", parentId)
            put("user_message", JsonObject(question + ("models" to strings(listOf(model)))))
            putJsonObject("background_tasks") {
                if (parentId == JsonNull && thread.size == 1) {
                    put("title_generation", ui["title"].field("auto").flag() ?: true)
                    put("tags_generation", ui["autoTags"].flag() ?: true)
                }
                put("follow_up_generation", ui["autoFollowUps"].flag() ?: true)
            }
        }
    }

    private fun strings(values: List<String>) = buildJsonArray { values.forEach { add(it) } }

    private fun stopTokens(stop: JsonElement?): JsonArray? {
        val tokens = if (stop is JsonArray) {
            stop.mapNotNull { it.text() }
        } else {
            stop.text()?.takeIf { it.isNotEmpty() }?.split(',')?.map { it.trim() } ?: return null
        }
        return strings(
            tokens.filter { it.isNotEmpty() }.map { token ->
                // Escapes such as \n are typed as text in the settings.
                runCatching { Json.parseToJsonElement("\"${token.replace("\"", "\\\"")}\"").text() }.getOrNull() ?: token
            },
        )
    }

    /** The files of the chat that its thread still shows, and the documents of the question. */
    private fun files(chat: JsonObject, thread: List<JsonObject>, question: JsonObject): List<JsonElement> {
        // As the page compares them, two files without id match each other.
        val shown = thread.flatMap { it["files"].objects() }.map { it["id"] }.toSet()
        val documents = setOf("doc", "text", "note", "canvas", "artifact", "chat", "collection", "folder")
        val attached = question["files"].objects().filter {
            val type = it.string("type")
            type in documents || (type == "file" && !isRasterImage(it.string("content_type")))
        }
        return (chat["files"].objects().filter { it["id"] in shown } + attached).distinct()
    }

    private fun isRasterImage(contentType: String?): Boolean {
        val type = contentType.orEmpty().substringBefore(';').trim().lowercase()
        return type.startsWith("image/") && type != "image/svg+xml"
    }

    private fun variables(user: JsonObject): JsonObject {
        val now = clock.instant().atZone(clock.zone)
        val date = now.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val time = now.format(DateTimeFormatter.ofPattern("HH:mm:ss"))
        return buildJsonObject {
            put("{{USER_NAME}}", user.string("name"))
            put("{{USER_EMAIL}}", user.string("email") ?: "Unknown")
            put("{{USER_LOCATION}}", "Unknown")
            put("{{CURRENT_DATETIME}}", "$date $time")
            put("{{CURRENT_DATE}}", date)
            put("{{CURRENT_TIME}}", time)
            put("{{CURRENT_WEEKDAY}}", now.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US))
            put("{{CURRENT_TIMEZONE}}", clock.zone.id)
            put("{{USER_LANGUAGE}}", Locale.getDefault().toLanguageTag())
        }
    }

    /**
     * The message of the assistant at each change, until it is completed, failed or cancelled.
     * An approval is reported and the follow-up goes on. A network cut fails it after 30 seconds.
     */
    fun follow(chatId: String, messageId: String): Flow<Progress> = flow {
        val start = clock.millis()
        var failingSince: Long? = null
        var last: Progress? = null
        var idle = 0
        while (true) {
            try {
                val chat = chat(chatId)
                failingSince = null
                val message = chatMessages(chat)[messageId] as? JsonObject
                var state = answerState(message)
                val halted = messageId in stopped
                // Approval comes first: a message that waits for one has no run.
                idle = if (state == AnswerState.Working && chat["run_ids"].items().isEmpty()) idle + 1 else 0
                if (halted && (state == AnswerState.Completed || idle >= 2)) {
                    state = AnswerState.Cancelled
                } else if (idle >= 2) {
                    state = AnswerState.Failed
                }
                val progress = Progress(visibleText(message), state)
                if (progress != last) emit(progress)
                last = progress
                if (state != AnswerState.Working && state != AnswerState.Approval) return@flow
            } catch (failure: Exception) {
                if (!failure.isPassing()) throw failure
                val since = failingSince ?: clock.millis().also { failingSince = it }
                if (clock.millis() - since >= PATIENCE) throw failure
            }
            delay(if (clock.millis() - start < PATIENCE) POLL else SLOW_POLL)
        }
    }

    /** Stops the answers of the chat. True once the server shows them finished, within 15 seconds. */
    suspend fun cancel(chatId: String): Boolean {
        var added = emptySet<String>()
        var accepted = false
        return try {
            withTimeoutOrNull(15.seconds) {
                val targets = expectedAnswers(chat(chatId))
                added = targets - stopped
                stopped += added
                exchange("/api/v1/chats/${segment(chatId)}/runs/cancel", JsonObject(emptyMap()))
                accepted = true
                while (!settled(chatId, targets)) delay(500)
                true
            } ?: false
        } catch (_: ServerError) {
            false
        } catch (_: ServerUnreachable) {
            false
        } finally {
            // A stop the server never took changes nothing.
            if (!accepted) stopped -= added
        }
    }

    private suspend fun settled(chatId: String, targets: Set<String>): Boolean = try {
        val chat = chat(chatId)
        chat["run_ids"].items().isEmpty() && targets.all { chatMessages(chat)[it].field("done").flag() == true }
    } catch (_: ServerUnreachable) {
        false
    }

    /**
     * Titles and tags a chat created by the voice, as `generateVoiceChatMetadata` does, unless its
     * title changed. A failure changes nothing for the exchange, so nothing is thrown.
     */
    suspend fun title(chatId: String, model: String, content: String) {
        try {
            val ui = settings()
            val request = buildJsonObject {
                put("model", model)
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "user")
                        put("content", content)
                    }
                }
                put("chat_id", chatId)
            }
            val title = if (ui["title"].field("auto").flag() ?: true) {
                try {
                    generate("title", request)["title"].word()
                } catch (_: ServerError) {
                    null
                } catch (_: ServerUnreachable) {
                    null
                }
            } else {
                null
            }
            val path = "/api/v1/chats/${segment(chatId)}"
            if (chat(chatId).string("title") == NEW_TITLE) {
                exchange(path, buildJsonObject { putJsonObject("chat") { put("title", title ?: content.take(100)) } })
            }
            if (ui["autoTags"].flag() ?: true) {
                generate("tags", request)["tags"].items().mapNotNull { it.word() }.forEach { tag ->
                    exchange("$path/tags", buildJsonObject { put("name", tag) })
                }
            }
        } catch (_: ServerError) {
        } catch (_: ServerUnreachable) {
        } catch (_: SessionExpired) {
        }
    }

    /** The JSON object that the system model wrote in its answer. */
    private suspend fun generate(task: String, request: JsonObject): JsonObject {
        val answer = exchange("/api/v1/system_model/$task/completions", request)
            .field("choices").objects().firstOrNull()?.get("message").field("content").text().orEmpty()
            .replace(Regex("['‘’`]"), "\"")
        val start = answer.indexOf('{')
        val end = answer.lastIndexOf('}')
        if (start < 0 || end < start) return JsonObject(emptyMap())
        return runCatching { Json.parseToJsonElement(answer.substring(start, end + 1)).obj() }
            .getOrDefault(JsonObject(emptyMap()))
    }

    private fun JsonElement?.word(): String? = text()?.trim()?.takeIf { it.isNotEmpty() }
}

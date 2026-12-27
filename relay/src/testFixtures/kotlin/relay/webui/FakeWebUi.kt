package relay.webui

import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import relay.account.reply

private fun parse(text: String) = Json.parseToJsonElement(text).jsonObject

/** An Open WebUI with its chats in memory. */
class FakeWebUi : Dispatcher() {
    private class Chat(var title: String) {
        val messages = LinkedHashMap<String, JsonObject>()
        var current: String? = null
        var updatedAt = 0L
        var lastReadAt = 0L
        val runs = mutableListOf<String>()
    }

    private val chats = ConcurrentHashMap<String, Chat>()
    /** Paths that answer 500. */
    val failing = mutableSetOf<String>()
    /** The questions submitted to the chat model. */
    val asked = mutableListOf<String>()
    var cancels = 0
    var models = """["m"]"""
    var cancelWorks = true
    /** "METHOD /path" of every request. */
    val requests = mutableListOf<String>()
    /** The bodies of the `resolve` requests. */
    val resolved = mutableListOf<JsonObject>()
    var resolveStatus = 200
    /** The list of chats answers 500, the chats themselves do not. */
    var listFails = false
    /** Chats the list leaves out. */
    val unlisted = mutableSetOf<String>()

    fun messages(chat: String = "chat1") = chats.getValue(chat).messages.values.toList()
    fun message(id: String) = chats.values.firstNotNullOf { it.messages[id] }

    fun seed(id: String, busy: Boolean = false) {
        val chat = Chat("Seeded").also { chats[id] = it }
        chat.messages["old"] = parse("""{"id":"old","parentId":null,"role":"user","content":"Earlier"}""")
        chat.current = "old"
        if (busy) {
            chat.messages["other"] = parse("""{"id":"other","parentId":"old","role":"assistant","content":"","done":false}""")
            chat.current = "other"
            chat.runs += "elsewhere"
        }
    }

    /** A chat whose answer [message] stopped on these tool calls. */
    fun block(chat: String, vararg calls: String, message: String = "m-$chat", title: String = "Seeded", updatedAt: Long = 0) {
        val target = chats.getOrPut(chat) { Chat(title) }
        target.title = title
        target.updatedAt = updatedAt
        target.messages[message] =
            parse("""{"id":"$message","parentId":null,"role":"assistant","done":false,"output":[${calls.joinToString()}]}""")
        target.current = message
    }

    /** A chat that ends on an answer to a question asked at [askedAt], in seconds or milliseconds. */
    fun answered(
        chat: String,
        text: String,
        updatedAt: Long,
        askedAt: Long = updatedAt - 5,
        lastReadAt: Long = 0,
        message: String = "m-$chat",
        done: Boolean = true,
        error: Boolean = false,
        title: String = "Seeded",
        spoken: Boolean = false,
        /** What was spoken announced a delegated work: its answer came after. */
        delegated: Boolean = false,
    ) {
        val target = chats.getOrPut(chat) { Chat(title) }
        target.updatedAt = updatedAt
        target.lastReadAt = lastReadAt
        target.messages["u-$message"] =
            parse("""{"id":"u-$message","parentId":null,"role":"user","content":"Q","timestamp":$askedAt}""")
        val failure = if (error) ""","error":{"content":"x"}""" else ""
        val call = if (delegated) ""","function_call_id":"f"""" else ""
        val speech = if (spoken) ""","meta":{"voice":{"speech":[{"item_id":"i","transcript":"Done"}]$call}}""" else ""
        target.messages[message] = parse(
            """{"id":"$message","parentId":"u-$message","role":"assistant","done":$done,
            "content":${JsonPrimitive(text)}$failure$speech}""",
        )
        target.current = message
    }

    fun delete(chat: String) {
        chats.remove(chat)
    }

    private fun waits(chat: Chat) = chat.messages.values.any { message ->
        val output = message["output"]?.toString().orEmpty()
        "\"pending\"" in output || "\"requires_approval\"" in output
    }

    private fun change(id: String, vararg fields: Pair<String, String>) {
        val chat = chats.values.first { id in it.messages }
        chat.messages[id] = JsonObject(chat.messages.getValue(id) + fields.associate { it.first to Json.parseToJsonElement(it.second) })
    }

    private fun settle(id: String) = chats.values.first { id in it.messages }.runs.clear()

    fun finish(id: String, text: String) {
        change(id, "done" to "true", "content" to JsonPrimitive(text).toString(), "output" to "[]")
        settle(id)
    }

    /** A tool call in the answer: running when `completed` has no result yet, or waiting when `pending`. */
    fun tool(id: String, status: String) {
        change(id, "output" to """[{"type":"function_call","call_id":"t","name":"x","status":"$status"}]""")
        if (status == "pending") settle(id)
    }

    /** The tool runs again after the approval. */
    fun resume(id: String) {
        tool(id, "completed")
        chats.values.first { id in it.messages }.runs += "resumed"
    }

    /** Finishes with the whole output of the chat model: its tool calls and its text. */
    fun answer(id: String, text: String, output: String) {
        change(id, "done" to "true", "content" to JsonPrimitive(text).toString(), "output" to output)
        settle(id)
    }

    fun titles() = chats.mapValues { it.value.title }

    /** The work disappears without finishing. */
    fun stall(id: String) = settle(id)

    @Synchronized
    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = request.target.substringBefore('?')
        requests += "${request.method} $path"
        if (failing.any { path.startsWith(it) }) return reply("{}", 500)
        val body = request.body?.utf8()?.takeIf { it.isNotEmpty() }?.let { parse(it) }
        val parts = path.removePrefix("/api/v1/chats/").split('/')
        return when {
            path == "/api/v1/activity/waiting" -> reply(
                """{"items":${chats.filterValues(::waits).keys.sorted().map { """{"id":"$it"}""" }}}""",
            )
            path == "/api/models" -> reply("""{"data":[{"id":"m"}]}""")
            path == "/api/v1/users/user/settings" -> reply("""{"ui":{"autoTags":false}}""")
            path == "/api/config" -> reply("""{"features":{}}""")
            path == "/api/v1/auths/" -> reply("""{"name":"Ann","role":"user"}""")
            path == "/api/v1/system_model/title/completions" ->
                reply("""{"choices":[{"message":{"content":"{\"title\":\"Sky\"}"}}]}""")
            path == "/api/v1/chats/" && listFails -> reply("{}", 500)
            path == "/api/v1/chats/" -> reply(
                JsonArray(
                    chats.entries.filter { it.key !in unlisted }.sortedBy { it.key }.map { (id, chat) ->
                        val updated = chat.updatedAt.takeIf { it > 0 } ?: 1_700_000_000
                        parse(
                            """{"id":"$id","title":${JsonPrimitive(chat.title)},"updated_at":$updated,
                            "last_read_at":${chat.lastReadAt}}""",
                        )
                    },
                ).toString(),
            )
            path == "/api/v1/chats/new" -> {
                val id = "chat${chats.size + 1}"
                val chat = Chat("New Chat").also { chats[id] = it }
                merge(chat, body!!.getValue("chat").jsonObject)
                reply("""{"id":"$id"}""")
            }
            path == "/api/chat/completions" -> complete(body!!)
            path.endsWith("/runs/cancel") -> {
                cancels++
                if (cancelWorks) {
                    val chat = chats.getValue(parts[0])
                    chat.messages.filterValues { it["done"] == JsonPrimitive(false) }.keys.toList().forEach {
                        change(it, "done" to "true", "output" to """[{"type":"message","status":"incomplete","content":[]}]""")
                    }
                    chat.runs.clear()
                }
                reply("{}")
            }
            parts.size == 3 && parts[1] == "messages" -> {
                val id = parts[2]
                val meta = message(id)["meta"] as? JsonObject ?: JsonObject(emptyMap())
                change(id, "meta" to JsonObject(meta + body!!).toString())
                reply("{}")
            }
            !chats.containsKey(parts[0]) -> reply("{}", 401)
            parts.size == 4 && parts[3] == "resolve" -> {
                resolved += body!!
                if (resolveStatus == 200) {
                    val output = message(parts[2]).getValue("output").toString()
                    change(parts[2], "output" to output.replace("\"pending\"", "\"completed\"")
                        .replace("\"requires_approval\"", "\"completed\""))
                }
                reply("{}", resolveStatus)
            }
            body != null -> {
                merge(chats.getValue(parts[0]), body.getValue("chat").jsonObject)
                reply("{}")
            }
            else -> {
                val chat = chats.getValue(parts[0])
                val history = """{"currentId":${JsonPrimitive(chat.current)},"messages":${JsonObject(chat.messages)}}"""
                val runs = JsonArray(chat.runs.map { JsonPrimitive(it) })
                reply(
                    """{"id":"${parts[0]}","title":${JsonPrimitive(chat.title)},"updated_at":${chat.updatedAt},"run_ids":$runs,
                    "chat":{"models":$models,"history":$history}}""",
                )
            }
        }
    }

    private fun merge(chat: Chat, sent: JsonObject) {
        (sent["title"] as? JsonPrimitive)?.let { chat.title = it.content }
        val history = sent["history"] as? JsonObject ?: return
        history.getValue("messages").jsonObject.forEach { (id, message) -> chat.messages[id] = message.jsonObject }
        chat.current = (history["currentId"] as JsonPrimitive).content
    }

    private fun complete(body: JsonObject): MockResponse {
        val chat = chats.getValue((body.getValue("chat_id") as JsonPrimitive).content)
        val question = body.getValue("user_message").jsonObject
        asked += (question.getValue("content") as JsonPrimitive).content
        val id = (body.getValue("id") as JsonPrimitive).content
        chat.messages[id] = parse("""{"id":"$id","parentId":${question["id"]},"role":"assistant","content":"","done":false,"model":"m"}""")
        chat.current = id
        chat.runs += "run-$id"
        return reply("""{"status":true,"run_ids":["run-$id"]}""")
    }
}

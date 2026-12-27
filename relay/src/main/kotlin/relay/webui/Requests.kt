package relay.webui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import relay.account.string

/** What an Open WebUI chat stopped for: a permission or questions. Reads the chat, asks nothing. */
class WaitingRequest(val chatId: String, val messageId: String, val callId: String, val ask: Ask)

sealed interface Ask {
    class Questions(val list: List<Question>) : Ask

    /** [arguments] in the order of the call, a nested value as compact JSON. */
    class Permission(val tool: String, val arguments: List<Pair<String, String>>) : Ask
}

class Question(val id: String, val header: String, val text: String, val options: List<Option>, val other: Boolean)

class Option(val label: String, val description: String)

sealed interface Reply {
    data object Approve : Reply

    data object Reject : Reply

    /** By question id. */
    class Answers(val values: Map<String, Answer>) : Reply
}

sealed interface Answer {
    class Choice(val index: Int, val option: Option) : Answer

    class Other(val text: String) : Answer
}

// A queued or an approved call waits for nobody.
private val ASKING = setOf("pending", "requires_approval")

/** The request that waits in the chat, or null. */
fun pendingRequest(chatId: String, chat: JsonObject): WaitingRequest? {
    for ((messageId, value) in chatMessages(chat)) {
        val message = value as? JsonObject ?: continue
        if (message.string("role") != "assistant" || message["done"].flag() == true) continue
        val output = message["output"].objects()
        val results = output.filter { it.string("type") == "function_call_output" }.mapNotNull { it.string("call_id") }.toSet()
        for (call in output) {
            if (call.string("type") != "function_call" || call.string("status") !in ASKING) continue
            if (call["approved"].flag() == true) continue
            val callId = call.string("call_id") ?: call.string("id") ?: continue
            if (callId in results) continue
            return ask(call)?.let { WaitingRequest(chatId, messageId, callId, it) }
        }
    }
    return null
}

private fun ask(call: JsonObject): Ask? {
    val name = call.string("name").orEmpty()
    // As the server, which reads no arguments as none.
    val raw = call.string("arguments")?.takeIf { it.isNotBlank() } ?: "{}"
    val arguments = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
    if (name == "ask_user") return questions(arguments ?: return null)
    val values = arguments?.map { (key, value) -> key to shown(value) } ?: listOf("arguments" to raw)
    return Ask.Permission(name, values)
}

private fun shown(value: JsonElement) = value.text() ?: value.toString()

/** Null when one of them cannot be answered. */
private fun questions(arguments: JsonObject): Ask.Questions? {
    val other = arguments["allow_other"].flag() ?: true
    val list = arguments["questions"].items().map { item ->
        val question = item.obj()
        Question(
            id = question.string("id") ?: return null,
            header = question.string("header").orEmpty(),
            text = question.string("question") ?: return null,
            options = question["options"].items().map {
                val option = it.obj()
                Option(option.string("label") ?: return null, option.string("description").orEmpty())
            },
            other = question["allow_other"].flag() ?: other,
        )
    }
    return if (list.isEmpty()) null else Ask.Questions(list)
}

package relay.webui

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import relay.account.string

/** What an Open WebUI chat stopped for: a permission or questions. Reads the chat, asks nothing. */
class WaitingRequest(val chatId: String, val messageId: String, val callId: String, val ask: Ask) {
    /** What identifies the request: a provider may reuse a call id from one message to the next. */
    val key get() = Triple(chatId, messageId, callId)
}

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

/**
 * The request that waits in the chat, or null. The current branch is searched first, newest first,
 * then the other messages, last first.
 */
fun pendingRequest(chatId: String, chat: JsonObject): WaitingRequest? {
    val messages = chatMessages(chat)
    val current = branch(chat).asReversed().mapNotNull { it.string("id") }
    val owner = chat.string("user_id")
    for (messageId in (current + messages.keys.reversed()).distinct()) {
        val message = messages[messageId] as? JsonObject ?: continue
        if (message.string("role") != "assistant" || message["done"].flag() == true) continue
        // In a shared chat, the server refuses an answer to another user's message.
        val author = message.string("user_id")
        if (author != null && owner != null && author != owner) continue
        waitingIn(chatId, messageId, message)?.let { return it }
    }
    return null
}

private fun waitingIn(chatId: String, messageId: String, message: JsonObject): WaitingRequest? {
    val output = message["output"].objects()
    val results = output.filter { it.string("type") == "function_call_output" }.mapNotNull { it.string("call_id") }.toSet()
    for (call in output) {
        if (call.string("type") != "function_call" || call.string("status") !in ASKING) continue
        if (call["approved"].flag() == true) continue
        val callId = call.string("call_id")?.takeIf { it.isNotEmpty() } ?: call.string("id") ?: continue
        if (callId in results) continue
        // An unreadable question cannot be answered here: the search goes on.
        return WaitingRequest(chatId, messageId, callId, ask(call) ?: continue)
    }
    return null
}

private fun ask(call: JsonObject): Ask? {
    val name = call.string("name")?.takeIf { it.isNotEmpty() } ?: "?"
    val sent = call["arguments"]?.takeUnless { it is JsonNull || it.text()?.isBlank() == true }
    val text = sent.text()
    // No arguments only when there are none: what cannot be read is shown as it is.
    val arguments = when {
        sent == null -> JsonObject(emptyMap())
        text != null -> runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject
        else -> sent as? JsonObject
    }
    if (name == "ask_user") return questions(arguments ?: return null)
    val values = arguments?.map { (key, value) -> key to shown(value) } ?: listOf("arguments" to (text ?: sent.toString()))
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

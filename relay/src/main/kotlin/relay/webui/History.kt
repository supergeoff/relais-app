package relay.webui

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import relay.account.string
import relay.call.Line

/** Reads the chats as the web page of Open WebUI does. */

enum class AnswerState { Working, Approval, Completed, Failed, Cancelled }

internal fun JsonElement?.field(name: String): JsonElement? = (this as? JsonObject)?.get(name)

internal fun JsonElement?.obj(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())

internal fun JsonElement?.items(): List<JsonElement> = (this as? JsonArray).orEmpty()

internal fun JsonElement?.objects(): List<JsonObject> = items().filterIsInstance<JsonObject>()

internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement?.flag(): Boolean? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull

/** As JavaScript reads `if (value)`. */
private fun JsonElement?.truthy(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonPrimitive -> if (isString) content.isNotEmpty() else content != "false" && content != "0"
    else -> true
}

internal fun chatMessages(chat: JsonObject): JsonObject = chat["chat"].field("history").field("messages").obj()

internal fun currentId(chat: JsonObject): String? = chat["chat"].field("history").field("currentId").text()

/** The messages from the root to [from]. */
fun branch(chat: JsonObject, from: String? = currentId(chat)): List<JsonObject> {
    val messages = chatMessages(chat)
    val seen = mutableSetOf<String>()
    val list = mutableListOf<JsonObject>()
    var id = from
    while (id != null && seen.add(id)) {
        val message = messages[id] as? JsonObject ?: break
        list += message
        id = message["parentId"].text()
    }
    return list.asReversed()
}

private val WAITING = setOf("pending", "queued", "requires_approval")
private val DROPPED = setOf("rejected", "cancelled", "failed")

/** `getBridgeTurnState`, plus `Cancelled` for a finished message that was stopped. */
fun answerState(message: JsonObject?): AnswerState {
    if (message == null) return AnswerState.Working
    if (message["error"].truthy()) return AnswerState.Failed
    val output = message["output"].objects()
    val results = output.filter { it.string("type") == "function_call_output" }.mapNotNull { it.string("call_id") }.toSet()
    val pending = output.filter {
        it.string("type") == "function_call" &&
            (it.string("call_id") ?: it.string("id")) !in results &&
            it.string("status") !in DROPPED
    }
    return when {
        pending.any { it.string("status") in WAITING || it.string("name") == "ask_user" } -> AnswerState.Approval
        // A stopped call stays without result, so this comes before the pending calls.
        // A text cut by the length limit is "incomplete" too: only a tool call tells a stop.
        message["done"].flag() == true &&
            output.any { it.string("type") == "function_call" && it.string("status") == "incomplete" } -> AnswerState.Cancelled
        pending.isNotEmpty() || message["done"].flag() != true -> AnswerState.Working
        else -> AnswerState.Completed
    }
}

private val DETAILS = Regex("<details[^>]*>[\\s\\S]*?</details>", RegexOption.IGNORE_CASE)

/** The answer without its reasoning and its tool calls. */
fun visibleText(message: JsonObject?): String {
    val output = message?.get("output").objects()
        .filter { it.string("type") == "message" }
        .map { item -> item["content"].objects().joinToString("") { it.string("text").orEmpty() } }
        .filter { it.isNotBlank() }
        .joinToString("\n")
    return output.ifEmpty { message?.string("content").orEmpty().replace(DETAILS, "").trim() }
}

private const val MAX_LINES = 100
private const val MAX_LINE = 32_000
private const val MAX_TOTAL = 64_000

/** What the voice knows of the conversation: the labels and the bounds of the page. */
fun voiceContext(branch: List<JsonObject>): List<Line> {
    var budget = MAX_TOTAL
    return branch.takeLast(MAX_LINES).asReversed().mapNotNull { message ->
        val role = message.string("role")
        if ((role != "user" && role != "assistant") || budget <= 0) return@mapNotNull null
        val content = line(role, message).take(minOf(MAX_LINE, budget))
        budget -= content.length
        content.takeIf { it.isNotEmpty() }?.let { Line(role, it) }
    }.asReversed()
}

private fun line(role: String, message: JsonObject): String {
    val content = visibleText(message)
    if (role != "assistant") return content
    val voice = message["meta"].field("voice") as? JsonObject
    val spoken = voice != null && message["model"] == voice["model"] && message["output"].items().isEmpty()
    val speech = if (spoken) {
        ""
    } else {
        voice?.get("speech").objects().mapNotNull { it.string("transcript")?.takeIf(String::isNotEmpty) }.joinToString("\n")
    }
    val state = answerState(message)
    // The page has no state of its own for a stopped message: it reads as completed.
    val label = if (state == AnswerState.Cancelled) "completed" else state.name.lowercase()
    val source = if (spoken) "Historical voice transcript, not current task status" else "Chat model"
    val head = "[$source; message_id=${message.string("id")}; state=$label]\n${if (label == "completed") content else ""}"
    return if (speech.isEmpty()) head else "$head\n[Historical voice transcript, not current task status]\n$speech"
}

/** Several answers side by side, which the relay does not do. Known before writing a question. */
fun hasSeveralModels(chat: JsonObject): Boolean =
    chat["chat"].field("models").items().count { !it.text().isNullOrBlank() } > 1

/**
 * The answers of the assistant that are still expected. Without any run, only one that waits for an
 * approval still is: the others are dead. With runs, those of these runs are, when the messages say so.
 */
internal fun expectedAnswers(chat: JsonObject): Set<String> {
    val runs = chat["run_ids"].items().mapNotNull { it.text() }.toSet()
    val open = chatMessages(chat).mapNotNull { (id, value) ->
        val message = value as? JsonObject ?: return@mapNotNull null
        if (message.string("role") != "assistant" || message["done"].flag() == true) null else id to message
    }
    val approvals = open.filter { answerState(it.second) == AnswerState.Approval }.map { it.first }
    if (runs.isEmpty()) return approvals.toSet()
    // Else, as `has_active_response` of the server: only an explicitly open reply that no run names.
    val running = open.filter { it.second["meta"].field("run_id").text() in runs }
        .ifEmpty { open.filter { it.second["done"].flag() == false && it.second["meta"].field("run_id").text() == null } }
    return (running.map { it.first } + approvals).toSet()
}

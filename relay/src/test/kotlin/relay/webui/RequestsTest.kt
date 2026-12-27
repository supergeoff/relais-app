package relay.webui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

private fun call(id: String, status: String, arguments: String = "{}", name: String = "send_mail") =
    """{"type":"function_call","call_id":"$id","name":"$name","status":"$status",
        "arguments":${JsonPrimitive(arguments)}}"""

private fun result(id: String) = """{"type":"function_call_output","call_id":"$id","output":[]}"""

private fun pending(vararg output: String, done: Boolean = false) = pendingRequest(
    "chat",
    Json.parseToJsonElement(
        """{"chat":{"history":{"currentId":"m","messages":{"m":{"id":"m","role":"assistant","done":$done,
            "output":[${output.joinToString()}]}}}}}""",
    ).jsonObject,
)

private const val QUESTIONS = """{"allow_other":true,"questions":[
    {"id":"q1","header":"Secret header","question":"Secret question","allow_other":false,"options":[
        {"label":"Train","description":"Secret train"},{"label":"Car","description":"Secret car"},
        {"label":"Bus","description":"Secret bus"}]},
    {"id":"q2","header":"When","question":"Which day?","options":[
        {"label":"Today","description":"Now"},{"label":"Later","description":"Not now"}]}]}"""

class RequestsTest {
    @Test
    fun reads_a_question() {
        val request = pending(call("c", "pending", QUESTIONS, "ask_user"))!!
        assertEquals(listOf("chat", "m", "c"), listOf(request.chatId, request.messageId, request.callId))
        val questions = assertIs<Ask.Questions>(request.ask).list
        assertEquals(listOf("q1", "q2"), questions.map { it.id })
        assertEquals("Secret header", questions[0].header)
        assertEquals("Secret question", questions[0].text)
        assertEquals(listOf("Train", "Car", "Bus"), questions[0].options.map { it.label })
        assertEquals("Secret car", questions[0].options[1].description)
        // The question's own `allow_other` wins over the one of the request.
        assertEquals(listOf(false, true), questions.map { it.other })
    }

    @Test
    fun reads_a_permission() {
        val request = pending(call("c", "requires_approval", """{"to":"a","body":{"x":1}}"""))!!
        val permission = assertIs<Ask.Permission>(request.ask)
        assertEquals("send_mail", permission.tool)
        assertEquals(listOf("to" to "a", "body" to """{"x":1}"""), permission.arguments)
    }

    @Test
    fun reads_only_the_call_that_waits() {
        val request = pending(call("a", "pending"), result("a"), call("b", "pending"), call("c", "queued"))
        assertEquals("b", request?.callId)
        assertNull(pending(call("c", "queued"), call("d", "approved")))
        // Without `call_id`, the id of the item stands for it.
        val old = """{"type":"function_call","id":"i","name":"n","status":"pending","arguments":"{}"}"""
        assertEquals("i", pending(old)?.callId)
    }

    @Test
    fun reads_nothing_in_a_finished_chat() {
        assertNull(pending(call("c", "pending"), done = true))
        assertNull(pending(call("c", "completed"), result("c")))
        assertNull(pendingRequest("chat", Json.parseToJsonElement("{}").jsonObject))
    }

    @Test
    fun keeps_unreadable_arguments() {
        val permission = assertIs<Ask.Permission>(pending(call("c", "pending", "{broken"))?.ask)
        assertEquals(listOf("arguments" to "{broken"), permission.arguments)
        assertNull(pending(call("c", "pending", "{broken", "ask_user")))
        assertNull(pending(call("c", "pending", """{"questions":[]}""", "ask_user")))
    }

    @Test
    fun texts_stay_out_of_the_logs() {
        val request = pending(call("c", "pending", QUESTIONS, "ask_user"))!!
        val question = (request.ask as Ask.Questions).list.first()
        val logged = "$request $question ${Answer.Other("Secret answer")}"
        assertFalse("Secret" in logged)
    }
}

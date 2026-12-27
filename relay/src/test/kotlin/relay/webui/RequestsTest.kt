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

private fun message(id: String, parent: String?, vararg output: String, more: String = "") =
    """"$id":{"id":"$id","parentId":${parent?.let { "\"$it\"" }},"role":"assistant",$more"output":[${output.joinToString()}]}"""

private fun read(current: String, vararg messages: String, owner: String = "") = pendingRequest(
    "chat",
    Json.parseToJsonElement(
        """{$owner"chat":{"history":{"currentId":"$current","messages":{${messages.joinToString()}}}}}""",
    ).jsonObject,
)

/** A permission whose arguments are written as [arguments], a JSON value; none when null. */
private fun shownArguments(arguments: String?): List<Pair<String, String>> {
    val field = arguments?.let { ""","arguments":$it""" }.orEmpty()
    val call = """{"type":"function_call","call_id":"c","name":"n","status":"pending"$field}"""
    return (pending(call)!!.ask as Ask.Permission).arguments
}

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

    @Test
    fun shows_arguments_that_are_not_text() {
        assertEquals(listOf("to" to "a", "body" to """{"x":1}"""), shownArguments("""{"to":"a","body":{"x":1}}"""))
        assertEquals(listOf("arguments" to """["rm","-rf"]"""), shownArguments("""["rm","-rf"]"""))
        assertEquals(listOf("arguments" to "7"), shownArguments("7"))
        assertEquals(listOf("arguments" to "[1]"), shownArguments("\"[1]\""))
        assertEquals(emptyList(), shownArguments(null))
        assertEquals(emptyList(), shownArguments("null"))
        assertEquals(emptyList(), shownArguments("\" \""))
    }

    @Test
    fun reads_a_question_given_as_an_object() {
        val call = """{"type":"function_call","call_id":"c","name":"ask_user","status":"pending","arguments":$QUESTIONS}"""
        assertEquals(2, assertIs<Ask.Questions>(pending(call)?.ask).list.size)
    }

    @Test
    fun the_current_branch_selects_between_siblings() {
        val messages = arrayOf(
            message("r", null),
            message("a", "r", call("ca", "pending")),
            message("b", "r", call("cb", "pending")),
        )
        assertEquals("a", read("a", *messages)?.messageId)
        assertEquals("b", read("b", *messages)?.messageId)
    }

    @Test
    fun the_newest_of_the_current_branch_wins() {
        val old = message("a", null, call("ca", "pending"))
        val new = message("b", "a", call("cb", "pending"))
        assertEquals("b", read("b", old, new)?.messageId)
        assertEquals("b", read("b", new, old)?.messageId)
    }

    @Test
    fun a_message_outside_the_current_branch_is_found() {
        val current = message("r", null)
        val first = message("a", "r", call("ca", "pending"))
        val last = message("b", "r", call("cb", "pending"))
        assertEquals("a", read("r", current, first)?.messageId)
        assertEquals("b", read("r", current, first, last)?.messageId)
    }

    @Test
    fun another_users_message_is_skipped() {
        val mine = message("a", null, call("ca", "pending"), more = """"user_id":"me",""")
        val theirs = message("b", "a", call("cb", "pending"), more = """"user_id":"other",""")
        assertEquals("a", read("b", mine, theirs, owner = """"user_id":"me",""")?.messageId)
        // Without both names, nothing tells them apart.
        assertEquals("b", read("b", mine, theirs)?.messageId)
        val unnamed = message("c", "b", call("cc", "pending"))
        assertEquals("c", read("c", mine, theirs, unnamed, owner = """"user_id":"me",""")?.messageId)
    }

    @Test
    fun an_unreadable_question_hides_nothing() {
        val broken = call("q", "pending", "{broken", "ask_user")
        assertEquals("c", pending(broken, call("c", "pending"))?.callId)
        val readable = message("a", null, call("ca", "pending"))
        assertEquals("a", read("b", readable, message("b", "a", broken))?.messageId)
    }

    @Test
    fun an_approved_call_is_not_waiting() {
        val approved = """{"type":"function_call","call_id":"a","name":"n","status":"pending","approved":true}"""
        assertNull(pending(approved))
        // A message without `done` is searched.
        assertEquals("c", read("m", message("m", null, approved, call("c", "pending")))?.callId)
    }

    @Test
    fun a_permission_stays_out_of_the_logs() {
        val request = pending(call("c", "pending", """{"Secret key":"Secret value"}"""))!!
        assertFalse("Secret" in "$request ${request.ask}")
    }

    @Test
    fun keeps_a_call_without_name_or_call_id_visible() {
        val call = """{"type":"function_call","call_id":"","id":"i","status":"pending"}"""
        val request = pending(call)!!
        assertEquals("i", request.callId)
        assertEquals("?", (request.ask as Ask.Permission).tool)
    }
}

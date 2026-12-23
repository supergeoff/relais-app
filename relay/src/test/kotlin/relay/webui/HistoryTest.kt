package relay.webui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import relay.account.string
import relay.call.Line

private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject

private fun call(status: String, name: String = "search") =
    """{"type":"function_call","call_id":"c1","name":"$name","status":"$status"}"""

private const val RESULT = """{"type":"function_call_output","call_id":"c1","output":[{"type":"input_text","text":"tool"}]}"""

private fun state(fields: String) = answerState(obj("""{"role":"assistant",$fields}"""))

class HistoryTest {
    @Test
    fun aMissingMessageIsStillWorking() = assertEquals(AnswerState.Working, answerState(null))

    @Test
    fun anErrorFails() = assertEquals(AnswerState.Failed, state(""""done":true,"error":{"content":"x"}"""))

    @Test
    fun aPendingCallThatNeedsAPersonAsksForApproval() {
        listOf("pending", "queued", "requires_approval").forEach {
            assertEquals(AnswerState.Approval, state(""""done":false,"output":[${call(it)}]"""), it)
        }
        assertEquals(AnswerState.Approval, state(""""done":false,"output":[${call("completed", "ask_user")}]"""))
    }

    @Test
    fun aRunningCallOrAnOpenMessageIsWorking() {
        assertEquals(AnswerState.Working, state(""""done":true,"output":[${call("in_progress")}]"""))
        assertEquals(AnswerState.Working, state(""""done":false,"content":"a""""))
        assertEquals(AnswerState.Working, state(""""content":"a""""))
    }

    @Test
    fun anAnsweredOrRejectedCallDoesNotHoldTheMessage() {
        assertEquals(AnswerState.Completed, state(""""done":true,"output":[${call("completed")},$RESULT]"""))
        listOf("rejected", "cancelled", "failed").forEach {
            assertEquals(AnswerState.Completed, state(""""done":true,"output":[${call(it)}]"""), it)
        }
    }

    @Test
    fun aFinishedMessageWithAnIncompleteToolCallIsCancelled() {
        assertEquals(AnswerState.Cancelled, state(""""done":true,"output":[${call("incomplete")},$RESULT]"""))
    }

    @Test
    fun aTextCutByTheLengthLimitIsCompleted() {
        assertEquals(
            AnswerState.Completed,
            state(""""done":true,"output":[{"type":"message","status":"incomplete","content":[]}]"""),
        )
    }

    @Test
    fun withRunsThatNoMessageNamesOnlyAnExplicitlyOpenAnswerWithoutRunIsExpected() {
        fun message(id: String, fields: String) = """"$id":{"role":"assistant"$fields}"""
        val messages = listOf(
            message("dead", ""","done":false,"meta":{"run_id":"old"}"""),
            message("silent", ""),
            message("live", ""","done":false"""),
        ).joinToString()
        val chat = obj("""{"run_ids":["r1"],"chat":{"history":{"messages":{$messages}}}}""")
        assertEquals(setOf("live"), expectedAnswers(chat))
    }

    @Test
    fun aChatWithSeveralModelsIsKnownBeforeAnyWriting() {
        assertTrue(hasSeveralModels(obj("""{"chat":{"models":["a","b"]}}""")))
        assertTrue(hasSeveralModels(obj("""{"chat":{"models":["a","a"]}}""")))
        assertFalse(hasSeveralModels(obj("""{"chat":{"models":["a",""]}}""")))
        assertFalse(hasSeveralModels(obj("""{"chat":{}}""")))
    }

    @Test
    fun theVisibleTextComesFromTheOutputMessages() {
        val message = obj(
            """{"content":"ignored","output":[
            {"type":"reasoning","content":[{"type":"output_text","text":"thought"}]},
            {"type":"message","content":[{"type":"output_text","text":"One "},{"type":"output_text","text":"two."}]},
            ${call("completed")},$RESULT,
            {"type":"message","content":[{"type":"output_text","text":"  "}]},
            {"type":"message","content":[{"type":"output_text","text":"Three."}]}]}""",
        )
        assertEquals("One two.\nThree.", visibleText(message))
    }

    @Test
    fun theVisibleTextOfAContentMessageHidesTheDetailsBlocks() {
        val message = obj("""{"content":"<details type=\"reasoning\">\n<summary>s</summary>\nsecret\n</details>\nHello.\n<DETAILS>x</DETAILS> "}""")
        assertEquals("Hello.", visibleText(message))
        assertEquals("", visibleText(obj("{}")))
    }

    @Test
    fun theBranchRunsFromTheRootToTheCurrentMessageAndStopsOnACycle() {
        val chat = obj(
            """{"chat":{"history":{"currentId":"c","messages":{
            "a":{"id":"a","parentId":null},"b":{"id":"b","parentId":"a"},
            "c":{"id":"c","parentId":"b"},"other":{"id":"other","parentId":"a"}}}}}""",
        )
        assertEquals(listOf("a", "b", "c"), branch(chat).map { it.string("id") })
        assertEquals(listOf("a", "other"), branch(chat, "other").map { it.string("id") })
        val loop = obj("""{"chat":{"history":{"currentId":"a","messages":{"a":{"id":"a","parentId":"b"},"b":{"id":"b","parentId":"a"}}}}}""")
        assertEquals(listOf("b", "a"), branch(loop).map { it.string("id") })
        assertEquals(emptyList(), branch(obj("""{"chat":{}}""")))
    }

    @Test
    fun theVoiceContextCarriesTheSameLabelsAsThePage() {
        val lines = voiceContext(
            listOf(
                obj("""{"id":"s","role":"system","content":"hidden"}"""),
                obj("""{"id":"u","role":"user","content":"Question","meta":{"voice":{"model":"rt"}}}"""),
                obj("""{"id":"m1","role":"assistant","model":"rt","content":"Spoken","done":true,"meta":{"voice":{"model":"rt","speech":[{"transcript":"Spoken"}]}}}"""),
                obj("""{"id":"m2","role":"assistant","model":"chat","content":"Written","done":true,"meta":{"voice":{"model":"rt","speech":[{"item_id":"1","transcript":"Said"},{"item_id":"2","transcript":""}]}}}"""),
                obj("""{"id":"m3","role":"assistant","model":"chat","content":"Partial","done":false}"""),
            ),
        )
        assertEquals(
            listOf(
                Line("user", "Question"),
                Line("assistant", "[Historical voice transcript, not current task status; message_id=m1; state=completed]\nSpoken"),
                Line(
                    "assistant",
                    "[Chat model; message_id=m2; state=completed]\nWritten\n[Historical voice transcript, not current task status]\nSaid",
                ),
                Line("assistant", "[Chat model; message_id=m3; state=working]\n"),
            ),
            lines,
        )
    }

    @Test
    fun theVoiceContextIsBounded() {
        val many = (1..150).map { obj("""{"role":"user","content":"$it"}""") }
        assertEquals((51..150).map { "$it" }, voiceContext(many).map { it.content })

        val long = (1..3).map { obj("""{"role":"user","content":"${"$it".repeat(40_000)}"}""") }
        val kept = voiceContext(long)
        assertEquals(listOf(32_000, 32_000), kept.map { it.content.length })
        assertEquals('2', kept.first().content.first())
    }
}

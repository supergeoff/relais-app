package relay.webui

import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import relay.account.MemoryStore
import relay.account.ServerError
import relay.account.ServerUnreachable
import relay.account.Session
import relay.account.Stored
import relay.account.lost
import relay.account.reply

private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

private const val VOICE = """{"call_id":"call","input_item_id":"item","model":"rt"}"""

private fun chat(current: String, messages: String, runs: String = "[]", more: String = "") =
    """{"id":"c1","title":"New Chat","run_ids":$runs,"chat":{$more"history":{"currentId":"$current","messages":{$messages}}}}"""

private const val QUESTION = """"q":{"id":"q","parentId":null,"childrenIds":["a"],"role":"user","content":"Why?"}"""

private fun answer(fields: String) = """"a":{"id":"a","parentId":"q","role":"assistant",$fields}"""

/** An answer with a tool call and its result in `output`. */
private val TOOLS = """"output":[{"type":"function_call","call_id":"t","name":"search","status":"completed"},
    {"type":"function_call_output","call_id":"t","output":[{"type":"input_text","text":"result"}]},
    {"type":"message","content":[{"type":"output_text","text":"Because."}]}]"""

private fun running(text: String) = chat("a", "$QUESTION,${answer(""""done":false,"content":"$text"""")}", """["r1"]""")

private fun done(text: String) = chat("a", "$QUESTION,${answer(""""done":true,"content":"$text"""")}")

@OptIn(ExperimentalCoroutinesApi::class)
class WebUiTest {
    private val server = MockWebServer()

    /** "METHOD /path" to the replies in order; the last one stays. */
    private val replies = mutableMapOf<String, ArrayDeque<MockResponse>>()
    private val asked = mutableListOf<String>()
    private val bodies = mutableMapOf<String, MutableList<JsonObject>>()
    private var offline: () -> Boolean = { false }
    /** Requests whose connection is refused: they never leave. */
    private var refused: (okhttp3.Request) -> Boolean = { false }
    private var ids = 0

    @BeforeTest
    fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val key = "${request.method} ${request.target}"
                asked += key
                assertEquals("Bearer access", request.headers["Authorization"])
                request.body?.utf8()?.takeIf { it.isNotEmpty() }?.let { bodies.getOrPut(key) { mutableListOf() } += json(it) }
                val queue = replies[key] ?: return reply("""{"detail":"missing"}""", 404)
                return if (queue.size > 1) queue.removeFirst() else queue.first()
            }
        }
        server.start()
    }

    @AfterTest
    fun stop() = server.close()

    private fun on(key: String, vararg body: String) {
        replies[key] = ArrayDeque(body.map { reply(it) })
    }

    private fun body(key: String) = bodies.getValue(key).last()

    private fun test(block: suspend TestScope.(WebUi) -> Unit) = runTest {
        val clock = object : Clock() {
            override fun instant(): Instant = Instant.ofEpochMilli(1_000_000_000 + testScheduler.currentTime)
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        val http = OkHttpClient.Builder()
            .addInterceptor {
                if (refused(it.request())) throw java.net.ConnectException("host.example")
                if (offline()) throw IOException("host.example") else it.proceed(it.request())
            }
            .build()
        val address = server.url("/").toString().trimEnd('/')
        val store = MemoryStore(Stored(address, "s", "access", 4_102_444_800, "refresh"))
        block(WebUi(Session(store, http, clock), http, clock, { "id${++ids}" }, StandardTestDispatcher(testScheduler)))
    }

    private fun account(
        ui: String = "{}",
        model: String = """{"id":"m","name":"Model M"}""",
        features: String = "{}",
        config: String = "",
        user: String = """{"name":"Ann","email":"ann@example.org","role":"user","permissions":{}}""",
    ) {
        on("GET /api/models", """{"data":[$model]}""")
        on("GET /api/v1/users/user/settings", """{"ui":$ui}""")
        on("GET /api/config", """{"features":$features$config}""")
        on("GET /api/v1/auths/", user)
    }

    private fun variables() = """{"{{USER_NAME}}":"Ann","{{USER_EMAIL}}":"ann@example.org","{{USER_LOCATION}}":"Unknown",
        "{{CURRENT_DATETIME}}":"1970-01-12 13:46:40","{{CURRENT_DATE}}":"1970-01-12","{{CURRENT_TIME}}":"13:46:40",
        "{{CURRENT_WEEKDAY}}":"Monday","{{CURRENT_TIMEZONE}}":"Z","{{USER_LANGUAGE}}":"${Locale.getDefault().toLanguageTag()}"}"""

    @Test
    fun aRequestCarriesTheDefaultsOfTheModelAndTheAccount() = test { web ->
        account(
            ui = """{"system":"Be brief.","params":{"temperature":0.5,"stop":"END, STOP"},"tools":["unused"],"autoFollowUps":false,"webSearch":"always"}""",
            model = """{"id":"m","name":"Model M","filters":[{"id":"f1"}],"info":{"meta":{"toolIds":["t1","gone","server:x"],
                "skillIds":["s1","off"],"defaultFilterIds":["f1","nofilter"],"defaultFeatureIds":["image_generation","code_interpreter"],
                "imageModelId":"img"}}}""",
            features = """{"enable_tools":true,"enable_tool_servers":true,"enable_functions":true,"enable_web_search":true,
                "enable_image_generation":true,"enable_code_interpreter":true,"enable_memories":true}""",
            user = """{"name":"Ann","email":"ann@example.org","role":"user",
                "permissions":{"features":{"web_search":true,"image_generation":true,"code_interpreter":false}}}""",
        )
        on("GET /api/v1/tools/", """[{"id":"t1"},{"id":"server:x"}]""")
        on("GET /api/v1/skills/", """[{"id":"s1","is_active":true},{"id":"off","is_active":false}]""")
        val question = """{"id":"q","parentId":null,"childrenIds":[],"role":"user","content":"Why?"}"""
        on("GET /api/v1/chats/c1", chat("q", """"q":$question""", more = """"models":["m"],"machine_id":"box","""))
        on("POST /api/chat/completions", """{"status":true,"chat_id":"c1","run_ids":["r1"]}""")

        assertEquals(Asked("c1", "id2"), web.ask("c1", "q"))
        val expected = """{"stream":true,"model":"m","messages":[{"role":"system","content":"Be brief."}],
            "params":{"temperature":0.5,"stop":["END","STOP"],"model_controls":{}},
            "filter_ids":["f1"],"tool_ids":["t1","server:x"],"skill_ids":["s1"],"machine_id":"box",
            "features":{"voice":true,"image_generation":{"model":"img"},"video_generation":false,"code_interpreter":false,
                "web_search":true,"memory":true},
            "variables":${variables()},"session_id":"id1","chat_id":"c1","id":"id2",
            "message_ids":[{"model_id":"m","message_id":"id2","modelIdx":0}],"parent_id":null,
            "user_message":{"id":"q","parentId":null,"childrenIds":[],"role":"user","content":"Why?","models":["m"]},
            "background_tasks":{"title_generation":true,"tags_generation":true,"follow_up_generation":false}}"""
        assertEquals(json(expected), body("POST /api/chat/completions"))
    }

    @Test
    fun aLaterRequestKeepsTheModelOfTheChatAndAsksForNoTitle() = test { web ->
        account(model = """{"id":"other"},{"id":"m","name":"Model M"}""")
        val history = """$QUESTION,${answer(""""done":true,$TOOLS""")},
            "q2":{"id":"q2","parentId":"a","childrenIds":[],"role":"user","content":"And?"}"""
        on("GET /api/v1/chats/c1", chat("q2", history, more = """"models":["m"],"""))
        on("POST /api/chat/completions", """{"status":true,"run_id":"r2"}""")

        assertEquals(Asked("c1", "id2"), web.ask("c1", "q2"))
        val sent = body("POST /api/chat/completions")
        assertEquals(json("""{"follow_up_generation":true}"""), sent["background_tasks"])
        assertEquals("\"m\"", sent["model"].toString())
        assertEquals("\"a\"", sent["parent_id"].toString())
        assertEquals("null", sent["machine_id"].toString())
        assertEquals("[]", sent["tool_ids"].toString())
        assertNull(sent["skill_ids"])
        assertNull(sent["messages"])
        // Without defaults that need them, the lists are not asked for.
        assertFalse(asked.any { "tools" in it || "skills" in it })
    }

    @Test
    fun anAnswerInProgressMakesTheChatBusy() = test { web ->
        account()
        val history = """$QUESTION,${answer(""""done":false""")}"""
        on("GET /api/v1/chats/c1", chat("a", history, """["r"]""", """"models":["m"],"""))
        assertEquals(Busy, web.ask("c1", "q"))
        assertFalse("POST /api/chat/completions" in asked)
    }

    @Test
    fun aRefusalKeepsItsStatusAndNoText() = test { web ->
        account()
        replies["GET /api/v1/chats/c1"] = ArrayDeque(listOf(reply("""{"detail":"secret text"}""", 401)))
        val failure = assertFailsWith<ServerError> { web.ask("c1", "q") }
        assertEquals(401, failure.status)
        assertEquals("HTTP 401", failure.message)
        offline = { true }
        val gone = assertFailsWith<ServerUnreachable> { web.chat("c1") }
        assertFalse("example" in gone.toString())
    }

    @Test
    fun aRedirectIsNotFollowed() = test { web ->
        replies["GET /api/config"] = ArrayDeque(
            listOf(MockResponse.Builder().code(302).addHeader("Location", "/elsewhere").build()),
        )
        assertEquals(302, assertFailsWith<ServerError> { web.config() }.status)
        assertEquals(listOf("GET /api/config"), asked)
    }

    @Test
    fun recentChatsIncludeThePinnedAndTheFiledOnes() = test { web ->
        val path = "GET /api/v1/chats/?page=1&limit=10&include_pinned=true&include_folders=true"
        on(path, """[{"id":"c1","title":"One","updated_at":5,"created_at":1},{"id":"c2","title":"Two","updated_at":4}]""")
        assertEquals(listOf(ChatSummary("c1", "One", 5, 0), ChatSummary("c2", "Two", 4, 0)), web.recent())
    }

    @Test
    fun recentTellsWhenAChatWasRead() = test { web ->
        val path = "GET /api/v1/chats/?page=1&limit=10&include_pinned=true&include_folders=true"
        on(path, """[{"id":"c1","title":"One","updated_at":5,"last_read_at":3},{"id":"c2","title":"Two","updated_at":4,"last_read_at":null}]""")
        assertEquals(listOf(3L, 0L), web.recent().map { it.lastReadAt })
    }

    private fun message(id: String, parent: String?, role: String, content: String, children: String = "[]", more: String = "") =
        """{"id":"$id","parentId":${parent?.let { "\"$it\"" }},"childrenIds":$children,"role":"$role","content":"$content",
            "done":true,"timestamp":1000000,"meta":{"voice":$VOICE}$more}"""

    private fun update(current: String, vararg messages: Pair<String, String>) =
        json("""{"chat":{"history":{"currentId":"$current","messages":{${messages.joinToString { "\"${it.first}\":${it.second}" }}}}}}""")

    @Test
    fun aNewQuestionFollowsTheCurrentMessageReadJustBefore() = test { web ->
        val answered = """$QUESTION,${answer(""""done":true,"content":"x"""")}"""
        on("GET /api/v1/chats/c1", chat("q", QUESTION), chat("a", answered))
        on("POST /api/v1/chats/c1", "{}")
        web.addMessage("c1", "user", "One", json(VOICE))
        assertEquals(update("id1", "id1" to message("id1", "q", "user", "One")), body("POST /api/v1/chats/c1"))
        // A message written meanwhile by the PWA.
        web.addMessage("c1", "user", "Two", json(VOICE))
        assertEquals(update("id2", "id2" to message("id2", "a", "user", "Two")), body("POST /api/v1/chats/c1"))
    }

    @Test
    fun aSpokenReplyFollowsItsQuestionAndTheAnswersAlreadyThere() = test { web ->
        val next = """{"id":"n","parentId":"a","childrenIds":[],"role":"user","content":"Next"}"""
        on("GET /api/v1/chats/c1", chat("n", """$QUESTION,${answer(""""done":true,"content":"x"""")},"n":$next"""))
        on("POST /api/v1/chats/c1", "{}")
        assertEquals("id1", web.addMessage("c1", "assistant", "Said", json(VOICE), "q"))
        val spoken = message("id1", "a", "assistant", "Said", """["n"]""", ""","model":"rt","modelName":"rt","modelIdx":0""")
        assertEquals(
            update("n", "id1" to spoken, "n" to next.replace(""""parentId":"a"""", """"parentId":"id1"""")),
            body("POST /api/v1/chats/c1"),
        )
    }

    @Test
    fun aFirstSpokenMessageCreatesTheChat() = test { web ->
        account(
            ui = """{"system":"Be brief."}""",
            model = """{"id":"m","info":{"meta":{"machineId":"box"}}}""",
            features = """{"enable_tool_servers":true}""",
        )
        on("GET /api/v1/machines/", """[{"id":"box"}]""")
        on("POST /api/v1/chats/new", """{"id":"c9"}""")
        assertEquals(Added("c9", "id1"), web.create("Why?", json(VOICE), "m"))
        val first = message("id1", null, "user", "Why?")
        assertEquals(
            json(
                """{"chat":{"title":"New Chat","models":["m"],"machine_id":"box","working_directory":"","system":"Be brief.",
                "params":{},"history":{"currentId":"id1","messages":{"id1":$first}},"messages":[$first],"files":[],"tags":[],
                "timestamp":1000000000},"folder_id":null,"variables":null,"task_id":null}""",
            ),
            body("POST /api/v1/chats/new"),
        )
    }

    @Test
    fun theVoiceIsMergedByItemBeforeItIsSent() = test { web ->
        val meta = """"meta":{"voice":{"model":"old","run_ids":["r"],"speech":[{"item_id":"1","transcript":"A"},{"item_id":"2","transcript":"B"}]}}"""
        on("GET /api/v1/chats/c1", chat("a", "$QUESTION,${answer(""""done":true,$meta""")}"))
        on("POST /api/v1/chats/c1/messages/a", "{}")
        web.saveVoice("c1", "a", json("""{"model":"rt","speech":[{"item_id":"2","transcript":"B2"},{"item_id":"3","transcript":"C"}]}"""))
        assertEquals(
            json(
                """{"voice":{"model":"rt","run_ids":["r"],"speech":[{"item_id":"1","transcript":"A"},
                {"item_id":"2","transcript":"B2"},{"item_id":"3","transcript":"C"}]}}""",
            ),
            body("POST /api/v1/chats/c1/messages/a"),
        )
        web.saveVoice("c1", "gone", json(VOICE))
        assertFalse("POST /api/v1/chats/c1/messages/gone" in asked)
    }

    @Test
    fun theFollowUpReadsEvery700MillisecondsThenEveryTwoSeconds() = test { web ->
        val times = mutableListOf<Long>()
        replies["GET /api/v1/chats/c1"] = ArrayDeque(List(50) { reply(running("Be")) } + reply(done("Because.")))
        offline = {
            times += testScheduler.currentTime
            false
        }
        val seen = web.follow("c1", "a").toList()
        assertEquals(listOf(Progress("Be", AnswerState.Working), Progress("Because.", AnswerState.Completed)), seen)
        assertEquals(700, times[1] - times[0])
        assertEquals(2000, times.last() - times[times.size - 2])
    }

    @Test
    fun aShortNetworkCutDoesNotFailTheWorkButALongOneDoes() = test { web ->
        on("GET /api/v1/chats/c1", done("Because."))
        offline = { testScheduler.currentTime < 25_000 }
        assertEquals(AnswerState.Completed, web.follow("c1", "a").toList().single().state)

        val from = testScheduler.currentTime
        offline = { true }
        assertFailsWith<ServerUnreachable> { web.follow("c1", "a").toList() }
        assertTrue(testScheduler.currentTime - from in 30_000..33_000)
    }

    @Test
    fun anUnknownChatEndsTheFollowUp() = test { web ->
        replies["GET /api/v1/chats/c1"] = ArrayDeque(listOf(reply("{}", 401)))
        assertEquals(401, assertFailsWith<ServerError> { web.follow("c1", "a").toList() }.status)
    }

    @Test
    fun anApprovalWithoutRunIsReportedAndTheFollowUpGoesOn() = test { web ->
        val waiting = """"done":false,"output":[{"type":"function_call","call_id":"t","name":"x","status":"pending"}]"""
        on(
            "GET /api/v1/chats/c1",
            chat("a", "$QUESTION,${answer(waiting)}"),
            chat("a", "$QUESTION,${answer(waiting)}"),
            chat("a", "$QUESTION,${answer(waiting)}"),
            chat("a", "$QUESTION,${answer(""""done":true,$TOOLS""")}"),
        )
        assertEquals(
            listOf(Progress("", AnswerState.Approval), Progress("Because.", AnswerState.Completed)),
            web.follow("c1", "a").toList(),
        )
    }

    @Test
    fun aWorkWithoutRunTwiceInARowFails() = test { web ->
        val stalled = chat("a", "$QUESTION,${answer(""""done":false,"content":"Be"""")}")
        on("GET /api/v1/chats/c1", stalled, running("Be"), stalled, stalled, done("never"))
        assertEquals(
            listOf(Progress("Be", AnswerState.Working), Progress("Be", AnswerState.Failed)),
            web.follow("c1", "a").toList(),
        )
        assertEquals(4, asked.size)
    }

    @Test
    fun aStopIsConfirmedAndTheStoppedAnswerIsCancelled() = test { web ->
        on("GET /api/v1/chats/c1", running("Be"), running("Be"), done("Be"))
        on("POST /api/v1/chats/c1/runs/cancel", """{"status":true}""")
        assertTrue(web.cancel("c1"))
        assertEquals(listOf(Progress("Be", AnswerState.Cancelled)), web.follow("c1", "a").toList())
    }

    @Test
    fun aStopThatIsNotConfirmedGivesUpAfter15Seconds() = test { web ->
        on("GET /api/v1/chats/c1", running("Be"))
        on("POST /api/v1/chats/c1/runs/cancel", """{"status":true}""")
        assertFalse(web.cancel("c1"))
        assertEquals(15_000, testScheduler.currentTime)
    }

    @Test
    fun aNewChatGetsATitleAndTags() = test { web ->
        on("GET /api/v1/users/user/settings", """{"ui":{}}""")
        on("POST /api/v1/system_model/title/completions", """{"choices":[{"message":{"content":"Here: {\"title\":\"Sky\"}"}}]}""")
        on("POST /api/v1/system_model/tags/completions", """{"choices":[{"message":{"content":"{\"tags\":[\"Science\"]}"}}]}""")
        on("GET /api/v1/chats/c1", done("x"))
        on("POST /api/v1/chats/c1", "{}")
        on("POST /api/v1/chats/c1/tags", "[]")
        web.title("c1", "m", "Why?")
        assertEquals(
            json("""{"model":"m","messages":[{"role":"user","content":"Why?"}],"chat_id":"c1"}"""),
            body("POST /api/v1/system_model/title/completions"),
        )
        assertEquals(json("""{"chat":{"title":"Sky"}}"""), body("POST /api/v1/chats/c1"))
        assertEquals(json("""{"name":"Science"}"""), body("POST /api/v1/chats/c1/tags"))
    }

    @Test
    fun aTitleChosenMeanwhileIsKeptAndAFailureStaysQuiet() = test { web ->
        on("GET /api/v1/users/user/settings", """{"ui":{"autoTags":false}}""")
        on("GET /api/v1/chats/c1", done("x").replace("New Chat", "Mine"))
        web.title("c1", "m", "Why?")
        assertFalse("POST /api/v1/chats/c1" in asked)
        // The title request fails: the question stands in.
        on("GET /api/v1/chats/c1", done("x"))
        on("POST /api/v1/chats/c1", "{}")
        web.title("c1", "m", "W".repeat(150))
        assertEquals(json("""{"chat":{"title":"${"W".repeat(100)}"}}"""), body("POST /api/v1/chats/c1"))
        offline = { true }
        web.title("c1", "m", "Why?")
    }

    @Test
    fun aTitleThatTakesTooLongLeavesTheQuestionAndTheTags() = test { web ->
        on("GET /api/v1/users/user/settings", """{"ui":{}}""")
        on("POST /api/v1/system_model/tags/completions", """{"choices":[{"message":{"content":"{\"tags\":[\"Science\"]}"}}]}""")
        on("GET /api/v1/chats/c1", done("x"))
        on("POST /api/v1/chats/c1", "{}")
        on("POST /api/v1/chats/c1/tags", "[]")
        refused = { "system_model/title" in it.url.encodedPath }
        web.title("c1", "m", "Why?")
        assertEquals(json("""{"chat":{"title":"Why?"}}"""), body("POST /api/v1/chats/c1"))
        assertEquals(json("""{"name":"Science"}"""), body("POST /api/v1/chats/c1/tags"))
    }

    private val completions = "POST /api/chat/completions"

    private fun posts(key: String) = asked.count { it == key }

    private fun open(runs: String = "[]", more: String = """"models":["m"],""") =
        chat("q", QUESTION, runs, more)

    private fun accepted(runs: String = """["r1"]""") =
        chat("id2", """$QUESTION,"id2":{"id":"id2","parentId":"q","role":"assistant","done":false}""", runs, """"models":["m"],""")

    @Test
    fun aRequestWhoseReplyIsLostButArrivedIsNotSentAgain() = test { web ->
        account()
        on("GET /api/v1/chats/c1", open(), accepted())
        replies[completions] = ArrayDeque(listOf(lost()))
        assertEquals(Asked("c1", "id2"), web.ask("c1", "q"))
        assertEquals(1, posts(completions))
    }

    /** Refuses the first connection to [path] only. */
    private fun refuseOnce(path: String) {
        var first = true
        refused = { it.url.encodedPath == path && first.also { _ -> first = false } }
    }

    @Test
    fun aRequestThatNeverLeftIsSentOnceMore() = test { web ->
        account()
        on("GET /api/v1/chats/c1", open())
        on(completions, """{"run_ids":["r1"]}""")
        refuseOnce("/api/chat/completions")
        assertEquals(Asked("c1", "id2"), web.ask("c1", "q"))
        assertEquals(1, posts(completions))
    }

    @Test
    fun aRequestWithoutReplyIsReadBackAndNeverSentAgain() = test { web ->
        account()
        on("GET /api/v1/chats/c1", open(), open(), open(), accepted())
        replies[completions] = ArrayDeque(listOf(lost()))
        assertEquals(Asked("c1", "id2"), web.ask("c1", "q"))
        assertEquals(1, posts(completions))
        assertEquals(5_000, testScheduler.currentTime)

        ids = 1
        on("GET /api/v1/chats/c1", open())
        replies[completions] = ArrayDeque(listOf(reply("{}", 504)))
        assertFailsWith<ServerError> { web.ask("c1", "q") }
        assertEquals(2, posts(completions))
    }

    @Test
    fun aLostRequestIsNotRepeatedWhenTheChatCannotBeRead() = test { web ->
        account()
        replies["GET /api/v1/chats/c1"] = ArrayDeque(listOf(reply(open()), lost()))
        replies[completions] = ArrayDeque(listOf(lost()))
        assertFailsWith<ServerUnreachable> { web.ask("c1", "q") }
        assertEquals(1, posts(completions))
    }

    private val added = """$QUESTION,"id1":{"id":"id1","parentId":"q","role":"user","content":"One"}"""

    @Test
    fun aLostMessageIsNeverWrittenTwice() = test { web ->
        val key = "POST /api/v1/chats/c1"
        on("GET /api/v1/chats/c1", chat("q", QUESTION), chat("id1", added))
        replies[key] = ArrayDeque(listOf(lost()))
        assertEquals("id1", web.addMessage("c1", "user", "One", json(VOICE)))
        assertEquals(1, posts(key))

        on("GET /api/v1/chats/c1", chat("q", QUESTION))
        replies[key] = ArrayDeque(listOf(lost(), reply("{}")))
        assertEquals("id2", web.addMessage("c1", "user", "Two", json(VOICE)))
        val sent = bodies.getValue(key).takeLast(2)
        assertEquals(sent[0], sent[1])
    }

    @Test
    fun aLostNewChatIsLookedForInTheRecentOnes() = test { web ->
        account()
        val key = "POST /api/v1/chats/new"
        val recent = "GET /api/v1/chats/?page=1&limit=10&include_pinned=true&include_folders=true"
        on(recent, """[{"id":"c1","title":"Old"},{"id":"c9","title":"New Chat"}]""")
        on("GET /api/v1/chats/c1", chat("q", QUESTION))
        on("GET /api/v1/chats/c9", chat("id1", """"id1":{"id":"id1","role":"user"}"""))
        replies[key] = ArrayDeque(listOf(lost()))
        assertEquals(Added("c9", "id1"), web.create("Why?", json(VOICE), "m"))
        assertEquals(1, posts(key))

        on("GET /api/v1/chats/c9", chat("q", QUESTION))
        assertFailsWith<ServerUnreachable> { web.create("Why?", json(VOICE), "m") }
        assertEquals(2, posts(key))

        on(key, """{"id":"c10"}""")
        refuseOnce("/api/v1/chats/new")
        assertEquals(Added("c10", "id3"), web.create("Why?", json(VOICE), "m"))
        assertEquals(3, posts(key))
    }

    @Test
    fun aLostVoiceIsSentOnceMoreOnlyWhenTheMessageDoesNotHoldIt() = test { web ->
        val key = "POST /api/v1/chats/c1/messages/a"
        val bare = chat("a", "$QUESTION,${answer(""""done":true""")}")
        val voiced = chat("a", "$QUESTION,${answer(""""done":true,"meta":{"voice":$VOICE,"run_id":"r"}""")}")
        on("GET /api/v1/chats/c1", bare, voiced)
        replies[key] = ArrayDeque(listOf(lost()))
        web.saveVoice("c1", "a", json(VOICE))
        assertEquals(1, posts(key))

        on("GET /api/v1/chats/c1", bare)
        replies[key] = ArrayDeque(listOf(lost(), reply("{}")))
        web.saveVoice("c1", "a", json(VOICE))
        assertEquals(3, posts(key))
    }

    private val approval = """"done":false,"output":[{"type":"function_call","call_id":"t","name":"x","status":"pending"}]"""

    @Test
    fun aDeadAnswerDoesNotMakeTheChatBusyButAnApprovalDoes() = test { web ->
        account()
        on(completions, """{"run_ids":["r1"]}""")
        val dead = chat("a", "$QUESTION,${answer(""""done":false,"content":"Be"""")}", more = """"models":["m"],""")
        on("GET /api/v1/chats/c1", dead)
        assertTrue(web.ask("c1", "q") is Asked)
        on("GET /api/v1/chats/c1", chat("a", "$QUESTION,${answer(approval)}", more = """"models":["m"],"""))
        assertEquals(Busy, web.ask("c1", "q"))
    }

    @Test
    fun aStopDoesNotWaitForADeadAnswer() = test { web ->
        val dead = """"old":{"id":"old","role":"assistant","done":false,"meta":{"run_id":"gone"}}"""
        on("POST /api/v1/chats/c1/runs/cancel", """{"status":true}""")
        on("GET /api/v1/chats/c1", chat("a", "$QUESTION,${answer(""""done":false""")},$dead"))
        assertTrue(web.cancel("c1"))

        val live = """"done":false,"meta":{"run_id":"r1"}"""
        on(
            "GET /api/v1/chats/c1",
            chat("a", "$QUESTION,${answer(live)},$dead", """["r1"]"""),
            chat("a", "$QUESTION,${answer(""""done":true""")},$dead"),
        )
        assertTrue(web.cancel("c1"))
    }

    @Test
    fun aStopWaitsUntilNoRunIsLeft() = test { web ->
        val finished = chat("a", "$QUESTION,${answer(""""done":true""")}", """["r1"]""")
        on("GET /api/v1/chats/c1", finished, finished, finished, done("x"))
        on("POST /api/v1/chats/c1/runs/cancel", """{"status":true}""")
        assertTrue(web.cancel("c1"))
        assertEquals(1_000, testScheduler.currentTime)
    }

    @Test
    fun aRefusedStopDoesNotMarkTheAnswerAsStopped() = test { web ->
        on("GET /api/v1/chats/c1", running("Be"), done("Because."))
        assertFalse(web.cancel("c1"))
        assertEquals(AnswerState.Completed, web.follow("c1", "a").toList().single().state)
    }

    @Test
    fun aRefusalEndsTheFollowUpAtOnce() = test { web ->
        replies["GET /api/v1/chats/c1"] = ArrayDeque(listOf(reply("{}", 403)))
        assertFailsWith<ServerError> { web.follow("c1", "a").toList() }
        assertEquals(0, testScheduler.currentTime)
        assertEquals(1, asked.size)
    }

    @Test
    fun aChatWithSeveralModelsIsNotAsked() = test { web ->
        on("GET /api/v1/chats/c1", open(more = """"models":["m","n"],"""))
        assertEquals(Unsupported, web.ask("c1", "q"))
        assertEquals(listOf("GET /api/v1/chats/c1"), asked)
    }

    private suspend fun TestScope.sent(web: WebUi, more: String = """"models":["m"],""", question: String = QUESTION): JsonObject {
        on("GET /api/v1/chats/c1", chat("q", question, more = more))
        on(completions, """{"run_ids":["r1"]}""")
        web.ask("c1", "q")
        return body(completions)
    }

    @Test
    fun theSystemPromptOfTheChatObjectIsNotSent() = test { web ->
        account(ui = """{"system":"Account."}""")
        val messages = sent(web, """"models":["m"],"system":"Old.",""").getValue("messages")
        assertEquals("""[{"role":"system","content":"Account."}]""", messages.toString())
    }

    private val interpreter = """{"id":"m","info":{"meta":{"defaultFeatureIds":["code_interpreter"]}}}"""
    private val admin = """{"name":"Ann","role":"admin"}"""

    private fun interpreted(web: JsonObject) = web.getValue("features").jsonObject.getValue("code_interpreter").toString()

    @Test
    fun theInterpreterRunsOnlyOnTheServerSideWithoutMachine() = test { web ->
        val features = """{"enable_code_interpreter":true,"enable_tool_servers":true}"""
        account(model = interpreter, features = features, user = admin, config = ""","code":{"interpreter_engine":"jupyter"}""")
        assertEquals("true", interpreted(sent(web)))
        assertEquals("false", interpreted(sent(web, """"models":["m"],"machine_id":"box",""")))
        on("GET /api/config", """{"features":$features,"code":{"interpreter_engine":"pyodide"}}""")
        assertEquals("false", interpreted(sent(web)))
    }

    @Test
    fun theMachineIsLeftOutWithoutToolServersOrTerminal() = test { web ->
        val more = """"models":["m"],"machine_id":"box","""
        account()
        assertEquals("null", sent(web, more)["machine_id"].toString())
        account(model = """{"id":"m","info":{"meta":{"capabilities":{"terminal":false}}}}""", features = """{"enable_tool_servers":true}""")
        assertEquals("null", sent(web, more)["machine_id"].toString())
    }

    @Test
    fun aModelWithoutTerminalGetsNoMachineAtCreation() = test { web ->
        account(
            model = """{"id":"m","info":{"meta":{"machineId":"box","capabilities":{"terminal":false}}}}""",
            features = """{"enable_tool_servers":true}""",
        )
        on("GET /api/v1/machines/", """[{"id":"box"}]""")
        on("POST /api/v1/chats/new", """{"id":"c9"}""")
        web.create("Why?", json(VOICE), "m")
        assertEquals("null", body("POST /api/v1/chats/new").getValue("chat").jsonObject["machine_id"].toString())
    }

    @Test
    fun attachmentsWithoutIdAndSvgImagesAreKeptAsThePageDoes() = test { web ->
        account()
        val page = """{"type":"web","name":"page"}"""
        val svg = """{"type":"file","id":"s","content_type":"image/svg+xml; charset=utf-8"}"""
        val png = """{"type":"file","id":"p","content_type":"image/png"}"""
        val question = """"q":{"id":"q","role":"user","content":"Why?","files":[$page,$svg,$png]}"""
        val files = sent(web, """"models":["m"],"files":[{"type":"collection","name":"c"}],""", question).getValue("files")
        assertEquals(json("""{"f":[{"type":"collection","name":"c"},$svg]}""").getValue("f"), files)
    }

    private val resolveKey = "POST /api/v1/chats/c1/messages/m1/resolve"

    private fun waitingQuestion() =
        WaitingRequest("c1", "m1", "c", Ask.Questions(emptyList()))

    @Test
    fun resolves_a_question() = test { web ->
        on(resolveKey, "{}")
        val train = Option("Train", "Départ 10 h 46")
        val answers = Reply.Answers(mapOf("q1" to Answer.Choice(0, train), "q2" to Answer.Other("Plutôt samedi")))
        assertTrue(web.resolve(waitingQuestion(), answers))
        val expected = """{"call_id":"c","action":"answer","answers":{
            "q1":{"type":"option","option_index":0,"label":"Train","description":"Départ 10 h 46"},
            "q2":{"type":"other","text":"Plutôt samedi"}}}"""
        assertEquals(json(expected), body(resolveKey))
    }

    @Test
    fun resolves_a_permission() = test { web ->
        on(resolveKey, "{}")
        val request = WaitingRequest("c1", "m1", "c", Ask.Permission("echo", emptyList()))
        assertTrue(web.resolve(request, Reply.Approve))
        assertEquals(json("""{"call_id":"c","action":"approve"}"""), body(resolveKey))
        assertTrue(web.resolve(request, Reply.Reject))
        assertEquals(json("""{"call_id":"c","action":"reject"}"""), body(resolveKey))
    }

    @Test
    fun an_already_handled_request_is_not_an_error() = test { web ->
        replies[resolveKey] = ArrayDeque(listOf(reply("""{"detail":"resolved"}""", 409)))
        assertFalse(web.resolve(waitingQuestion(), Reply.Approve))
        replies[resolveKey] = ArrayDeque(listOf(reply("{}", 500)))
        assertEquals(500, assertFailsWith<ServerError> { web.resolve(waitingQuestion(), Reply.Approve) }.status)
    }

    @Test
    fun a_lost_reply_is_not_sent_twice() = test { web ->
        replies[resolveKey] = ArrayDeque(listOf(lost(), reply("{}")))
        assertFailsWith<ServerUnreachable> { web.resolve(waitingQuestion(), Reply.Approve) }
        assertEquals(listOf(resolveKey), asked)
    }

    @Test
    fun lists_the_waiting_chats() = test { web ->
        on("GET /api/v1/activity/waiting?limit=50", """{"items":[{"id":"c2","title":"Two"},{"id":"c1"}],"more":false}""")
        assertEquals(listOf("c2", "c1"), web.waiting())
    }
}

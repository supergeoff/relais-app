@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package relay

import java.io.IOException
import java.time.Instant
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import relay.account.FakeClock
import relay.account.MemoryStore
import relay.account.Session
import relay.account.SessionExpired
import relay.account.Stored
import relay.link.AlertAsk
import relay.link.AlertKind
import relay.link.FromPhone
import relay.link.Outcome
import relay.link.ToPhone
import relay.webui.Change
import relay.webui.FakeWebUi
import relay.webui.LiveEvent
import relay.webui.WebUi

private fun call(id: String, name: String, arguments: String) =
    """{"type":"function_call","call_id":"$id","name":"$name","status":"pending","arguments":${JsonPrimitive(arguments)}}"""

private fun permission(id: String = "c", arguments: String = """{"to":"a"}""") = call(id, "send_mail", arguments)

private fun question(id: String, text: String, other: Boolean, vararg labels: String) =
    """{"id":"$id","question":"$text","allow_other":$other,"options":[${labels.joinToString { """{"label":"$it"}""" }}]}"""

private fun questions(vararg list: String, id: String = "q") =
    call(id, "ask_user", """{"questions":[${list.joinToString()}]}""")

/** What [FakeClock] says. */
private const val NOW = 1_000_000L

private val THREE = questions(
    question("q1", "How?", false, "Train", "Car"),
    question("q2", "When?", false, "Today", "Later"),
    question("q3", "Who?", true, "Me"),
)

class AlertsTest {
    private val server = MockWebServer()
    private val web = FakeWebUi()

    @BeforeTest
    fun start() {
        server.dispatcher = web
        server.start()
    }

    @AfterTest
    fun stop() = server.close()

    private inner class Rig(val test: TestScope, run: String = "a") {
        var offline = false
        var audible = true
        var broken = false
        /** Holds what is sent to the network meanwhile, until [release]. */
        var holding = false
        private val held = mutableListOf<Runnable>()
        private val network = StandardTestDispatcher(test.testScheduler)
        private val io = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (holding) held += block else network.dispatch(context, block)
            }
        }
        val job = Job(test.backgroundScope.coroutineContext.job)
        val heard = mutableListOf<FromPhone>()
        val told = mutableListOf<Pair<String, Told?>>()
        var beeps = 0
        val talking = mutableSetOf<String>()
        val seen = object : Seen {
            override var at: Long? = null
        }
        val store = MemoryStore(Stored(server.url("/").toString().trimEnd('/'), "s", "access", 4_102_444_800, "refresh"))
        private val http = OkHttpClient.Builder()
            .addInterceptor { if (offline) throw IOException("down") else it.proceed(it.request()) }
            .build()
        val clock = FakeClock()
        private val events = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 64)
        val alerts = Alerts(
            CoroutineScope(test.backgroundScope.coroutineContext + job),
            WebUi(Session(store, http, clock), http, clock, { "id" }, io),
            clock,
            tell = { if (broken) error("broken") else heard += it },
            talking = { it in talking },
            audible = { audible },
            notify = { chat, what -> told += chat to what },
            onAlert = { beeps++ },
            seen = seen,
            run = run,
        )

        init {
            test.backgroundScope.launch { alerts.follow(events) }
            test.runCurrent()
        }

        fun release() {
            holding = false
            held.forEach { network.dispatch(EmptyCoroutineContext, it) }
            held.clear()
            test.runCurrent()
        }

        fun link() {
            alerts.linked(true)
            test.runCurrent()
        }

        fun pass(millis: Long = 1_000) {
            test.advanceTimeBy(millis)
            test.runCurrent()
        }

        fun signal(chat: String, change: Change = Change.BLOCKED) {
            events.tryEmit(LiveEvent.Changed(chat, null, change))
        }

        fun blocked(chat: String = "c1") {
            signal(chat)
            pass()
        }

        fun join() {
            events.tryEmit(LiveEvent.Joined)
            pass()
        }

        fun finished(chat: String = "c1", change: Change = Change.FINISHED) {
            signal(chat, change)
            pass(10_000)
            pass()
        }

        fun back() {
            link()
            pass()
        }

        fun away() {
            alerts.linked(false)
            test.runCurrent()
        }

        fun send(message: ToPhone) {
            alerts.receive(message)
            test.runCurrent()
        }

        fun dictate(id: String, question: Int, text: String?): Outcome? {
            var outcome: Outcome? = null
            var done = false
            test.backgroundScope.launch {
                outcome = alerts.dictated(id, question, text)
                done = true
            }
            test.runCurrent()
            assertTrue(done)
            return outcome
        }

        inline fun <reified T : FromPhone> all() = heard.filterIsInstance<T>()
        val shown get() = all<FromPhone.Alert>()
        val results get() = all<FromPhone.AlertResult>().map { it.id to it.outcome }
        val gone get() = all<FromPhone.AlertGone>().map { it.id }
        val waiting get() = all<FromPhone.Waiting>().last()
        val asked get() = shown.last().ask as AlertAsk.Question
        fun gets(chat: String) = web.requests.count { it == "GET /api/v1/chats/$chat" }
        val lists get() = web.requests.count { it == "GET /api/v1/chats/" }
        val posts get() = web.requests.count { it.endsWith("/resolve") }
    }

    private fun test(block: Rig.() -> Unit) = runTest { Rig(this).block() }

    @Test
    fun a_blocked_chat_alerts_once() = test {
        web.block("c1", permission(), title = "Mail")
        repeat(3) { signal("c1") }
        pass()
        assertEquals(2, gets("c1"))
        blocked()
        assertEquals(
            listOf(FromPhone.Alert("a1", "Mail", true, AlertAsk.Permission("send_mail", "to : a", false))),
            shown,
        )
        assertEquals(listOf("a1"), waiting.items.map { it.id })
        assertEquals(AlertKind.Permission, waiting.items.single().kind)
        assertEquals("send_mail", waiting.items.single().text)
        assertEquals(1, beeps)
    }

    @Test
    fun a_group_gives_one_alert() = test {
        web.block("c1", permission(), title = "Old", updatedAt = 1)
        web.block("c2", permission(), title = "New", updatedAt = 2)
        signal("c2")
        signal("c1")
        pass()
        assertEquals(listOf("New"), shown.map { it.title })
        assertEquals(listOf("New", "Old"), waiting.items.map { it.title })
        assertEquals(2, waiting.count)
        assertEquals(1, beeps)
    }

    @Test
    fun only_ten_are_listed() = test {
        repeat(11) { web.block("c$it", permission()) }
        join()
        assertEquals(10, waiting.items.size)
        assertEquals(11, waiting.count)
    }

    @Test
    fun what_waited_before_is_found_on_joining() = test {
        web.block("c1", permission())
        join()
        assertEquals(1, shown.size)
        join()
        assertEquals(1, shown.size)
    }

    @Test
    fun handled_elsewhere_goes_away() = test {
        web.block("c1", permission())
        blocked()
        web.block("c1")
        signal("c1", Change.OUTPUT)
        pass()
        assertEquals(listOf("a1"), gone)
        assertEquals(0, waiting.count)
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.AlreadyHandled), results)
        assertEquals(0, posts)
    }

    @Test
    fun an_unknown_chat_is_read_only_when_blocked() = test {
        web.block("c1", permission())
        listOf(Change.OUTPUT, Change.FINISHED, Change.FAILED, Change.READ).forEach { signal("c1", it) }
        pass()
        assertEquals(0, gets("c1"))
    }

    @Test
    fun a_failed_reread_keeps_the_request() = test {
        web.block("c1", permission())
        blocked()
        web.failing += "/api/v1/chats/c1"
        blocked()
        assertEquals(emptyList(), gone)
    }

    @Test
    fun the_next_request_of_a_message_alerts() = test {
        web.block("c1", permission("one"))
        blocked()
        web.block("c1", permission("two"))
        blocked()
        assertEquals(listOf("a1"), gone)
        assertEquals(listOf("a1", "a2"), shown.map { it.id })
    }

    @Test
    fun a_decision_never_reaches_a_newer_request() = test {
        web.block("c1", permission(arguments = """{"to":"a"}"""))
        blocked()
        web.block("c1", permission(arguments = """{"to":"b"}"""))
        blocked()
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.AlreadyHandled), results)
        assertEquals(0, posts)
    }

    @Test
    fun a_decision_is_sent_once() = test {
        web.block("c1", permission())
        blocked()
        alerts.receive(ToPhone.Decide("a1", false))
        alerts.receive(ToPhone.Decide("a1", true))
        pass()
        assertEquals(listOf("a1" to Outcome.Refused), results)
        assertEquals("\"reject\"", web.resolved.single()["action"].toString())
        assertEquals(0, waiting.count)
        blocked()
        assertEquals(1, shown.size)
    }

    @Test
    fun three_questions_are_answered_together() = test {
        web.block("c1", THREE)
        blocked()
        assertEquals(listOf(0, 3), listOf(asked.index, asked.count))
        send(ToPhone.Choose("a1", 0, 1))
        assertEquals(1, asked.index)
        // Neither the question now asked nor a choice of it.
        send(ToPhone.Choose("a1", 0, 0))
        send(ToPhone.Choose("a1", 1, 2))
        send(ToPhone.Choose("a1", 1, 0))
        assertEquals(0, posts)
        // The choice for the question already answered brought the current question again.
        assertEquals(listOf(true, false, false, false), shown.map { it.sound })
        assertEquals(emptyList(), results)
        send(ToPhone.Choose("a1", 2, 0))
        assertEquals(listOf("a1" to Outcome.Sent), results)
        val answers = web.resolved.single()["answers"].toString()
        assertEquals(1, posts)
        assertTrue(listOf("Car", "Today", "Me").all { "\"label\":\"$it\"" in answers })
    }

    @Test
    fun reopening_resumes_at_the_next_question() = test {
        web.block("c1", THREE)
        blocked()
        send(ToPhone.Choose("a1", 0, 0))
        send(ToPhone.OpenAlert("a1"))
        assertEquals(1, asked.index)
        assertEquals(false, shown.last().sound)
    }

    @Test
    fun long_lists_and_texts_are_cut() = test {
        val long = "word ".repeat(50)
        web.block("c1", questions(question("q1", "**Which?**", false, long, *Array(12) { "n$it" })))
        blocked()
        assertEquals("Which?", asked.text)
        assertEquals(12, asked.choices.size)
        assertTrue(asked.choices.first().label.length <= 80)
    }

    @Test
    fun already_handled() = test {
        web.block("c1", permission())
        blocked()
        web.resolveStatus = 409
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.AlreadyHandled), results)
        assertEquals(listOf("a1"), gone)
        assertEquals(0, waiting.count)
        blocked()
        assertEquals(1, shown.size)
    }

    @Test
    fun an_unsent_decision_is_not_sent_later() = test {
        web.block("c1", permission())
        blocked()
        offline = true
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.NoNetwork), results)
        offline = false
        join()
        pass(60_000)
        assertEquals(0, posts)
        assertEquals(1, waiting.count)
        send(ToPhone.Decide("a1", true))
        assertEquals("a1" to Outcome.Allowed, results.last())
    }

    @Test
    fun a_refusal_of_the_server_keeps_the_request() = test {
        web.block("c1", THREE)
        blocked()
        send(ToPhone.Choose("a1", 0, 0))
        send(ToPhone.Choose("a1", 1, 0))
        web.resolveStatus = 500
        send(ToPhone.Choose("a1", 2, 0))
        assertEquals(listOf("a1" to Outcome.Failed), results)
        web.resolveStatus = 200
        send(ToPhone.Choose("a1", 2, 0))
        assertEquals("a1" to Outcome.Sent, results.last())
    }

    @Test
    fun an_expired_session_is_said() = test {
        web.block("c1", permission())
        blocked()
        store.clear()
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.SessionExpired), results)
    }

    @Test
    fun following_ends_with_the_session() = test {
        test.backgroundScope.launch {
            assertFailsWith<SessionExpired> { alerts.follow(flow { throw SessionExpired() }) }
        }
        pass()
    }

    @Test
    fun a_cut_permission_cannot_be_allowed() = test {
        web.block("c1", permission(arguments = """{"body":"${"word ".repeat(400)}"}"""))
        blocked()
        val shownText = shown.single().ask as AlertAsk.Permission
        assertTrue(shownText.cut && shownText.text.length <= TEXT_LIMIT)
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.Failed), results)
        assertEquals(0, posts)
        send(ToPhone.Decide("a1", false))
        assertEquals("a1" to Outcome.Refused, results.last())
    }

    @Test
    fun a_permission_keeps_its_exact_text() = test {
        web.block("c1", permission(arguments = """{"command":"# echo **a**\n__b__","delay":5}"""))
        blocked()
        assertEquals("command : # echo **a**\n__b__\ndelay : 5", (shown.single().ask as AlertAsk.Permission).text)
    }

    @Test
    fun a_spoken_choice() = test {
        fun spoken(other: Boolean, text: String?): Pair<Outcome?, String> {
            val chat = "s${web.resolved.size}-${shown.size}"
            web.block(chat, questions(question("q1", "How?", other, "Train de nuit", "Vélo", "Car")))
            blocked(chat)
            val before = web.resolved.size
            val outcome = dictate(shown.last().id, 0, text)
            return outcome to web.resolved.drop(before).joinToString { it["answers"].toString() }
        }
        spoken(true, "velo !").let { assertTrue(it.first == Outcome.Sent && "\"option_index\":1" in it.second) }
        spoken(true, "plutôt le vélo").let { assertTrue("\"text\":\"plutôt le vélo\"" in it.second) }
        spoken(false, "plutôt le vélo").let { assertTrue("\"option_index\":1" in it.second) }
        assertEquals(Outcome.Choose to "", spoken(false, "le vélo ou le car"))
        assertEquals(Outcome.Choose to "", spoken(false, "la carriole"))
        assertEquals(Outcome.NotUnderstood to "", spoken(true, null))
    }

    @Test
    fun a_dictated_answer_needs_its_question() = test {
        web.block("c1", THREE)
        web.block("c2", permission())
        blocked("c1")
        blocked("c2")
        // Another question than the one asked: that one is shown again.
        assertNull(dictate("a1", 1, "Today"))
        assertEquals(false, shown.last().sound)
        assertEquals(0, asked.index)
        assertEquals(Outcome.Failed, dictate("a2", 0, "oui"))
        assertEquals(Outcome.AlreadyHandled, dictate("a9", 0, "oui"))
        // Not the last question: the next one is the reply.
        assertNull(dictate("a1", 0, "car"))
        assertEquals(emptyList(), results)
        assertEquals(1, asked.index)
        assertEquals(0, posts)
    }

    @Test
    fun the_phone_is_told_without_the_badge() = test {
        web.block("c1", permission(), title = "Trip")
        blocked()
        assertEquals(listOf<Pair<String, Told?>>("c1" to Told(AlertKind.Permission, "Trip", "send_mail")), told)
        // What the badge does of it does not repeat it.
        link()
        send(ToPhone.AlertReceived("a1"))
        pass(60_000)
        assertEquals(1, told.size)
        web.block("c1")
        blocked()
        assertEquals("c1" to null, told.last())
        assertEquals(2, told.size)
    }

    @Test
    fun the_phone_is_told_each_chat_of_a_group() = test {
        web.block("c1", permission())
        web.block("c2", permission())
        join()
        assertEquals(1, shown.size)
        assertEquals(setOf("c1", "c2"), told.map { it.first }.toSet())
    }

    @Test
    fun the_phone_follows_the_questions() = test {
        web.block("c1", THREE)
        blocked()
        send(ToPhone.Choose("a1", 0, 0))
        assertEquals(listOf("How?", "When?"), told.map { it.second?.text })
        send(ToPhone.Choose("a1", 1, 0))
        dictate("a1", 2, "me")
        assertEquals("c1" to null, told.last())
    }

    @Test
    fun an_answer_reaches_the_phone_without_the_badge_and_goes_once_read() = test {
        seen.at = NOW
        web.answered("c1", "**Done**", NOW + 10, title = "Trip")
        finished()
        assertEquals(listOf<Pair<String, Told?>>("c1" to Told(AlertKind.Message, "Trip", "Done")), told)
        signal("c1", Change.READ)
        pass()
        assertEquals("c1" to null, told.last())
    }

    @Test
    fun an_answer_told_by_an_earlier_run_goes_once_read() = test {
        seen.at = NOW
        signal("c1", Change.READ)
        pass()
        assertEquals(listOf<Pair<String, Told?>>("c1" to null), told)
        told.clear()
        web.answered("c2", "Read", NOW - 10, lastReadAt = NOW - 5)
        web.answered("c3", "Unread", NOW - 10)
        web.block("c4", permission())
        join()
        assertEquals(listOf("c2"), told.filter { it.second == null }.map { it.first })
        // A request is not settled by a reading.
        signal("c4", Change.READ)
        pass()
        assertEquals("c4", told.last().first)
        assertTrue(told.last().second != null)
    }

    @Test
    fun a_returning_badge_gets_what_it_missed() = test {
        web.block("c1", permission())
        blocked()
        heard.clear()
        alerts.linked(true)
        pass(0)
        assertTrue(heard.first() is FromPhone.Waiting)
        assertEquals(listOf("a1"), shown.map { it.id })
        send(ToPhone.AlertReceived("a1"))
        heard.clear()
        alerts.linked(true)
        pass(0)
        assertEquals(1, heard.size)
    }

    @Test
    fun a_deleted_chat_goes_away_on_reading() = test {
        web.block("c1", permission())
        blocked()
        web.delete("c1")
        blocked()
        assertEquals(listOf("a1"), gone)
        assertEquals(0, waiting.count)
    }

    @Test
    fun a_deleted_chat_goes_away_on_answering() = test {
        web.block("c1", permission())
        blocked()
        web.delete("c1")
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.Failed), results)
        assertEquals(listOf("a1"), gone)
        assertEquals(0, waiting.count)
    }

    @Test
    fun a_deleted_chat_stays_while_the_list_cannot_be_read() = test {
        web.block("c1", permission())
        blocked()
        web.delete("c1")
        web.failing += "/api/v1/activity/waiting"
        blocked()
        assertEquals(emptyList(), gone)
    }

    @Test
    fun one_receipt_covers_all_that_blocked_while_away() = test {
        web.block("c1", permission(), updatedAt = 1)
        blocked("c1")
        web.block("c2", permission(), updatedAt = 2)
        blocked("c2")
        pass(30_000)
        heard.clear()
        link()
        assertEquals(listOf("a2"), shown.map { it.id })
        send(ToPhone.AlertReceived("a2"))
        heard.clear()
        link()
        assertEquals(emptyList(), shown)
    }

    @Test
    fun what_was_listed_with_a_handled_alert_is_resent() = test {
        web.block("c1", permission(), updatedAt = 1)
        web.block("c2", permission(), updatedAt = 2)
        web.block("c3", permission(), updatedAt = 3)
        join()
        val announced = shown.single().id
        web.block("c3")
        signal("c3", Change.OUTPUT)
        pass()
        assertEquals(listOf(announced), gone)
        heard.clear()
        link()
        val resent = shown.single().id
        send(ToPhone.AlertReceived(resent))
        heard.clear()
        link()
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_shortened_tool_name_cuts_the_permission() = test {
        web.block("c1", call("c", "tool ".repeat(30), "{}"))
        blocked()
        assertTrue((shown.single().ask as AlertAsk.Permission).cut)
        send(ToPhone.Decide("a1", true))
        assertEquals(listOf("a1" to Outcome.Failed), results)
        assertEquals(0, posts)
    }

    @Test
    fun a_failed_list_at_joining_is_read_once_more() = test {
        web.block("c1", permission())
        web.failing += "/api/v1/activity/waiting"
        join()
        web.failing.clear()
        pass(5_000)
        pass()
        assertEquals(1, shown.size)
    }

    @Test
    fun a_failed_first_reading_is_tried_once_more() = test {
        web.block("c1", permission())
        web.failing += "/api/v1/chats/c1"
        blocked()
        web.failing.clear()
        pass(5_000)
        pass()
        assertEquals(1, shown.size)
        web.block("c2", permission())
        web.failing += "/api/v1/chats/c2"
        blocked("c2")
        pass(60_000)
        assertEquals(2, gets("c2"))
    }

    @Test
    fun a_dictation_that_breaks_completes() = test {
        web.block("c1", THREE)
        blocked()
        broken = true
        assertEquals(Outcome.Failed, dictate("a1", 0, "car"))
    }

    @Test
    fun a_dictation_completes_when_the_scope_is_cancelled() = test {
        web.block("c1", questions(question("q1", "How?", false, "Car")))
        blocked()
        holding = true
        var outcome: Outcome? = null
        this.test.backgroundScope.launch { outcome = alerts.dictated("a1", 0, "car") }
        this.test.runCurrent()
        assertNull(outcome)
        job.cancel()
        release()
        assertEquals(Outcome.Failed, outcome)
    }

    @Test
    fun a_reading_that_ends_before_the_resolve_says_gone_once() = test {
        web.block("c1", permission())
        blocked()
        holding = true
        send(ToPhone.Decide("a1", true))
        holding = false
        web.block("c1")
        blocked()
        assertEquals(listOf("a1"), gone)
        assertEquals(emptyList(), results)
        web.resolveStatus = 409
        release()
        assertEquals(listOf("a1" to Outcome.AlreadyHandled), results)
        assertEquals(listOf("a1"), gone)
        assertEquals(1, posts)
    }

    @Test
    fun a_signal_after_a_failed_resolve_does_not_alert_again() = test {
        web.block("c1", permission())
        blocked()
        web.resolveStatus = 500
        send(ToPhone.Decide("a1", true))
        blocked()
        assertEquals(1, shown.size)
    }

    @Test
    fun an_id_of_another_run_resolves_nothing() = runTest {
        val before = Rig(this, newRun())
        web.block("c1", permission())
        web.block("c2", THREE)
        before.blocked("c1")
        before.blocked("c2")
        before.job.cancel()
        val (first, second) = before.shown.map { it.id }
        val after = Rig(this, newRun())
        web.block("c3", permission())
        web.block("c4", THREE)
        after.blocked("c3")
        after.blocked("c4")
        after.send(ToPhone.Decide(first, true))
        after.send(ToPhone.Choose(second, 0, 0))
        assertEquals(listOf(first to Outcome.AlreadyHandled, second to Outcome.AlreadyHandled), after.results)
        assertEquals(Outcome.AlreadyHandled, after.dictate(second, 0, "car"))
        assertEquals(0, after.posts)
        assertTrue(after.shown.none { it.id == first || it.id == second })
    }

    @Test
    fun a_choice_for_another_question_shows_the_current_one_again() = test {
        web.block("c1", THREE)
        blocked()
        send(ToPhone.Choose("a1", 0, 0))
        heard.clear()
        send(ToPhone.Choose("a1", 0, 1))
        assertEquals(listOf("a1" to 1), shown.map { it.id to (it.ask as AlertAsk.Question).index })
        assertEquals(false, shown.single().sound)
        assertEquals(emptyList(), results)
    }

    @Test
    fun a_dictation_for_an_answered_question_shows_the_current_one_again() = test {
        web.block("c1", THREE)
        blocked()
        send(ToPhone.Choose("a1", 0, 0))
        heard.clear()
        assertNull(dictate("a1", 0, "car"))
        assertEquals(listOf("a1" to 1), shown.map { it.id to (it.ask as AlertAsk.Question).index })
        assertEquals(emptyList(), results)
    }

    @Test
    fun an_answer_read_while_the_server_was_away_is_dropped_on_its_return() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        signal("c1", Change.FINISHED)
        web.answered("c2", "Long", NOW + 10, askedAt = NOW - 100, lastReadAt = NOW + 10)
        signal("c2", Change.FINISHED)
        pass(10_000)
        pass()
        assertEquals(2, waiting.count)
        web.answered("c1", "Done", NOW + 10, lastReadAt = NOW + 20)
        join()
        // The long one was already read when it was announced.
        assertEquals(1, waiting.count)
        assertEquals(1, gone.size)
    }

    @Test
    fun quiet_when_the_phone_is() = test {
        audible = false
        web.block("c1", permission())
        blocked()
        assertEquals(false, shown.single().sound)
        assertEquals(0, beeps)
    }

    private val message get() = FromPhone.Alert("a1", "Trip", true, AlertAsk.Message("c1", "Done"))

    @Test
    fun an_unread_answer_alerts() = test {
        link()
        web.answered("c1", "**Done**", NOW + 10, title = "Trip")
        finished()
        assertEquals(listOf(message), shown)
        assertEquals(AlertKind.Message to "Done", waiting.items.single().let { it.kind to it.text })
        assertEquals(1, beeps)
        assertEquals(NOW + 10, seen.at)
    }

    @Test
    fun a_long_text_is_cut_to_its_beginning() = test {
        link()
        web.answered("c1", "word ".repeat(100), NOW + 10)
        finished()
        val text = (shown.single().ask as AlertAsk.Message).text
        assertTrue(text.startsWith("word word") && text.length <= 300)
    }

    @Test
    fun a_read_short_answer_does_not() = test {
        link()
        web.answered("c1", "Done", NOW + 10, lastReadAt = NOW + 10)
        finished()
        assertEquals(1, gets("c1"))
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_long_answer_alerts_even_read() = test {
        link()
        // Real dates: milliseconds are told from seconds by their size.
        val end = 1_700_000_000L
        fun read(chat: String, askedAt: Long) {
            web.answered(chat, "Done", end, askedAt = askedAt, lastReadAt = end)
            finished(chat)
        }
        read("c1", end - 61)
        read("c2", (end - 61) * 1_000)
        read("c3", (end - 60) * 1_000)
        assertEquals(listOf("c1", "c2"), shown.map { (it.ask as AlertAsk.Message).chat })
    }

    @Test
    fun the_start_of_an_answer_is_not_its_end() = test {
        link()
        web.answered("c1", "Do", NOW + 10, done = false)
        finished()
        assertEquals(emptyList(), shown)
        web.answered("c1", "Done", NOW + 20)
        signal("c1", Change.FINISHED)
        pass(5_000)
        signal("c1", Change.FINISHED)
        pass(9_999)
        assertEquals(1, gets("c1"))
        pass(1)
        pass()
        assertEquals(1, shown.size)
    }

    @Test
    fun an_answer_alerts_once() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        finished()
        finished()
        send(ToPhone.Select("c1"))
        finished()
        assertEquals(1, shown.size)
        assertEquals(0, waiting.count)
    }

    @Test
    fun not_during_its_own_exchange() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        signal("c1", Change.FINISHED)
        pass(5_000)
        talking += "c1"
        pass(5_000)
        pass()
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_failed_answer_says_so() = test {
        link()
        web.answered("c1", "", NOW + 10, error = true)
        finished(change = Change.FAILED)
        assertEquals("Le modèle a échoué", (shown.single().ask as AlertAsk.Message).text)
    }

    @Test
    fun a_chat_with_a_request_alerts_only_for_it() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        finished()
        web.block("c1", permission(), message = "next", updatedAt = NOW + 20)
        finished()
        assertEquals(listOf("a1"), gone)
        assertEquals(listOf("a1", "a2"), shown.map { it.id })
        assertEquals(listOf(AlertKind.Permission), waiting.items.map { it.kind })
    }

    @Test
    fun requests_come_before_messages() = test {
        link()
        web.block("c1", permission(), updatedAt = 1)
        web.answered("c2", "Done", NOW + 10)
        signal("c2", Change.FINISHED)
        pass(10_000)
        signal("c1")
        pass()
        assertEquals(listOf(AlertKind.Permission, AlertKind.Message), waiting.items.map { it.kind })
        assertTrue(shown.single().ask is AlertAsk.Permission)
        heard.clear()
        link()
        assertTrue(shown.single().ask is AlertAsk.Permission)
    }

    @Test
    fun the_first_start_alerts_nothing() = test {
        web.answered("c1", "Done", NOW - 10)
        back()
        join()
        assertEquals(emptyList(), shown)
        assertEquals(0, gets("c1"))
        assertEquals(NOW, seen.at)
    }

    @Test
    fun the_way_back_catches_up() = test {
        back()
        away()
        web.answered("c1", "One", NOW + 10, askedAt = NOW - 100)
        web.answered("c2", "Two", NOW + 20)
        web.answered("c3", "Read", NOW + 30, askedAt = NOW - 100, lastReadAt = NOW + 30)
        web.answered("c4", "Before", NOW - 10)
        clock.now = Instant.ofEpochSecond(NOW + 100)
        back()
        assertEquals(listOf("c2"), shown.map { (it.ask as AlertAsk.Message).chat })
        assertEquals(2, waiting.count)
        assertEquals(listOf(0, 0), listOf(gets("c3"), gets("c4")))
        // The server's clock, not the phone's.
        assertEquals(NOW + 30, seen.at)
        away()
        val before = web.requests.size
        back()
        assertEquals(before + 1, web.requests.size)
    }

    @Test
    fun joining_catches_up_too() = test {
        back()
        web.answered("c1", "Done", NOW + 10)
        join()
        pass()
        assertEquals(1, shown.size)
    }

    @Test
    fun a_failed_catch_up_leaves_the_date() = test {
        back()
        away()
        web.answered("c1", "Done", NOW + 10)
        web.answered("c2", "Done", NOW + 20)
        clock.now = Instant.ofEpochSecond(NOW + 100)
        web.failing += "/api/v1/chats/c1"
        back()
        assertEquals(NOW, seen.at)
        web.failing.clear()
        away()
        back()
        assertEquals(2, waiting.count)
        assertEquals(NOW + 20, seen.at)
    }

    @Test
    fun an_answer_told_while_the_badge_is_away_reaches_it_on_its_return() = test {
        back()
        away()
        web.answered("c1", "Done", NOW + 10)
        finished()
        assertEquals(NOW + 10, seen.at)
        heard.clear()
        back()
        assertEquals(listOf("a1"), shown.map { it.id })
        assertEquals(1, told.size)
    }

    @Test
    fun reading_elsewhere_removes_it() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        finished()
        web.block("c2", permission())
        blocked("c2")
        signal("c1", Change.READ)
        signal("c2", Change.READ)
        pass()
        assertEquals(listOf("a1"), gone)
        assertEquals(listOf("a2"), waiting.items.map { it.id })
    }

    @Test
    fun choosing_the_chat_removes_it() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        finished()
        send(ToPhone.Select("c1"))
        assertEquals(listOf("a1"), gone)
        assertEquals(0, waiting.count)
    }

    @Test
    fun a_newer_answer_replaces_it() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        finished()
        web.answered("c1", "Again", NOW + 20, message = "next")
        finished()
        assertEquals(listOf("a1"), gone)
        assertEquals(listOf("a2"), waiting.items.map { it.id })
    }

    @Test
    fun a_chat_missing_from_the_list_does_not_alert() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        web.unlisted += "c1"
        finished()
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_failed_list_is_not_unread() = test {
        link()
        web.answered("c1", "Done", NOW + 10, lastReadAt = NOW + 10)
        web.answered("c2", "Done", NOW + 20)
        web.listFails = true
        finished("c1")
        finished("c2")
        assertEquals(emptyList(), shown)
        assertEquals(NOW, seen.at)
        web.listFails = false
        finished("c1")
        pass(5_000)
        pass()
        assertEquals(listOf("c2"), shown.map { (it.ask as AlertAsk.Message).chat })
    }

    @Test
    fun a_spoken_answer_is_not_announced() = test {
        link()
        web.answered("c1", "Done", NOW + 10, spoken = true)
        finished()
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_delegated_answer_with_only_its_opening_line_spoken_is_announced() = test {
        link()
        web.answered("c1", "Done", NOW + 10, spoken = true, delegated = true)
        finished()
        assertEquals(1, shown.size)
    }

    @Test
    fun an_answer_heard_in_its_exchange_stays_quiet() = test {
        back()
        talking += "c1"
        web.answered("c1", "Done", NOW + 10)
        finished()
        talking.clear()
        away()
        // The voice is written to the chat, without any signal.
        web.answered("c1", "Done", NOW + 40)
        back()
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_missed_answer_is_not_passed() = test {
        back()
        away()
        web.answered("c1", "Missed", NOW + 10)
        web.failing += "/api/v1/chats/c1"
        back()
        web.answered("c2", "Seen", NOW + 20, lastReadAt = NOW + 20)
        finished("c2")
        assertEquals(NOW, seen.at)
        web.failing.clear()
        away()
        back()
        assertEquals(listOf("c1"), shown.map { (it.ask as AlertAsk.Message).chat })
        assertEquals(NOW + 20, seen.at)
    }

    @Test
    fun a_failed_catch_up_is_tried_once_more() = test {
        back()
        away()
        web.answered("c1", "Done", NOW + 10)
        web.listFails = true
        back()
        pass(5_000)
        pass(60_000)
        assertEquals(2, lists)
        web.listFails = false
        away()
        back()
        web.listFails = true
        away()
        back()
        web.listFails = false
        pass(5_000)
        assertEquals(5, lists)
    }

    @Test
    fun a_failed_answer_reading_is_caught_up() = test {
        back()
        web.answered("c1", "Done", NOW + 10)
        web.failing += "/api/v1/chats/c1"
        finished()
        web.failing.clear()
        pass(5_000)
        pass()
        assertEquals(1, shown.size)
    }

    @Test
    fun a_chat_still_settling_is_not_passed() = test {
        back()
        web.answered("c1", "Done", NOW + 10)
        web.answered("c2", "Done", NOW + 20)
        signal("c2", Change.FINISHED)
        pass(5_000)
        signal("c1", Change.FINISHED)
        pass(5_000)
        assertEquals(NOW + 9, seen.at)
        pass(5_000)
        assertEquals(NOW + 10, seen.at)
    }

    @Test
    fun an_answer_read_while_it_is_fetched_does_not_alert() = test {
        link()
        web.answered("c1", "Done", NOW + 10)
        signal("c1", Change.FINISHED)
        holding = true
        pass(10_000)
        signal("c1", Change.READ)
        test.runCurrent()
        release()
        pass()
        assertEquals(1, gets("c1"))
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_catch_up_asked_during_another_runs_after_it() = test {
        holding = true
        seen.at = NOW
        link()
        away()
        link()
        release()
        pass()
        assertEquals(2, lists)
    }

    @Test
    fun a_request_left_on_an_earlier_message_keeps_the_answer_quiet() = test {
        back()
        away()
        web.block("c1", permission(), message = "old")
        web.answered("c1", "Done", NOW + 10)
        back()
        assertEquals(emptyList(), shown)
    }

    @Test
    fun a_return_is_quiet_when_the_phone_is() = test {
        audible = false
        web.block("c1", permission())
        blocked()
        back()
        assertEquals(listOf(false, false), shown.map { it.sound })
        assertEquals(0, beeps)
    }

    @Test
    fun what_ended_at_the_last_look_is_not_new() = test {
        seen.at = NOW
        web.answered("c1", "Done", NOW)
        back()
        assertEquals(0, gets("c1"))
    }

    @Test
    fun a_reading_elsewhere_during_the_catch_up_counts_once() = test {
        back()
        away()
        // Long enough to be announced even when read, were it not missed.
        web.answered("c1", "Done", NOW + 10, askedAt = NOW - 100)
        holding = true
        link()
        signal("c1", Change.READ)
        test.runCurrent()
        release()
        pass()
        assertEquals(emptyList(), shown)
        // That reading says nothing about the answer that comes next.
        web.answered("c1", "Again", NOW + 20, message = "next")
        finished()
        assertEquals(1, shown.size)
    }

    @Test
    fun an_earlier_reading_elsewhere_does_not_hide_a_missed_answer() = test {
        back()
        away()
        web.answered("c1", "Done", NOW + 10)
        holding = true
        link()
        signal("c1", Change.READ)
        test.runCurrent()
        release()
        away()
        web.answered("c1", "Again", NOW + 20, message = "next")
        back()
        assertEquals(1, shown.size)
    }

    @Test
    fun an_answer_still_being_written_is_not_passed() = test {
        back()
        web.answered("c1", "Do", NOW + 10, done = false)
        finished()
        assertEquals(NOW, seen.at)
    }

    @Test
    fun a_catch_up_under_way_is_not_passed_by_a_later_answer() = test {
        back()
        away()
        for (chat in listOf("c1", "c3", "c4")) web.answered(chat, "Done", NOW + 10)
        web.failing += "/api/v1/chats/c1"
        holding = true
        link()
        web.answered("c2", "Seen", NOW + 20, lastReadAt = NOW + 20)
        signal("c2", Change.FINISHED)
        pass(10_000)
        release()
        pass()
        assertEquals(NOW, seen.at)
    }

    @Test
    fun an_answer_is_sent_once_while_it_is_on_its_way() = test {
        link()
        web.block("c1", questions(question("t", "Which one?", false, "Train", "Car")))
        blocked()
        holding = true
        send(ToPhone.Choose("a1", 0, 0))
        send(ToPhone.Choose("a1", 0, 0))
        assertEquals(Outcome.AlreadyHandled, dictate("a1", 0, "Car"))
        release()
        pass()
        assertEquals(1, posts)
    }

}

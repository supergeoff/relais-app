@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package relay.call

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** The commands of `mute` and of an interruption, as the server receives them. */
class InterruptTest {
    private class Rig(private val test: TestScope) {
        val bridge = FakeBridge()
        val events = mutableListOf<CallEvent>()
        private val clock = object : Clock() {
            override fun instant(): Instant = Instant.ofEpochMilli(test.testScheduler.currentTime)
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
        }
        val call = Call(test.backgroundScope, clock, { bridge }, { Auth("https://example.invalid", "token", "model") })
        val server get() = bridge.server

        init {
            test.backgroundScope.launch { call.events.collect { events += it } }
        }

        suspend fun asked(item: String = "a"): Take.Understood {
            call.startTake()
            call.audio(ByteArray(6400) { 1 })
            test.runCurrent()
            server.hear(item, "words")
            val take = test.backgroundScope.async { call.endTake() }.await() as Take.Understood
            call.respond(take)
            test.runCurrent()
            return take
        }

        fun sent() = server.received.filter {
            it.kind() !in setOf("input_audio_buffer.append", "bridge.respond", "bridge.ping")
        }

        fun run() = test.runCurrent()
        fun clean() = assertEquals(emptyList(), server.refused)
    }

    private fun cancel(id: String) = event("response.cancel") { put("response_id", id) }

    private fun truncate(response: String, millis: Long) = event("conversation.item.truncate") {
        put("item_id", "speech-$response")
        put("content_index", 0)
        put("audio_end_ms", millis)
    }

    @Test
    fun muteThenStartCancelsAndTruncatesAtTheHeardPosition() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.speak("r1", "long answer", 500)
        rig.run()
        rig.call.mute("r1", 4_800)
        rig.run()
        assertEquals(emptyList(), rig.sent(), "a mute alone cancels and truncates nothing")
        rig.call.interrupt()
        rig.run()
        assertEquals(listOf(cancel("r1"), truncate("r1", 200)), rig.sent())
        assertTrue(CallEvent.Interrupted("r1") in rig.events)
        rig.events.clear()
        rig.server.speak("r1", "more", 100)
        rig.run()
        assertTrue(rig.events.none { it is CallEvent.Audio }, "its sound is dropped")
        rig.clean()
    }

    @Test
    fun thePositionIsNeverBeyondTheSoundReceivedAndZeroWhenNothingPlayed() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.speak("r1", "answer", 100)
        rig.server.done("r1")
        rig.run()
        rig.call.mute("r1", 1_000_000)
        rig.call.interrupt()
        rig.run()
        assertEquals(listOf(truncate("r1", 100)), rig.sent(), "a finished response is not cancelled")
        rig.asked("b")
        rig.server.created("r2", "input_item_id" to "b")
        rig.server.speak("r2", "answer", 100)
        rig.run()
        rig.call.mute("r2", 0)
        rig.call.interrupt()
        rig.run()
        assertEquals(listOf(cancel("r2"), truncate("r2", 0)), rig.sent().drop(1))
        rig.clean()
    }

    @Test
    fun withoutARecentMuteNothingIsTruncated() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.speak("r1", "answer", 100)
        rig.run()
        rig.call.mute("r1", 100)
        rig.run()
        advanceTimeBy(5_000)
        rig.call.interrupt()
        rig.run()
        assertEquals(listOf(cancel("r1")), rig.sent())
    }

    @Test
    fun aCancellationWaitsForTheResponseToBeCreated() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.call.interrupt()
        rig.run()
        assertEquals(emptyList(), rig.sent())
        rig.server.created("r1", "input_item_id" to "a")
        rig.run()
        assertEquals(listOf(cancel("r1")), rig.sent())
        rig.clean()
    }

    @Test
    fun anAnnouncementIsAskedOnceAndNeverTruncated() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.done("r1")
        rig.run()
        rig.call.announce("approval")
        rig.run()
        rig.server.created("s1")
        rig.server.speak("s1", "approval needed", 100)
        rig.run()
        rig.call.mute("s1", 100)
        rig.call.interrupt()
        rig.run()
        assertEquals(
            listOf(event("bridge.status") { put("status", "approval") }, cancel("s1")),
            rig.sent(),
        )
        rig.clean()
    }

    private fun Rig.delegated() {
        server.created("r1", "input_item_id" to "a")
        server.delegate("r1", "call-1", "x")
        server.done("r1")
        run()
    }

    @Test
    fun anInterruptionDropsTheResultWaitingToBeSaid() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.delegated()
        rig.call.startTake()
        rig.call.result("call-1", "completed", "done")
        rig.call.interrupt()
        rig.server.hear("b", "noise")
        rig.run()
        backgroundScope.async { rig.call.endTake() }.await()
        rig.run()
        assertTrue(rig.server.received.none { it.kind() == "bridge.respond" && "call_id" in it })
    }

    @Test
    fun aResultReplacesTheAnnouncementStillWaiting() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.delegate("r1", "call-1", "x")
        rig.run()
        rig.call.announce("approval")
        rig.call.result("call-1", "completed", "done")
        rig.server.done("r1")
        rig.run()
        assertTrue(rig.server.received.none { it.kind() == "bridge.status" })
    }

    @Test
    fun whatWasHeardOfAResponseIsReportedBeforeTheCallCloses() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.emit(
            event("response.output_audio_transcript.delta") {
                put("response_id", "r1")
                put("item_id", "i")
                put("delta", "Half a")
            },
        )
        rig.run()
        rig.bridge.lose(BridgeFailed(1006))
        rig.run()
        val said = rig.events.indexOfFirst { it is CallEvent.Said }
        assertTrue(said >= 0 && said < rig.events.indexOfFirst { it is CallEvent.Closed })
    }

    @Test
    fun aCutTranscriptIsStillReported() = runTest {
        val rig = Rig(this)
        rig.asked()
        rig.server.created("r1", "input_item_id" to "a")
        rig.server.emit(
            event("response.output_audio_transcript.delta") {
                put("response_id", "r1")
                put("item_id", "i")
                put("delta", "Half a")
            },
        )
        rig.server.done("r1", "cancelled")
        rig.run()
        assertEquals("Half a", rig.events.filterIsInstance<CallEvent.Said>().single().text)
    }
}

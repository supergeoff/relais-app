@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package relay.mac

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlinx.serialization.json.put
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import relay.call.event
import relay.call.FakeRealtime
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import relay.call.Auth
import relay.call.BridgeFailed
import relay.call.Call
import relay.call.FakeBridge
import relay.call.kind
import relay.call.pcm
import relay.call.value

private fun wav(data: ByteArray, rate: Int = 16_000, channels: Int = 1): ByteArray {
    val bytes = ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN)
    bytes.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVEfmt ".toByteArray()).putInt(16)
    bytes.putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * 2 * channels)
    bytes.putShort((2 * channels).toShort()).putShort(16).put("data".toByteArray()).putInt(data.size).put(data)
    return bytes.array()
}

class TrialTest {
    @Test
    fun onlyPcm16MonoAt16kHzIsRead() {
        val data = byteArrayOf(1, 2, 3, 4)
        assertContentEquals(data, readWav(wav(data)))
        assertNull(readWav(wav(data, rate = 44_100)))
        assertNull(readWav(wav(data, channels = 2)))
        assertNull(readWav("not a sound".toByteArray()))
    }

    private fun model(settings: String, config: String): String? = MockWebServer().use { server ->
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                assertEquals("Bearer token", request.headers["Authorization"])
                val body = when (request.target) {
                    "/api/v1/users/user/settings" -> settings
                    "/api/config" -> config
                    "/api/models" -> """{"data":[{"id":"listed"}]}"""
                    else -> "{}"
                }
                return MockResponse.Builder().body(body).build()
            }
        }
        server.start()
        runBlocking { defaultModel(OkHttpClient(), server.url("/").toString().trimEnd('/'), "token") }
    }

    @Test
    fun theModelIsTheAccountsThenTheServersThenTheFirstListed() {
        assertEquals("mine", model("""{"ui":{"models":["mine"]}}""", """{"default_models":"theirs"}"""))
        assertEquals("theirs", model("null", """{"default_models":"theirs,other"}"""))
        assertEquals("listed", model("""{"ui":{"models":[""]}}""", """{"default_models":null}"""))
    }

    private fun TestScope.clock() = object : Clock() {
        override fun instant(): Instant = Instant.ofEpochMilli(testScheduler.currentTime)
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = this
    }

    @Test
    fun eachFileGetsOneAnswerAndADelegationIsCancelled() = runTest {
        val bridge = FakeBridge()
        val server = bridge.server
        var items = 0
        var speaking = false
        server.onCommand = { command ->
            when (command.kind()) {
                "input_audio_buffer.append" -> {
                    val voice = command.pcm().any { it != 0.toByte() }
                    if (voice && !speaking) server.started("item-${++items}")
                    if (!voice && speaking) {
                        server.stopped("item-$items")
                        server.transcribed("item-$items", "sentence $items")
                    }
                    speaking = voice
                }
                "bridge.respond" -> {
                    val call = command["call_id"]
                    if (call != null) {
                        server.created("follow", "call_id" to command.value("call_id"))
                        server.speak("follow", "not sent")
                        server.done("follow")
                    } else {
                        server.created("r$items", "input_item_id" to command.value("item_id"))
                        if (items == 2) server.delegate("r$items", "call-1", "search") else server.speak("r$items", "hello")
                        server.done("r$items")
                    }
                }
            }
        }
        val out = mutableListOf<String>()
        val call = Call(backgroundScope, clock(), { bridge }, { Auth("https://example.invalid", "secret", "m") })
        val sound = ByteArray(16_000) { 1 }

        assertEquals(0, trial(call, listOf("a.wav" to sound, "b.wav" to sound), clock(), out::add))

        assertEquals(emptyList(), server.refused)
        val text = out.joinToString("\n")
        listOf(
            "Transcription : sentence 1", "Texte dit : hello", "Début de la voix",
            "Transcription : sentence 2", "la demande est annulée", "Texte dit : not sent",
            "100 ms de son", "événement response.created",
        ).forEach { assertTrue(it in text, "$it missing in\n$text") }
        assertTrue("sans demande" !in text && "secret" !in text && "example.invalid" !in text)
        val result = server.received.single { it.kind() == "bridge.result" }
        assertEquals("cancelled", result.value("status"))
        assertTrue(bridge.closed)
    }

    @Test
    fun aRefusedCallShowsTheClassAndTheCodeOnly() = runTest {
        val out = mutableListOf<String>()
        val auth = Auth("https://example.invalid", "secret", "m")
        val call = Call(backgroundScope, clock(), { FakeBridge(BridgeFailed(403)) }, { auth })

        assertEquals(1, trial(call, listOf("a.wav" to ByteArray(3200) { 1 }), clock(), out::add))

        val text = out.joinToString("\n")
        assertTrue("Appel fermé : BridgeFailed, code 403" in text, text)
        assertTrue("secret" !in text && "example.invalid" !in text)
    }

    private class Scene(val test: TestScope, val clock: Clock) {
        val bridge = FakeBridge()
        val server = bridge.server
        val out = mutableListOf<String>()
        val voiceAt = mutableListOf<Long>()
        var heard: String? = "sentence"
        var onRespond: FakeRealtime.() -> Unit = {}
        var onGoOn: FakeRealtime.() -> Unit = {}
        private var speaking = false
        private var items = 0
        val text get() = out.joinToString("\n")

        init {
            server.onCommand = { command ->
                when (command.kind()) {
                    "input_audio_buffer.append" -> {
                        val voice = command.pcm().any { it != 0.toByte() }
                        if (voice) voiceAt += test.testScheduler.currentTime
                        if (voice && !speaking) server.started("item-${++items}")
                        if (!voice && speaking) {
                            server.stopped("item-$items")
                            server.transcribed("item-$items", heard)
                        }
                        speaking = voice
                    }
                    "bridge.respond" -> server.onRespond()
                    "bridge.animation.respond" -> server.onGoOn()
                }
            }
        }

        fun later(millis: Long, action: () -> Unit) {
            test.backgroundScope.launch {
                delay(millis)
                action()
            }
        }

        suspend fun run(): Int {
            val auth = Auth("https://example.invalid", "secret", "m")
            val call = Call(test.backgroundScope, clock, { bridge }, { auth })
            return trial(call, listOf("a.wav" to ByteArray(32_000) { 1 }), clock, out::add)
        }
    }

    private fun FakeRealtime.answer(id: String, text: String, status: String = "completed") {
        created(id, "input_item_id" to "item-1")
        speak(id, text)
        done(id, status)
    }

    @Test
    fun theFileIsSentAtTheRealPace() = runTest {
        val scene = Scene(this, clock())
        scene.onRespond = { answer("r1", "hello") }
        assertEquals(0, scene.run())
        assertTrue(scene.voiceAt.last() - scene.voiceAt.first() >= 900, "${scene.voiceAt}")
    }

    @Test
    fun aGroupOfEventsShowsTheTimeOfItsFirstAndOfItsLast() = runTest {
        val scene = Scene(this, clock())
        scene.onRespond = {
            created("r1", "input_item_id" to "item-1")
            fun part() = emit(event("response.output_audio_transcript.delta") { put("response_id", "r1") })
            part()
            scene.later(3000) {
                part()
                done("r1")
            }
        }
        scene.run()
        val line = scene.out.single { "transcript.delta" in it }
        val times = Regex("\\d+,\\d\\d").findAll(line).map { it.value.replace(',', '.').toDouble() }.toList()
        assertEquals(2, times.size, line)
        assertEquals(3.0, times[1] - times[0], 0.01, line)
    }

    @Test
    fun aResponseToSomethingElseDoesNotFinishTheTake() = runTest {
        val scene = Scene(this, clock())
        scene.onRespond = {
            created("other")
            done("other")
            scene.later(5000) { answer("r1", "the real answer") }
        }
        assertEquals(0, scene.run())
        assertTrue("the real answer" in scene.text, scene.text)
    }

    @Test
    fun aGestureAloneDoesNotFinishTheTake() = runTest {
        val scene = Scene(this, clock())
        scene.onRespond = {
            created("r1", "input_item_id" to "item-1")
            gesture("r1", "g1")
            done("r1")
        }
        scene.onGoOn = { scene.later(5000) { answer("r2", "after the gesture") } }
        assertEquals(0, scene.run())
        assertTrue("after the gesture" in scene.text, scene.text)
    }

    @Test
    fun aResponseNobodyAskedForIsReported() = runTest {
        val scene = Scene(this, clock())
        scene.onRespond = { answer("r1", "hello") }
        scene.later(500) {
            scene.server.created("auto")
            scene.server.done("auto")
        }
        scene.run()
        assertTrue("sans demande" in scene.text, scene.text)
    }

    @Test
    fun aTakeThatIsNotUnderstoodFails() = runTest {
        val scene = Scene(this, clock())
        scene.heard = ""
        assertEquals(1, scene.run())
    }

    @Test
    fun aFailedResponseFails() = runTest {
        val scene = Scene(this, clock())
        scene.onRespond = { answer("r1", "hello", "failed") }
        assertEquals(1, scene.run())
    }

    @Test
    fun aTakeThatIsUnavailableFails() = runTest {
        val scene = Scene(this, clock())
        scene.heard = null
        scene.server.onCommand = { if (it.kind() == "input_audio_buffer.append") scene.bridge.lose(BridgeFailed(1006)) }
        assertEquals(1, scene.run())
    }

    @Test
    fun agentModelsArePassedOver() {
        assertEquals("plain", model("""{"ui":{"models":["agent:x:y:z","plain"]}}""", "{}"))
        assertEquals("theirs", model("""{"ui":{"models":["agent:x:y:z"]}}""", """{"default_models":"agent:a:b:c,theirs"}"""))
    }
}

package top.supergeoff.relais

import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import relay.account.Stored
import relay.link.Adpcm
import relay.link.FromPhone
import relay.link.Reassembly
import relay.link.Wire
import relay.link.fragments
import relay.webui.FakeWebUi

private const val PATIENCE = 15_000L

class SessionTest {
    private val web = FakeWebUi()
    private val fake = Server(web)
    private val server = MockWebServer()
    private val store = Store()
    private val settings = Settings(MemoryPreferences())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val written = CopyOnWriteArrayList<ByteArray>()
    private val states = CopyOnWriteArrayList<LinkStatus>()
    private var forgotten = 0
    private var now = 10_000L
    private var acked = 0
    private val voices = CopyOnWriteArrayList<ByteArray>()
    private val output = BadgeOutput()
    private val logs = CopyOnWriteArrayList<String>()
    private val stays = CopyOnWriteArrayList<Long>()
    private val received = Reassembly()
    private val messages = CopyOnWriteArrayList<String>()
    private lateinit var session: BadgeSession

    @Before
    fun start() {
        server.dispatcher = fake
        server.start()
        val address = "http://127.0.0.1:${server.port}"
        store.value = Stored(address, "old-session", "access", 4_102_444_800, "refresh")
        settings.account = "Ann"
        settings.server = address
        val engine = Engine(scope, OkHttpClient(), Clock.systemUTC(), store, settings, Quiet())
        session = BadgeSession(
            engine, settings, { written += it }, { now },
            changed = { states += it }, forgotten = { forgotten++ },
            writeVoice = { voices += it }, output = output, log = { logs += it },
            stay = { stays += it },
        )
        session.mtu(247)
    }

    @After
    fun stop() {
        session.closed()
        scope.cancel()
        server.close()
    }

    private fun badge(json: String) = fragments(json, 247).forEach(session::message)

    private fun hello(version: Int = Wire.VERSION) = badge("""{"type":"hello","version":$version,"session":"s1"}""")

    /** Confirms every write, as the badge does. */
    private fun drain() {
        while (acked < written.size) {
            received.add(written[acked++])?.let { messages += it }
            session.written()
        }
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(PATIENCE) {
        while (true) {
            drain()
            if (condition()) break
            delay(10)
        }
    }

    private fun told(type: String) = messages.any { it.contains("\"type\":\"$type\"") }

    private fun frame(turn: Int, seq: Int) =
        byteArrayOf(turn.toByte(), 0, 0, 0, seq.toByte(), 0, 0, 0, 0) + ByteArray(Adpcm.BLOCK_BYTES) { 0x17 }

    @Test
    fun a_resting_badge_lets_the_phone_sleep() = runBlocking<Unit> {
        hello()
        until { told("messages") }
        badge("""{"type":"awake","on":false}""")
        assertEquals(10_000L, stays.last())
        stays.clear()
        badge("""{"type":"battery","percent":50}""")
        session.send(FromPhone.AlertGone("a1"))
        drain()
        assertTrue(stays.size >= 2)
        assertTrue(stays.all { it == 10_000L })
        badge("""{"type":"awake","on":true}""")
        assertEquals(600_000L, stays.last())
        badge("""{"type":"awake","on":false}""")
        session.closed()
        stays.clear()
        hello()
        assertTrue(stays.all { it == 600_000L })
    }

    @Test
    fun an_old_badge_keeps_the_lock() = runBlocking<Unit> {
        hello()
        until { told("messages") }
        badge("""{"type":"battery","percent":50}""")
        session.voice(frame(1, 0))
        assertTrue(stays.isNotEmpty())
        assertTrue(stays.all { it == 600_000L })
    }

    @Test
    fun nothingPassesBeforeHello() = runBlocking<Unit> {
        badge("""{"type":"start","turn":1}""")
        session.voice(frame(1, 0))
        badge("""{"type":"send","turn":1}""")
        badge("""{"type":"battery","percent":50}""")
        delay(200)
        assertTrue(written.isEmpty())
        assertTrue(fake.sockets.isEmpty())
        assertEquals(null, settings.battery)
    }

    @Test
    fun aQuestionGoesThroughAndItsAnswerComesBack() = runBlocking<Unit> {
        hello()
        badge("""{"type":"start","turn":1}""")
        repeat(5) { session.voice(frame(1, it)) }
        badge("""{"type":"send","turn":1}""")
        until { told("answer") }
        assertEquals(listOf(LinkStatus.LINKED), states)
        assertEquals(10_000L, settings.lastWake)
    }

    @Test
    fun anOlderBadgeIsAskedToUpdate() = runBlocking<Unit> {
        hello(Wire.VERSION - 1)
        badge("""{"type":"start","turn":1}""")
        delay(200)
        drain()
        assertEquals(listOf(LinkStatus.UPDATE_BADGE), states)
        assertEquals(listOf("""{"type":"hello","version":1}"""), messages)
        assertTrue(fake.sockets.isEmpty())
    }

    @Test
    fun aNewerBadgeAsksToUpdateTheApp() = runBlocking<Unit> {
        hello(Wire.VERSION + 1)
        delay(200)
        drain()
        assertEquals(listOf(LinkStatus.UPDATE_APP), states)
        assertEquals(1, messages.size)
    }

    @Test
    fun theBeepSettingFollowsHello() = runBlocking<Unit> {
        settings.beep = Beep.NONE
        hello()
        until { told("link") }
        assertEquals("""{"type":"hello","version":1}""", messages[0])
        assertEquals("""{"type":"settings","beep":false}""", messages[1])
        // The beep of the phone is not the badge's.
        settings.beep = Beep.PHONE
        session.settingsChanged()
        settings.beep = Beep.BADGE
        session.settingsChanged()
        session.settingsChanged()
        until { messages.count { it == """{"type":"settings","beep":true}""" } == 1 }
    }

    @Test
    fun theBatteryIsKept() {
        hello()
        badge("""{"type":"battery","percent":82}""")
        assertEquals(82, settings.battery)
    }

    @Test
    fun writesOneFragmentAtATime() = runBlocking<Unit> {
        session.mtu(23)
        hello()
        delay(200)
        assertEquals(1, written.size)
        session.written()
        assertEquals(2, written.size)
        assertTrue(written.all { it.size <= 20 })
    }

    @Test
    fun nothingOfAnEndedLinkIsWritten() = runBlocking<Unit> {
        session.mtu(23)
        hello()
        session.closed()
        session.written()
        delay(200)
        assertEquals(1, written.size)
        // The next link starts with the first fragment of its own hello, not with the rest of the old one.
        session.mtu(23)
        hello()
        assertEquals(2, written.size)
        assertEquals(0x80, written[1][0].toInt() and 0xFF)
        assertTrue(written[1].decodeToString(startIndex = 1).startsWith("{\"type\":\"hello\""))
    }

    @Test
    fun aLargeMtuKeepsTheFragmentsWithinAnAttribute() = runBlocking<Unit> {
        session.mtu(517)
        hello()
        session.send(FromPhone.Answer(1u, "a".repeat(2_000), false))
        until { told("answer") }
        assertEquals(512, written.maxOf { it.size })
    }

    @Test
    fun aForgottenPhoneEndsTheLinkTest() = runBlocking<Unit> {
        hello()
        until { told("link") }
        session.startTest()
        badge("""{"type":"forget_phone"}""")
        assertEquals(LinkTest.Failed(REPAIR_TEXT), session.test.value)
    }

    @Test
    fun anEndedTestSaysWhyOnce() {
        session.endTest("Liaison arrêtée.")
        assertEquals(LinkTest.Idle, session.test.value)
        session.startTest()
        session.endTest("Liaison arrêtée.")
        session.endTest("Active le Bluetooth.")
        assertEquals(LinkTest.Failed("Liaison arrêtée."), session.test.value)
    }

    @Test
    fun aVersionMismatchIsRememberedWhileTheBadgeSleeps() {
        settings.badge = "badge address"
        hello(Wire.VERSION - 1)
        session.closed()
        assertEquals(LinkStatus.UPDATE_BADGE, idleStatus(settings))
        hello(Wire.VERSION + 1)
        session.closed()
        assertEquals(LinkStatus.UPDATE_APP, idleStatus(settings))
        hello()
        session.closed()
        assertEquals(LinkStatus.WAITING, idleStatus(settings))
    }

    @Test
    fun aForgottenPhoneForgetsTheVersion() {
        settings.badgeVersion = Wire.VERSION - 1
        hello()
        settings.badgeVersion = Wire.VERSION - 1
        badge("""{"type":"forget_phone"}""")
        assertEquals(null, settings.badgeVersion)
    }

    @Test
    fun eachLinkHasItsOwnVoiceDecoder() {
        val first = session.decoder
        session.closed()
        assertNotSame(first, session.decoder)
    }

    @Test
    fun aForgottenPhoneIsMarkedForRepair() {
        hello()
        badge("""{"type":"forget_phone"}""")
        assertTrue(settings.needsRepair)
        assertEquals(1, forgotten)
    }

    @Test
    fun theLinkTestGivesItsDelay() = runBlocking<Unit> {
        session.startTest()
        assertEquals(LinkTest.Running, session.test.value)
        now += 1_200
        hello()
        assertEquals(LinkTest.Done(1_200), session.test.value)
        until { told("link") }
        // Already linked: the delay of one write and its answer.
        delay(100)
        drain()
        session.startTest()
        now += 40
        drain()
        assertEquals(LinkTest.Done(40), session.test.value)
    }

    @Test
    fun theLinkTestEndsAfter30Seconds() {
        session.startTest()
        now += 29_999
        session.tick()
        assertEquals(LinkTest.Running, session.test.value)
        now += 1
        session.tick()
        assertEquals(LinkTest.Failed("Badge introuvable. Allume-le, puis recommence."), session.test.value)
        hello()
        assertEquals(LinkTest.Failed("Badge introuvable. Allume-le, puis recommence."), session.test.value)
    }

    @Test
    fun aFailureToldToTheBadgeIsKeptAsTheLastError() = runBlocking<Unit> {
        hello()
        badge("""{"type":"send","turn":7}""")
        until { told("failed") }
        assertEquals(10_000L to "Je n'ai pas compris", settings.lastError)
    }

    private fun spoken(seq: Int, stream: Int = 1) =
        byteArrayOf(stream.toByte(), 0, 0, 0, seq.toByte(), 0, 0, 0, 0) + ByteArray(Adpcm.BLOCK_BYTES)

    private fun linked(speaker: Boolean = true) {
        session.speaker(speaker)
        hello()
        // What a new link is told, and what is read from the server for it: once that is over, nothing
        // comes between the voice frames.
        runBlocking {
            until { told("pairing_code") }
            do {
                val before = written.size
                delay(500)
                drain()
            } while (written.size != before)
        }
    }

    @Test
    fun theVoiceIsOfferedOnceTheBadgeIsLinkedUntilTheLinkIsCut() {
        session.speaker(true)
        assertNull(output.sink)
        hello()
        assertSame(session, output.sink)
        assertFalse(settings.badgeWithoutVoice)
        session.closed()
        assertNull(output.sink)
        session.say(spoken(0))
        assertTrue(voices.isEmpty())
    }

    @Test
    fun aBadgeWithoutTheCharacteristicIsNotSpokenToAndItIsRemembered() {
        linked(speaker = false)
        assertNull(output.sink)
        session.closed()
        assertTrue(settings.badgeWithoutVoice)
        session.speaker(true)
        session.mtu(247)
        hello()
        assertFalse(settings.badgeWithoutVoice)
    }

    @Test
    fun aLinkTooNarrowForAFrameCarriesNoVoice() {
        session.mtu(100)
        session.speaker(true)
        hello()
        assertNull(output.sink)
    }

    @Test
    fun oneVoiceFrameAtATimeAndMessagesGoFirst() {
        linked()
        val before = written.size
        session.say(spoken(0))
        session.say(spoken(1))
        assertEquals(1, voices.size)
        session.send(FromPhone.Speaking(1u, true))
        // Held by the frame under way, and only by it.
        assertEquals(before, written.size)
        session.voiceWritten(true)
        assertEquals(before + 1, written.size)
        assertEquals(1, voices.size)
        session.written()
        assertEquals(2, voices.size)
    }

    /** 30 ms for each fragment, written with response; a voice frame goes at once. */
    @Test
    fun aLongMessageLetsTheVoiceThrough() {
        linked()
        val before = written.size
        session.send(FromPhone.Answer(1u, "a".repeat(9_500), false))
        var acked = before
        var confirmed = voices.size
        var said = 0
        var due: Int? = null
        var ms = 0
        while (ms < 3_000) {
            if (ms % 20 == 0) session.say(spoken(said++))
            while (confirmed < voices.size) {
                confirmed++
                session.voiceWritten(true)
            }
            if (due == ms) {
                due = null
                acked++
                session.written()
            }
            if (due == null && written.size > acked) due = ms + 30
            ms++
        }
        assertTrue("${written.size - before} fragments", written.size - before >= 40)
        assertEquals(written.size, acked)
        session.hush(1, null)
        assertEquals("voice: $said frames sent, 0 dropped", logs.single().substringBefore(" in "))
    }

    @Test
    fun aCongestedLinkKeepsABoundedQueueOfTheNewestFrames() {
        linked()
        repeat(100) { session.say(spoken(it)) }
        repeat(100) { session.voiceWritten(true) }
        assertEquals(listOf(0) + (80..99), voices.map { it[4].toInt() })
        session.hush(1, null)
        assertEquals("voice: 21 frames sent, 79 dropped", logs.single().substringBefore(" in "))
    }

    @Test
    fun aFrameRefusedIsDroppedButAStopIsTriedAgain() {
        linked()
        session.say(spoken(0))
        session.say(spoken(1))
        session.voiceWritten(false)
        assertEquals(1, voices.last()[4].toInt())
        session.hush(1, spoken(2).copyOf(9))
        session.voiceWritten(true)
        session.voiceWritten(false)
        assertEquals(listOf(169, 169, 9, 9), voices.map { it.size })
        session.voiceWritten(true)
        assertEquals(4, voices.size)
    }

    @Test
    fun theFramesWaitingForAClosedLineAreDropped() {
        linked()
        repeat(3) { session.say(spoken(it)) }
        session.say(spoken(0, stream = 2))
        session.hush(1, spoken(3).copyOf(9))
        repeat(5) { session.voiceWritten(true) }
        assertEquals(listOf(1 to 169, 2 to 169, 1 to 9), voices.map { it[0].toInt() to it.size })
    }
}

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
}

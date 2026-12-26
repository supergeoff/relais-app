package top.supergeoff.relais

import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import relay.account.Stored
import relay.call.kind
import relay.link.Failure
import relay.link.FromPhone
import relay.link.ToPhone
import relay.webui.FakeWebUi

private const val PATIENCE = 15_000L

private class FakeMic : Mic {
    val chunks = AtomicInteger()
    val closed = AtomicBoolean()
    @Volatile var broken = false

    override fun read(pcm: ByteArray): Int {
        check(!closed.get()) { "read after close" }
        Thread.sleep(5)
        if (broken) return -3
        // A sample of 0x4000 is half of the full scale.
        for (index in pcm.indices) pcm[index] = if (index % 2 == 1) 0x40 else 0
        chunks.incrementAndGet()
        return pcm.size
    }

    override fun close() = closed.set(true)
}

class MicTrialTest {
    private val web = FakeWebUi()
    private val fake = Server(web)
    private val server = MockWebServer()
    private val http = OkHttpClient()
    private val store = Store()
    private val settings = Settings(MemoryPreferences())
    private val speaker = Quiet()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val mics = CopyOnWriteArrayList<FakeMic>()
    private val times = CopyOnWriteArrayList<Long>()
    @Volatile private var noMic = false

    @Before
    fun start() {
        server.dispatcher = fake
        server.start()
        val address = "http://127.0.0.1:${server.port}"
        store.value = Stored(address, "old-session", "access", 4_102_444_800, "refresh")
        settings.account = "Ann"
        settings.server = address
    }

    @After
    fun stop() {
        scope.cancel()
        server.close()
    }

    private fun engine() =
        Engine(scope, http, Clock.systemUTC(), store, settings, speaker, attach = { it.output(false) })

    private fun trial(engine: Engine) = MicTrial(
        engine,
        { if (noMic) null else FakeMic().also { mics += it } },
        { if (times.isEmpty()) 0 else times.removeAt(0) },
    )

    private suspend fun until(condition: () -> Boolean) = withTimeout(PATIENCE) { while (!condition()) delay(10) }

    private suspend inline fun <reified T : TrialState> MicTrial.reach(): T =
        withTimeout(PATIENCE) { state.first { it is T } as T }

    /** Talks until the phone has some of the voice. */
    private suspend fun MicTrial.talk() {
        start()
        until { mics.last().chunks.get() >= 5 }
    }

    @Test
    fun measuresFromTheEndOfThePhrase() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.talk()
        assertEquals(TrialState.Talking(50), trial.state.value)
        // Read at the end of the phrase, when it is understood, then with the answer.
        times += listOf(1_000L, 2_100L, 3_700L)
        trial.send()
        assertEquals(TrialState.Done("Why?", 1_100, "Because.", 2_700), trial.reach<TrialState.Done>())
        assertTrue(mics.single().closed.get())
        trial.close()
        assertEquals(TrialState.Idle, trial.state.value)
    }

    @Test
    fun eachTrialMakesItsOwnConversation() = runBlocking<Unit> {
        fake.delegates = true
        val trial = trial(engine())
        for (count in 1..2) {
            trial.talk()
            trial.send()
            until { fake.models.size == count }
            trial.close()
        }
    }

    @Test
    fun closingDiscardsThePhrase() = runBlocking<Unit> {
        val engine = engine()
        val trial = trial(engine)
        trial.talk()
        trial.close()
        assertEquals(TrialState.Idle, trial.state.value)
        until { mics.single().closed.get() }
        delay(500)
        assertEquals(TrialState.Idle, trial.state.value)
        assertEquals(0, speaker.played.get())
        assertTrue(web.asked.isEmpty())
        assertTrue(fake.sockets.all { socket -> socket.server.received.none { it.kind() == "bridge.respond" } })
    }

    @Test
    fun closingSilencesTheAnswer() = runBlocking<Unit> {
        speaker.holding = true
        val trial = trial(engine())
        trial.talk()
        trial.send()
        trial.reach<TrialState.Done>()
        until { speaker.played.get() > 0 }
        val before = speaker.stops.get()
        trial.close()
        until { speaker.stops.get() > before }
    }

    @Test
    fun aBadgeThatWakesTakesOver() = runBlocking<Unit> {
        val engine = engine()
        val trial = trial(engine)
        trial.talk()
        val badge = Recorder()
        val link = engine.take(badge, "real")
        assertEquals(TrialState.Failed("Le badge a pris la main."), trial.reach<TrialState.Failed>())
        until { mics.single().closed.get() }
        // The badge is served, and closing the trial takes nothing from it.
        trial.close()
        engine.receive(link, ToPhone.Start(1u))
        engine.audio(link, 1, ByteArray(6400) { 1 })
        engine.receive(link, ToPhone.Send(1u))
        badge.next<FromPhone.Answer>()
    }

    @Test
    fun refusesWhileTheBadgeIsLinked() = runBlocking<Unit> {
        val engine = engine()
        val trial = trial(engine)
        val link = engine.take(Recorder(), "real")
        trial.start()
        assertEquals(TrialState.Failed("Le badge est relié. Attends qu'il se rendorme."), trial.state.value)
        assertTrue(mics.isEmpty())
        engine.leave(link)
        trial.talk()
        assertTrue(trial.state.value is TrialState.Talking)
        trial.close()
    }

    @Test
    fun anAccountChangeEndsTheTrial() = runBlocking<Unit> {
        val engine = engine()
        val trial = trial(engine)
        trial.talk()
        engine.signOut()
        trial.reach<TrialState.Idle>()
        until { mics.single().closed.get() }
    }

    @Test
    fun aMicrophoneThatDoesNotOpenIsSaid() = runBlocking<Unit> {
        noMic = true
        val engine = engine()
        val trial = trial(engine)
        trial.start()
        assertEquals(TrialState.Failed("Le micro ne s'ouvre pas."), trial.state.value)
        noMic = false
        trial.talk()
        trial.close()
    }

    @Test
    fun aMicrophoneThatStopsIsReleased() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.talk()
        mics.single().broken = true
        assertEquals(TrialState.Failed("Le micro s'est arrêté."), trial.reach<TrialState.Failed>())
        assertTrue(mics.single().closed.get())
    }

    @Test
    fun aFailureOfThePhoneIsShown() = runBlocking<Unit> {
        store.value = store.value!!.copy(expiresAt = 0)
        fake.refreshStatus = 401
        val trial = trial(engine())
        trial.talk()
        trial.send()
        assertEquals(TrialState.Failed("Reconnecte-toi sur le téléphone"), trial.reach<TrialState.Failed>())
        until { mics.single().closed.get() }
    }

    @Test
    fun failuresUseTheWordsOfTheBadge() {
        assertEquals(
            listOf(
                "Téléphone introuvable",
                "Pas de réseau",
                "Liaison Bluetooth coupée",
                "Service vocal indisponible",
                "Je n'ai pas compris",
                "Échec",
                "Reconnecte-toi sur le téléphone",
            ),
            Failure.entries.map(::words),
        )
    }
}

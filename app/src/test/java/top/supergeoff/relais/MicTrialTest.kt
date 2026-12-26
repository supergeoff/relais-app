package top.supergeoff.relais

import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import relay.account.Stored
import relay.call.kind
import relay.call.pcm
import relay.link.Failure
import relay.link.FromPhone
import relay.link.ToPhone
import relay.webui.FakeWebUi

private const val PATIENCE = 15_000L

private class FakeMic : Mic {
    val chunks = AtomicInteger()
    val closed = AtomicBoolean()
    @Volatile var broken = false
    @Volatile var pace = 5L

    override fun read(pcm: ByteArray): Int {
        check(!closed.get()) { "read after close" }
        Thread.sleep(pace)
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
    private val now = AtomicLong()
    @Volatile private var noMic = false
    @Volatile private var denied = false
    @Volatile private var pace = 5L
    /** The microphone opens once this is counted down. */
    @Volatile private var opening: CountDownLatch? = null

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

    /** What the trial asked to run later, which each test runs when it chooses. */
    private val delayed = CopyOnWriteArrayList<Pair<Long, () -> Unit>>()

    private val failures = CopyOnWriteArrayList<String>()

    private fun trial(engine: Engine) =
        MicTrial(engine, ::open, now::get, { failures += it }) { ms, action -> delayed += ms to action }

    private fun elapse() = delayed.forEach { it.second() }

    private fun open(): Mic? {
        opening?.await(5, TimeUnit.SECONDS)
        if (denied) throw SecurityException()
        return if (noMic) null else FakeMic().also {
            it.pace = pace
            mics += it
        }
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(PATIENCE) { while (!condition()) delay(10) }

    private suspend inline fun <reified T : TrialState> MicTrial.reach(): T =
        withTimeout(PATIENCE) { state.first { it is T } as T }

    /** Talks until the phone has some of the voice. */
    private suspend fun MicTrial.talk() {
        val before = mics.size
        start()
        until { mics.size > before && mics.last().chunks.get() >= 5 }
    }

    private fun commands(kind: String) =
        fake.sockets.flatMap { socket ->
            // Not there before the call is authenticated.
            runCatching { socket.server.received.toList() }.getOrDefault(emptyList()).filter { it.kind() == kind }
        }

    /** A phrase sent at 1 000 ms, understood and never answered: the test says what comes next. */
    private suspend fun MicTrial.thinking(): Badge {
        fake.silent = true
        talk()
        now.set(1_000)
        send()
        until { commands("bridge.respond").isNotEmpty() }
        // What the phone said of the phrase has then reached the trial.
        delay(200)
        return badge!!
    }

    /** What the badge is told at [at] ms. */
    private fun Badge.at(at: Long, message: FromPhone) {
        now.set(at)
        send(message)
    }

    private fun MicTrial.answerMs() = (state.value as TrialState.Done).answerMs

    private suspend fun MicTrial.answered(spoken: Boolean = false): Badge {
        val badge = thinking()
        if (spoken) badge.at(2_000, FromPhone.Speaking(1u, true))
        badge.at(3_000, FromPhone.Answer(1u, "Because.", false))
        return badge
    }

    @Test
    fun theVoiceThatComesAfterTheAnswerIsKeptUntilItEnds() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.answered()
        assertTrue(trial.voicing.value)
        badge.send(FromPhone.Speaking(1u, true))
        elapse()
        assertTrue(trial.voicing.value)
        badge.send(FromPhone.Speaking(1u, false))
        assertFalse(trial.voicing.value)
    }

    @Test
    fun aVoiceThatStartedBeforeTheAnswerIsKeptUntilItEnds() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.answered(spoken = true)
        elapse()
        assertTrue(trial.voicing.value)
        badge.send(FromPhone.Speaking(1u, false))
        assertFalse(trial.voicing.value)
    }

    @Test
    fun anAnswerThatIsNotSpokenIsReleasedAfterTheDelay() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.answered()
        assertEquals(3_000L, delayed.single().first)
        assertTrue(trial.voicing.value)
        elapse()
        assertFalse(trial.voicing.value)
    }

    @Test
    fun aFailureAClosureAndATakeoverReleaseTheVoice() = runBlocking<Unit> {
        val engine = engine()
        val ends = listOf<(MicTrial, Badge) -> Unit>(
            { _, badge -> badge.send(FromPhone.Failed(1u, Failure.VoiceUnavailable)) },
            { trial, _ -> trial.close() },
            { _, badge -> badge.replaced() },
        )
        for (end in ends) {
            val trial = trial(engine)
            val badge = trial.answered(spoken = true)
            assertTrue(trial.voicing.value)
            end(trial, badge)
            assertFalse(trial.voicing.value)
            trial.close()
            fake.sockets.clear()
        }
    }

    @Test
    fun anApprovalIsNotAwaitedForEver() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.thinking()
        badge.send(FromPhone.Approval(1u))
        badge.send(FromPhone.Approval(1u))
        assertEquals(10 * 60_000L, delayed.single().first)
        assertEquals(TrialState.Waiting, trial.state.value)
        elapse()
        assertEquals(TrialState.Failed("La réponse est dans Open WebUI."), trial.state.value)
        assertEquals(listOf("La réponse est dans Open WebUI."), failures)
    }

    @Test
    fun anApprovalAnsweredInTimeStaysAnswered() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.thinking()
        badge.send(FromPhone.Approval(1u))
        badge.send(FromPhone.Answer(1u, "Because.", false))
        elapse()
        assertTrue(trial.state.value is TrialState.Done)
        assertTrue(failures.isEmpty())
    }

    @Test
    fun aFailedTrialIsKeptAsTheLastError() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.thinking().send(FromPhone.Failed(1u, Failure.VoiceUnavailable))
        assertEquals(listOf("Service vocal indisponible"), failures)
        noMic = true
        trial.start()
        trial.reach<TrialState.Failed>()
        assertEquals("Le micro ne s'ouvre pas.", failures.last())
    }

    @Test
    fun aPauseClosesATrialThatListens() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.talk()
        trial.pause()
        assertEquals(TrialState.Idle, trial.state.value)
        until { mics.single().closed.get() }
    }

    @Test
    fun aPauseLeavesTheAnswerAndTheApprovalToCome() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.thinking()
        trial.pause()
        assertEquals(TrialState.Thinking, trial.state.value)
        badge.at(2_000, FromPhone.Approval(1u))
        trial.pause()
        assertEquals(TrialState.Waiting, trial.state.value)
        badge.at(4_000, FromPhone.Answer(1u, "Because.", false))
        trial.pause()
        assertEquals("Because.", (trial.state.value as TrialState.Done).answer)
    }

    @Test
    fun measuresFromTheEndOfThePhrase() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.talk()
        assertEquals(TrialState.Talking(50), trial.state.value)
        trial.send()
        assertEquals(TrialState.Done("Why?", 0, "Because.", 0), trial.reach<TrialState.Done>())
        assertTrue(mics.single().closed.get())
        trial.close()
        assertEquals(TrialState.Idle, trial.state.value)
    }

    @Test
    fun theAnswerIsTimedFromItsFirstSound() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.thinking()
        badge.at(1_800, FromPhone.Understood(1u, "Why?"))
        badge.at(2_500, FromPhone.Speaking(1u, true))
        badge.at(4_000, FromPhone.Answer(1u, "Because.", false))
        assertEquals(TrialState.Done("Why?", 800, "Because.", 1_500), trial.state.value)
    }

    @Test
    fun anAnswerWithoutSoundIsTimedFromItsText() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.thinking().at(3_000, FromPhone.Answer(1u, "Because.", false))
        assertEquals(2_000L, trial.answerMs())
    }

    @Test
    fun wordsBeforeADelegationDoNotCount() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.thinking()
        badge.at(1_200, FromPhone.Speaking(1u, true))
        badge.at(1_500, FromPhone.Speaking(1u, false))
        badge.at(2_500, FromPhone.Speaking(1u, true))
        badge.at(4_000, FromPhone.Answer(1u, "Because.", false))
        assertEquals(1_500L, trial.answerMs())
    }

    @Test
    fun anApprovalIsWaitedForAndCanBeLeft() = runBlocking<Unit> {
        fake.delegates = true
        val trial = trial(engine())
        trial.talk()
        trial.send()
        until { web.asked.isNotEmpty() }
        web.tool(web.messages().last().getValue("id").toString().trim('"'), "pending")
        trial.reach<TrialState.Waiting>()
        trial.close()
        assertEquals(TrialState.Idle, trial.state.value)
    }

    @Test
    fun theAnswerOrAFailureEndsTheWaitForAnApproval() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.thinking()
        badge.at(2_000, FromPhone.Approval(1u))
        assertEquals(TrialState.Waiting, trial.state.value)
        badge.at(3_000, FromPhone.Answer(1u, "Because.", false))
        assertEquals(2_000L, trial.answerMs())
        trial.close()
        val next = trial.thinking()
        next.send(FromPhone.Approval(1u))
        next.send(FromPhone.Failed(1u, Failure.ModelFailed))
        assertEquals(TrialState.Failed("Échec"), trial.state.value)
    }

    @Test
    fun anAnswerAfterClosingIsIgnored() = runBlocking<Unit> {
        val trial = trial(engine())
        val badge = trial.thinking()
        trial.close()
        badge.send(FromPhone.Answer(1u, "Because.", false))
        assertEquals(TrialState.Idle, trial.state.value)
    }

    @Test
    fun sendFollowsTheLastOfTheVoice() = runBlocking<Unit> {
        pace = 300
        val trial = trial(engine())
        trial.start()
        until { mics.size == 1 && mics.single().chunks.get() >= 2 }
        // In the middle of a read, whose voice still belongs to the phrase.
        delay(100)
        trial.send()
        trial.reach<TrialState.Done>()
        // 40 ms at 24 kHz for each chunk of the microphone.
        val heard = commands("input_audio_buffer.append").sumOf { it.pcm().size }
        assertTrue("$heard", heard > mics.single().chunks.get() * 1_920 - 960)
    }

    @Test
    fun talkingEndsAfterAMinuteAndSendsNothing() = runBlocking<Unit> {
        val trial = trial(engine())
        trial.talk()
        now.set(59_999)
        delay(100)
        assertTrue(trial.state.value is TrialState.Talking)
        now.set(60_000)
        trial.reach<TrialState.Idle>()
        until { mics.single().closed.get() }
        delay(500)
        assertTrue(commands("bridge.respond").isEmpty())
    }

    @Test
    fun closingWhileTheMicrophoneOpensReleasesIt() = runBlocking<Unit> {
        val latch = CountDownLatch(1)
        opening = latch
        val trial = trial(engine())
        trial.start()
        assertTrue("start waited for the microphone", mics.isEmpty())
        trial.close()
        latch.countDown()
        until { mics.size == 1 && mics.single().closed.get() }
        assertEquals(0, mics.single().chunks.get())
        assertEquals(TrialState.Idle, trial.state.value)
    }

    @Test
    fun aDeniedPermissionIsSaid() = runBlocking<Unit> {
        denied = true
        val trial = trial(engine())
        trial.start()
        assertEquals(TrialState.Failed("Autorise le micro pour essayer un appel."), trial.reach<TrialState.Failed>())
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
        assertTrue(commands("bridge.respond").isEmpty())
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
        assertEquals(TrialState.Failed("Le micro ne s'ouvre pas."), trial.reach<TrialState.Failed>())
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

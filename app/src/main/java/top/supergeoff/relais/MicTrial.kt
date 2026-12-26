package top.supergeoff.relais

import java.util.UUID
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import relay.link.Failure
import relay.link.FromPhone
import relay.link.ToPhone

/** 40 ms of PCM 16 bit mono at 16 kHz. */
internal const val MIC_CHUNK = 1_280

/** Each trial is a badge that has just started, so its take is the first one. */
private const val TURN = 1u

private const val LONGEST_PHRASE_MS = 60_000L

/** How long the voice of an answer may take to start once its text is there. */
private const val VOICE_WAIT_MS = 3_000L

/** After that, the phone has changed conversation: the answer of an approval does not come here any more. */
private const val APPROVAL_WAIT_MS = 10 * 60_000L

private fun afterDelay(ms: Long, action: () -> Unit) {
    thread(name = "relais-voice-wait", isDaemon = true) {
        Thread.sleep(ms)
        action()
    }
}

sealed interface TrialState {
    data object Idle : TrialState

    /** [level] is the peak of the last chunk, from 0 to 100. */
    data class Talking(val level: Int) : TrialState

    data object Thinking : TrialState

    /** The model waits for an approval in Open WebUI. */
    data object Waiting : TrialState

    /** [saidMs] and [answerMs] run from the end of the phrase. */
    data class Done(val said: String, val saidMs: Long, val answer: String, val answerMs: Long) : TrialState

    data class Failed(val text: String) : TrialState
}

interface Mic {
    /** Waits for sound, PCM 16 bit mono at 16 kHz. Returns the bytes read, negative when the microphone failed. */
    fun read(pcm: ByteArray): Int

    fun close()
}

/** What the badge writes for each failure. */
internal fun words(failure: Failure) = when (failure) {
    Failure.PhoneMissing -> "Téléphone introuvable"
    Failure.NoNetwork -> "Pas de réseau"
    Failure.LinkLost -> "Liaison Bluetooth coupée"
    Failure.VoiceUnavailable -> "Service vocal indisponible"
    Failure.NotUnderstood -> "Je n'ai pas compris"
    Failure.ModelFailed -> "Échec"
    Failure.SessionExpired -> "Reconnecte-toi sur le téléphone"
}

/**
 * A call tried with the microphone of the phone in place of the badge. It makes a real conversation.
 * The screen calls [pause] when it leaves the foreground. Every method may be called from any thread.
 * [mic] may take a moment: it gives null when the microphone does not open, and throws a [SecurityException]
 * without the permission. [ticks] is a monotonic time in milliseconds.
 */
class MicTrial(
    private val engine: Engine,
    private val mic: () -> Mic?,
    private val ticks: () -> Long,
    /** Told why a trial failed, with the words of the page. */
    private val failed: (String) -> Unit = {},
    private val later: (Long, () -> Unit) -> Unit = ::afterDelay,
) {
    private val current = MutableStateFlow<TrialState>(TrialState.Idle)
    val state: StateFlow<TrialState> = current

    private val speaking = MutableStateFlow(false)

    /** The voice of an answered trial plays, or is about to: the app must stay alive for it. */
    val voicing: StateFlow<Boolean> = speaking

    /** The wait for that voice to start. */
    private var awaited: Any? = null

    /** The trial that the engine serves. */
    private var run: Run? = null

    private inner class Run : Badge {
        lateinit var link: Link

        /** Set to stop the microphone, and run once it is closed. */
        @Volatile var end: (() -> Unit)? = null
        var startedAt = 0L
        var sentAt = 0L
        /** When the sound that the answer will be timed from started. */
        var soundAt: Long? = null
        var said = ""
        var voiceOn = false
        var saidMs = 0L

        override fun send(message: FromPhone) = synchronized(this@MicTrial) {
            if (run === this) received(this, message)
        }

        override fun replaced() = synchronized(this@MicTrial) {
            if (run === this) takenOver(this)
        }
    }

    /** The badge of the trial under way, which the tests speak to. */
    internal val badge: Badge? @Synchronized get() = run

    private val answering get() = current.value.let { it == TrialState.Thinking || it == TrialState.Waiting }

    private val busy get() = current.value is TrialState.Talking || answering

    @Synchronized
    fun start() {
        if (busy) return
        drop()
        val next = Run()
        val link = engine.borrow(next, UUID.randomUUID().toString())
        if (link == null) {
            fail("Le badge est relié. Attends qu'il se rendorme.")
            return
        }
        next.link = link
        next.startedAt = ticks()
        run = next
        engine.receive(link, ToPhone.NewConversation)
        engine.receive(link, ToPhone.Start(TURN))
        current.value = TrialState.Talking(0)
        thread(name = "relais-trial") { capture(next) }
    }

    @Synchronized
    fun send() {
        val of = run ?: return
        if (current.value !is TrialState.Talking) return
        of.sentAt = ticks()
        current.value = TrialState.Thinking
        // After the last of the voice.
        of.end = { engine.receive(of.link, ToPhone.Send(TURN)) }
    }

    /** The screen is left: the microphone is never left open, but what is asked goes on to its answer. */
    @Synchronized
    fun pause() {
        if (current.value is TrialState.Talking) close()
    }

    @Synchronized
    fun close() {
        drop()
        current.value = TrialState.Idle
    }

    /** Silences what the trial says, forgets its phrase and frees the place of the badge. */
    private fun drop() {
        quiet()
        val of = run ?: return
        run = null
        of.end = {}
        engine.receive(of.link, ToPhone.Mute(TURN))
        engine.receive(of.link, ToPhone.Discard(TURN))
        engine.leave(of.link)
    }

    private fun fail(text: String) {
        current.value = TrialState.Failed(text)
        failed(text)
    }

    private fun awaitApproval(of: Run) {
        current.value = TrialState.Waiting
        later(APPROVAL_WAIT_MS) {
            synchronized(this) {
                if (run === of && current.value == TrialState.Waiting) {
                    drop()
                    fail("La réponse est dans Open WebUI.")
                }
            }
        }
    }

    /** No voice of the trial is to be waited for any more. */
    private fun quiet() {
        awaited = null
        speaking.value = false
    }

    /** Once the answer is there: its voice plays already, or has a moment to start. */
    private fun awaitVoice(of: Run) {
        speaking.value = true
        if (of.voiceOn) return
        val mine = Any()
        awaited = mine
        later(VOICE_WAIT_MS) {
            synchronized(this) { if (awaited === mine) quiet() }
        }
    }

    /** Runs on its own thread, which alone opens, reads and closes the microphone. */
    private fun capture(of: Run) {
        val opened = runCatching(mic)
        val from = opened.getOrNull()
        if (from == null) {
            val denied = opened.exceptionOrNull() is SecurityException
            synchronized(this) {
                if (run === of && busy) {
                    drop()
                    fail(if (denied) "Autorise le micro pour essayer un appel." else "Le micro ne s'ouvre pas.")
                }
            }
            return
        }
        val pcm = ByteArray(MIC_CHUNK)
        try {
            while (of.end == null) {
                val read = from.read(pcm)
                if (read < 0) break
                if (read == 0) continue
                engine.audio(of.link, TURN.toInt(), pcm.copyOf(read))
                synchronized(this) {
                    if (of.end == null) {
                        if (ticks() - of.startedAt >= LONGEST_PHRASE_MS) {
                            close()
                        } else {
                            current.value = TrialState.Talking(level(pcm, read))
                        }
                    }
                }
            }
        } catch (_: RuntimeException) {
            // Told below as a microphone that stopped.
        } finally {
            runCatching(from::close)
        }
        synchronized(this) {
            val end = of.end
            if (end != null) {
                end()
            } else {
                drop()
                fail("Le micro s'est arrêté.")
            }
        }
    }

    private fun level(pcm: ByteArray, size: Int): Int {
        var peak = 0
        for (index in 0 until size - 1 step 2) {
            val sample = (pcm[index].toInt() and 0xff) or (pcm[index + 1].toInt() shl 8)
            peak = maxOf(peak, abs(sample))
        }
        return peak * 100 / 32_768
    }

    private fun received(of: Run, message: FromPhone) {
        when (message) {
            // The account changed: nothing of the trial belongs to the new one.
            is FromPhone.Link -> if (!message.on) close()
            is FromPhone.Understood -> {
                of.said = message.text
                of.saidMs = ticks() - of.sentAt
            }
            is FromPhone.Speaking -> if (message.turn == TURN) {
                of.voiceOn = message.on
                if (answering) {
                    // What stops before the answer was said before a delegation or for an approval.
                    of.soundAt = if (message.on) of.soundAt ?: ticks() else null
                } else if (current.value is TrialState.Done) {
                    awaited = null
                    speaking.value = message.on
                }
            }
            is FromPhone.Approval -> if (current.value == TrialState.Thinking && message.turn == TURN) awaitApproval(of)
            is FromPhone.Answer -> if (answering && message.turn == TURN) {
                val answerMs = (of.soundAt ?: ticks()) - of.sentAt
                // Before the state: whoever sees the answer sees that its voice is awaited.
                awaitVoice(of)
                current.value = TrialState.Done(of.said, of.saidMs, message.text, answerMs)
            }
            is FromPhone.Failed -> {
                quiet()
                if (busy) {
                    of.end = of.end ?: {}
                    fail(words(message.failure))
                }
            }
            else -> Unit
        }
    }

    /** A badge woke: what it replaced is no longer listened to. A result already shown stays. */
    private fun takenOver(of: Run) {
        run = null
        of.end = {}
        quiet()
        if (busy) fail("Le badge a pris la main.")
    }
}

package top.supergeoff.relais

import android.Manifest
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import relay.Cue
import relay.Phone
import relay.call.AudioLine
import relay.call.LineSpeaker
import relay.call.OUTPUT_BUFFER
import relay.call.OUTPUT_RATE
import relay.call.Speaker

/** How long a chime may take beyond its own length, and then to leave the device. */
private const val BEEP_WAIT = 1_000L
private const val BEEP_DRAIN = 100L
/** Zeros after a chime, in milliseconds, so that its last samples leave the buffers. */
private const val BEEP_TAIL = 30

/**
 * The sound of the phone: the voice of the answer, behind the queue of [LineSpeaker], and the chimes
 * of « Bip », on a thread of their own. Lines are opened on the thread of the
 * speaker, which alone may wait there for the routing of a line; neither the main thread nor the queue of
 * the phone does. Everything else, but [chime], comes from the main thread.
 */
class Sound(context: Context, private val settings: Settings, private val badge: BadgeOutput) : AutoCloseable {
    private val context = context.applicationContext
    private val audio = this.context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    /** Guards what follows. A line never takes it from inside the speaker: that would deadlock. */
    private val lock = Any()
    private var route: Route = Route.Silent
    private var phone: Phone? = null
    private var line: TrackLine? = null
    private var badgeLine: BadgeLine? = null
    /** A new stream for each line of the badge, from a start that an earlier run of the app did not use. */
    private val streams = AtomicInteger(Random.nextInt())

    /** A device not played on: not tried again until the route changes or the call ends. */
    @Volatile private var banned: Int? = null

    /** Changes of route: a line opened meanwhile is out of date. */
    @Volatile private var routes = 0

    private val found = MutableStateFlow(emptyList<Output>())
    val outputs: StateFlow<List<Output>> = found

    private var devices = emptyList<Device>()

    /** Chimes are played one at a time, away from the queue of the phone. */
    private val beeps = Executors.newSingleThreadExecutor()
    /** An alert has no chime yet. */
    private val chimes = (Cue.entries - Cue.ALERT).associateWith { cue ->
        val file = when (cue) {
            Cue.OPEN -> R.raw.open
            Cue.SENT -> R.raw.sent
            else -> R.raw.cancelled
        }
        chimeSamples(this.context.resources.openRawResource(file).use { it.readBytes() })
    }

    /** The number of the last chime asked for, which replaces the one still playing. */
    private val asked = AtomicInteger()
    @Volatile private var closed = false

    private val line24k = LineSpeaker(::open)
    val speaker: Speaker = line24k

    private val watcher = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) =
            refresh(removed = removed.filter { it.isSink }.map { it.id }.toSet())
    }

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refresh(noisy = true)
    }

    init {
        refresh()
        badge.listener = { main.post { if (!closed) refresh() } }
        audio.registerAudioDeviceCallback(watcher, main)
        this.context.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        line24k.start()
    }

    /** Tells the phone each change of route, before the new route is used. */
    fun attach(phone: Phone) = synchronized(lock) {
        this.phone = phone
        phone.output(route == Route.Silent)
    }

    /** To be called when the answer or the chosen device was changed. */
    fun changed() = refresh()

    /** A device not played on during the call is tried again at the next one. */
    fun callEnded() {
        synchronized(lock) { banned = null }
        refresh()
    }

    /** The chime of [cue], if the beep is set on the phone. From any thread, returns at once. */
    fun chime(cue: Cue) {
        if (cue !in chimes) return
        val since = System.nanoTime()
        val number = asked.incrementAndGet()
        // Refused once closed.
        runCatching { beeps.execute { runCatching { play(cue, number, since) } } }
    }

    override fun close() {
        closed = true
        badge.listener = {}
        beeps.shutdown()
        main.removeCallbacksAndMessages(null)
        audio.unregisterAudioDeviceCallback(watcher)
        context.unregisterReceiver(noisy)
        synchronized(lock) {
            routes++
            phone = null
            line?.kill()
        }
        // Outside the lock: the thread of the speaker may be waiting for it.
        line24k.close()
    }

    private fun refresh(removed: Set<Int> = emptySet(), noisy: Boolean = false) {
        synchronized(lock) {
            devices = scan()
            found.value = outputs(devices)
            val gone = lost(route, removed, noisy)
            // Warned but still listed: silent until Android has removed it.
            val next = if (noisy && gone) {
                Route.Silent
            } else {
                route(settings.answer, settings.device, found.value, badge.sink != null)
            }
            reroute(route, next, gone, { phone?.output(it) }, ::use)
        }
    }

    private fun use(next: Route) {
        route = next
        routes++
        banned = null
        line?.kill()
        badgeLine?.kill()
    }

    private fun scan() = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { info ->
        Device(
            info.id, info.type, shownAddress(info.address), info.label(),
            watch = classOf(info) == BluetoothClass.Device.WEARABLE_WRIST_WATCH,
        )
    }

    /** Unknown without the permission: the device then counts as earphones. */
    private fun classOf(info: AudioDeviceInfo): Int? {
        if (!isBluetooth(info.type)) return null
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        return try {
            val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            adapter?.getRemoteDevice(info.address)?.bluetoothClass?.deviceClass
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            // The address is hidden.
            null
        }
    }

    /** Null keeps the voice silent: it drains at its pace. Runs on the thread of the speaker. */
    private fun open(): AudioLine? {
        val wanted: Output
        val wantedType: Int
        val routesThen: Int
        synchronized(lock) {
            // No audio focus: what plays on the phone goes on.
            if (route == Route.Badge) {
                val sink = badge.sink ?: return null
                return BadgeLine(sink, streams.getAndIncrement(), System::nanoTime).also { badgeLine = it }
            }
            routesThen = routes
            val on = route as? Route.On
            // Silent, the only voice that still comes here is the replay asked on the badge.
            val output = on?.output ?: found.value.firstOrNull { it.kind == Kind.PHONE }
            wanted = output?.takeIf { it.id != banned } ?: return null
            wantedType = devices.firstOrNull { it.id == wanted.id }?.type ?: AudioDeviceInfo.TYPE_UNKNOWN
        }
        // This request only: asking for a new one takes the focus from our own previous one.
        val interrupted = AtomicBoolean()
        fun stale() = interrupted.get() || routes != routesThen
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        lateinit var focus: AudioFocusRequest
        focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener({ change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    interrupted.set(true)
                    focusLost(focus)
                }
            }, main)
            .build()
        var opened: TrackLine? = null
        try {
            val granted = audio.requestAudioFocus(focus)
            if (!mayOpen(audio.mode, granted)) return null
            val target = find(wanted, wantedType) ?: return null
            val made = TrackLine(track(attributes), target, focus, wanted.id, routesThen)
            opened = made
            if (!made.track.setPreferredDevice(target)) return null
            if (!made.start(::stale)) {
                synchronized(lock) { if (!stale()) banned = wanted.id }
                return null
            }
            synchronized(lock) {
                if (stale()) return null
                line = made
            }
            opened = null
            return made
        } catch (_: RuntimeException) {
            return null
        } finally {
            // Whatever was not handed over is given back.
            val made = opened
            if (made != null) made.close() else if (line?.focus !== focus) audio.abandonAudioFocusRequest(focus)
        }
    }

    /** The device of [wanted] as Android lists it now. */
    private fun find(wanted: Output, type: Int): AudioDeviceInfo? {
        val list = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return list.firstOrNull { it.id == wanted.id }
            ?: list.firstOrNull { sameDevice(it.type, it.address, it.label(), type, wanted.address, wanted.name) }
    }

    /**
     * Without audio focus: what plays on the phone goes on. [since] is when the message of the badge was told.
     * A later chime than [number] ends this one, and so does [chimeStops].
     */
    private fun play(cue: Cue, number: Int, since: Long) {
        fun replaced() = closed || asked.get() != number
        if (replaced()) return
        val wanted: Output
        val type: Int
        synchronized(lock) {
            wanted = beepOutput(settings.beep, settings.device, found.value, audio.mode) ?: return
            type = devices.firstOrNull { it.id == wanted.id }?.type ?: AudioDeviceInfo.TYPE_UNKNOWN
        }
        val target = find(wanted, type) ?: return
        val track = track(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
            CHIME_RATE,
        )
        try {
            if (!track.setPreferredDevice(target)) return
            // Nothing is heard unless Android routes the track to the device asked for.
            val lead = confirm(track, target, CHIME_RATE, ::replaced) ?: return
            val chime = chimes.getValue(cue)
            val end = lead + chime.size
            val pcm = chime.copyOf(chime.size + CHIME_RATE * BEEP_TAIL / 1000)
            val stamp = AudioTimestamp()
            var written = 0
            var first: Long? = null
            fun taken() = chimeStops(track.routedDevice?.isSame(target), audio.mode)
            var stopped = taken()
            val limit = SystemClock.elapsedRealtime() + pcm.size * 1000L / CHIME_RATE + BEEP_WAIT
            while (!stopped && !replaced() && head(track) < end && SystemClock.elapsedRealtime() < limit) {
                // Never blocking: a later chime must be able to end this one.
                val count = track.write(pcm, written, pcm.size - written, AudioTrack.WRITE_NON_BLOCKING)
                check(count >= 0)
                written += count
                if (first == null && head(track) > lead) {
                    first = if (track.getTimestamp(stamp)) {
                        presentedAt(lead, stamp.framePosition, stamp.nanoTime, CHIME_RATE)
                    } else {
                        System.nanoTime()
                    }
                }
                SystemClock.sleep(5)
                stopped = taken()
            }
            first?.let { Log.d("RELAIS", "chime $cue: first sample after ${(it - since) / 1_000_000} ms") }
            // What the mixer took is still on its way out.
            if (stopped) {
                // Nothing of it is heard anywhere else.
                track.pause()
                track.flush()
            } else if (!replaced()) {
                SystemClock.sleep(BEEP_DRAIN)
            }
        } finally {
            track.release()
        }
    }

    /**
     * Plays silence until Android has routed the track to [target]. Returns the samples of silence written,
     * or null when it did not within [ROUTE_WAIT].
     */
    private fun confirm(track: AudioTrack, target: AudioDeviceInfo, rate: Int, stale: () -> Boolean): Long? {
        // A short sound must be played without filling the whole buffer.
        track.setStartThresholdInFrames(rate / 50)
        track.play()
        val silence = ByteArray(rate / 100 * 2)
        val since = SystemClock.elapsedRealtime()
        var lead = 0L
        while (!stale()) {
            val taken = track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
            check(taken >= 0)
            lead += taken / 2
            when (routing(false, track.routedDevice?.isSame(target), SystemClock.elapsedRealtime() - since)) {
                Routing.CONFIRMED -> return lead
                Routing.FAILED -> return null
                Routing.WAIT -> SystemClock.sleep(10)
            }
        }
        return null
    }

    private fun head(track: AudioTrack) = track.playbackHeadPosition.toLong() and 0xffffffffL

    private fun AudioDeviceInfo.label() = productName?.toString().orEmpty()

    private fun AudioDeviceInfo.isSame(other: AudioDeviceInfo) =
        sameDevice(type, address, label(), other.type, other.address, other.label())

    /** A phone call, or another app, takes the sound: we do not talk over it. */
    private fun focusLost(focus: AudioFocusRequest) {
        synchronized(lock) {
            line?.takeIf { it.focus === focus }?.kill()
        }
    }

    private fun track(attributes: AudioAttributes, rate: Int = OUTPUT_RATE): AudioTrack {
        val format = AudioFormat.Builder()
            .setSampleRate(rate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val least = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(format)
            .setBufferSizeInBytes(maxOf(least, OUTPUT_BUFFER))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    /**
     * Written and closed by the speaker. Once [kill]ed it throws where the speaker reads it, which then
     * finishes the voice under way without sound.
     */
    private inner class TrackLine(
        val track: AudioTrack,
        private val target: AudioDeviceInfo,
        val focus: AudioFocusRequest,
        private val outputId: Int,
        private val openedAt: Int,
    ) : AudioLine {
        @Volatile private var dead = false
        private var released = false

        /** What the track did not take at once. */
        private var held: ByteArray? = null
        private var written = 0L

        /** Samples of silence written before the voice, while the routing was being confirmed. */
        private var lead = 0L

        private val routed = AudioRouting.OnRoutingChangedListener { checkRoute() }

        /** False when the track was not routed to the device asked for: no voice was written. */
        fun start(stale: () -> Boolean): Boolean {
            lead = confirm(track, target, OUTPUT_RATE, stale) ?: return false
            track.addOnRoutingChangedListener(routed, main)
            return true
        }

        private fun onTarget() = track.routedDevice?.isSame(target)

        override val free: Int
            get() {
                check(!dead)
                flush()
                if (held != null) return 0
                val size = minOf(OUTPUT_BUFFER, track.bufferSizeInFrames * 2)
                // The silence still in the buffer takes room as well.
                return (size - (written + (lead - head(track)) * 2)).toInt().coerceIn(0, size)
            }

        override val position: Long
            get() {
                check(!dead)
                flush()
                return heard(head(track), lead)
            }

        override fun write(pcm: ByteArray, offset: Int, length: Int) {
            written += length
            push(pcm.copyOfRange(offset, offset + length))
            checkRoute()
        }

        private fun flush() {
            held?.let(::push)
        }

        private fun push(bytes: ByteArray) {
            val taken = track.write(bytes, 0, bytes.size, AudioTrack.WRITE_NON_BLOCKING)
            check(taken >= 0)
            held = if (taken < bytes.size) bytes.copyOfRange(taken, bytes.size) else null
        }

        /** Android may route a track elsewhere than asked: it is then stopped rather than heard aloud. */
        private fun checkRoute() {
            synchronized(this) {
                if (released || dead || routing(true, onTarget(), 0) != Routing.FAILED) return
            }
            kill()
            // At once, before the speaker opens a line again, and without the lock of the sound: this may
            // run inside the speaker.
            if (routes == openedAt) banned = outputId
        }

        /** Silences at once, from any thread. The speaker closes the line afterwards. */
        fun kill() = synchronized(this) {
            dead = true
            if (!released) runCatching { track.pause() }
        }

        override fun close() {
            synchronized(this) {
                if (released) return
                released = true
                runCatching {
                    track.removeOnRoutingChangedListener(routed)
                    track.pause()
                    track.flush()
                }
                track.release()
            }
            // It stays the current line until another one is made: a ban posted by it still applies.
            audio.abandonAudioFocusRequest(focus)
        }
    }
}

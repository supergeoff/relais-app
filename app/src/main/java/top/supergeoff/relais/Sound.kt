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
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import relay.Phone
import relay.call.AudioLine
import relay.call.LineSpeaker
import relay.call.OUTPUT_BUFFER
import relay.call.OUTPUT_RATE
import relay.call.Speaker

/** What became of a trial sound. */
enum class Heard {
    PLAYING, PLAYED, NOT_REACHED, REFUSED, DEVICE_REFUSED, NOT_FOR_CALLS, ROUTE_CHANGED, ELSEWHERE, NOT_CONFIRMED, FAILED
}

private enum class CallDevice { ACTIVE, REFUSED, NOT_REACHED, STALE }

private const val CALL_DEVICE_WAIT = 5_000L

/**
 * The sound of the phone, behind the queue of [LineSpeaker]. Lines are opened on the thread of the
 * speaker, which alone may wait there for a call device; neither the main thread nor the queue of the
 * phone does. Everything else comes from the main thread.
 */
class Sound(context: Context, private val settings: Settings) : AutoCloseable {
    private val context = context.applicationContext
    private val audio = this.context.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    /** Guards what follows. A line never takes it from inside the speaker: that would deadlock. */
    private val lock = Any()
    private var route: Route = Route.Silent
    private var phone: Phone? = null
    private var line: TrackLine? = null
    private var trial: Trial? = null
    private var holdsCall = false

    /** A device not reached, or not played on: not tried again until the route changes or the call ends. */
    @Volatile private var banned: Int? = null

    /** Changes of route, and calls ended: a line opened meanwhile is out of date. */
    @Volatile private var routes = 0
    @Volatile private var ended = 0

    private val found = MutableStateFlow(emptyList<Output>())
    val outputs: StateFlow<List<Output>> = found

    /** Every device that Android lists, for the trial screen. */
    internal var devices = emptyList<Device>()
        private set

    /** Called on the main thread each time the devices were listed again. */
    internal var onScan: (() -> Unit)? = null

    private val line24k = LineSpeaker(::open)
    val speaker: Speaker = line24k

    private class Trial(val output: Output, val heard: (Heard) -> Unit) {
        @Volatile var line: TrackLine? = null
    }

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
        audio.registerAudioDeviceCallback(watcher, main)
        this.context.registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        scope.launch { line24k.idle.collect { played() } }
        line24k.start()
    }

    /** Tells the phone each change of route, before the new route is used. */
    fun attach(phone: Phone) = synchronized(lock) {
        this.phone = phone
        phone.output(route == Route.Silent)
    }

    /** To be called when the mode or the chosen device was changed. */
    fun changed() = refresh()

    /** Gives the call device back. */
    fun callEnded() {
        synchronized(lock) {
            ended++
            banned = null
            if (holdsCall) {
                line?.kill()
                giveCallBack()
            }
        }
        refresh()
    }

    override fun close() {
        onScan = null
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        audio.unregisterAudioDeviceCallback(watcher)
        context.unregisterReceiver(noisy)
        synchronized(lock) {
            routes++
            trial = null
            phone = null
            line?.kill()
        }
        // Outside the lock: the thread of the speaker may be waiting for it.
        line24k.close()
        synchronized(lock) { giveCallBack() }
    }

    /**
     * Plays the trial sound on [output], whatever the route. False while another one plays.
     * [heard] is called on the main thread.
     */
    internal fun trial(output: Output, heard: (Heard) -> Unit): Boolean {
        synchronized(lock) {
            if (trial != null) return false
            banned = null
            giveCallBack()
            trial = Trial(output, heard)
        }
        line24k.stop()
        heard(Heard.PLAYING)
        line24k.play(tone())
        return true
    }

    /** The queue was played to its end. */
    private fun played() {
        val current = synchronized(lock) { trial } ?: return
        // A moment more for the last samples to be heard before the call device is given back.
        main.postDelayed({
            val whole = (current.line?.reached ?: 0) >= TONE_SAMPLES
            finish(current, if (whole) Heard.PLAYED else Heard.FAILED)
        }, 500)
    }

    private fun finish(current: Trial, result: Heard) {
        synchronized(lock) {
            if (trial !== current) return
            trial = null
        }
        current.heard(result)
        callEnded()
    }

    private fun refresh(removed: Set<Int> = emptySet(), noisy: Boolean = false) {
        synchronized(lock) {
            devices = scan()
            found.value = outputs(devices)
            val gone = lost(route, removed, noisy)
            // Warned but still listed: silent until Android has removed it.
            val next = if (noisy && gone) Route.Silent else route(settings.mode, settings.device, found.value)
            reroute(route, next, gone, { phone?.output(it) }, ::use)
        }
        onScan?.invoke()
    }

    private fun use(next: Route) {
        route = next
        routes++
        banned = null
        trial?.let { main.post { finish(it, Heard.ROUTE_CHANGED) } }
        line?.kill()
        giveCallBack()
    }

    private fun scan(): List<Device> {
        fun read(info: AudioDeviceInfo, media: Boolean, bluetoothClass: Int? = classOf(info)) = Device(
            info.id, info.type, info.address, info.productName?.toString().orEmpty(),
            media = media, call = !media, watch = bluetoothClass == BluetoothClass.Device.WEARABLE_WRIST_WATCH,
            bluetoothClass = bluetoothClass,
        )
        return merge(
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { read(it, true) },
            audio.availableCommunicationDevices.map { read(it, false) },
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
        val asCall: Boolean
        val current: Trial?
        val routesThen: Int
        val endedThen: Int
        synchronized(lock) {
            current = trial
            routesThen = routes
            endedThen = ended
            val on = route as? Route.On
            // Silent, the only voice that still comes here is the replay asked on the badge.
            val output = current?.output ?: on?.output ?: found.value.firstOrNull { it.kind == Kind.PHONE }
            wanted = output?.takeIf { it.id != banned } ?: return null
            asCall = if (current != null) wanted.kind == Kind.CALL_ONLY else on?.asCall == true
            wantedType = if (asCall) {
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            } else {
                devices.firstOrNull { it.id == wanted.id }?.type ?: AudioDeviceInfo.TYPE_UNKNOWN
            }
        }
        // This request only: asking for a new one takes the focus from our own previous one.
        val interrupted = AtomicBoolean()
        fun stale() = interrupted.get() || routes != routesThen || (asCall && ended != endedThen)
        fun report(result: Heard) {
            if (current != null) main.post { finish(current, result) }
        }

        val attributes = AudioAttributes.Builder()
            .setUsage(if (asCall) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_ASSISTANT)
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
            val mode = synchronized(lock) {
                audio.mode.takeUnless { holdsCall && it == AudioManager.MODE_IN_COMMUNICATION }
                    ?: AudioManager.MODE_NORMAL
            }
            if (!mayOpen(mode, granted)) {
                report(Heard.REFUSED)
                return null
            }
            val list = if (asCall) {
                audio.availableCommunicationDevices
            } else {
                audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            }
            val target = list.firstOrNull { it.id == wanted.id }
                ?: list.firstOrNull {
                    sameDevice(it.type, it.address, it.label(), wantedType, wanted.address, wanted.name)
                }
            if (target == null) {
                report(if (asCall) Heard.NOT_FOR_CALLS else Heard.FAILED)
                return null
            }
            if (asCall) {
                val taken = takeCallDevice(target, ::stale)
                if (taken != CallDevice.ACTIVE) {
                    if (taken != CallDevice.STALE && !stale()) {
                        synchronized(lock) {
                            if (!stale()) {
                                // So that each voice does not wait again.
                                if (taken == CallDevice.NOT_REACHED) banned = wanted.id
                                giveCallBack()
                            }
                        }
                        report(if (taken == CallDevice.REFUSED) Heard.DEVICE_REFUSED else Heard.NOT_REACHED)
                    }
                    return null
                }
            } else {
                synchronized(lock) { giveCallBack() }
            }
            val made = TrackLine(track(attributes), target, focus, current, wanted.id, routesThen)
            opened = made
            if (!asCall && !made.track.setPreferredDevice(target)) {
                report(Heard.DEVICE_REFUSED)
                return null
            }
            if (!made.start(::stale)) {
                if (!stale()) {
                    synchronized(lock) {
                        if (!stale()) {
                            banned = wanted.id
                            giveCallBack()
                        }
                    }
                    report(if (made.routeKnown) Heard.ELSEWHERE else Heard.NOT_CONFIRMED)
                }
                return null
            }
            synchronized(lock) {
                if (stale()) return null
                line = made
                current?.line = made
            }
            opened = null
            return made
        } catch (_: RuntimeException) {
            synchronized(lock) { giveCallBack() }
            report(Heard.FAILED)
            return null
        } finally {
            if (interrupted.get()) {
                synchronized(lock) { giveCallBack() }
                report(Heard.REFUSED)
            }
            // Whatever was not handed over is given back.
            val made = opened
            if (made != null) made.close() else if (line?.focus !== focus) audio.abandonAudioFocusRequest(focus)
        }
    }

    private fun AudioDeviceInfo.label() = productName?.toString().orEmpty()

    private fun AudioDeviceInfo.isSame(other: AudioDeviceInfo) =
        sameDevice(type, address, label(), other.type, other.address, other.label())

    /** The device is taken only when a sound is about to play, and is active a while after it was asked for. */
    private fun takeCallDevice(device: AudioDeviceInfo, stale: () -> Boolean): CallDevice {
        synchronized(lock) {
            if (stale()) return CallDevice.STALE
            holdsCall = true
            audio.mode = AudioManager.MODE_IN_COMMUNICATION
            if (!audio.setCommunicationDevice(device)) return CallDevice.REFUSED
        }
        val end = SystemClock.elapsedRealtime() + CALL_DEVICE_WAIT
        while (!stale()) {
            val active = audio.communicationDevice
            if (active != null && active.isSame(device)) return CallDevice.ACTIVE
            if (SystemClock.elapsedRealtime() >= end) return CallDevice.NOT_REACHED
            SystemClock.sleep(50)
        }
        return CallDevice.STALE
    }

    /** Under [lock]. */
    private fun giveCallBack() {
        if (!holdsCall) return
        holdsCall = false
        runCatching { audio.clearCommunicationDevice() }
        audio.mode = AudioManager.MODE_NORMAL
    }

    /** A phone call, or another app, takes the sound: we do not talk over it. */
    private fun focusLost(focus: AudioFocusRequest) {
        synchronized(lock) {
            val playing = line?.takeIf { it.focus === focus } ?: return
            playing.report(Heard.REFUSED)
            playing.kill()
            giveCallBack()
        }
    }

    private fun track(attributes: AudioAttributes): AudioTrack {
        val format = AudioFormat.Builder()
            .setSampleRate(OUTPUT_RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val least = AudioTrack.getMinBufferSize(
            OUTPUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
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
        private val trial: Trial?,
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

        /** Whether Android ever said where the track goes. */
        var routeKnown = false
            private set

        /** The last count of samples played. */
        @Volatile var reached = 0L
            private set

        private val routed = AudioRouting.OnRoutingChangedListener { checkRoute() }

        /**
         * Plays silence until Android has routed the track to the device asked for. False when it did not
         * within [ROUTE_WAIT]: no voice was written.
         */
        fun start(stale: () -> Boolean): Boolean {
            // A short sentence must be played without filling the whole buffer.
            track.setStartThresholdInFrames(OUTPUT_RATE / 50)
            track.play()
            val silence = ByteArray(OUTPUT_RATE / 100 * 2)
            val since = SystemClock.elapsedRealtime()
            while (!stale()) {
                val taken = track.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                check(taken >= 0)
                lead += taken / 2
                val onTarget = onTarget()
                if (onTarget != null) routeKnown = true
                when (routing(false, onTarget, SystemClock.elapsedRealtime() - since)) {
                    Routing.CONFIRMED -> {
                        track.addOnRoutingChangedListener(routed, main)
                        return true
                    }
                    Routing.FAILED -> return false
                    Routing.WAIT -> SystemClock.sleep(10)
                }
            }
            return false
        }

        private fun onTarget() = track.routedDevice?.isSame(target)

        private fun head() = track.playbackHeadPosition.toLong() and 0xffffffffL

        override val free: Int
            get() {
                check(!dead)
                flush()
                if (held != null) return 0
                val size = minOf(OUTPUT_BUFFER, track.bufferSizeInFrames * 2)
                // The silence still in the buffer takes room as well.
                return (size - (written + (lead - head()) * 2)).toInt().coerceIn(0, size)
            }

        override val position: Long
            get() {
                check(!dead)
                flush()
                reached = heard(head(), lead)
                return reached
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
            main.post {
                synchronized(lock) { if (line === this && routes == openedAt) giveCallBack() }
                report(Heard.ELSEWHERE)
            }
        }

        fun report(result: Heard) {
            trial?.let { main.post { finish(it, result) } }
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

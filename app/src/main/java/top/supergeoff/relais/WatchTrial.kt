package top.supergeoff.relais

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRouting
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.OutcomeReceiver
import android.os.SystemClock
import android.telecom.CallAttributes
import android.telecom.CallControl
import android.telecom.CallControlCallback
import android.telecom.CallEndpoint
import android.telecom.CallEventCallback
import android.telecom.CallException
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import java.util.function.Consumer
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val AUDIO_WAIT = 5_000L
private const val PLAY_WINDOW = 12_000L
private const val RATE = 24_000
private const val ACCOUNT = "watch-trial"
private val ADDRESS = Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")

/** Also the anonymized form, to keep any of them off the screen. */
private val MASKED = Regex("([0-9A-Fa-fXx]{2}:){5}[0-9A-Fa-f]{2}")

/**
 * Whether an audio device is the wanted hands-free device. Two full addresses decide alone; a hidden
 * or anonymized one leaves the name.
 */
fun isWanted(address: String, name: String, wantedAddress: String, wantedNames: List<String>): Boolean =
    if (ADDRESS.matches(address) && ADDRESS.matches(wantedAddress)) {
        address.equals(wantedAddress, ignoreCase = true)
    } else {
        name.isNotEmpty() && name in wantedNames
    }

/** Runs at once on the main thread, so that a cancelled try has released everything on return. */
private object Main : CoroutineDispatcher() {
    private val handler = Handler(Looper.getMainLooper())
    override fun isDispatchNeeded(context: CoroutineContext) = Looper.myLooper() != handler.looper
    override fun dispatch(context: CoroutineContext, block: Runnable) {
        handler.post(block)
    }
}

/** The way to open the audio of the device. */
enum class Way(val label: String) {
    QUIET("sans appel"), CALL("avec appel"), INCOMING("avec appel entrant"), SIMPLE("appel simple")
}

/** Why a try ends before the tone was played. */
private class Stop(reason: String) : Exception(reason)

/**
 * Temporary trial of two ways to reach a hands-free only device. Everything runs on the main thread,
 * and only while BLUETOOTH_CONNECT is granted. To be deleted with [SoundTrialActivity].
 */
@SuppressLint("MissingPermission")
class WatchTrial(private val context: Context, private val changed: () -> Unit) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Main)
    private var headset: BluetoothHeadset? = null
    private var job: Job? = null
    private var closed = false

    private var since = 0L
    private val lines = mutableListOf<String>()
    val log: String get() = lines.joinToString("\n")
    val busy: Boolean get() = job?.isCompleted == false

    /** Set from a callback to end the try under way. */
    private var stopReason: String? = null

    /** Told the address of each audio state change of the current try. */
    private var watched: BluetoothDevice? = null

    /** Of the current try: samples of the tone played, and closings of the audio before the release. */
    private var played = 0L
    private var closings = 0
    private var counting = false

    private val profile = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(which: Int, proxy: BluetoothProfile) {
            if (closed) {
                adapter?.closeProfileProxy(BluetoothProfile.HEADSET, proxy)
                return
            }
            headset = proxy as BluetoothHeadset
            changed()
        }

        override fun onServiceDisconnected(which: Int) {
            headset = null
            if (busy) stopReason = "service Bluetooth perdu"
            changed()
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED) {
                @Suppress("DEPRECATION")
                val device = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                if (!busy || device == null) return
                val state = when (intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)) {
                    BluetoothHeadset.STATE_AUDIO_CONNECTED -> "connecté"
                    BluetoothHeadset.STATE_AUDIO_CONNECTING -> "en connexion"
                    BluetoothHeadset.STATE_AUDIO_DISCONNECTED -> "fermé"
                    else -> "inconnu"
                }
                val other = if (device == watched) "" else " (autre appareil)"
                val previous = intent.getIntExtra(BluetoothProfile.EXTRA_PREVIOUS_STATE, -1)
                if (counting && device == watched && previous == BluetoothHeadset.STATE_AUDIO_CONNECTED &&
                    state == "fermé"
                ) {
                    closings++
                }
                log("audio mains libres $state : ${name(device)}$other")
            } else {
                changed()
            }
        }
    }

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = changed()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = changed()
    }

    init {
        context.registerReceiver(
            receiver,
            IntentFilter(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED).apply {
                addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
            },
            Context.RECEIVER_EXPORTED,
        )
        audio.registerAudioDeviceCallback(devices, main)
        adapter?.getProfileProxy(context, profile, BluetoothProfile.HEADSET)
    }

    fun connected(): List<BluetoothDevice> = headset?.connectedDevices.orEmpty()

    fun name(device: BluetoothDevice): String = names(device).firstOrNull() ?: "sans nom"

    fun deviceClass(device: BluetoothDevice): Int? = device.bluetoothClass?.deviceClass

    private fun names(device: BluetoothDevice) = listOfNotNull(device.alias, device.name).filter { it.isNotEmpty() }

    private fun AudioDeviceInfo.isFor(device: BluetoothDevice) = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO &&
        isWanted(address, productName?.toString().orEmpty(), device.address, names(device))

    private fun scoDevices() = (audio.availableCommunicationDevices + audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
        .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }

    fun seen(device: BluetoothDevice) = scoDevices().any { it.isFor(device) }

    private fun log(line: String) {
        lines += "${SystemClock.elapsedRealtime() - since} ms ${line.replace(MASKED, "…")}"
        changed()
    }

    private fun logSeen(moment: String) {
        val names = scoDevices().map { it.productName?.toString().orEmpty() }.distinct()
        log("$moment, appareil d'appel vu par Android : ${names.joinToString().ifEmpty { "aucun" }}")
    }

    fun start(device: BluetoothDevice, way: Way) {
        if (busy || closed) return
        lines.clear()
        since = SystemClock.elapsedRealtime()
        stopReason = null
        watched = device
        played = 0
        closings = 0
        counting = true
        job = scope.launch {
            val cleanups = ArrayDeque<() -> Unit>()
            try {
                log("demande ${way.label} : ${name(device)}")
                if (audio.mode != AudioManager.MODE_NORMAL) {
                    throw Stop("un appel ou un autre usage vocal est en cours (mode ${audio.mode})")
                }
                val proxy = headset ?: throw Stop("service mains libres indisponible")
                if (way == Way.QUIET) {
                    recognition(proxy, device, cleanups)
                } else if (way == Way.SIMPLE) {
                    simple(proxy, device, cleanups)
                } else if (Build.VERSION.SDK_INT >= 34) {
                    call(proxy, device, way == Way.INCOMING, cleanups)
                }
            } catch (stop: Stop) {
                log("arrêt : ${stop.message}")
            } catch (cancelled: CancellationException) {
                log("arrêt : écran quitté")
                throw cancelled
            } catch (error: RuntimeException) {
                log("arrêt : erreur ${error.javaClass.simpleName} : ${error.message}")
            } finally {
                counting = false
                while (cleanups.isNotEmpty()) {
                    runCatching(cleanups.removeLast()).onFailure { log("libération : ${it.javaClass.simpleName} : ${it.message}") }
                }
                log("libération demandée")
            }
            logSeen("fin")
            delay(3_000)
            logSeen("3 s après la fin (mode audio ${audio.mode})")
        }.also {
            it.invokeOnCompletion {
                counting = false
                log("Bilan : ${played * 1000 / RATE} ms de son joués sur la montre, $closings fermetures")
                main.post(changed)
            }
        }
        changed()
    }

    private suspend fun waitFor(limit: Long, condition: () -> Boolean): Boolean {
        val end = SystemClock.elapsedRealtime() + limit
        while (true) {
            stopReason?.let { throw Stop(it) }
            if (condition()) return true
            if (SystemClock.elapsedRealtime() >= end) return false
            delay(20)
        }
    }

    private suspend fun recognition(proxy: BluetoothHeadset, device: BluetoothDevice, cleanups: ArrayDeque<() -> Unit>) {
        // Before the first try: one that returns false may still have started the recognition.
        cleanups.addLast {
            log("stopVoiceRecognition : ${proxy.stopVoiceRecognition(device)}")
            audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        }
        // Where the audio system manages the link, a first try only makes the device active and a second
        // one only stops what is left of it.
        var started = false
        var tries = 0
        while (!started && tries < 4) {
            if (tries > 0) {
                delay(700)
                stopReason?.let { throw Stop(it) }
            }
            started = proxy.startVoiceRecognition(device)
            log("startVoiceRecognition, essai ${++tries} : $started")
        }
        if (!started) throw Stop("la reconnaissance vocale est refusée")

        val open = waitFor(1_500) { proxy.isAudioConnected(device) }
        log(if (open) "son de l'appareil ouvert" else "son pas encore ouvert, piste muette vers l'appareil")
        var offered: AudioDeviceInfo? = null
        var listed: AudioDeviceInfo? = null
        waitFor(1_500) {
            offered = audio.availableCommunicationDevices.firstOrNull { it.isFor(device) }
            listed = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.isFor(device) }
            offered != null
        }
        val target = offered ?: listed ?: throw Stop("aucune sortie SCO pour cet appareil")
        // Earlier than the link, the communication device can replace the recognition by a virtual call.
        val preferred = !open || offered == null
        if (preferred) {
            log("sortie choisie par setPreferredDevice")
        } else {
            log("setCommunicationDevice : ${audio.setCommunicationDevice(target)}")
        }
        play(device, target.takeIf { preferred }, cleanups, { proxy.isAudioConnected(device) })
    }

    /** The mode and the communication device of a call, without any call. */
    private suspend fun simple(proxy: BluetoothHeadset, device: BluetoothDevice, cleanups: ArrayDeque<() -> Unit>) {
        fun target() = audio.availableCommunicationDevices.firstOrNull { it.isFor(device) }
        cleanups.addLast {
            audio.clearCommunicationDevice()
            audio.mode = AudioManager.MODE_NORMAL
        }
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        log("mode audio demandé : communication")
        fun select(): Boolean {
            val wanted = target() ?: return false
            log("setCommunicationDevice : ${audio.setCommunicationDevice(wanted)}")
            return true
        }
        if (!select()) throw Stop("cet appareil n'est pas proposé pour les appels")
        play(device, null, cleanups, { proxy.isAudioConnected(device) }, reopen = {
            // The same device asked twice changes nothing: given back first.
            audio.clearCommunicationDevice()
            if (!select()) log("appareil plus proposé pour les appels")
        })
    }

    /** What Telecom says of one call. */
    private class Call {
        var control: CallControl? = null
        var error: String? = null
        var active = false
        var endpoints = emptyList<CallEndpoint>()
        var current: CallEndpoint? = null
        var hangingUp = false
        var hungUp = false

        /** The try is over: a call that arrives afterwards is dropped. */
        var over = false
    }

    @TargetApi(34)
    private fun <T> outcome(failed: (String) -> Unit, done: (T) -> Unit) = object : OutcomeReceiver<T, CallException> {
        override fun onResult(result: T) = done(result)
        override fun onError(error: CallException) = failed("code ${error.code}, ${error.message}")
    }

    @TargetApi(34)
    private fun hangUp(control: CallControl, done: (Boolean) -> Unit) = control.disconnect(
        DisconnectCause(DisconnectCause.LOCAL),
        context.mainExecutor,
        outcome<Void?>({
            log("raccrochage refusé : $it")
            done(false)
        }) { done(true) },
    )

    private fun describe(endpoint: CallEndpoint) = if (Build.VERSION.SDK_INT >= 34) {
        val type = when (endpoint.endpointType) {
            CallEndpoint.TYPE_BLUETOOTH -> "Bluetooth"
            CallEndpoint.TYPE_EARPIECE -> "écouteur"
            CallEndpoint.TYPE_SPEAKER -> "haut-parleur"
            CallEndpoint.TYPE_WIRED_HEADSET -> "filaire"
            CallEndpoint.TYPE_STREAMING -> "diffusion"
            else -> "inconnu"
        }
        "$type « ${endpoint.endpointName} »"
    } else {
        ""
    }

    @TargetApi(34)
    private suspend fun call(
        proxy: BluetoothHeadset,
        device: BluetoothDevice,
        incoming: Boolean,
        cleanups: ArrayDeque<() -> Unit>,
    ) {
        val telecom = context.getSystemService(TelecomManager::class.java)
        val handle = PhoneAccountHandle(ComponentName(context, WatchCallService::class.java), ACCOUNT)
        telecom.registerPhoneAccount(
            PhoneAccount.builder(handle, "RELAIS")
                .setCapabilities(PhoneAccount.CAPABILITY_SUPPORTS_TRANSACTIONAL_OPERATIONS)
                .build(),
        )
        log("compte d'appel enregistré")

        val call = Call()
        // Never while the call or its hang-up is still in flight: the answer then does it.
        fun unregister() {
            runCatching { telecom.unregisterPhoneAccount(handle) }
        }
        fun hang(control: CallControl) {
            call.hangingUp = true
            hangUp(control) { done ->
                call.hungUp = true
                if (done) log("appel raccroché")
                if (call.over) unregister()
            }
        }
        val notifications = context.getSystemService(NotificationManager::class.java)
        if (!notifications.areNotificationsEnabled()) log("attention : notifications refusées pour RELAIS")
        cleanups.addLast {
            call.over = true
            WatchCallService.onHangUp = null
            val control = call.control
            if (control == null) {
                if (call.error != null) unregister()
            } else {
                if (!call.hangingUp) hang(control) else if (call.hungUp) unregister()
                WatchCallService.stop(context)
            }
        }
        val direction = if (incoming) CallAttributes.DIRECTION_INCOMING else CallAttributes.DIRECTION_OUTGOING
        val attributes = CallAttributes.Builder(handle, direction, "RELAIS", Uri.parse("sip:relais"))
            .setCallType(CallAttributes.AUDIO_CALL)
            .build()
        telecom.addCall(
            attributes,
            context.mainExecutor,
            outcome<CallControl>({
                call.error = "appel refusé : $it"
                if (call.over) unregister()
            }) { control ->
                if (call.over) {
                    hang(control)
                } else {
                    call.control = control
                    // Within 5 s of the call, as Telecom requires.
                    WatchCallService.onHangUp = { stopReason = "raccroché depuis la notification" }
                    try {
                        val service = Intent(context, WatchCallService::class.java)
                        if (incoming) service.action = WatchCallService.INCOMING
                        context.startForegroundService(service)
                    } catch (error: RuntimeException) {
                        call.error = "service d'appel refusé : ${error.javaClass.simpleName} : ${error.message}"
                    }
                }
            },
            object : CallControlCallback {
                override fun onSetActive(done: Consumer<Boolean>) {
                    log("Telecom : appel à reprendre")
                    done.accept(true)
                }

                override fun onSetInactive(done: Consumer<Boolean>) {
                    stopReason = "appel mis en attente par le système"
                    done.accept(true)
                }

                override fun onAnswer(videoState: Int, done: Consumer<Boolean>) {
                    log("appel décroché par le système ou l'appareil")
                    call.active = true
                    done.accept(true)
                }

                override fun onDisconnect(cause: DisconnectCause, done: Consumer<Boolean>) {
                    stopReason = "raccroché par le système ou l'appareil (code ${cause.code})"
                    done.accept(true)
                }

                override fun onCallStreamingStarted(done: Consumer<Boolean>) = done.accept(false)
            },
            object : CallEventCallback {
                override fun onCallEndpointChanged(endpoint: CallEndpoint) {
                    call.current = endpoint
                    if (!call.over) log("Telecom envoie sur : ${describe(endpoint)}")
                }

                override fun onAvailableCallEndpointsChanged(endpoints: List<CallEndpoint>) {
                    call.endpoints = endpoints
                    if (!call.over) log("Telecom propose : ${endpoints.joinToString { describe(it) }}")
                }

                override fun onMuteStateChanged(muted: Boolean) = Unit
                override fun onCallStreamingFailed(reason: Int) = Unit
                override fun onEvent(event: String, extras: android.os.Bundle) = Unit
            },
        )
        if (!waitFor(AUDIO_WAIT) { call.control != null || call.error != null }) throw Stop("appel sans réponse après 5 s")
        call.error?.let { throw Stop(it) }
        val control = call.control ?: throw Stop("appel absent")
        log("appel ajouté")
        if (incoming) {
            log("appel entrant, décroché dans 1 s")
            if (!waitFor(1_000) { call.active }) {
                log("demande answer")
                control.answer(
                    CallAttributes.AUDIO_CALL,
                    context.mainExecutor,
                    outcome<Void?>({ call.error = "answer refusé : $it" }) { call.active = true },
                )
            }
        } else {
            log("demande setActive")
            control.setActive(context.mainExecutor, outcome<Void?>({ call.error = "setActive refusé : $it" }) { call.active = true })
        }
        if (!waitFor(AUDIO_WAIT) { call.active || call.error != null }) throw Stop("appel pas actif après 5 s")
        call.error?.let { throw Stop(it) }
        log("appel actif")
        // The notification of an ongoing call takes the place of the ringing one.
        if (incoming) context.startService(Intent(context, WatchCallService::class.java))

        fun wanted() = call.endpoints.firstOrNull {
            it.endpointType == CallEndpoint.TYPE_BLUETOOTH && it.endpointName.toString() in names(device)
        }
        if (!waitFor(3_000) { wanted() != null }) throw Stop("Telecom ne propose pas cet appareil")
        val endpoint = wanted() ?: throw Stop("Telecom ne propose plus cet appareil")
        fun onEndpoint() = call.current?.let {
            it.endpointType == CallEndpoint.TYPE_BLUETOOTH && it.endpointName.toString() in names(device)
        } == true
        fun request() {
            log("demande de sortie : ${describe(endpoint)}")
            val asked = wanted() ?: endpoint
            control.requestCallEndpointChange(
                asked,
                context.mainExecutor,
                outcome<Void?>({ log("changement de sortie en erreur : $it") }) {
                    // No event comes if it already was the current one.
                    call.current = asked
                    log("changement de sortie accepté")
                },
            )
        }
        waitFor(500) { false }
        // An answered call may still be seen as ringing for a moment.
        waitFor(1_500) { audio.mode != AudioManager.MODE_RINGTONE }
        if (onEndpoint()) log("Telecom envoie déjà sur l'appareil, rien à demander") else request()

        // No preferred nor communication device: Telecom alone routes the sound of its calls.
        play(
            device, null, cleanups, { proxy.isAudioConnected(device) },
            moved = { if (onEndpoint()) null else "Telecom envoie ailleurs" },
            reopen = ::request,
        )

        counting = false
        log("demande de raccrochage")
        hang(control)
        waitFor(2_000) { call.hungUp }
    }

    /**
     * Writes silence, and the tone only while the audio of [device] is open and the track is routed to
     * it: the tone is never heard on another output. A closed link or a sound [moved] elsewhere is asked
     * for again with [reopen], three times at most; without it, a link that closes ends the try.
     */
    private suspend fun play(
        device: BluetoothDevice,
        preferred: AudioDeviceInfo?,
        cleanups: ArrayDeque<() -> Unit>,
        linked: () -> Boolean,
        moved: () -> String? = { null },
        reopen: (() -> Unit)? = null,
    ) {
        val least = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(least, RATE / 10 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        fun head() = track.playbackHeadPosition.toLong() and 0xffffffffL
        fun onTarget() = track.routedDevice?.isFor(device) == true

        val zeros = ByteArray(RATE / 10 * 2)
        // Silence around the tone: a link just opened may swallow the first samples, and what is still on
        // its way when it closes is then silence.
        val pause = ByteArray(RATE * 2 * 3 / 10)
        val tone = tone()
        var queue = ByteArray(0)
        var offset = 0
        var written = 0L

        /** Where the tone starts in the track, or null while it is silent. */
        var from: Long? = null
        var before = 0L
        fun count() {
            from?.let { played = before + (head() - it).coerceIn(0, TONE_SAMPLES - before) }
        }
        fun silence() {
            count()
            runCatching {
                track.pause()
                track.flush()
                track.play()
                written = head()
            }
            from = null
            before = played
        }
        val rerouted = AudioRouting.OnRoutingChangedListener {
            if (from != null && !onTarget()) {
                silence()
                log("son coupé, routedDevice : ${routed(track)}")
            }
        }
        cleanups.addLast {
            count()
            from = null
            runCatching {
                track.pause()
                track.flush()
            }
            track.removeOnRoutingChangedListener(rerouted)
            track.release()
        }
        if (preferred != null) log("setPreferredDevice : ${track.setPreferredDevice(preferred)}")
        track.addOnRoutingChangedListener(rerouted, main)
        track.setStartThresholdInFrames(RATE / 50)
        track.play()

        fun push(bytes: ByteArray, at: Int): Int {
            val taken = track.write(bytes, at, bytes.size - at, AudioTrack.WRITE_NON_BLOCKING)
            if (taken < 0) throw Stop("écriture du son refusée ($taken)")
            written += taken / 2
            return taken
        }
        var opened = closings > 0
        var state: String? = null
        var requests = 0
        var asked = SystemClock.elapsedRealtime()
        val whole = waitFor(PLAY_WINDOW) {
            if (audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_RINGTONE) {
                silence()
                throw Stop("un appel téléphonique arrive")
            }
            val open = linked()
            opened = opened || open
            val elsewhere = moved()
            val wait = elsewhere
                ?: if (!open) "liaison fermée" else if (!onTarget()) "routedDevice ${routed(track)}" else null
            if (wait == null) {
                if (from == null) {
                    log(if (before == 0L) "son lancé sur ${name(device)}" else "son repris sur ${name(device)}")
                    from = written + pause.size / 2
                    queue = pause + tone.copyOfRange(before.toInt() * 2, tone.size) + pause
                    offset = 0
                }
                // All that the track accepts: small writes at this pace would leave it starved.
                if (offset < queue.size) offset += push(queue, offset)
                count()
            } else {
                if (from != null) silence()
                if (wait != state) log("silence : $wait")
                push(zeros, 0)
                val lost = elsewhere != null || (opened && !open)
                if (lost && reopen == null && !open) throw Stop("le son de l'appareil s'est fermé")
                if (lost && reopen != null && requests < 3 && SystemClock.elapsedRealtime() - asked >= 1_000) {
                    requests++
                    asked = SystemClock.elapsedRealtime()
                    log("nouvelle demande $requests sur 3")
                    reopen()
                }
            }
            state = wait
            from != null && offset == queue.size && head() >= written
        }
        log(if (whole) "son joué en entier" else "fin des ${PLAY_WINDOW / 1000} s, son incomplet")
        log("routedDevice : ${routed(track)}")
        // The routing changes that the end brings are no longer a failure.
        silence()
    }

    private fun routed(track: AudioTrack): String {
        val info = track.routedDevice ?: return "inconnu"
        val type = AudioDeviceInfo::class.java.fields
            .firstOrNull { it.name.startsWith("TYPE_") && it.getInt(null) == info.type }?.name ?: "type ${info.type}"
        return "$type « ${info.productName} »"
    }

    /** Ends the try under way; everything is released when this returns. */
    fun stop() {
        job?.cancel()
    }

    fun close() {
        stop()
        closed = true
        context.unregisterReceiver(receiver)
        audio.unregisterAudioDeviceCallback(devices)
        headset?.let { adapter?.closeProfileProxy(BluetoothProfile.HEADSET, it) }
        headset = null
    }
}

/** Holds the call notification of the trial, as a foreground service of the phone call type. */
class WatchCallService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            HANG_UP -> onHangUp?.invoke()
            // The app answers by itself.
            ANSWER -> Unit
            STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> startForeground(
                NOTIFICATION,
                notification(intent?.action == INCOMING),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL,
            )
        }
        return START_NOT_STICKY
    }

    private fun notification(incoming: Boolean): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            // Low: the notification itself must make no sound on the phone.
            NotificationChannel(CHANNEL, "Essai d'appel", NotificationManager.IMPORTANCE_LOW),
        )
        fun send(action: String) = PendingIntent.getService(
            this, 0, Intent(this, WatchCallService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE,
        )
        val caller = Person.Builder().setName("RELAIS").build()
        val style = if (incoming) {
            Notification.CallStyle.forIncomingCall(caller, send(HANG_UP), send(ANSWER))
        } else {
            Notification.CallStyle.forOngoingCall(caller, send(HANG_UP))
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(style)
            .setCategory(Notification.CATEGORY_CALL)
            .build()
    }

    companion object {
        private const val CHANNEL = "watch-trial"
        private const val NOTIFICATION = 90
        private const val HANG_UP = "top.supergeoff.relais.HANG_UP"
        private const val STOP = "top.supergeoff.relais.STOP"
        private const val ANSWER = "top.supergeoff.relais.ANSWER"
        const val INCOMING = "top.supergeoff.relais.INCOMING"

        var onHangUp: (() -> Unit)? = null

        /** A command and not stopService: it comes after the start, which must reach startForeground. */
        fun stop(context: Context) {
            context.startService(Intent(context, WatchCallService::class.java).setAction(STOP))
        }
    }
}

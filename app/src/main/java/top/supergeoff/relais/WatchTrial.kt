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

    fun start(device: BluetoothDevice, withCall: Boolean) {
        if (busy || closed) return
        lines.clear()
        since = SystemClock.elapsedRealtime()
        stopReason = null
        watched = device
        job = scope.launch {
            val cleanups = ArrayDeque<() -> Unit>()
            try {
                log("demande ${if (withCall) "avec" else "sans"} appel : ${name(device)}")
                if (audio.mode != AudioManager.MODE_NORMAL) {
                    throw Stop("un appel ou un autre usage vocal est en cours (mode ${audio.mode})")
                }
                val proxy = headset ?: throw Stop("service mains libres indisponible")
                if (!withCall) {
                    recognition(proxy, device, cleanups)
                } else if (Build.VERSION.SDK_INT >= 34) {
                    call(device, cleanups)
                }
            } catch (stop: Stop) {
                log("arrêt : ${stop.message}")
            } catch (cancelled: CancellationException) {
                log("arrêt : écran quitté")
                throw cancelled
            } catch (error: RuntimeException) {
                log("arrêt : erreur ${error.javaClass.simpleName} : ${error.message}")
            } finally {
                while (cleanups.isNotEmpty()) {
                    runCatching(cleanups.removeLast()).onFailure { log("libération : ${it.javaClass.simpleName} : ${it.message}") }
                }
                log("libération demandée")
            }
            logSeen("fin")
            delay(3_000)
            logSeen("3 s après la fin (mode audio ${audio.mode})")
        }.also { it.invokeOnCompletion { main.post(changed) } }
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

        var open = waitFor(1_500) { proxy.isAudioConnected(device) }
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
        val linked = {
            val now = proxy.isAudioConnected(device)
            if (now && !open) log("son de l'appareil ouvert")
            open = open || now
            now
        }
        play(device, target.takeIf { preferred }, cleanups, linked) {
            if (!linked() && open) "le son de l'appareil s'est fermé" else null
        }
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
    private suspend fun call(device: BluetoothDevice, cleanups: ArrayDeque<() -> Unit>) {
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
        val attributes = CallAttributes.Builder(handle, CallAttributes.DIRECTION_OUTGOING, "RELAIS", Uri.parse("sip:relais"))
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
                        context.startForegroundService(Intent(context, WatchCallService::class.java))
                    } catch (error: RuntimeException) {
                        call.error = "service d'appel refusé : ${error.javaClass.simpleName} : ${error.message}"
                    }
                }
            },
            object : CallControlCallback {
                override fun onSetActive(done: Consumer<Boolean>) = done.accept(true)
                override fun onSetInactive(done: Consumer<Boolean>) {
                    stopReason = "appel mis en attente par le système"
                    done.accept(true)
                }

                override fun onAnswer(videoState: Int, done: Consumer<Boolean>) = done.accept(true)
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
        control.setActive(context.mainExecutor, outcome<Void?>({ call.error = "setActive refusé : $it" }) { call.active = true })
        if (!waitFor(AUDIO_WAIT) { call.active || call.error != null }) throw Stop("setActive sans réponse après 5 s")
        call.error?.let { throw Stop(it) }
        log("appel actif")

        fun wanted() = call.endpoints.firstOrNull {
            it.endpointType == CallEndpoint.TYPE_BLUETOOTH && it.endpointName.toString() in names(device)
        }
        if (!waitFor(3_000) { wanted() != null }) throw Stop("Telecom ne propose pas cet appareil")
        val endpoint = wanted() ?: throw Stop("Telecom ne propose plus cet appareil")
        fun onEndpoint() = call.current?.identifier == endpoint.identifier
        // Telecom may report a failure after 2 s although the switch lands just after: only the endpoint
        // counts, with one more request if it stays wrong.
        var asked = SystemClock.elapsedRealtime()
        var patience = 4_000L
        var requests = 0
        fun request() {
            requests++
            asked = SystemClock.elapsedRealtime()
            control.requestCallEndpointChange(
                endpoint,
                context.mainExecutor,
                outcome<Void?>({
                    log("changement de sortie en erreur : $it")
                    asked = SystemClock.elapsedRealtime()
                    patience = 1_000
                }) {
                    // No event comes if it already was the current one.
                    call.current = endpoint
                    log("changement de sortie accepté")
                },
            )
        }
        request()
        val switched = waitFor(10_000) {
            if (!onEndpoint() && requests < 2 && SystemClock.elapsedRealtime() - asked >= patience) {
                log("sortie toujours différente, nouvelle demande")
                request()
            }
            onEndpoint()
        }
        if (!switched) throw Stop("sortie inchangée après 10 s")

        // No preferred nor communication device: Telecom alone routes the sound of its calls.
        play(device, null, cleanups, { true }) { if (onEndpoint()) null else "Telecom a changé de sortie" }

        hang(control)
        waitFor(2_000) { call.hungUp }
    }

    /**
     * Writes silence until the track is routed to [device], then the tone, and stops as soon as it goes
     * elsewhere: the tone is never heard on another output.
     */
    private suspend fun play(
        device: BluetoothDevice,
        preferred: AudioDeviceInfo?,
        cleanups: ArrayDeque<() -> Unit>,
        linked: () -> Boolean,
        problem: () -> String?,
    ) {
        val rate = 24_000
        val least = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(least, rate / 10 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        var toned = false
        fun silence() {
            runCatching {
                track.pause()
                track.flush()
            }
        }
        fun onTarget() = track.routedDevice?.isFor(device) == true
        val moved = AudioRouting.OnRoutingChangedListener {
            if (toned && !onTarget()) {
                silence()
                stopReason = "le son partait ailleurs : ${routed(track)}"
            }
        }
        cleanups.addLast {
            silence()
            track.removeOnRoutingChangedListener(moved)
            track.release()
        }
        if (preferred != null) log("setPreferredDevice : ${track.setPreferredDevice(preferred)}")
        track.addOnRoutingChangedListener(moved, main)
        track.setStartThresholdInFrames(rate / 50)
        track.play()

        val zeros = ByteArray(rate / 10 * 2)
        var written = 0L
        fun push(bytes: ByteArray, offset: Int, length: Int): Int {
            val taken = track.write(bytes, offset, length, AudioTrack.WRITE_NON_BLOCKING)
            if (taken < 0) throw Stop("écriture du son refusée ($taken)")
            written += taken / 2
            return taken
        }
        // The silence may be what opens the link.
        val opened = waitFor(AUDIO_WAIT) {
            push(zeros, 0, zeros.size)
            onTarget() && linked()
        }
        log("routedDevice : ${routed(track)}")
        val confirmed = onTarget()
        if (confirmed && !opened) log("liaison toujours fermée, le son est joué quand même")
        if (!confirmed) throw Stop("la sortie voulue n'est pas confirmée, rien n'a été joué")
        log("sortie confirmée : ${name(device)}")

        fun check() {
            problem()?.let {
                silence()
                throw Stop(it)
            }
            if (!onTarget()) {
                silence()
                throw Stop("le son partait ailleurs : ${routed(track)}")
            }
            if (audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_RINGTONE) {
                silence()
                throw Stop("un appel téléphonique arrive")
            }
        }
        // A moment of silence first: a link just opened may swallow the first samples.
        // And some after it: what is still on its way when the link closes is then silence.
        val pause = ByteArray(rate * 2 * 3 / 10)
        val tone = pause + tone() + pause
        var offset = 0
        val whole = waitFor(6_000) {
            check()
            toned = true
            // All that the track accepts: small writes at this pace would leave it starved.
            if (offset < tone.size) offset += push(tone, offset, tone.size - offset)
            offset == tone.size && (track.playbackHeadPosition.toLong() and 0xffffffffL) >= written
        }
        if (!whole) throw Stop("le son n'a pas été joué en entier")
        log("son joué en entier, routedDevice : ${routed(track)}")
        // The routing changes that the end of the call brings are no longer a failure.
        toned = false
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
            STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> startForeground(NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
        }
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            // Low: the notification itself must make no sound on the phone.
            NotificationChannel(CHANNEL, "Essai d'appel", NotificationManager.IMPORTANCE_LOW),
        )
        val hangUp = PendingIntent.getService(
            this, 0, Intent(this, WatchCallService::class.java).setAction(HANG_UP), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setStyle(Notification.CallStyle.forOngoingCall(Person.Builder().setName("RELAIS").build(), hangUp))
            .setCategory(Notification.CATEGORY_CALL)
            .build()
    }

    companion object {
        private const val CHANNEL = "watch-trial"
        private const val NOTIFICATION = 90
        private const val HANG_UP = "top.supergeoff.relais.HANG_UP"
        private const val STOP = "top.supergeoff.relais.STOP"

        var onHangUp: (() -> Unit)? = null

        /** A command and not stopService: it comes after the start, which must reach startForeground. */
        fun stop(context: Context) {
            context.startService(Intent(context, WatchCallService::class.java).setAction(STOP))
        }
    }
}

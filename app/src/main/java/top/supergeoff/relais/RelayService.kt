package top.supergeoff.relais

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import relay.link.Wire
import top.supergeoff.relais.ui.Tone

enum class LinkStatus {
    OFF, NO_BADGE, SEARCHING, CONNECTING, PAIRING, WAITING, LINKED, REPAIR, BLUETOOTH_OFF, UPDATE_BADGE, UPDATE_APP
}

/** The short word of a status and its colour. */
data class Pill(val word: String, val tone: Tone)

fun pill(status: LinkStatus) = when (status) {
    LinkStatus.OFF -> Pill("Arrêtée", Tone.NEUTRAL)
    LinkStatus.NO_BADGE -> Pill("Aucun badge", Tone.NEUTRAL)
    LinkStatus.SEARCHING -> Pill("Recherche…", Tone.NEUTRAL)
    LinkStatus.CONNECTING -> Pill("Connexion…", Tone.NEUTRAL)
    LinkStatus.PAIRING -> Pill("Association", Tone.NEUTRAL)
    LinkStatus.WAITING -> Pill("En attente", Tone.NEUTRAL)
    LinkStatus.LINKED -> Pill("Relié", Tone.SUCCESS)
    LinkStatus.REPAIR -> Pill("À associer", Tone.DANGER)
    LinkStatus.BLUETOOTH_OFF -> Pill("Bluetooth coupé", Tone.NEUTRAL)
    LinkStatus.UPDATE_BADGE -> Pill("Mets à jour le badge", Tone.DANGER)
    LinkStatus.UPDATE_APP -> Pill("Mets à jour RELAIS", Tone.DANGER)
}

const val PAIRING_TEXT = "Tape le code à six chiffres affiché sur le badge."
const val UNPAIR_BY_HAND = "Retire le badge dans les réglages Bluetooth d'Android."
const val REPAIR_TEXT = "Le badge ne reconnaît plus ce téléphone. Associe-le de nouveau."
const val PERMISSION_TEXT = "Autorise les appareils à proximité."
const val BLUETOOTH_TEXT = "Active le Bluetooth."
private const val REFUSED_TEXT = "Android a refusé de démarrer la liaison."

/** What the permanent notification says. */
fun noticeText(status: LinkStatus, account: Account, trying: Boolean = false, calling: Boolean = false) = when {
    trying -> "Essai d'appel en cours"
    status == LinkStatus.PAIRING -> PAIRING_TEXT
    account is Account.Waiting -> "Connexion au compte"
    account == Account.None -> "Aucun compte relié"
    else -> when (status) {
        LinkStatus.LINKED -> if (calling) "Badge relié, appel en cours" else "Badge relié"
        LinkStatus.WAITING -> "En attente du badge"
        LinkStatus.OFF -> "Liaison arrêtée"
        LinkStatus.NO_BADGE -> "Aucun badge associé"
        LinkStatus.REPAIR -> REPAIR_TEXT
        else -> pill(status).word
    }
}

/** Whether there is a badge to reach, as the user wants it. */
fun wantsLink(settings: Settings) = !settings.needsRepair && settings.badge != null && settings.linkOn

/** What the settings alone say, without a connection. */
fun idleStatus(settings: Settings) = when {
    settings.needsRepair -> LinkStatus.REPAIR
    settings.badge == null -> LinkStatus.NO_BADGE
    !settings.linkOn -> LinkStatus.OFF
    else -> when (val version = settings.badgeVersion) {
        null, Wire.VERSION -> LinkStatus.WAITING
        else -> if (version < Wire.VERSION) LinkStatus.UPDATE_BADGE else LinkStatus.UPDATE_APP
    }
}

/** [idleStatus], where a badge that the app may not reach is not said to be awaited. */
fun shownStatus(settings: Settings, allowed: Boolean) =
    if (!allowed && wantsLink(settings)) LinkStatus.OFF else idleStatus(settings)

/** Why a test of the link cannot succeed now, or null. */
fun testRefusal(settings: Settings, allowed: Boolean, bluetoothOn: Boolean): String? =
    when (val status = idleStatus(settings)) {
        LinkStatus.OFF -> "Liaison arrêtée."
        LinkStatus.REPAIR -> REPAIR_TEXT
        LinkStatus.NO_BADGE -> "Aucun badge associé."
        else -> when {
            !allowed -> PERMISSION_TEXT
            !bluetoothOn -> BLUETOOTH_TEXT
            status != LinkStatus.WAITING -> "${pill(status).word}."
            else -> null
        }
    }

private fun TrialState.running() =
    this is TrialState.Talking || this == TrialState.Thinking || this == TrialState.Waiting

/** Whether the service must run. */
fun needed(settings: Settings, account: Account, trial: TrialState, voicing: Boolean = false): Boolean =
    account is Account.Waiting || trial.running() || voicing || wantsLink(settings)

/**
 * Keeps the app alive for the badge, a sign-in and a trial of a call. The companion is what the screens
 * use, from the main thread.
 */
class RelayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var worker: HandlerThread
    private lateinit var handler: Handler
    private lateinit var link: BadgeLink
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Liaison avec le badge", NotificationManager.IMPORTANCE_LOW),
        )
        worker = HandlerThread("link").apply { start() }
        handler = Handler(worker.looper)
        link = BadgeLink(
            this, engine, handler,
            status = { new ->
                // A service that is ending says nothing about its successor.
                if (running == null || running === this) {
                    state.value = new
                    if (new == LinkStatus.LINKED) reason.value = null
                    main.post(::evaluate)
                }
            },
            problem = reason,
            ended = { main.post(::evaluate) },
            test = result,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        running = this
        lastStart = startId
        // Before anything else: Android gives a few seconds for it.
        try {
            startForeground(ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (_: IllegalStateException) {
            return refused(startId)
        } catch (_: SecurityException) {
            return refused(startId)
        }
        reason.compareAndSet(REFUSED_TEXT, null)
        when (intent?.action) {
            ACTION_ASSOCIATE -> {
                associationAsked = false
                link.requestAssociation()
            }
            ACTION_STOP -> settings.linkOn = false
        }
        sync()
        // After the link is open, so that the test has something to wait for.
        if (intent?.action == ACTION_TEST) handler.post(link::test)
        return START_STICKY
    }

    private fun refused(startId: Int): Int {
        refusedStart()
        if (running === this) running = null
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
        // Unless another instance has taken over.
        if (running == null) engine.watch(false)
        handler.post {
            link.destroy()
            worker.quitSafely()
        }
        super.onDestroy()
    }

    /** Brings the link to what the settings ask, then stops the service if it has nothing left to do. */
    private fun sync() {
        handler.post {
            link.open()
            link.settingsChanged()
        }
        evaluate()
    }

    private fun evaluate() {
        if (running !== this) return
        engine.watch(wantsLink(settings))
        if (wanted(this, link.associating)) {
            getSystemService(NotificationManager::class.java).notify(ID, notification())
        } else {
            running = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(lastStart)
        }
    }

    private fun notification(): Notification {
        val account = engine.account.value
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_HOME),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(
                noticeText(
                    state.value, account,
                    trying = micTrial.state.value.running() || micTrial.voicing.value,
                    calling = engine.calling.value,
                ),
            )
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        val icon = Icon.createWithResource(this, R.drawable.ic_notification)
        if (account == Account.None) {
            builder.addAction(Notification.Action.Builder(icon, "Ouvrir RELAIS", open).build())
        } else if (settings.linkOn && settings.badge != null) {
            val stop = PendingIntent.getService(
                this, 0, Intent(this, RelayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(icon, "Arrêter", stop).build())
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL = "link"
        private const val ID = 1
        private const val ACTION_ASSOCIATE = "associate"
        private const val ACTION_STOP = "stop"
        private const val ACTION_TEST = "test"

        /** The service in the foreground. Written on the main thread. */
        @Volatile private var running: RelayService? = null

        private val state = MutableStateFlow(LinkStatus.OFF)
        private val reason = MutableStateFlow<String?>(null)
        private val result = MutableStateFlow<LinkTest>(LinkTest.Idle)

        /** What [associate] found, for [cancelAssociation]. */
        private var linkWasOn = true

        /** Asked and not yet taken by the service. */
        private var associationAsked = false

        val status: StateFlow<LinkStatus> = state

        /** Why the last thing asked of the badge failed, as said to the user. */
        val problem: StateFlow<String?> = reason

        val linkTest: StateFlow<LinkTest> = result

        private fun wanted(context: Context, associating: Boolean): Boolean {
            if (associating) return true
            val account = context.engine.account.value
            val trial = context.micTrial.state.value
            val voicing = context.micTrial.voicing.value
            if (!needed(context.settings, account, trial, voicing)) return false
            // Without the permission, the badge alone is no reason to run.
            return bluetoothAllowed(context) || account is Account.Waiting || trial.running() || voicing
        }

        /** To call when something that [needed] reads, or a setting of the badge, may have changed. */
        fun refresh(context: Context) {
            val service = running
            if (service != null) return service.sync()
            val allowed = bluetoothAllowed(context)
            if (allowed) reason.compareAndSet(PERMISSION_TEXT, null)
            else if (wantsLink(context.settings)) reason.value = PERMISSION_TEXT
            state.value = shownStatus(context.settings, allowed)
            if (wanted(context, false)) start(context, null)
        }

        fun associate(context: Context) {
            // Asked twice, the switch read now is the one of the first time.
            if (!associationAsked && running?.link?.associating != true) linkWasOn = context.settings.linkOn
            associationAsked = true
            context.settings.linkOn = true
            reason.value = null
            start(context, ACTION_ASSOCIATE)
        }

        /** Leaves the badge associated before as it was. */
        fun cancelAssociation(context: Context) {
            val service = running ?: return
            if (!service.link.associating) return
            context.settings.linkOn = linkWasOn
            service.handler.post(service.link::cancelAssociation)
        }

        fun forget(context: Context) {
            val settings = context.settings
            val address = settings.badge ?: return
            settings.badge = null
            settings.badgeVersion = null
            settings.badgeWithoutVoice = false
            settings.needsRepair = false
            settings.battery = null
            settings.lastWake = null
            reason.value = null
            val service = running
            if (service != null) {
                service.handler.post { service.link.forget(address) }
            } else if (!unpair(context, address)) {
                reason.value = UNPAIR_BY_HAND
            }
            refresh(context)
        }

        fun tryLink(context: Context) {
            val adapter = context.getSystemService(BluetoothManager::class.java).adapter
            val refused = testRefusal(context.settings, bluetoothAllowed(context), adapter?.isEnabled == true)
            if (refused != null) {
                result.value = LinkTest.Failed(refused)
                return
            }
            result.value = LinkTest.Running
            start(context, ACTION_TEST)
        }

        private fun start(context: Context, action: String?) {
            try {
                context.startForegroundService(Intent(context, RelayService::class.java).setAction(action))
            } catch (_: IllegalStateException) {
                // Android refuses a start from the background: the next opening of the app starts it.
                refusedStart()
            } catch (_: SecurityException) {
                refusedStart()
            }
        }

        private fun refusedStart() {
            associationAsked = false
            reason.value = REFUSED_TEXT
            result.compareAndSet(LinkTest.Running, LinkTest.Failed(REFUSED_TEXT))
        }
    }
}

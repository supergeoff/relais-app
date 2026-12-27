package top.supergeoff.relais

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import relay.webui.Change
import relay.webui.LiveEvent

/** Long enough for the 10 s before an answer is read, and the 30 s before the phone notifies. */
private const val EVENT_MS = 45_000L
/** For what is only followed: an answer being written, or a chat read elsewhere. */
private const val FOLLOWED_MS = 5_000L
/** Renewed while delays run; a count that never comes back to 0 cannot drain the battery. */
private const val DELAY_MS = 60_000L
/** The count of the delays is 0 between two of them, and while what follows one is read. */
private const val SETTLED_MS = 10_000L
/** To connect and join again. */
private const val CHECK_MS = 15_000L
private const val ALARM_MS = 15 * 60_000L

/** A wake lock, always with a time limit, which the next [hold] replaces. */
internal interface Hold {
    fun hold(millis: Long)
    fun release()
}

/**
 * When the phone must stay awake, or look at the connection again, while the signals of the server are
 * followed. From any thread.
 */
internal class Vigil(
    private val event: Hold,
    private val delay: Hold,
    private val check: Hold,
    private val joined: () -> Boolean,
    private val alarm: (Boolean) -> Unit,
    private val listen: (Boolean) -> Unit,
    private val checkLive: () -> Unit,
    private val networkBack: () -> Unit,
    /** Monotonic milliseconds, which go on while the device sleeps. */
    private val now: () -> Long,
) {
    /** When the hold of the events ends. */
    private var heldUntil = 0L

    private var running = false
    /** A loss already held for: the attempts that fail after it do not keep the phone awake. */
    private var lost = false
    private var delayed = false
    private var firstNetwork = true

    @Synchronized
    fun live(on: Boolean) {
        if (on == running) return
        running = on
        lost = false
        delayed = false
        firstNetwork = true
        heldUntil = 0
        listen(on)
        alarm(on)
        if (on) return
        event.release()
        delay.release()
        check.release()
    }

    /** On the thread that reads the server, before the event goes on. */
    @Synchronized
    fun event(happened: LiveEvent) {
        val loss = happened == LiveEvent.Lost
        if (loss && lost) return
        lost = loss
        val followed = happened is LiveEvent.Changed &&
            (happened.change == Change.OUTPUT || happened.change == Change.READ)
        val millis = if (followed) FOLLOWED_MS else EVENT_MS
        // A hold replaces the one before: a shorter one must not cut a longer one short.
        if (now() + millis >= heldUntil) {
            heldUntil = now() + millis
            event.hold(millis)
        }
        if (delayed) delay.hold(DELAY_MS)
    }

    @Synchronized
    fun delays(count: Int) {
        if (running && count > 0) {
            delayed = true
            delay.hold(DELAY_MS)
        } else if (delayed) {
            delayed = false
            delay.hold(SETTLED_MS)
        }
    }

    @Synchronized
    fun check() {
        if (!running) return
        check.hold(CHECK_MS)
        checkLive()
    }

    @Synchronized
    fun alarmed() {
        check()
        if (running) alarm(true)
    }

    /** A network is there. The first one told is the one that a joined connection already uses. */
    @Synchronized
    fun available() {
        if (!running) return
        val first = firstNetwork
        firstNetwork = false
        if (first && joined()) return
        check.hold(CHECK_MS)
        networkBack()
    }
}

/** [Vigil] with the locks, the alarm and the network of Android. */
class Watch(context: Context) {
    private val context = context.applicationContext
    private val power = this.context.getSystemService(PowerManager::class.java)
    private val alarms = this.context.getSystemService(AlarmManager::class.java)
    private val connectivity = this.context.getSystemService(ConnectivityManager::class.java)

    private val vigil = Vigil(
        lock("relais:event"), lock("relais:delay"), lock("relais:check"),
        joined = { this.context.engine.joined },
        alarm = ::alarm,
        listen = ::listen,
        checkLive = { this.context.engine.checkLive() },
        networkBack = { this.context.engine.networkBack() },
        now = SystemClock::elapsedRealtime,
    )

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = vigil.check()
    }

    private var network: ConnectivityManager.NetworkCallback? = null

    fun event(happened: LiveEvent) = vigil.event(happened)

    fun alarmed() = vigil.alarmed()

    fun follow(engine: Engine, scope: CoroutineScope) {
        scope.launch {
            combine(engine.live, engine.delays, ::Pair).collect { (on, delays) ->
                vigil.live(on)
                vigil.delays(delays)
            }
        }
    }

    private fun lock(tag: String): Hold {
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply { setReferenceCounted(false) }
        return object : Hold {
            override fun hold(millis: Long) = lock.acquire(millis)

            override fun release() {
                if (lock.isHeld) lock.release()
            }
        }
    }

    /** Not exact: no permission is asked for it. */
    private fun alarm(on: Boolean) {
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, AlarmReceiver::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        if (!on) return alarms.cancel(intent)
        alarms.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + ALARM_MS, intent,
        )
    }

    private fun listen(on: Boolean) {
        if (on) {
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                context.registerReceiver(screen, filter)
            }
            // A callback of its own each time: its first network is the one there at its registration.
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = vigil.available()
            }
            connectivity.registerDefaultNetworkCallback(callback)
            network = callback
        } else {
            context.unregisterReceiver(screen)
            network?.let(connectivity::unregisterNetworkCallback)
            network = null
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as App
        // Built first: a process started by this alarm has no engine yet.
        app.engine
        app.watch.alarmed()
    }
}

package top.supergeoff.relais

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.time.Clock
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

class App : Application() {
    val settings by lazy { Settings(getSharedPreferences("relais", Context.MODE_PRIVATE)) }

    val badgeOutput = BadgeOutput()

    /** First used from the main thread, as [Sound] wants. */
    val sound by lazy { Sound(this, settings, badgeOutput) }

    /** What wakes the phone for the signals of the server. */
    val watch: Watch by lazy { Watch(this) }

    /** First used from the main thread, as [Sound] wants. */
    val engine: Engine by lazy {
        val main = Handler(Looper.getMainLooper())
        val sound = sound
        val failed = CoroutineExceptionHandler { _, failure ->
            // The class alone: a message often names the server.
            Log.e("RELAIS", failure.javaClass.simpleName)
        }
        Engine(
            // One thread at a time, as the phone and the call were tested.
            CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1) + failed),
            OkHttpClient(),
            Clock.systemDefaultZone(),
            Vault(File(filesDir, "session"), ::keystoreKey),
            settings,
            sound.speaker,
            attach = sound::attach,
            callEnded = { main.post { sound.callEnded() } },
            onCue = sound::chime,
            ticks = SystemClock::elapsedRealtime,
            phoneName = Build.MODEL,
            audible = {
                getSystemService(NotificationManager::class.java).currentInterruptionFilter ==
                    NotificationManager.INTERRUPTION_FILTER_ALL
            },
            onLive = watch::event,
        ).also { follow(it, main) }
    }

    val micTrial by lazy {
        MicTrial(
            engine,
            { PhoneMic.open(this) },
            SystemClock::elapsedRealtime,
            { settings.lastError = System.currentTimeMillis() to it },
        ).also { trial ->
            val main = Handler(Looper.getMainLooper())
            // The level of the microphone changes all the time: only a change of step matters.
            watching.launch {
                merge(trial.state.map { it.javaClass }.distinctUntilChanged(), trial.voicing).collect {
                    main.post { RelayService.refresh(this@App) }
                }
            }
        }
    }

    private val watching = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Notifies what the user must see, and starts the service when the account needs it. */
    private fun follow(engine: Engine, main: Handler) {
        val notices = Notices(this)
        // What still blocks is notified again; a finished answer is not, so its notice stays.
        notices.clear(blocked = true)
        // Subscribed before any badge or trial: an alert is told only once.
        watching.launch(start = CoroutineStart.UNDISPATCHED) {
            engine.events.collect {
                when (it) {
                    is Notice.Alert -> notices.alert(it.url, it.told)
                    is Notice.Gone -> notices.gone(it.url)
                    Notice.Cleared -> notices.clear()
                }
            }
        }
        watch.follow(engine, watching)
        // The permanent notification tells whether a call is open.
        watching.launch { engine.calling.collect { main.post { RelayService.refresh(this@App) } } }
        // The state of the account, unlike an event, is still there after a restart of the app.
        watching.launch {
            engine.account.collect {
                notices.account(it)
                main.post { RelayService.refresh(this@App) }
            }
        }
    }
}

val Context.settings get() = (applicationContext as App).settings
val Context.engine get() = (applicationContext as App).engine
val Context.micTrial get() = (applicationContext as App).micTrial
val Context.sound get() = (applicationContext as App).sound
val Context.badgeOutput get() = (applicationContext as App).badgeOutput

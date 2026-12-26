package top.supergeoff.relais

import android.app.Application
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient

class App : Application() {
    val settings by lazy { Settings(getSharedPreferences("relais", Context.MODE_PRIVATE)) }

    private val sound by lazy { Sound(this, settings) }

    /** First used from the main thread, as [Sound] wants. */
    val engine by lazy {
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
            ticks = SystemClock::elapsedRealtime,
            phoneName = Build.MODEL,
        )
    }

    val micTrial by lazy { MicTrial(engine, { PhoneMic.open(this) }, SystemClock::elapsedRealtime) }
}

val Context.settings get() = (applicationContext as App).settings
val Context.engine get() = (applicationContext as App).engine
val Context.micTrial get() = (applicationContext as App).micTrial

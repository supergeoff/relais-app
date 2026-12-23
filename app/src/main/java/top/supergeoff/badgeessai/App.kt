package top.supergeoff.badgeessai

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.os.SystemClock

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        // Tells a kill by HyperOS from a Bluetooth failure.
        val exits = getSystemService(ActivityManager::class.java)
            .getHistoricalProcessExitReasons(null, 0, 16)
            .filter { it.timestamp > Store.lastExitMs }
            .sortedBy { it.timestamp }
        for (exit in exits) {
            Store.logProcess("arret heure_ms=${exit.timestamp} raison=${reason(exit.reason)} importance=${exit.importance}")
            Store.lastExitMs = exit.timestamp
        }
        Store.logProcess("demarrage ${Store.now()} depuis_boot_ms=${SystemClock.elapsedRealtime()}")
    }

    private fun reason(code: Int) = when (code) {
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_natif"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependance"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "ressources"
        ApplicationExitInfo.REASON_EXIT_SELF -> "sortie"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "memoire"
        ApplicationExitInfo.REASON_OTHER -> "autre"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission"
        ApplicationExitInfo.REASON_SIGNALED -> "signal"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "demande_utilisateur"
        ApplicationExitInfo.REASON_USER_STOPPED -> "utilisateur_arrete"
        else -> "code_$code"
    }
}

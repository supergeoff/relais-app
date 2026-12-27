package top.supergeoff.relais

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** An update stops the app: the service is then started again, as at boot. */
internal fun restarts(action: String?) =
    action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (restarts(intent.action)) RelayService.refresh(context)
    }
}

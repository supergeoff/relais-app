package top.supergeoff.relais

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri

private const val CHANNEL = "alerts"
private const val APPROVAL = 2
private const val SIGN_IN = 3

/** The chat of an approval, which names its notification. */
internal fun chatOf(url: String) = url.substringAfterLast('/')

/** What must be seen even with the app closed, with sound. */
class Notices(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java).apply {
        createNotificationChannel(NotificationChannel(CHANNEL, "Alertes", NotificationManager.IMPORTANCE_DEFAULT))
    }

    /** The same approval may be told twice: it rings once. */
    fun approve(url: String) {
        val open = PendingIntent.getActivity(
            context, 0, Intent(Intent.ACTION_VIEW, Uri.parse(url)), PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(chatOf(url), APPROVAL, notification("À valider dans Open WebUI", "Ouvrir la conversation", open))
    }

    fun account(account: Account) {
        if (account != Account.Expired) return manager.cancel(SIGN_IN)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(SIGN_IN, notification("Reconnecte-toi à Open WebUI", "Ouvrir RELAIS", open))
    }

    private fun notification(title: String, action: String, open: PendingIntent) =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, action, open).build())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
}

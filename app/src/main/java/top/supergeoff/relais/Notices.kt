package top.supergeoff.relais

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import relay.Told
import relay.link.AlertKind

private const val CHANNEL = "alerts"
private const val BLOCKED = 2
private const val SIGN_IN = 3
private const val ANSWER = 4

/** The chat of an alert, which names its notification. */
internal fun chatOf(url: String) = url.substringAfterLast('/')

/** The title and the text of an alert. */
internal fun wording(told: Told?): Pair<String, String?> = when (told?.kind) {
    null -> "À valider dans Open WebUI" to null
    AlertKind.Permission -> told.title to "Autorisation demandée : ${told.text}"
    AlertKind.Question -> told.title to "Question : ${told.text}"
    AlertKind.Message -> told.title to told.text.ifEmpty { "Réponse terminée" }
}

/** Whether the account has just expired: a restart or a cancelled sign-in does not say it again. */
internal fun signInRings(last: Account?, now: Account) = now == Account.Expired && last is Account.In

/** What must be seen even with the app closed, with sound. */
class Notices(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java).apply {
        createNotificationChannel(NotificationChannel(CHANNEL, "Alertes", NotificationManager.IMPORTANCE_DEFAULT))
    }

    /** The last state of the account that was not a sign-in under way. */
    private var settled: Account? = null

    /** The same alert may be told twice: it rings once. */
    fun alert(url: String, told: Told?) {
        val open = PendingIntent.getActivity(
            context, 0, Intent(Intent.ACTION_VIEW, Uri.parse(url)), PendingIntent.FLAG_IMMUTABLE,
        )
        val (title, text) = wording(told)
        val id = if (told?.kind == AlertKind.Message) ANSWER else BLOCKED
        manager.notify(chatOf(url), id, notification(title, "Ouvrir la conversation", open, text))
    }

    fun gone(url: String) = listOf(BLOCKED, ANSWER).forEach { manager.cancel(chatOf(url), it) }

    /** Also those posted by an earlier run of the app; only the requests if [blocked]. */
    fun clear(blocked: Boolean = false) = manager.activeNotifications
        .filter { it.id == BLOCKED || (!blocked && it.id == ANSWER) }
        .forEach { manager.cancel(it.tag, it.id) }

    fun account(account: Account) {
        // The notice stays while a new sign-in waits.
        if (account is Account.Waiting) return
        val rings = signInRings(settled, account)
        settled = account
        if (account != Account.Expired) return manager.cancel(SIGN_IN)
        if (!rings) return
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_ACCOUNT),
            PendingIntent.FLAG_IMMUTABLE,
        )
        manager.notify(SIGN_IN, notification("Reconnecte-toi à Open WebUI", "Ouvrir RELAIS", open))
    }

    private fun notification(title: String, action: String, open: PendingIntent, text: String? = null) =
        Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(text?.let { Notification.BigTextStyle().bigText(it) })
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, action, open).build())
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
}

package top.supergeoff.badgeessai

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date

@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var state: TextView
    private lateinit var listen: Button
    private lateinit var resend: Button
    private lateinit var keep: Button

    private val refresh = object : Runnable {
        override fun run() {
            show()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = (16 * resources.displayMetrics.density).toInt()
            setPadding(margin, margin, margin, margin)
        }
        fun text(content: String) = TextView(this).apply {
            text = content
            textSize = 16f
            column.addView(this)
        }
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener {
                action()
                show()
            }
            column.addView(this)
        }
        state = text("")
        button("Associer") { askThenAssociate() }
        text(
            "Réglages d'HyperOS, à faire avant toute mesure :\n" +
                "1. Démarrage automatique en arrière-plan autorisé.\n" +
                "2. Économiseur de batterie sur « Aucune restriction ».\n" +
                "3. Application verrouillée dans les applications récentes.",
        )
        button("Fiche de l'application") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        button("Essai : 10 réveils") { command(Command.Start(1, 10, false, 10)) }
        button("Commencer") { command(Command.Start(20, 60, true, 48)) }
        button("Arrêter") { command(Command.Stop) }
        resend = button("Renvoyer la commande") { Store.pending?.let(::command) }
        keep = button("Ne pas renvoyer") {
            Store.pending?.let { Store.applied(it, Store.attemptMs) }
            Store.pending = null
        }
        listen = button("Écouter") { VoiceTake.play() }
        button("Partager le relevé") {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Store.export())
            startActivity(Intent.createChooser(send, "Partager le relevé"))
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(column)
        })
    }

    override fun onResume() {
        super.onResume()
        LinkService.resume(this)
        refresh.run()
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun command(command: Command) {
        Store.pending = command
        LinkService.resume(this)
    }

    private fun askThenAssociate() {
        val wanted = mutableListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(wanted.toTypedArray(), 1)
    }

    @SuppressLint("BatteryLife")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        val scan = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        if (!scan || !LinkService.allowed(this)) return
        LinkService.associate(this)
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
                )
            } catch (e: ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun show() {
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        val rows = Store.rows()
        val lines = mutableListOf<String>()
        if (Store.needsRepair) {
            lines += "À associer de nouveau : oublie « badge-essai » dans les réglages Bluetooth, puis touche Associer."
        }
        lines += LinkService.status
        if (Store.address == null) lines += "Aucun badge associé."
        rows.lastOrNull()?.let { row ->
            val at = row.wakeMs?.let { time.format(Date(it)) } ?: "heure inconnue"
            val result = outcomeText(row.record.outcome, Store.active == row.record.n to row.record.atS)
            lines += "Dernier réveil : n° ${row.record.n}, $at, $result"
            row.phone?.received?.let { lines += "Blocs reçus : $it, manquants : ${row.missing}" }
        }
        lines += "Réveils reçus : ${rows.size}. Manquants certains : ${Store.missedWakes()}."
        val timerWakes = rows.filter { it.record.cause == CAUSE_TIMER }.mapNotNull { it.wakeMs }
        if (Store.campaign?.overdue(timerWakes, System.currentTimeMillis()) == true) {
            lines += "Aucun réveil reçu depuis deux périodes (le badge est peut-être absent ou éteint)."
        }
        // A write lasts less than 10 seconds: after that, its answer is lost.
        val unanswered = Store.pending != null && Store.attemptMs != 0L &&
            System.currentTimeMillis() - Store.attemptMs > 10_000
        if (unanswered) {
            lines += "Commande envoyée sans réponse du badge, qui l'a peut-être appliquée. La renvoyer " +
                "relancerait la campagne."
        } else if (Store.pending != null) {
            lines += "Commande en attente. Appuie sur PWR pour l'appliquer, puis appuie de nouveau pour " +
                "arrêter le micro."
        }
        resend.visibility = if (unanswered) View.VISIBLE else View.GONE
        keep.visibility = resend.visibility
        if (!VoiceTake.isEmpty) lines += "Prise de voix gardée : ${VoiceTake.seconds} s."
        state.text = lines.joinToString("\n")
        listen.isEnabled = !VoiceTake.isEmpty
    }
}

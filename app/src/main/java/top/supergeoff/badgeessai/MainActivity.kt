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
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.DateFormat
import java.util.Date

@SuppressLint("SetTextI18n")
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var ui: Ui
    private lateinit var link: TextView
    private lateinit var linkNotice: Ui.Notice
    private lateinit var repair: Ui.Notice
    private lateinit var overdue: Ui.Notice
    private lateinit var waiting: Ui.Notice
    private lateinit var unanswered: Ui.Notice
    private lateinit var welcome: View
    private lateinit var wakes: View
    private lateinit var trial: View
    private lateinit var voice: View
    private lateinit var share: View
    private lateinit var again: View
    private lateinit var outcome: TextView
    private lateinit var received: TextView
    private lateinit var total: TextView
    private lateinit var lastWake: Ui.Row
    private lateinit var blocks: Ui.Row
    private lateinit var allWakes: Ui.Row
    private lateinit var take: Ui.Row
    private lateinit var listen: Button

    private val refresh = object : Runnable {
        override fun run() {
            show()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        buildNotices()
        buildSections()
        val content = ui.column(
            24, repair.view, unanswered.view, waiting.view, overdue.view, linkNotice.view,
            welcome, wakes, trial, voice, phoneSettings(), share, again,
        ).apply { setPadding(ui.dp(16), ui.dp(4), ui.dp(16), ui.dp(24)) }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(header(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(ScrollView(context).apply { addView(content) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })
    }

    private fun header(): View {
        link = ui.pill()
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
            addView(ui.icon(R.drawable.ic_mark, 32, null))
            val name = ui.text("RELAIS", 16, 700, line = 1.25f, tracking = 0.08f)
            addView(name, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = ui.dp(12) })
            addView(link)
        }
    }

    private fun buildNotices() {
        linkNotice = ui.Notice()
        overdue = ui.Notice()
        waiting = ui.Notice()
        repair = ui.Notice(ui.button("Associer", Ui.Kind.PRIMARY) { askThenAssociate() })
        unanswered = ui.Notice(
            ui.button("Renvoyer la commande") { Store.pending?.let(::command) },
            ui.button("Ne pas renvoyer", Ui.Kind.GHOST) {
                Store.pending?.let { Store.applied(it, Store.attemptMs) }
                Store.pending = null
                show()
            },
        )
    }

    private fun buildSections() {
        welcome = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(ui.dp(16), ui.dp(32), ui.dp(16), ui.dp(8))
            addView(ui.disc(R.drawable.ic_badge), LinearLayout.LayoutParams(ui.dp(72), ui.dp(72)))
            fun below(view: View, gap: Int) =
                addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = ui.dp(gap) })
            below(ui.title("Associe ton badge").apply { gravity = Gravity.CENTER }, 20)
            val why = "L'app garde la liaison Bluetooth avec le badge, même quand le téléphone est verrouillé."
            below(ui.body(why).apply { gravity = Gravity.CENTER }, 8)
            below(ui.button("Associer", Ui.Kind.PRIMARY, compact = false, R.drawable.ic_search) { askThenAssociate() }, 20)
        }

        outcome = ui.pill()
        received = ui.text("", 15, 600)
        total = ui.text("", 15, 600)
        lastWake = ui.Row("", "", outcome)
        blocks = ui.Row("Blocs reçus", "", received)
        allWakes = ui.Row("Réveils reçus", "", total)
        wakes = ui.section("Dernier réveil", lastWake, blocks, allWakes)

        trial = ui.section(
            "Essai",
            ui.Row("Essai court", "10 réveils, un par minute", ui.button("Lancer") { command(Command.Start(1, 10, false, 10)) }),
            ui.Row(
                "Essai de la journée", "48 réveils, un toutes les 20 minutes",
                ui.button("Commencer", Ui.Kind.PRIMARY) { command(Command.Start(20, 60, true, 48)) },
            ),
            ui.Row("Arrêter l'essai", null, ui.button("Arrêter", Ui.Kind.DANGER) { command(Command.Stop) }),
        )

        listen = ui.button("Écouter", icon = R.drawable.ic_play) { VoiceTake.play() }
        take = ui.Row("Prise de voix", "", listen)
        voice = ui.section("Voix", take)

        share = ui.button("Partager le relevé", compact = false, icon = R.drawable.ic_upload) {
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Store.export())
            startActivity(Intent.createChooser(send, "Partager le relevé"))
        }
        again = ui.button("Associer un badge", Ui.Kind.GHOST, compact = false) { askThenAssociate() }
    }

    private fun phoneSettings() = ui.section(
        "Réglages du téléphone",
        ui.Row("Démarrage automatique", "Autorisé en arrière-plan"),
        ui.Row("Économiseur de batterie", "Sur « Aucune restriction »"),
        ui.Row("Applications récentes", "Application verrouillée"),
        ui.Row("Fiche de l'application", null, ui.icon(R.drawable.ic_chevron, 18, R.color.muted_foreground)) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        },
    )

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
        show()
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

    private fun View.shownIf(shown: Boolean) {
        visibility = if (shown) View.VISIBLE else View.GONE
    }

    private fun show() {
        val rows = Store.rows()
        val associated = Store.address != null
        welcome.shownIf(!associated)
        trial.shownIf(associated)
        voice.shownIf(associated || !VoiceTake.isEmpty)
        // The records outlive the association: they stay readable and shareable.
        wakes.shownIf(associated || rows.isNotEmpty())
        share.shownIf(associated || rows.isNotEmpty())
        again.shownIf(associated && !Store.needsRepair)
        showLink(associated)
        showWakes(rows)
        showCommand()
        listen.isEnabled = !VoiceTake.isEmpty
        listen.alpha = if (listen.isEnabled) 1f else 0.4f
        take.sub.text = if (VoiceTake.isEmpty) "Aucune prise gardée" else "Gardée : ${VoiceTake.seconds} s"
    }

    private fun showLink(associated: Boolean) {
        val state = linkState(LinkService.status, associated, Store.needsRepair)
        ui.paint(link, state.label, state.tone, dot = true)
        linkNotice.show(state.notice, state.noticeTone)
        repair.show(
            "À associer de nouveau : oublie « badge-essai » dans les réglages Bluetooth, puis touche Associer."
                .takeIf { Store.needsRepair },
            Tone.DANGER,
        )
    }

    private fun showWakes(rows: List<Row>) {
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM)
        val last = rows.lastOrNull()
        lastWake.view.shownIf(last != null)
        blocks.view.shownIf(last?.phone?.received != null)
        if (last != null) {
            lastWake.title.text = "Réveil n° ${last.record.n}"
            lastWake.sub.text = last.wakeMs?.let { time.format(Date(it)) } ?: "heure inconnue"
            val result = outcomeText(last.record.outcome, Store.active == last.record.n to last.record.atS)
            val tone = when (result) {
                "complet" -> Tone.SUCCESS
                "en cours" -> Tone.NEUTRAL
                else -> Tone.DANGER
            }
            ui.paint(outcome, result, tone)
            received.text = "${last.phone?.received}"
            blocks.sub.text = "Manquants : ${last.missing}"
        }
        total.text = "${rows.size}"
        allWakes.sub.text = "Manquants certains : ${Store.missedWakes()}"
        val timerWakes = rows.filter { it.record.cause == CAUSE_TIMER }.mapNotNull { it.wakeMs }
        val late = Store.campaign?.overdue(timerWakes, System.currentTimeMillis()) == true
        overdue.show(
            "Aucun réveil reçu depuis deux périodes (le badge est peut-être absent ou éteint).".takeIf { late },
            Tone.WARNING,
        )
    }

    private fun showCommand() {
        val pending = Store.pending != null
        // A write lasts less than 10 seconds: after that, its answer is lost.
        val lost = pending && Store.attemptMs != 0L && System.currentTimeMillis() - Store.attemptMs > 10_000
        unanswered.show(
            ("Commande envoyée sans réponse du badge, qui l'a peut-être appliquée. La renvoyer " +
                "relancerait la campagne.").takeIf { lost },
            Tone.WARNING,
        )
        waiting.show(
            ("Commande en attente. Appuie sur PWR pour l'appliquer, puis appuie de nouveau pour " +
                "arrêter le micro.").takeIf { pending && !lost },
            Tone.NEUTRAL,
        )
    }
}

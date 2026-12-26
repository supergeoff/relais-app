package top.supergeoff.relais

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothClass
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

private const val IDLE = "Touche une sortie pour l'entendre."

/** Temporary screen to hear each output of the phone. To be deleted with its button and manifest entry. */
class SoundTrialActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private var sound: Sound? = null
    private var watch: WatchTrial? = null
    private lateinit var hands: LinearLayout
    private lateinit var journal: TextView
    private var playing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        status = ui.text(IDLE, 14, 400)
        list = ui.column(8)
        hands = ui.column(8)
        journal = ui.text("", 12, 500).apply { setTextIsSelectable(true) }
        val page = ui.column(12, ui.title("Son (essai)"), hands, journal, status, list).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(page)
        })
        val missing = listOfNotNull(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 },
        ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) listen() else requestPermissions(missing.toTypedArray(), 1)
    }

    // Refused or not, the outputs are listed: only the watches cannot be told apart without it.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) =
        listen()

    private fun listen() {
        if (sound != null || isDestroyed) return
        sound = Sound(this, settings).also { it.onScan = ::show }
        show()
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            watch = WatchTrial(this, ::showWatch)
        }
        showWatch()
    }

    override fun onResume() {
        super.onResume()
        showWatch()
    }

    override fun onStop() {
        watch?.stop()
        super.onStop()
    }

    override fun onDestroy() {
        watch?.close()
        watch = null
        sound?.close()
        super.onDestroy()
    }

    private fun showWatch() {
        if (isDestroyed) return
        hands.removeAllViews()
        val watch = watch
        journal.text = watch?.log.orEmpty()
        val devices = watch?.connected().orEmpty()
        val title = if (devices.isEmpty()) {
            "Montre\n" + if (watch == null) "Autorise le Bluetooth pour RELAIS." else "Aucun appareil d'appel connecté"
        } else {
            "Montre"
        }
        hands.addView(ui.text(title, 15, 700))
        for (device in devices) {
            val watched = watch ?: break
            val seen = if (watched.seen(device)) "vu" else "pas vu"
            hands.addView(
                ui.text("${watched.name(device)}\n${className(watched.deviceClass(device))}\n$seen par Android (SCO)", 14, 500),
            )
            val free = !watched.busy && !playing
            val available = Build.VERSION.SDK_INT >= 34
            fun tryButton(label: String, way: Way, enabled: Boolean) = ui.button(label) {
                status.text = IDLE
                watched.start(device, way)
            }.apply { isEnabled = free && enabled }
            val since = if (available) "" else " : Android 14 requis"
            hands.addView(
                ui.column(
                    4,
                    tryButton("Sans appel", Way.QUIET, true),
                    tryButton("Avec appel$since", Way.CALL, available),
                    tryButton("Avec appel entrant$since", Way.INCOMING, available),
                    tryButton("Appel simple", Way.SIMPLE, watched.seen(device)),
                ),
            )
        }
    }

    private fun show() {
        val sound = sound ?: return
        list.removeAllViews()
        val outputs = sound.outputs.value
        val rows = outputs.map { output ->
            val device = sound.devices.first { it.id == output.id }
            ui.Row(output.name, "${output.kind} · ${detail(device)}") { play(output) }
        }
        if (rows.isNotEmpty()) list.addView(ui.section("Sorties", *rows.toTypedArray()))
        val left = sound.devices.filter { device -> outputs.none { it.id == device.id } }.map { device ->
            ui.Row(device.name, detail(device)).apply { title.setTextColor(getColor(R.color.muted_foreground)) }
        }
        if (left.isNotEmpty()) list.addView(ui.section("Laissées de côté", *left.toTypedArray()))
    }

    private fun play(output: Output) {
        if (watch?.busy == true) return
        sound?.trial(output) { heard ->
            playing = heard == Heard.PLAYING
            showWatch()
            status.text = "${output.name} : " + when (heard) {
                Heard.PLAYING -> "lecture en cours…"
                Heard.PLAYED -> "son joué."
                Heard.NOT_REACHED -> "appareil non joint après 5 s."
                Heard.REFUSED -> "refusé, un appel ou une autre application occupe le son."
                Heard.DEVICE_REFUSED -> "Android a refusé cet appareil."
                Heard.NOT_FOR_CALLS -> "cet appareil n'est pas proposé pour les appels."
                Heard.ROUTE_CHANGED -> "la liste des sorties a changé pendant l'essai."
                Heard.ELSEWHERE -> "arrêté, Android envoyait le son ailleurs."
                Heard.NOT_CONFIRMED -> "Android n'a pas confirmé la sortie."
                Heard.FAILED -> "le son n'a pas pu être joué."
            }
        }
    }

    private fun detail(device: Device): String {
        val lists = when {
            device.media && device.call -> "média et appel"
            device.media -> "média"
            else -> "appel"
        }
        val kind = "${typeName(device.type)} · $lists" + if (device.watch) " · montre" else ""
        return if (isBluetooth(device.type)) "$kind\n${className(device.bluetoothClass)}" else kind
    }

    private fun className(value: Int?): String {
        if (value == null) return "classe inconnue"
        val name = BluetoothClass.Device::class.java.fields.firstOrNull { it.getInt(null) == value }?.name
        return "classe ${name?.let { "$it " }.orEmpty()}($value)"
    }

    private fun typeName(type: Int) = AudioDeviceInfo::class.java.fields
        .firstOrNull { it.name.startsWith("TYPE_") && it.getInt(null) == type }?.name ?: "type $type"
}

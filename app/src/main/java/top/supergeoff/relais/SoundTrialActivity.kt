package top.supergeoff.relais

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothClass
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Temporary screen to hear each output of the phone. To be deleted with its button and manifest entry. */
class SoundTrialActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private var sound: Sound? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        status = ui.text("Touche une sortie pour l'entendre.", 14, 400)
        list = ui.column(8)
        val page = ui.column(12, ui.title("Son (essai)"), status, list).apply {
            setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12))
        }
        setContentView(ScrollView(this).apply {
            fitsSystemWindows = true
            addView(page)
        })
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED) {
            listen()
        } else {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        }
    }

    // Refused or not, the outputs are listed: only the watches cannot be told apart without it.
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) =
        listen()

    private fun listen() {
        if (sound != null || isDestroyed) return
        sound = Sound(this, settings).also { it.onScan = ::show }
        show()
    }

    override fun onDestroy() {
        sound?.close()
        super.onDestroy()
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
        sound?.trial(output) { heard ->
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

package top.supergeoff.relais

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
import android.provider.Settings as SystemSettings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var ui: Ui
    private lateinit var link: TextView
    private lateinit var notice: Ui.Notice

    private val refresh = object : Runnable {
        override fun run() {
            show()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = Ui(this)
        notice = ui.Notice()
        val associate = ui.button("Associer", Ui.Kind.PRIMARY, compact = false) { askThenAssociate() }
        val trial = ui.button("Son (essai)", compact = false) {
            startActivity(Intent(this, SoundTrialActivity::class.java))
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(header(), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(
                notice.view,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(ui.dp(16), 0, ui.dp(16), 0) },
            )
            addView(
                associate,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(ui.dp(16), 0, ui.dp(16), 0) },
            )
            addView(
                trial,
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(ui.dp(16), 0, ui.dp(16), 0) },
            )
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

    override fun onResume() {
        super.onResume()
        RelayService.refresh(this)
        refresh.run()
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    private fun askThenAssociate() {
        val wanted = mutableListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(wanted.toTypedArray(), 1)
    }

    @SuppressLint("BatteryLife")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        val scan = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        if (!scan || !bluetoothAllowed(this)) return
        RelayService.associate(this)
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            try {
                startActivity(
                    Intent(SystemSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
                )
            } catch (e: ActivityNotFoundException) {
                startActivity(Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun show() {
        val status = RelayService.status.value
        val state = pill(status)
        ui.paint(link, state.word, state.tone, dot = true)
        if (status == LinkStatus.PAIRING) notice.show(PAIRING_TEXT, Tone.NEUTRAL)
        else notice.show(RelayService.problem.value, Tone.DANGER)
    }
}

package top.supergeoff.relais

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.app.NotificationManager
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
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import top.supergeoff.relais.ui.Actions
import top.supergeoff.relais.ui.Fix
import top.supergeoff.relais.ui.Health
import top.supergeoff.relais.ui.Navigator
import top.supergeoff.relais.ui.Page
import top.supergeoff.relais.ui.Pages
import top.supergeoff.relais.ui.Sheet
import top.supergeoff.relais.ui.Shown
import top.supergeoff.relais.ui.Ui
import top.supergeoff.relais.ui.associating
import top.supergeoff.relais.ui.badgeDetail
import top.supergeoff.relais.ui.home
import top.supergeoff.relais.ui.lastErrorText

private const val ASK_TO_ASSOCIATE = 1
private const val ASK_BLUETOOTH = 2
private const val ASK_NOTIFICATIONS = 3
private const val ASK_MICROPHONE = 4
private const val LEVELS_KEPT = 16

/** The one screen of the app: it draws the page of the [Navigator] and does what the page asks. */
class MainActivity : Activity(), Actions {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var ui: Ui
    private lateinit var pages: Pages
    private lateinit var navigator: Navigator
    private lateinit var header: FrameLayout
    private lateinit var scroll: ScrollView

    /** Collects while the activity is started. */
    private var watching: CoroutineScope? = null
    private var asking: Job? = null

    private var shown: Shown? = null
    private var health = Health(bluetooth = true, notifications = true, battery = true)
    private var address: String? = null

    /** The user asked to sign in: the page of the server is opened as soon as its address is known. */
    private var wantsBrowser = false
    private var resumed = false
    private var refused: String? = null
    private var models: Result<List<String>>? = null
    private var sheet: Dialog? = null
    private val levels = ArrayDeque<Int>()
    private var back: OnBackInvokedCallback? = null

    private val draw = Runnable { show() }

    private val tick = object : Runnable {
        override fun run() {
            show()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        navigator = Navigator(savedInstanceState)
        address = savedInstanceState?.getString("address")
        wantsBrowser = savedInstanceState?.getBoolean("wantsBrowser") == true
        ui = Ui(this)
        pages = Pages(ui, this, this)
        header = FrameLayout(this)
        scroll = ScrollView(this).apply { isFillViewport = true }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(header, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            // The app draws under the bars of the system: nothing of it may stay there.
            setOnApplyWindowInsetsListener { view, insets ->
                val taken = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime(),
                )
                view.setPadding(taken.left, taken.top, taken.right, taken.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        // A restored activity keeps its page, and so does one reopened from the recent apps.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            follow(intent)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        follow(intent)
    }

    /** The page that a notification asks for. */
    private fun follow(intent: Intent) {
        when (intent.action) {
            ACTION_HOME -> open(Page.HOME)
            ACTION_ACCOUNT -> open(Page.ACCOUNT)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        navigator.save(outState)
        outState.putString("address", address)
        outState.putBoolean("wantsBrowser", wantsBrowser)
    }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(Dispatchers.Default)
        watching = scope
        scope.launch {
            merge(
                RelayService.status, RelayService.problem, RelayService.linkTest, engine.account, engine.version,
                engine.signInError, micTrial.state, sound.outputs,
            ).collect {
                handler.removeCallbacks(draw)
                handler.post(draw)
            }
        }
        // The version of the server is only known once asked.
        engine.refresh()
        if (navigator.sheet == Sheet.MODEL) askForModels()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        readPhone()
        RelayService.refresh(this)
        tick.run()
    }

    override fun onPause() {
        resumed = false
        handler.removeCallbacks(tick)
        super.onPause()
    }

    override fun onStop() {
        watching?.cancel()
        watching = null
        handler.removeCallbacks(draw)
        // A rotation is not leaving.
        if (!isChangingConfigurations) micTrial.close()
        super.onStop()
    }

    override fun onDestroy() {
        sheet?.dismiss()
        sheet = null
        super.onDestroy()
    }

    /** Android 13 and later use the callback registered in [followBack]. */
    @SuppressLint("GestureBackNavigation")
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (navigator.page == Page.HOME) super.onBackPressed() else open(Page.HOME)
    }

    /** Taken only away from home, so that Android shows where the gesture leads when it leaves. */
    private fun followBack() {
        if (Build.VERSION.SDK_INT < 33) return
        val away = navigator.page != Page.HOME
        val registered = back
        if (away && registered == null) {
            val callback = OnBackInvokedCallback { open(Page.HOME) }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
            back = callback
        } else if (!away && registered != null) {
            onBackInvokedDispatcher.unregisterOnBackInvokedCallback(registered)
            back = null
        }
    }

    /** The settings of the phone, read again each time the app comes back. */
    private fun readPhone() {
        health = Health(
            bluetooth = granted(Manifest.permission.BLUETOOTH_SCAN) && bluetoothAllowed(this),
            notifications = getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
            battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
        )
        // Allowed meanwhile in the settings of Android.
        if (health.bluetooth && refused == PERMISSION_TEXT) refused = null
    }

    private fun granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun snapshot(): Shown {
        val account = engine.account.value
        val status = RelayService.status.value
        val version = engine.version.value
        val now = System.currentTimeMillis()
        val trial = micTrial.state.value
        return Shown(
            page = navigator.page,
            sheet = navigator.sheet,
            home = home(account, status, settings, version, health, now),
            account = account,
            status = status,
            problem = refused ?: RelayService.problem.value,
            signInError = engine.signInError.value,
            version = version,
            health = health,
            server = settings.server,
            hasBadge = settings.badge != null,
            needsRepair = settings.needsRepair,
            associating = associating(status, settings),
            linkOn = settings.linkOn,
            linkDetail = badgeDetail(settings, status, now),
            battery = settings.battery,
            beep = settings.beep,
            mode = settings.mode,
            model = settings.model,
            device = settings.device,
            idleSeconds = settings.idleSeconds,
            trial = if (trial is TrialState.Talking) TrialState.Talking(0) else trial,
            linkTest = RelayService.linkTest.value,
            lastError = lastErrorText(settings.lastError, now),
            models = models,
            outputs = sound.outputs.value.filter { it.kind != Kind.PHONE },
        )
    }

    private fun show() {
        val next = snapshot()
        val last = shown
        if (next != last) {
            shown = next
            val at = if (last?.page == next.page) scroll.scrollY else 0
            val typing = pages.address?.takeIf { it.hasFocus() }?.selectionStart
            header.removeAllViews()
            header.addView(pages.header(next))
            scroll.removeAllViews()
            scroll.addView(pages.body(next, address ?: next.server.orEmpty()))
            scroll.post { scroll.scrollTo(0, at) }
            if (typing != null) {
                pages.address?.let {
                    it.requestFocus()
                    it.setSelection(typing.coerceIn(0, it.length()))
                }
            }
            showSheet(next)
            followBack()
        }
        showLevel()
        openBrowser()
    }

    private fun showLevel() {
        val level = pages.level
        val trial = micTrial.state.value
        if (level == null || trial !is TrialState.Talking) return levels.clear()
        levels.addLast(trial.level)
        while (levels.size > LEVELS_KEPT) levels.removeFirst()
        level.show(levels)
    }

    private fun showSheet(next: Shown) {
        if (next.sheet == null) {
            sheet?.dismiss()
            sheet = null
            return
        }
        val dialog = sheet ?: Dialog(this).also { made ->
            made.setOnCancelListener { sheet(null) }
            sheet = made
        }
        dialog.setContentView(ScrollView(this).apply { addView(pages.sheet(next)) })
        dialog.window?.run {
            setBackgroundDrawable(ui.sheetBackground())
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
    }

    override fun open(page: Page) {
        // The microphone is never left open behind another page.
        if (navigator.page == Page.DIAGNOSTIC && page != Page.DIAGNOSTIC) micTrial.close()
        navigator.go(page)
        if (page == Page.ACCOUNT) engine.refresh()
        show()
    }

    override fun sheet(sheet: Sheet?) {
        navigator.sheet = sheet
        if (sheet == Sheet.MODEL) askForModels()
        show()
    }

    private fun askForModels() {
        val scope = watching ?: return
        asking?.cancel()
        models = null
        val engine = engine
        asking = scope.launch {
            val answer = runCatching { engine.models() }
            handler.post {
                models = answer
                show()
            }
        }
    }

    override fun typed(address: String) {
        this.address = address
    }

    override fun signIn() {
        refused = null
        wantsBrowser = true
        engine.signIn((address ?: settings.server.orEmpty()).trim())
    }

    override fun cancelSignIn() {
        wantsBrowser = false
        engine.cancelSignIn()
    }

    private fun openBrowser() {
        if (!wantsBrowser || engine.account.value !is Account.Waiting || !resumed) return
        wantsBrowser = false
        reopenBrowser()
    }

    override fun reopenBrowser() {
        val url = (engine.account.value as? Account.Waiting)?.url ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: ActivityNotFoundException) {
            refused = "Aucun navigateur sur ce téléphone."
            show()
        }
    }

    override fun signOut() {
        address = null
        engine.signOut()
        open(Page.HOME)
    }

    override fun associate() {
        refused = null
        val wanted = mutableListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        requestPermissions(wanted.toTypedArray(), ASK_TO_ASSOCIATE)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        // An interrupted request answers with nothing.
        if (permissions.isEmpty()) return
        readPhone()
        when (requestCode) {
            ASK_TO_ASSOCIATE ->
                if (health.bluetooth) RelayService.associate(this)
                else refused = PERMISSION_TEXT
            // Refused twice, Android does not ask any more: only the page of the app can allow it.
            ASK_BLUETOOTH, ASK_NOTIFICATIONS -> {
                val silent = permissions.indices.any {
                    results[it] != PackageManager.PERMISSION_GRANTED &&
                        !shouldShowRequestPermissionRationale(permissions[it])
                }
                if (silent) appSettings()
                RelayService.refresh(this)
            }
            // Refused, the trial says why it cannot start.
            ASK_MICROPHONE -> micTrial.start()
        }
        show()
    }

    override fun cancelAssociation() = RelayService.cancelAssociation(this)

    override fun forget() {
        RelayService.forget(this)
        open(Page.HOME)
    }

    override fun keepLink(on: Boolean) {
        settings.linkOn = on
        RelayService.refresh(this)
        show()
    }

    override fun model(model: String?) {
        settings.model = model
        sheet(null)
    }

    override fun mode(mode: Mode) {
        settings.mode = mode
        sound.changed()
        show()
    }

    override fun device(device: Chosen?) {
        settings.device = device
        sound.changed()
        sheet(null)
    }

    override fun idle(seconds: Int) {
        settings.idleSeconds = seconds
        show()
    }

    override fun beep(on: Boolean) {
        settings.beep = on
        RelayService.refresh(this)
        show()
    }

    @SuppressLint("BatteryLife")
    override fun fix(fix: Fix) {
        when (fix) {
            Fix.ASSOCIATE -> associate()
            Fix.TRY_CALL -> {
                open(Page.DIAGNOSTIC)
                startTrial()
            }
            Fix.BLUETOOTH -> requestPermissions(
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT), ASK_BLUETOOTH,
            )
            Fix.NOTIFICATIONS ->
                if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), ASK_NOTIFICATIONS)
                } else {
                    start(
                        Intent(SystemSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(SystemSettings.EXTRA_APP_PACKAGE, packageName),
                    )
                }
            Fix.BATTERY -> try {
                startActivity(
                    Intent(SystemSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")),
                )
            } catch (_: ActivityNotFoundException) {
                start(Intent(SystemSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }

    private fun start(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            appSettings()
        }
    }

    override fun appSettings() {
        startActivity(Intent(SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
    }

    override fun startTrial() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), ASK_MICROPHONE)
            return
        }
        micTrial.start()
        show()
    }

    override fun sendTrial() {
        micTrial.send()
        show()
    }

    override fun closeTrial() {
        micTrial.close()
        show()
    }

    override fun tryLink() {
        RelayService.tryLink(this)
        show()
    }

    companion object {
        /** Two actions, so that Android does not take one pending intent of a notification for the other. */
        const val ACTION_HOME = "top.supergeoff.relais.HOME"
        const val ACTION_ACCOUNT = "top.supergeoff.relais.ACCOUNT"
    }
}

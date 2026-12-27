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
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.job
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
import top.supergeoff.relais.ui.badgeNotice
import top.supergeoff.relais.ui.connecting
import top.supergeoff.relais.ui.home
import top.supergeoff.relais.ui.lastErrorText
import top.supergeoff.relais.ui.newMessages
import top.supergeoff.relais.ui.refusedForGood
import top.supergeoff.relais.ui.signInMessage
import top.supergeoff.relais.ui.silentBefore
import top.supergeoff.relais.ui.trialPermissions
import top.supergeoff.relais.ui.versionDetail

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
    private var health = Health(bluetooth = false, notifications = true, battery = true)
    private var address: String? = null

    private var resumed = false
    private var refused: String? = null
    private var noBrowser = false
    private var said = emptyList<String>()
    private var sheetList: ScrollView? = null

    /** The permissions of the request under way that Android no longer asked about before it. */
    private var silent = emptySet<String>()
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
        silent = savedInstanceState?.getStringArray("silent")?.toSet().orEmpty()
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
        outState.putStringArray("silent", silent.toTypedArray())
    }

    override fun onStart() {
        super.onStart()
        val scope = CoroutineScope(Dispatchers.Default)
        watching = scope
        // Read here: the first use of the engine and of the sound is made on the main thread.
        val changes = merge(
            RelayService.status, RelayService.problem, RelayService.linkTest, engine.account, engine.version,
            engine.calledVersion, engine.signInError, micTrial.state, sound.outputs,
        )
        scope.launch {
            changes.collect {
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
        if (!isChangingConfigurations) micTrial.pause()
        super.onStop()
    }

    override fun onDestroy() {
        sheet?.dismiss()
        sheet = null
        sheetList = null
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
        val couldNot = !health.bluetooth
        health = Health(
            bluetooth = granted(Manifest.permission.BLUETOOTH_SCAN) && bluetoothAllowed(this),
            notifications = getSystemService(NotificationManager::class.java).areNotificationsEnabled(),
            battery = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
        )
        // The names and classes of the Bluetooth outputs can now be read.
        if (couldNot && health.bluetooth) sound.changed()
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
            signInError = signInMessage(account, engine.signInError.value, noBrowser),
            connecting = connecting(wantsBrowser, account, engine.signInError.value),
            pairingNotice = badgeNotice(status, settings),
            version = version,
            versionDetail = versionDetail(version, settings),
            health = health,
            server = settings.server,
            hasBadge = settings.badge != null,
            needsRepair = settings.needsRepair,
            badgeWithoutVoice = settings.badgeWithoutVoice,
            associating = associating(status, settings),
            linkOn = settings.linkOn,
            linkDetail = badgeDetail(settings, status, now),
            battery = settings.battery,
            beep = settings.beep,
            answer = settings.answer,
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
        if (isDestroyed) return
        // A sign-in that succeeded has nothing left to say.
        if (engine.account.value is Account.In) noBrowser = false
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
            announce()
            showSheet(next)
            followBack()
        }
        showLevel()
        // The screen stays on while the phrase is said.
        if (micTrial.state.value is TrialState.Talking) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        openBrowser()
    }

    @Suppress("DEPRECATION")
    private fun announce() {
        newMessages(said, pages.said).forEach { scroll.announceForAccessibility(it) }
        said = pages.said.toList()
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
            sheetList = null
            return
        }
        val dialog = sheet ?: Dialog(this).also { made ->
            made.requestWindowFeature(Window.FEATURE_NO_TITLE)
            made.setOnCancelListener { sheet(null) }
            sheet = made
        }
        val list = sheetList ?: ScrollView(this).also {
            sheetList = it
            dialog.setContentView(it)
        }
        val at = list.scrollY
        list.removeAllViews()
        list.addView(pages.sheet(next))
        list.post { list.scrollTo(0, at) }
        dialog.window?.run {
            setBackgroundDrawable(ui.sheetBackground())
            setLayout(MATCH_PARENT, WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
        dialog.show()
    }

    override fun open(page: Page) {
        // The microphone is never left open behind another page.
        if (navigator.page == Page.DIAGNOSTIC && page != Page.DIAGNOSTIC) micTrial.pause()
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
            val mine = coroutineContext.job
            val answer = try {
                Result.success(engine.models())
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            handler.post {
                // Asked again meanwhile, or the activity was left.
                if (asking !== mine || watching !== scope) return@post
                models = answer
                show()
            }
        }
    }

    override fun typed(address: String) {
        this.address = address
    }

    override fun signIn() {
        noBrowser = false
        wantsBrowser = true
        engine.signIn((address ?: settings.server.orEmpty()).trim())
        // The button says at once that it is working.
        show()
    }

    override fun cancelSignIn() {
        wantsBrowser = false
        noBrowser = false
        engine.cancelSignIn()
        show()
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
            noBrowser = false
        } catch (_: ActivityNotFoundException) {
            noBrowser = true
        }
        // Not from [openBrowser], which is inside [show].
        handler.post(draw)
    }

    override fun signOut() {
        address = null
        wantsBrowser = false
        engine.signOut()
        open(Page.HOME)
    }

    override fun associate() {
        refused = null
        val wanted = mutableListOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
        ask(ASK_TO_ASSOCIATE, *wanted.toTypedArray())
    }

    private fun ask(code: Int, vararg permissions: String) {
        val asked = permissions.toList()
        silent = silentBefore(asked, settings::asked, ::shouldShowRequestPermissionRationale)
        settings.markAsked(asked)
        requestPermissions(arrayOf(*permissions), code)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        // An interrupted request answers with nothing.
        if (permissions.isEmpty()) return
        readPhone()
        // Once Android does not ask any more, only the settings of the app can allow it.
        fun forGood(vararg among: String) = refusedForGood(
            permissions.toList(),
            results.map { it == PackageManager.PERMISSION_GRANTED },
            among.toSet(),
            silent,
            ::shouldShowRequestPermissionRationale,
        )
        val nearby = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        when (requestCode) {
            ASK_TO_ASSOCIATE ->
                if (health.bluetooth) {
                    RelayService.associate(this)
                } else {
                    refused = PERMISSION_TEXT
                    if (forGood(*nearby)) appSettings()
                }
            ASK_BLUETOOTH -> {
                if (forGood(*nearby)) appSettings()
                RelayService.refresh(this)
            }
            ASK_NOTIFICATIONS -> {
                if (forGood(*permissions)) appSettings()
                RelayService.refresh(this)
            }
            ASK_MICROPHONE -> {
                // Refused, the trial says why it cannot start.
                micTrial.start()
                if (forGood(Manifest.permission.RECORD_AUDIO)) appSettings()
            }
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

    override fun answer(answer: Answer) {
        settings.answer = answer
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

    override fun beep(beep: Beep) {
        settings.beep = beep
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
            Fix.BLUETOOTH -> ask(
                ASK_BLUETOOTH, Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT,
            )
            Fix.NOTIFICATIONS ->
                if (Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS)) {
                    ask(ASK_NOTIFICATIONS, Manifest.permission.POST_NOTIFICATIONS)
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
        val wanted = trialPermissions(
            granted(Manifest.permission.RECORD_AUDIO),
            granted(Manifest.permission.POST_NOTIFICATIONS),
            settings.asked(Manifest.permission.POST_NOTIFICATIONS),
            Build.VERSION.SDK_INT,
        )
        if (wanted.isNotEmpty()) return ask(ASK_MICROPHONE, *wanted.toTypedArray())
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
        /**
         * The user asked to sign in: the page of the server is opened as soon as its address is known. Kept
         * through a rotation, and forgotten with the process, as the sign-in itself.
         */
        private var wantsBrowser = false

        /** Two actions, so that Android does not take one pending intent of a notification for the other. */
        const val ACTION_HOME = "top.supergeoff.relais.HOME"
        const val ACTION_ACCOUNT = "top.supergeoff.relais.ACCOUNT"
    }
}

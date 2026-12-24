package top.supergeoff.badgeessai

import android.Manifest
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.concurrent.thread

/** Keeps the link with the badge. Everything runs on one thread. */
@SuppressLint("MissingPermission")
class LinkService : Service() {
    /** What the phone sees of one wake, over one connection or more. */
    private class Session(var connectedAt: Long, var conditions: Phone) {
        val reception = Reception()
        var key: Pair<Int, Long>? = null
        var netMs: Long? = null
        var netError: String? = null
        var sawRecord = false

        fun phone() = conditions.copy(
            received = reception.counter.received,
            duplicates = reception.counter.duplicates,
            span = reception.counter.span,
            kind = reception.kind,
            firstBlockMs = reception.firstBlockAt?.let { it - connectedAt },
            durationMs = reception.firstAt?.let { reception.lastAt!! - it },
            netMs = netMs,
            netError = netError,
        )
    }

    private lateinit var handler: Handler
    private lateinit var worker: HandlerThread
    private lateinit var queue: GattQueue
    private lateinit var sessionLock: PowerManager.WakeLock
    private lateinit var retryLock: PowerManager.WakeLock
    private val adapter: BluetoothAdapter? get() = getSystemService(BluetoothManager::class.java).adapter

    private var gatt: BluetoothGatt? = null
    private var connected = false
    private var ready = false
    private var writing = false
    private var associating = false
    private var setupStarted = false
    private var scan: ScanCallback? = null
    private var session: Session? = null
    private var previous: Session? = null

    private val retry = Runnable { open() }
    private val scanTimeout = Runnable { associationFailed("Badge introuvable") }
    private val bondTimeout = Runnable { associationFailed("Association sans réponse") }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0)) {
                    BluetoothAdapter.STATE_OFF -> {
                        closeGatt()
                        status = "Bluetooth coupé"
                    }
                    BluetoothAdapter.STATE_ON -> restartLater()
                }
                return
            }
            val device = intent.getParcelableDevice() ?: return
            if (device.address != gatt?.device?.address) return
            if (intent.action == ACTION_KEY_MISSING) return needsRepair()
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                BluetoothDevice.BOND_BONDED -> if (connected) setUp()
                BluetoothDevice.BOND_NONE ->
                    if (associating) associationFailed("Association refusée") else needsRepair()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.getParcelableDevice(): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        worker = HandlerThread("link").apply { start() }
        handler = Handler(worker.looper)
        queue = GattQueue(handler) { status ->
            if (status in AUTH_STATUSES && !associating) needsRepair()
            else if (associating) associationFailed("Association échouée ($status)")
            else restartLater()
        }
        val power = getSystemService(PowerManager::class.java)
        sessionLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "essai:session")
            .apply { setReferenceCounted(false) }
        retryLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "essai:retry")
            .apply { setReferenceCounted(false) }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(ACTION_KEY_MISSING)
        }
        // The Bluetooth stack is another process: its protected broadcasts need an exported receiver.
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, null, handler, RECEIVER_EXPORTED)
        else registerReceiver(receiver, filter, null, handler)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Liaison avec le badge", NotificationManager.IMPORTANCE_LOW),
        )
        running = this
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        val action = intent?.action
        handler.post {
            when {
                action == ACTION_ASSOCIATE -> associate()
                associating -> Unit
                gatt == null -> {
                    handler.removeCallbacks(retry)
                    open()
                }
                else -> writePending()
            }
        }
        return START_STICKY
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("RELAIS")
            .setContentText(status)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .build()
    }

    /** Forgets the service first: a later status must not post its notification again. */
    private fun finish() {
        running = null
        stopSelf()
    }

    override fun onDestroy() {
        running = null
        unregisterReceiver(receiver)
        handler.post {
            stopScan()
            handler.removeCallbacksAndMessages(null)
            closeGatt()
            worker.quitSafely()
        }
        super.onDestroy()
    }

    private fun associate() {
        stopScan()
        handler.removeCallbacks(retry)
        closeGatt()
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: return associationFailed("Active le Bluetooth")
        associating = true
        status = "Recherche du badge…"
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord ?: return
                if (record.deviceName != DEVICE_NAME) return
                if (record.serviceUuids?.any { it.uuid == SERVICE } != true) return
                handler.post {
                    if (scan == null) return@post
                    stopScan()
                    status = "Connexion au badge…"
                    connect(result.device, auto = false)
                    handler.postDelayed(bondTimeout, 60_000)
                }
            }
        }
        scan = callback
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        handler.postDelayed(scanTimeout, 30_000)
    }

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        scan?.let { adapter?.bluetoothLeScanner?.stopScan(it) }
        scan = null
    }

    private fun associationFailed(reason: String) {
        stopScan()
        handler.removeCallbacks(bondTimeout)
        associating = false
        closeGatt()
        status = reason
        if (Store.address == null || Store.needsRepair) finish() else restartLater()
    }

    private fun needsRepair() {
        Store.needsRepair = true
        handler.removeCallbacks(retry)
        closeGatt()
        status = "À associer de nouveau"
        finish()
    }

    private fun open() {
        if (gatt != null || associating || Store.needsRepair) return
        val address = Store.address ?: return
        val adapter = adapter?.takeIf { it.isEnabled } ?: run {
            status = "Bluetooth coupé"
            return
        }
        status = "En attente du badge"
        // The bonded device knows that its address is a random static one.
        val device = adapter.bondedDevices.orEmpty().firstOrNull { it.address == address }
            ?: if (Build.VERSION.SDK_INT >= 33) {
                adapter.getRemoteLeDevice(address, BluetoothDevice.ADDRESS_TYPE_RANDOM)
            } else {
                adapter.getRemoteDevice(address)
            }
        connect(device, auto = true)
    }

    private fun connect(device: BluetoothDevice, auto: Boolean) {
        gatt = device.connectGatt(
            this, auto, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler,
        )
        if (gatt == null) restartLater()
    }

    private fun closeGatt() {
        queue.clear()
        gatt?.disconnect()
        gatt?.close()
        gatt = null
        connected = false
        ready = false
        writing = false
        setupStarted = false
        endSession()
        if (sessionLock.isHeld) sessionLock.release()
    }

    private fun restartLater() {
        closeGatt()
        // A delayed message does not run while the CPU sleeps.
        retryLock.acquire(15_000)
        handler.removeCallbacks(retry)
        handler.postDelayed(retry, 5_000)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                onConnected(g)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                val normal = connected && (status == BluetoothGatt.GATT_SUCCESS || status == PEER_CLOSED)
                when {
                    associating -> associationFailed("Association échouée ($status)")
                    status in AUTH_STATUSES -> needsRepair()
                    // The badge closes the link at the end of each session: wait for it again at once.
                    normal -> {
                        closeGatt()
                        open()
                    }
                    else -> restartLater()
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            if (g === gatt) queue.finished(status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g === gatt) queue.finished(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (g === gatt) queue.finished(status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (g === gatt) queue.finished(status)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (g === gatt) received(c.uuid, value)
        }

        @Deprecated("Before Android 13")
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33 && g === gatt) received(c.uuid, c.value ?: return)
        }
    }

    private fun onConnected(g: BluetoothGatt) {
        connected = true
        sessionLock.acquire(90_000)
        handler.removeCallbacks(retry)
        session = Session(SystemClock.elapsedRealtime(), conditions())
        status = "Badge relié"
        when {
            g.device.bondState == BluetoothDevice.BOND_BONDED -> setUp()
            !associating -> needsRepair()
            g.device.bondState == BluetoothDevice.BOND_NONE -> {
                status = "Tape le code à six chiffres lu sur l'ordinateur"
                // False while the system is already pairing: wait for the bond broadcast.
                if (!g.device.createBond() && g.device.bondState != BluetoothDevice.BOND_BONDING) {
                    associationFailed("Association impossible")
                }
            }
        }
    }

    private fun setUp() {
        val g = gatt ?: return
        if (setupStarted) return
        setupStarted = true
        queue.add({ g.requestMtu(247) }) {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        }
        queue.add({ g.discoverServices() }) {
            val service = g.getService(SERVICE)
            val record = service?.getCharacteristic(RECORD)
            val voice = service?.getCharacteristic(VOICE)
            if (record == null || voice == null) {
                if (associating) associationFailed("Service du badge absent") else restartLater()
            } else {
                // The record first: it must be listened to when the voice subscription starts the session.
                subscribe(g, record) {}
                subscribe(g, voice) {
                    ready = true
                    if (associating) {
                        associating = false
                        handler.removeCallbacks(bondTimeout)
                        Store.address = g.device.address
                        Store.needsRepair = false
                    }
                    writePending()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun subscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic, done: () -> Unit) {
        queue.add({
            val cccd = c.getDescriptor(CCCD)
            val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            cccd != null && g.setCharacteristicNotification(c, true) &&
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, value) == BluetoothStatusCodes.SUCCESS
                } else {
                    cccd.value = value
                    g.writeDescriptor(cccd)
                }
        }, done)
    }

    /**
     * Sends the command once. A write left without an answer may have been applied, and a second
     * Start would restart the campaign: the screen then asks the user.
     */
    @Suppress("DEPRECATION")
    private fun writePending() {
        val g = gatt ?: return
        if (!ready || writing) return
        val command = Store.pending ?: return
        if (Store.attemptMs != 0L) return
        val c = g.getService(SERVICE)?.getCharacteristic(COMMAND) ?: return
        writing = true
        queue.add({
            val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            Store.attemptMs = System.currentTimeMillis()
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, command.toBytes(), type) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = type
                c.value = command.toBytes()
                g.writeCharacteristic(c)
            }
            if (!started) Store.attemptMs = 0
            started
        }) {
            writing = false
            Store.applied(command, System.currentTimeMillis())
            // Another button may have been touched during the write.
            if (Store.pending == command) Store.pending = null
            writePending()
        }
    }

    private fun received(uuid: UUID, value: ByteArray) {
        val s = session ?: return
        when (uuid) {
            RECORD -> WakeRecord.parse(value)?.let { onRecord(s, it) }
            VOICE -> VoiceBlock.parse(value)?.let { onVoice(session ?: s, it) }
        }
    }

    private fun onRecord(s: Session, record: WakeRecord) {
        // The first record of a connection, still running, is the session being lived.
        val live = !s.sawRecord && !s.reception.ended && record.outcome == OUTCOME_RUNNING
        s.sawRecord = true
        if (live) {
            offset = clockOffset(record, System.currentTimeMillis())
            val key = record.n to record.atS
            val before = previous?.takeIf { it.key == key }
            if (before != null) {
                // Same wake after a lost link: keep counting.
                before.sawRecord = true
                session = before
            } else {
                s.key = key
                measureNetwork(s)
            }
            Store.active = key
        }
        Store.merge(record, offset)
        session?.let { if (it.key == record.n to record.atS) flush(it) }
    }

    private fun onVoice(s: Session, block: VoiceBlock) {
        if (block.kind == KIND_END) {
            s.reception.ended = true
            flush(s)
            return
        }
        s.reception.add(block, SystemClock.elapsedRealtime())
        // A new take has a new counter, which makes VoiceTake forget the previous one.
        if (block.kind == KIND_MIC) VoiceTake.put(s.reception.counter, block)
        if (s.reception.counter.received % 50 == 0) flush(s)
    }

    private fun flush(s: Session) {
        val key = s.key ?: return
        val phone = s.phone()
        Store.update(key) { it.copy(phone = phone) }
    }

    private fun endSession() {
        val s = session ?: return
        session = null
        if (s.key == null) return
        previous = s
        Store.active = null
        flush(s)
    }

    private fun measureNetwork(s: Session) {
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "essai:network")
        lock.acquire(25_000)
        thread {
            val start = SystemClock.elapsedRealtime()
            val error = try {
                val connection = URL("https://connectivitycheck.gstatic.com/generate_204")
                    .openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                connection.useCaches = false
                val code = connection.responseCode
                connection.disconnect()
                if (code == 204) null else "HTTP $code"
            } catch (e: java.io.IOException) {
                e.javaClass.simpleName
            }
            val ms = SystemClock.elapsedRealtime() - start
            handler.post {
                // The name lookup has no time limit of its own.
                s.netError = error ?: if (ms > 10_000) "delai" else null
                s.netMs = ms
                flush(s)
            }
            if (lock.isHeld) lock.release()
        }
    }

    private fun conditions(): Phone {
        val power = getSystemService(PowerManager::class.java)
        val headsets = setOf(
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
        )
        return Phone(
            locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked,
            doze = power.isDeviceIdleMode,
            lightDoze = if (Build.VERSION.SDK_INT >= 33) power.isDeviceLightIdleMode else null,
            charging = getSystemService(BatteryManager::class.java).isCharging,
            headset = getSystemService(AudioManager::class.java)
                .getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in headsets },
            exempt = power.isIgnoringBatteryOptimizations(packageName),
            android = "${Build.VERSION.RELEASE} ${Build.VERSION.INCREMENTAL}",
        )
    }

    companion object {
        private const val CHANNEL = "link"
        private const val ACTION_ASSOCIATE = "associate"
        private const val ACTION_KEY_MISSING = "android.bluetooth.device.action.KEY_MISSING"

        /** The badge closed the link itself. */
        private const val PEER_CLOSED = 0x13

        /** Insufficient authentication or encryption, missing key, MIC failure. */
        private val AUTH_STATUSES = setOf(0x05, 0x06, 0x0f, 0x3d, 0x89)

        private val SERVICE: UUID = UUID.fromString(SERVICE_UUID)
        private val VOICE: UUID = UUID.fromString(VOICE_UUID)
        private val RECORD: UUID = UUID.fromString(RECORD_UUID)
        private val COMMAND: UUID = UUID.fromString(COMMAND_UUID)
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** The started service, whose notification shows [status]. */
        @Volatile
        private var running: LinkService? = null

        /** For the screen and the notification. */
        @Volatile
        var status = "Liaison arrêtée"
            private set(value) {
                if (field == value) return
                field = value
                running?.run { getSystemService(NotificationManager::class.java).notify(1, notification()) }
            }

        /** Kept while the process lives, for records that come without a running one. */
        private var offset: Long? = null

        fun allowed(context: Context) =
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        fun associate(context: Context) {
            context.startForegroundService(Intent(context, LinkService::class.java).setAction(ACTION_ASSOCIATE))
        }

        /** Starts or pokes the service if a badge is associated. */
        fun resume(context: Context) {
            if (Store.address != null && !Store.needsRepair && allowed(context)) {
                context.startForegroundService(Intent(context, LinkService::class.java))
            }
        }
    }
}

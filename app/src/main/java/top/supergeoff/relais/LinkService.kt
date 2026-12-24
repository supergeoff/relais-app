package top.supergeoff.relais

import android.Manifest
import android.annotation.SuppressLint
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
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import java.util.UUID

/** Keeps the link with the badge. Everything runs on one thread. */
@SuppressLint("MissingPermission")
class LinkService : Service() {
    private lateinit var handler: Handler
    private lateinit var worker: HandlerThread
    private lateinit var queue: GattQueue
    private lateinit var sessionLock: PowerManager.WakeLock
    private lateinit var retryLock: PowerManager.WakeLock
    private val adapter: BluetoothAdapter? get() = getSystemService(BluetoothManager::class.java).adapter

    private var gatt: BluetoothGatt? = null
    private var connected = false
    private var associating = false
    private var setupStarted = false
    private var scan: ScanCallback? = null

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
        sessionLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relais:session")
            .apply { setReferenceCounted(false) }
        retryLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relais:retry")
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
        if (settings.badge == null || settings.needsRepair) finish() else restartLater()
    }

    private fun needsRepair() {
        settings.needsRepair = true
        handler.removeCallbacks(retry)
        closeGatt()
        status = "À associer de nouveau"
        finish()
    }

    private fun open() {
        if (gatt != null || associating || settings.needsRepair) return
        val address = settings.badge ?: return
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
        setupStarted = false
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
    }

    private fun onConnected(g: BluetoothGatt) {
        connected = true
        sessionLock.acquire(90_000)
        handler.removeCallbacks(retry)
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
            val toPhone = g.getService(SERVICE)?.getCharacteristic(TO_PHONE)
            if (toPhone == null) {
                if (associating) associationFailed("Service du badge absent") else restartLater()
            } else {
                // Subscribing needs the encrypted link: the badge is kept once it has succeeded.
                // What it notifies is not read yet.
                subscribe(g, toPhone) {
                    if (associating) {
                        associating = false
                        handler.removeCallbacks(bondTimeout)
                        settings.badge = g.device.address
                        settings.needsRepair = false
                    }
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

    companion object {
        private const val CHANNEL = "link"
        private const val ACTION_ASSOCIATE = "associate"
        private const val ACTION_KEY_MISSING = "android.bluetooth.device.action.KEY_MISSING"

        /** The badge closed the link itself. */
        private const val PEER_CLOSED = 0x13

        /** Insufficient authentication or encryption, missing key, MIC failure. */
        private val AUTH_STATUSES = setOf(0x05, 0x06, 0x0f, 0x3d, 0x89)

        // Version 1 of the badge's Bluetooth format.
        private const val DEVICE_NAME = "RELAIS"
        private val SERVICE: UUID = UUID.fromString("6f1d0001-5b0e-4c55-9d0a-3f2b7c1e8a40")
        private val TO_PHONE: UUID = UUID.fromString("6f1d0003-5b0e-4c55-9d0a-3f2b7c1e8a40")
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

        fun allowed(context: Context) =
            context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

        fun associate(context: Context) {
            context.startForegroundService(Intent(context, LinkService::class.java).setAction(ACTION_ASSOCIATE))
        }

        /** Starts or pokes the service if a badge is associated. */
        fun resume(context: Context) {
            val settings = context.settings
            if (settings.badge != null && !settings.needsRepair && allowed(context)) {
                context.startForegroundService(Intent(context, LinkService::class.java))
            }
        }
    }
}

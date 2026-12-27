package top.supergeoff.relais

import android.Manifest
import android.annotation.SuppressLint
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
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import relay.link.Adpcm
import relay.link.FromPhone
import relay.link.Reassembly
import relay.link.ToPhone
import relay.link.VoiceDecoder
import relay.link.VoiceFrame
import relay.link.Wire
import relay.link.decode
import relay.link.encode
import relay.link.fragments

sealed interface LinkTest {
    data object Idle : LinkTest

    data object Running : LinkTest

    data class Done(val delayMs: Long) : LinkTest

    data class Failed(val text: String) : LinkTest
}

private const val TEST_MS = 30_000L
private const val SMALLEST_MTU = 23
/** A voice frame and the 3 bytes of its write. */
private const val VOICE_MTU = 9 + Adpcm.BLOCK_BYTES + 3
private const val STOP_BYTES = 9
/** Voice frames that may wait for the link: 400 ms. The oldest are dropped beyond. */
private const val VOICE_WAITING = 20
/** Voice frames that pass between two fragments of a long message, which alone would hold them for a second. */
private const val VOICE_BETWEEN = 2
/** A stop refused by a congested link is asked again, this many times at most. */
private const val STOP_TRIES = 50
/** Between a refused voice write and the next one. */
private const val REFUSED_MS = 10L
/** A fragment is 3 bytes shorter than the MTU, and an attribute holds 512 bytes at most. */
private const val LARGEST_MTU = 515
private const val NOT_FOUND = "Badge introuvable. Allume-le, puis recommence."

/**
 * The protocol of one badge: what it says is given to the engine, and what the engine says is cut and
 * written one fragment at a time. It also takes the voice of the answer to [output], one frame at a time
 * between two fragments. [closed] ends a link, and the next one starts from nothing.
 * [now] is in milliseconds since the epoch. Every method may be called from any thread.
 */
class BadgeSession(
    private val engine: Engine,
    private val settings: Settings,
    /** Writes one fragment, whose end is told by [written]. It must not block. */
    private val write: (ByteArray) -> Unit,
    private val now: () -> Long,
    private val changed: (LinkStatus) -> Unit = {},
    private val forgotten: () -> Unit = {},
    private val result: MutableStateFlow<LinkTest> = MutableStateFlow(LinkTest.Idle),
    /** Writes one voice frame, whose end is told by [voiceWritten]. It must not block. */
    private val writeVoice: (ByteArray) -> Unit = {},
    private val output: BadgeOutput = BadgeOutput(),
    private val log: (String) -> Unit = {},
    /** Keeps the processor for this long from now, which replaces what was left. */
    private val stay: (Long) -> Unit = {},
) : Badge, VoiceSink {
    val test: StateFlow<LinkTest> = result

    private val reassembly = Reassembly()
    internal var decoder = VoiceDecoder()
        private set
    private var mtu = SMALLEST_MTU

    /** Null until the hello of a badge of the same version: nothing else passes before. */
    private var link: Link? = null
    private var peer: Peer? = null

    /** Fragments to write, the first one being written when [writing]. */
    private val pending = ArrayDeque<ByteArray>()
    private var writing = false
    private var toldBeep = false

    /** The badge said that it rests: what passes then holds the processor shortly. */
    private var resting = false

    private fun stayAwake() = stay(if (resting) REST_MS else AWAKE_MS)

    /** Whether the badge has the characteristic of the voice. */
    private var hasSpeaker = false
    private val voices = ArrayDeque<ByteArray>()
    /** The voice frame being written. */
    private var speaking: ByteArray? = null
    private var stopTries = 0
    /** Voice frames that may still pass before the next fragment. */
    private var passing = 0
    private var sent = 0
    private var dropped = 0
    private var voiceSince: Long? = null

    private var testedAt = 0L
    /** Writes left before the tested message is confirmed, 0 when the test waits for a hello. */
    private var testWrites = 0

    /** What one link of the engine says: an earlier one is not listened to. */
    private inner class Peer : Badge {
        override fun send(message: FromPhone) = synchronized(this@BadgeSession) {
            if (peer === this) this@BadgeSession.send(message)
        }
    }

    @Synchronized
    override fun send(message: FromPhone) {
        if (link == null) return
        if (message is FromPhone.Failed) settings.lastError = now() to words(message.failure)
        enqueue(message)
    }

    @Synchronized
    fun message(fragment: ByteArray) {
        stayAwake()
        val message = reassembly.add(fragment)?.let(::decode) ?: return
        if (message is ToPhone.Hello) return hello(message)
        val of = link ?: return
        if (message is ToPhone.Awake) {
            resting = !message.on
            stayAwake()
        }
        when (message) {
            is ToPhone.Battery -> settings.battery = message.percent
            ToPhone.ForgetPhone -> {
                settings.needsRepair = true
                settings.badgeVersion = null
                endTest(REPAIR_TEXT)
                closed()
                forgotten()
            }
            else -> engine.receive(of, message)
        }
    }

    @Synchronized
    fun voice(frame: ByteArray) {
        stayAwake()
        val of = link ?: return
        val parsed = VoiceFrame.parse(frame) ?: return
        engine.audio(of, parsed.turn, decoder.decode(parsed))
    }

    /** To call once the services of the badge are known, before its hello. */
    @Synchronized
    fun speaker(present: Boolean) {
        hasSpeaker = present
    }

    @Synchronized
    override fun say(frame: ByteArray) {
        if (link == null || !hasSpeaker) return
        if (voiceSince == null) voiceSince = now()
        if (voices.count { it.size > STOP_BYTES } >= VOICE_WAITING) {
            voices.removeAt(voices.indexOfFirst { it.size > STOP_BYTES })
            dropped++
        }
        voices.addLast(frame)
        writeNext()
    }

    @Synchronized
    override fun hush(stream: Int, stop: ByteArray?) {
        val waiting = voices.size
        voices.removeAll { it.size > STOP_BYTES && streamOf(it) == stream }
        dropped += waiting - voices.size
        endVoice()
        if (link == null || stop == null) return
        voices.addLast(stop)
        writeNext()
    }

    /** The end of the write asked of [writeVoice]: not [sent] when the link refused it. */
    @Synchronized
    fun voiceWritten(sent: Boolean) {
        val frame = speaking ?: return
        speaking = null
        if (frame.size == STOP_BYTES) {
            if (!sent && ++stopTries < STOP_TRIES) voices.addFirst(frame) else stopTries = 0
        } else if (!sent) {
            // Counted as sent when it was handed over.
            this.sent = (this.sent - 1).coerceAtLeast(0)
            dropped++
        }
        writeNext()
    }

    private fun streamOf(frame: ByteArray) = ByteBuffer.wrap(frame).order(ByteOrder.LITTLE_ENDIAN).int

    private fun endVoice() {
        val since = voiceSince ?: return
        log("voice: $sent frames sent, $dropped dropped in ${now() - since} ms")
        voiceSince = null
        sent = 0
        dropped = 0
    }

    @Synchronized
    fun mtu(value: Int) {
        mtu = value.coerceAtMost(LARGEST_MTU)
    }

    @Synchronized
    fun written() {
        if (!writing) return
        writing = false
        pending.removeFirst()
        passing = if (pending.isEmpty()) 0 else VOICE_BETWEEN
        if (testWrites > 0 && --testWrites == 0) tested()
        writeNext()
    }

    @Synchronized
    fun closed() {
        link?.let(engine::leave)
        link = null
        peer = null
        resting = false
        pending.clear()
        writing = false
        testWrites = 0
        reassembly.reset()
        decoder = VoiceDecoder()
        mtu = SMALLEST_MTU
        output.detach(this)
        endVoice()
        hasSpeaker = false
        voices.clear()
        speaking = null
        stopTries = 0
        passing = 0
    }

    /** The beep was changed on the phone. */
    @Synchronized
    fun settingsChanged() {
        if (link != null && badgeBeeps() != toldBeep) tellBeep()
    }

    /** Measures the answer of the badge: its hello, or one write when it is already there. */
    @Synchronized
    fun startTest() {
        testedAt = now()
        testWrites = 0
        result.value = LinkTest.Running
        if (link == null) return
        tellBeep()
        testWrites = pending.size
    }

    /** To call once the test had the time to end. */
    @Synchronized
    fun tick() {
        if (result.value == LinkTest.Running && now() - testedAt >= TEST_MS) {
            testWrites = 0
            result.value = LinkTest.Failed(NOT_FOUND)
        }
    }

    /** A test under way cannot succeed any more. */
    @Synchronized
    fun endTest(reason: String) {
        if (result.value != LinkTest.Running) return
        testWrites = 0
        result.value = LinkTest.Failed(reason)
    }

    private fun tested() {
        if (result.value == LinkTest.Running) result.value = LinkTest.Done(now() - testedAt)
    }

    private fun hello(message: ToPhone.Hello) {
        resting = false
        enqueue(FromPhone.Hello(Wire.VERSION))
        settings.badgeVersion = message.version.takeIf { it != Wire.VERSION }
        if (message.version != Wire.VERSION) {
            val status = if (message.version < Wire.VERSION) LinkStatus.UPDATE_BADGE else LinkStatus.UPDATE_APP
            endTest("${pill(status).word}.")
            changed(status)
            return
        }
        tellBeep()
        settings.lastWake = now()
        val next = Peer()
        peer = next
        link = engine.take(next, message.session)
        if (testWrites == 0) tested()
        // Remembered while the badge sleeps, for the page of the conversation.
        settings.badgeWithoutVoice = !hasSpeaker
        if (hasSpeaker && mtu >= VOICE_MTU) output.attach(this)
        changed(LinkStatus.LINKED)
    }

    private fun badgeBeeps() = settings.beep == Beep.BADGE

    private fun tellBeep() {
        toldBeep = badgeBeeps()
        enqueue(FromPhone.Settings(toldBeep))
    }

    private fun enqueue(message: FromPhone) {
        pending.addAll(fragments(encode(message), mtu))
        writeNext()
    }

    /**
     * One write at a time. A message waits for one voice frame at most, and its fragments then take turns
     * with [VOICE_BETWEEN] frames.
     */
    private fun writeNext() {
        if (writing || speaking != null) return
        val message = pending.firstOrNull()
        if (message != null && (passing == 0 || voices.isEmpty())) {
            writing = true
            stayAwake()
            return write(message)
        }
        val frame = voices.removeFirstOrNull() ?: return
        if (passing > 0) passing--
        speaking = frame
        if (frame.size > STOP_BYTES) sent++
        stayAwake()
        writeVoice(frame)
    }
}

private const val ACTION_KEY_MISSING = "android.bluetooth.device.action.KEY_MISSING"

/** The badge closed the link itself. */
private const val PEER_CLOSED = 0x13

/** Insufficient authentication or encryption, missing key, MIC failure. */
private val AUTH_STATUSES = setOf(0x05, 0x06, 0x0f, 0x3d, 0x89)

private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

/** Only a safety net: the lock is held while the badge is awake, and renewed by what passes. */
private const val AWAKE_MS = 10 * 60_000L
/** What is held after a message of a badge that rests, or one written to it. */
private const val REST_MS = 10_000L

fun bluetoothAllowed(context: Context) =
    context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

/** Removes the pairing kept by Android. False when Android refuses. */
@SuppressLint("MissingPermission", "DiscouragedPrivateApi")
fun unpair(context: Context, address: String): Boolean {
    if (!bluetoothAllowed(context)) return false
    return runCatching {
        val adapter = context.getSystemService(BluetoothManager::class.java).adapter
        // Nothing to remove without a pairing. With Bluetooth off, the list is empty and says nothing.
        if (!adapter.isEnabled) return false
        val device = adapter.bondedDevices.orEmpty().firstOrNull { it.address == address } ?: return true
        // A hidden system method, called by reflection: the public one of Android 16 belongs to
        // CompanionDeviceManager.
        BluetoothDevice::class.java.getMethod("removeBond").invoke(device) as Boolean
    }.getOrDefault(false)
}

/**
 * The Bluetooth link with the badge. Every method runs on the thread of [handler], except those
 * said otherwise. [ended] is told the end of an association or of a link that will not come back.
 */
@SuppressLint("MissingPermission")
class BadgeLink(
    private val context: Context,
    engine: Engine,
    private val handler: Handler,
    private val status: (LinkStatus) -> Unit,
    private val problem: MutableStateFlow<String?>,
    private val ended: () -> Unit,
    test: MutableStateFlow<LinkTest>,
) {
    private val settings = context.settings
    private val adapter: BluetoothAdapter? get() = context.getSystemService(BluetoothManager::class.java).adapter
    private val power = context.getSystemService(PowerManager::class.java)
    private val sessionLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relais:session")
        .apply { setReferenceCounted(false) }
    private val session = BadgeSession(
        engine, settings, ::write, System::currentTimeMillis,
        changed = status,
        forgotten = { handler.post(::needsRepair) },
        result = test,
        writeVoice = ::writeVoice,
        output = context.badgeOutput,
        log = { Log.d("RELAIS", it) },
        stay = { sessionLock.acquire(it) },
    )
    private val queue = GattQueue(handler) { code ->
        when {
            associating -> associationFailed("Association échouée ($code)")
            code in AUTH_STATUSES -> needsRepair()
            else -> restartLater()
        }
    }
    private val retryLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "relais:retry")
        .apply { setReferenceCounted(false) }

    @Volatile private var gatt: BluetoothGatt? = null
    private var connected = false
    private var setupStarted = false
    private var scan: ScanCallback? = null
    /** The badge being associated, while Android removes the pairing it had. */
    private var unbonding: BluetoothDevice? = null

    /** Read from any thread. */
    @Volatile var associating = false
        private set

    private val retry = Runnable { open() }
    private val scanTimeout = Runnable { associationFailed("Badge introuvable") }
    private val bondTimeout = Runnable { associationFailed("Association sans réponse") }
    private val testTimeout = Runnable { session.tick() }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0)) {
                    BluetoothAdapter.STATE_OFF -> {
                        if (associating) associationFailed("Active le Bluetooth")
                        handler.removeCallbacks(retry)
                        session.endTest(BLUETOOTH_TEXT)
                        closeGatt()
                        if (wantsLink(settings)) status(LinkStatus.BLUETOOTH_OFF)
                    }
                    BluetoothAdapter.STATE_ON -> {
                        problem.compareAndSet(BLUETOOTH_TEXT, null)
                        if (wantsLink(settings)) restartLater()
                    }
                }
                return
            }
            val device = intent.device() ?: return
            val removing = unbonding
            if (device.address == removing?.address) {
                // Asked for by the association itself: not a refusal. It goes on once the pairing is gone.
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                if (intent.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED && state == BluetoothDevice.BOND_NONE) {
                    unbonding = null
                    connect(removing, auto = false)
                }
                return
            }
            if (device.address != gatt?.device?.address) return
            if (intent.action == ACTION_KEY_MISSING) {
                // During an association, the badge saved before is not to blame.
                return if (associating) associationFailed("Association refusée") else needsRepair()
            }
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                BluetoothDevice.BOND_BONDED -> if (connected) setUp()
                BluetoothDevice.BOND_NONE ->
                    if (associating) associationFailed("Association refusée") else needsRepair()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun Intent.device(): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= 33) {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }

    init {
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(ACTION_KEY_MISSING)
        }
        // The Bluetooth stack is another process: its protected broadcasts need an exported receiver.
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter, null, handler)
        }
    }

    private fun idle() = status(shownStatus(settings, bluetoothAllowed(context)))

    /** Waits for the badge, unless the link is already there or not wanted. */
    fun open() {
        if (bluetoothAllowed(context)) problem.compareAndSet(PERMISSION_TEXT, null)
        if (!settings.linkOn) return stop()
        if (associating || gatt != null) return
        handler.removeCallbacks(retry)
        val address = settings.badge
        if (address == null || settings.needsRepair) return idle()
        if (!bluetoothAllowed(context)) {
            problem.value = PERMISSION_TEXT
            return idle()
        }
        val adapter = adapter?.takeIf { it.isEnabled } ?: return status(LinkStatus.BLUETOOTH_OFF)
        problem.compareAndSet(BLUETOOTH_TEXT, null)
        idle()
        // The bonded device knows that its address is a random static one.
        val device = adapter.bondedDevices.orEmpty().firstOrNull { it.address == address }
            ?: if (Build.VERSION.SDK_INT >= 33) {
                adapter.getRemoteLeDevice(address, BluetoothDevice.ADDRESS_TYPE_RANDOM)
            } else {
                adapter.getRemoteDevice(address)
            }
        connect(device, auto = true)
    }

    /** Ends the link and everything under way. [open] starts it again. */
    fun stop() {
        val wasAssociating = associating
        associating = false
        unbonding = null
        session.endTest(testRefusal(settings, bluetoothAllowed(context), true) ?: "Liaison arrêtée.")
        stopScan()
        handler.removeCallbacks(retry)
        handler.removeCallbacks(bondTimeout)
        closeGatt()
        if (retryLock.isHeld) retryLock.release()
        idle()
        if (wasAssociating) ended()
    }

    fun destroy() {
        context.unregisterReceiver(receiver)
        stop()
        handler.removeCallbacksAndMessages(null)
    }

    /** From any thread: the service must then stay until [associate] has run. */
    fun requestAssociation() {
        associating = true
        handler.post(::associate)
    }

    /** Ends the association under way, and goes back to the badge there was before. */
    fun cancelAssociation() {
        if (!associating) return
        associating = false
        unbonding = null
        stopScan()
        handler.removeCallbacks(bondTimeout)
        closeGatt()
        problem.value = null
        open()
        ended()
    }

    private fun associate() {
        if (!associating) return
        unbonding = null
        stopScan()
        handler.removeCallbacks(retry)
        handler.removeCallbacks(bondTimeout)
        closeGatt()
        val scanning = context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
        if (scanning != PackageManager.PERMISSION_GRANTED || !bluetoothAllowed(context)) {
            return associationFailed(PERMISSION_TEXT)
        }
        val scanner = adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: return associationFailed(BLUETOOTH_TEXT)
        status(LinkStatus.SEARCHING)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val record = result.scanRecord ?: return
                if (record.deviceName != Wire.NAME) return
                if (record.serviceUuids?.any { it.uuid == Wire.SERVICE } != true) return
                val found = this
                handler.post {
                    if (scan !== found) return@post
                    stopScan()
                    status(LinkStatus.CONNECTING)
                    handler.postDelayed(bondTimeout, 60_000)
                    pair(result.device)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                val failed = this
                handler.post { if (scan === failed) associationFailed("Recherche impossible ($errorCode)") }
            }
        }
        scan = callback
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        handler.postDelayed(scanTimeout, 30_000)
    }

    /**
     * Android keeps its pairing when the badge loses its own, and encryption then fails for ever:
     * the old one is removed before pairing.
     */
    private fun pair(device: BluetoothDevice) {
        if (device.bondState != BluetoothDevice.BOND_BONDED) return connect(device, auto = false)
        unbonding = device
        if (!unpair(context, device.address)) associationFailed(UNPAIR_BY_HAND)
    }

    /** Ends the link, then removes the pairing. */
    fun forget(address: String) {
        stop()
        if (!unpair(context, address)) problem.value = UNPAIR_BY_HAND
    }

    fun test() {
        session.startTest()
        handler.removeCallbacks(testTimeout)
        handler.postDelayed(testTimeout, 30_000)
        open()
    }

    fun settingsChanged() = session.settingsChanged()

    private fun stopScan() {
        handler.removeCallbacks(scanTimeout)
        scan?.let { if (bluetoothAllowed(context)) adapter?.bluetoothLeScanner?.stopScan(it) }
        scan = null
    }

    private fun associationFailed(reason: String) {
        stopScan()
        handler.removeCallbacks(bondTimeout)
        associating = false
        unbonding = null
        closeGatt()
        report(reason.removeSuffix("."))
        idle()
        // The badge associated before, if any.
        if (wantsLink(settings)) restartLater()
        ended()
    }

    private fun report(reason: String) {
        problem.value = "$reason."
        settings.lastError = System.currentTimeMillis() to reason
    }

    private fun needsRepair() {
        settings.needsRepair = true
        if (associating) report(REPAIR_TEXT.removeSuffix("."))
        session.endTest(REPAIR_TEXT)
        associating = false
        unbonding = null
        handler.removeCallbacks(retry)
        handler.removeCallbacks(bondTimeout)
        closeGatt()
        idle()
        ended()
    }

    private fun connect(device: BluetoothDevice, auto: Boolean) {
        gatt = device.connectGatt(
            context, auto, callback, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler,
        )
        if (gatt == null) {
            if (associating) associationFailed("Association impossible") else restartLater()
        }
    }

    private fun closeGatt() {
        queue.clear()
        val old = gatt
        // First: a write asked from now on is dropped.
        gatt = null
        old?.disconnect()
        old?.close()
        connected = false
        setupStarted = false
        session.closed()
        if (sessionLock.isHeld) sessionLock.release()
    }

    private fun restartLater() {
        closeGatt()
        idle()
        if (!settings.linkOn) return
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
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) session.mtu(mtu)
            queue.finished(status)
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

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            received(g, c.uuid, value)

        /** Before Android 13. */
        @Deprecated("Deprecated in Java")
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) received(g, c.uuid, c.value)
        }
    }

    private fun received(g: BluetoothGatt, from: UUID, value: ByteArray) {
        if (g !== gatt) return
        when (from) {
            Wire.VOICE -> session.voice(value)
            Wire.TO_PHONE -> session.message(value)
        }
    }

    private fun onConnected(g: BluetoothGatt) {
        connected = true
        sessionLock.acquire(AWAKE_MS)
        handler.removeCallbacks(retry)
        status(LinkStatus.CONNECTING)
        when {
            g.device.bondState == BluetoothDevice.BOND_BONDED -> setUp()
            !associating -> needsRepair()
            else -> {
                status(LinkStatus.PAIRING)
                // False while the system is already pairing: wait for the bond broadcast.
                if (g.device.bondState == BluetoothDevice.BOND_NONE &&
                    !g.device.createBond() && g.device.bondState != BluetoothDevice.BOND_BONDING
                ) {
                    associationFailed("Association impossible")
                }
            }
        }
    }

    private fun setUp() {
        val g = gatt ?: return
        if (setupStarted) return
        setupStarted = true
        status(LinkStatus.CONNECTING)
        queue.add({ g.requestMtu(247) }) {
            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
        }
        queue.add({ g.discoverServices() }) {
            val service = g.getService(Wire.SERVICE)
            val voice = service?.getCharacteristic(Wire.VOICE)
            val toPhone = service?.getCharacteristic(Wire.TO_PHONE)
            if (voice == null || toPhone == null || service.getCharacteristic(Wire.TO_BADGE) == null) {
                if (associating) associationFailed("Service du badge absent") else restartLater()
            } else {
                // Android may keep the list of a badge bonded before it had a speaker.
                session.speaker(service.getCharacteristic(Wire.SPEAKER) != null)
                subscribe(g, voice)
                // Subscribing needs the encrypted link: the badge is kept once it has succeeded.
                subscribe(g, toPhone) {
                    if (associating) {
                        handler.removeCallbacks(bondTimeout)
                        // Saved first: the service reads them once the association is over.
                        if (settings.badge != g.device.address) settings.badgeVersion = null
                        settings.badge = g.device.address
                        settings.needsRepair = false
                        associating = false
                        problem.value = null
                        ended()
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun subscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic, done: () -> Unit = {}) {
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
        }, done = done)
    }

    /** From any thread, by the session. A refused frame does not end the link. */
    @Suppress("DEPRECATION")
    private fun writeVoice(frame: ByteArray) {
        val g = gatt ?: return
        handler.post {
            if (g !== gatt) return@post
            val c = g.getService(Wire.SERVICE)?.getCharacteristic(Wire.SPEAKER)
                ?: return@post session.voiceWritten(false)
            val refused = { handler.postDelayed({ if (g === gatt) session.voiceWritten(false) }, REFUSED_MS); Unit }
            queue.add({
                val type = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(c, frame, type) == BluetoothStatusCodes.SUCCESS
                } else {
                    c.writeType = type
                    c.value = frame
                    g.writeCharacteristic(c)
                }
            }, refused) { session.voiceWritten(true) }
        }
    }

    /** From any thread, by the session. */
    @Suppress("DEPRECATION")
    private fun write(fragment: ByteArray) {
        val g = gatt ?: return
        handler.post {
            if (g !== gatt) return@post
            val c = g.getService(Wire.SERVICE)?.getCharacteristic(Wire.TO_BADGE) ?: return@post restartLater()
            queue.add({
                val type = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(c, fragment, type) == BluetoothStatusCodes.SUCCESS
                } else {
                    c.writeType = type
                    c.value = fragment
                    g.writeCharacteristic(c)
                }
            }) { session.written() }
        }
    }
}

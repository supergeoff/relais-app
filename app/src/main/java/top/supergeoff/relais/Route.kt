package top.supergeoff.relais

import android.media.AudioDeviceInfo
import android.media.AudioManager
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/** [CALL_ONLY] has no music output: it is reached as in a phone call. */
enum class Kind { PHONE, EARPHONES, WATCH, CALL_ONLY }

data class Output(val id: Int, val kind: Kind, val address: String, val name: String)

/** Where the answer goes. */
sealed interface Route {
    data object Silent : Route
    data class On(val output: Output, val asCall: Boolean) : Route
}

/** An audio device as Android lists it, in the music list, the call list or both. */
data class Device(
    val id: Int,
    val type: Int,
    val address: String,
    val name: String,
    val media: Boolean,
    val call: Boolean,
    /** Its Bluetooth class says it is a wrist watch. */
    val watch: Boolean,
    /** Its Bluetooth device class, or null when it is not known. */
    val bluetoothClass: Int? = null,
)

fun isBluetooth(type: Int) = type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
    type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
    type == AudioDeviceInfo.TYPE_BLE_SPEAKER || type == AudioDeviceInfo.TYPE_HEARING_AID

private val EARPHONE_TYPES = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET,
    AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
    AudioDeviceInfo.TYPE_USB_HEADSET,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
    AudioDeviceInfo.TYPE_BLE_HEADSET,
    AudioDeviceInfo.TYPE_HEARING_AID,
)

/** Without a chosen device, a loud answer comes from the phone. */
fun route(mode: Mode, chosen: Chosen?, outputs: List<Output>): Route {
    val output = when {
        mode == Mode.DISCREET -> outputs.firstOrNull { it.kind == Kind.EARPHONES }
        chosen == null -> outputs.firstOrNull { it.kind == Kind.PHONE }
        // The phone is chosen by having no device: a chosen one never resolves to it, whatever its name.
        else -> outputs.filter { it.kind != Kind.PHONE }.let { others ->
            others.firstOrNull { chosen.address.isNotEmpty() && it.address == chosen.address }
                // Android hides an address from an app that may not read it: the name is all that is left.
                ?: others.firstOrNull {
                    (it.address.isEmpty() || chosen.address.isEmpty()) && it.name == chosen.name
                }
        }
    } ?: return Route.Silent
    return Route.On(output, asCall = output.kind == Kind.CALL_ONLY)
}

/** Sorted by id, so that a device plugged later never takes the place of an earlier one. */
fun outputs(devices: List<Device>): List<Output> {
    val music = devices.filter { it.type in EARPHONE_TYPES }
    fun twins(a: Device, b: Device) =
        if (a.address.isEmpty() || b.address.isEmpty()) a.name == b.name else a.address == b.address
    return devices.mapNotNull { device ->
        val kind = when {
            device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Kind.PHONE
            device.type in EARPHONE_TYPES -> if (device.watch) Kind.WATCH else Kind.EARPHONES
            device.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && music.none { twins(it, device) } -> Kind.CALL_ONLY
            else -> return@mapNotNull null
        }
        Output(device.id, kind, device.address, device.name)
    }.sortedBy { it.id }
}

/** One entry for each device, with the lists it comes from. */
fun merge(media: List<Device>, call: List<Device>): List<Device> {
    val merged = media.toMutableList()
    for (device in call) {
        val index = merged.indexOfFirst {
            it.id == device.id || (it.type == device.type && it.address == device.address && it.name == device.name)
        }
        if (index < 0) {
            merged += device.copy(media = false, call = true)
        } else {
            merged[index] = merged[index].copy(call = true)
        }
    }
    return merged
}

/** Across the two lists and the routing of a track. A hidden address leaves the name to tell. */
fun sameDevice(type: Int, address: String, name: String, otherType: Int, otherAddress: String, otherName: String) =
    type == otherType &&
        if (address.isEmpty() || otherAddress.isEmpty()) name == otherName else address == otherAddress

/** How long a new track may take to be routed to the device asked for. */
const val ROUTE_WAIT = 500L

enum class Routing { WAIT, CONFIRMED, FAILED }

/**
 * Whether a track may be given the voice. [onTarget] is null while its routing is not known, and
 * [elapsed] counts the milliseconds since it was started.
 */
fun routing(confirmed: Boolean, onTarget: Boolean?, elapsed: Long) = when {
    onTarget == true -> Routing.CONFIRMED
    confirmed -> if (onTarget == false) Routing.FAILED else Routing.CONFIRMED
    elapsed >= ROUTE_WAIT -> Routing.FAILED
    else -> Routing.WAIT
}

/** Samples of the voice heard, when [lead] samples of silence were written before it. */
fun heard(head: Long, lead: Long) = (head - lead).coerceAtLeast(0)

/** [audioMode] is the one set by others: our own call mode is not to be given here. */
fun mayOpen(audioMode: Int, focus: Int) =
    audioMode == AudioManager.MODE_NORMAL && focus == AudioManager.AUDIOFOCUS_REQUEST_GRANTED

/** Whether the device in use is gone. [noisy]: Android warns that the sound is about to move to the speaker. */
fun lost(current: Route, removed: Set<Int>, noisy: Boolean) =
    current is Route.On && (current.output.id in removed || (noisy && current.output.kind != Kind.PHONE))

/** A lost device silences the phone before anything else. A new route is told before it is used. */
fun reroute(current: Route, next: Route, lost: Boolean, tell: (Boolean) -> Unit, use: (Route) -> Unit) {
    if (lost) tell(true)
    if (!lost && next == current) return
    tell(next == Route.Silent)
    use(next)
}

const val TONE_SAMPLES = 48_000

/** The trial sound: 2 s of a soft 440 Hz sine, PCM 16 bit mono at 24 kHz, faded in and out over 100 ms. */
fun tone(): ByteArray {
    val rate = 24_000.0
    val fade = 2_400.0
    val pcm = ByteArray(TONE_SAMPLES * 2)
    for (i in 0 until TONE_SAMPLES) {
        val gain = min(1.0, min(i, TONE_SAMPLES - 1 - i) / fade)
        val sample = (sin(2 * PI * 440 * i / rate) * 0.1 * Short.MAX_VALUE * gain).toInt()
        pcm[i * 2] = sample.toByte()
        pcm[i * 2 + 1] = (sample shr 8).toByte()
    }
    return pcm
}

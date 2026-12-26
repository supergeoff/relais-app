package top.supergeoff.relais

import android.media.AudioDeviceInfo
import android.media.AudioManager

enum class Kind { PHONE, EARPHONES, WATCH }

data class Output(
    val id: Int, val kind: Kind, val address: String, val name: String, val bluetooth: Boolean = false,
)

/** Where the answer goes. */
sealed interface Route {
    data object Silent : Route
    data class On(val output: Output) : Route
    /** Said by the badge, over its link. */
    data object Badge : Route
}

/** An audio output as Android lists it. */
data class Device(
    val id: Int,
    val type: Int,
    val address: String,
    val name: String,
    /** Its Bluetooth class says it is a wrist watch. */
    val watch: Boolean,
)

/** Android hides an address as `XX:XX:XX:XX:EE:FF` without the permission: the name then decides. */
fun shownAddress(address: String) = if (address.startsWith("XX:")) "" else address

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

/** Whether a sound is made on the phone, which then needs a device. */
fun usesPhone(answer: Answer, beep: Beep) = answer == Answer.PHONE || beep == Beep.PHONE

/** The route of the answer. [badge]: the badge is linked and can be spoken to; otherwise it only shows. */
fun route(answer: Answer, chosen: Chosen?, outputs: List<Output>, badge: Boolean = false): Route = when (answer) {
    Answer.PHONE -> deviceRoute(chosen, outputs)
    Answer.BADGE -> if (badge) Route.Badge else Route.Silent
    Answer.SILENT -> Route.Silent
}

/** The device picked, or the phone without one. Silent when the picked one is absent. */
fun deviceRoute(chosen: Chosen?, outputs: List<Output>): Route {
    val output = when {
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
    return Route.On(output)
}

/** Sorted by id, so that a device plugged later never takes the place of an earlier one. */
fun outputs(devices: List<Device>): List<Output> {
    return devices.mapNotNull { device ->
        val kind = when {
            device.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Kind.PHONE
            device.type in EARPHONE_TYPES -> if (device.watch) Kind.WATCH else Kind.EARPHONES
            else -> return@mapNotNull null
        }
        Output(device.id, kind, device.address, device.name, isBluetooth(device.type))
    }.sortedBy { it.id }
}

/** Across two listings or the routing of a track. A hidden address leaves the name to tell. */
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

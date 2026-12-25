package top.supergeoff.relais

import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteTest {
    private val phone = Output(1, Kind.PHONE, "", "Phone")
    private val buds = Output(2, Kind.EARPHONES, "AA", "Buds")
    private val watch = Output(3, Kind.WATCH, "BB", "Watch")
    private val callWatch = Output(4, Kind.CALL_ONLY, "CC", "Call watch")

    private fun chosen(output: Output) = Chosen(output.address, output.name)
    private fun media(output: Output) = Route.On(output, asCall = false)

    @Test
    fun discreetUsesEarphones() =
        assertEquals(media(buds), route(Mode.DISCREET, null, listOf(phone, watch, buds)))

    @Test
    fun discreetIsSilentWithoutEarphones() {
        assertEquals(Route.Silent, route(Mode.DISCREET, chosen(watch), listOf(phone, watch)))
        assertEquals(Route.Silent, route(Mode.DISCREET, null, listOf(phone)))
    }

    @Test
    fun loudWithThePhoneChosenUsesItEvenWithEarphones() {
        assertEquals(media(phone), route(Mode.LOUD, null, listOf(phone, buds)))
    }

    @Test
    fun aChosenDeviceIsNeverThePhoneEvenWithItsName() {
        // A wired headset has no address and may carry the name of the phone's model.
        val headset = Output(2, Kind.EARPHONES, "", "Phone")
        assertEquals(media(headset), route(Mode.LOUD, chosen(headset), listOf(phone, headset)))
        assertEquals(Route.Silent, route(Mode.LOUD, chosen(headset), listOf(phone)))
    }

    @Test
    fun loudUsesTheChosenDevice() {
        assertEquals(media(buds), route(Mode.LOUD, chosen(buds), listOf(phone, buds)))
        assertEquals(media(watch), route(Mode.LOUD, chosen(watch), listOf(phone, buds, watch)))
    }

    @Test
    fun loudIsSilentWhenTheChosenDeviceIsAbsent() =
        assertEquals(Route.Silent, route(Mode.LOUD, chosen(watch), listOf(phone, buds)))

    @Test
    fun aWatchNeverCountsAsEarphones() =
        assertEquals(Route.Silent, route(Mode.DISCREET, null, listOf(phone, watch, callWatch)))

    @Test
    fun aCallOnlyDeviceIsReachedAsACall() = assertEquals(
        Route.On(callWatch, asCall = true),
        route(Mode.LOUD, chosen(callWatch), listOf(phone, callWatch)),
    )

    @Test
    fun theChosenDeviceIsFoundByNameWhenItsAddressIsHidden() {
        val hidden = buds.copy(address = "")
        assertEquals(media(hidden), route(Mode.LOUD, chosen(buds), listOf(phone, hidden)))
        // Another address is another device, whatever its name.
        assertEquals(Route.Silent, route(Mode.LOUD, chosen(buds), listOf(phone, buds.copy(address = "ZZ"))))
    }

    private fun device(id: Int, type: Int, address: String = "", watch: Boolean = false, name: String = "d$id") =
        Device(id, type, address, name, media = true, call = false, watch = watch)

    @Test
    fun devicesBecomeOutputsOfTheRightKind() {
        val found = outputs(
            listOf(
                device(9, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "BB", watch = true),
                device(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE),
                device(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                device(3, AudioDeviceInfo.TYPE_WIRED_HEADSET),
                device(4, AudioDeviceInfo.TYPE_WIRED_HEADPHONES),
                device(5, AudioDeviceInfo.TYPE_USB_HEADSET),
                device(6, AudioDeviceInfo.TYPE_BLE_HEADSET, "DD"),
                device(7, AudioDeviceInfo.TYPE_HEARING_AID, "EE"),
                device(8, AudioDeviceInfo.TYPE_HDMI),
            ),
        )
        assertEquals(listOf(2, 3, 4, 5, 6, 7, 9), found.map { it.id })
        assertEquals(
            listOf(Kind.PHONE) + List(5) { Kind.EARPHONES } + Kind.WATCH,
            found.map { it.kind },
        )
    }

    @Test
    fun aCallOutputWithoutMusicOutputIsCallOnly() {
        val found = outputs(
            listOf(
                device(1, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "AA"),
                device(2, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "AA"),
                device(3, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "BB", watch = true),
            ),
        )
        assertEquals(listOf(1 to Kind.EARPHONES, 3 to Kind.CALL_ONLY), found.map { it.id to it.kind })
    }

    @Test
    fun aCallOutputIsPairedByNameWhenAddressesAreHidden() {
        val found = outputs(
            listOf(
                device(1, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, name = "Buds"),
                device(2, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, name = "Buds"),
            ),
        )
        assertEquals(listOf(1), found.map { it.id })
    }

    @Test
    fun theTwoListsAreMerged() {
        val speaker = device(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val sco = device(5, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "BB")
        val merged = merge(listOf(speaker), listOf(speaker.copy(id = 7), sco))
        assertEquals(
            listOf(speaker.copy(call = true), sco.copy(media = false, call = true)),
            merged,
        )
    }

    @Test
    fun aDeviceIsTheSameByTypeAndAddress() {
        val sco = AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        assertTrue(sameDevice(sco, "AA", "Buds", sco, "AA", "Other name"))
        assertFalse(sameDevice(sco, "AA", "Buds", sco, "BB", "Buds"))
        assertFalse(sameDevice(sco, "", "d", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, "", "d"))
    }

    @Test
    fun aHiddenAddressIsReplacedByTheName() {
        val sco = AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        assertTrue(sameDevice(sco, "", "Buds", sco, "AA", "Buds"))
        assertFalse(sameDevice(sco, "", "Buds", sco, "BB", "Watch"))
        assertFalse(sameDevice(sco, "AA", "Buds", sco, "", "Watch"))
    }

    @Test
    fun aRouteConfirmedLateIsAccepted() {
        assertEquals(Routing.WAIT, routing(confirmed = false, onTarget = null, elapsed = 0))
        assertEquals(Routing.WAIT, routing(confirmed = false, onTarget = false, elapsed = 200))
        assertEquals(Routing.CONFIRMED, routing(confirmed = false, onTarget = true, elapsed = 499))
    }

    @Test
    fun aRouteNeverConfirmedFailsAfterHalfASecond() {
        assertEquals(Routing.FAILED, routing(confirmed = false, onTarget = null, elapsed = 500))
        assertEquals(Routing.FAILED, routing(confirmed = false, onTarget = false, elapsed = 500))
    }

    @Test
    fun aRouteChangedAfterConfirmationFailsAtOnce() {
        assertEquals(Routing.FAILED, routing(confirmed = true, onTarget = false, elapsed = 0))
        assertEquals(Routing.CONFIRMED, routing(confirmed = true, onTarget = null, elapsed = 9_000))
    }

    @Test
    fun theLeadingSilenceIsNotHeard() {
        assertEquals(0, heard(head = 100, lead = 480))
        assertEquals(20, heard(head = 500, lead = 480))
    }

    @Test
    fun aFreeOutputMayOpen() =
        assertTrue(mayOpen(AudioManager.MODE_NORMAL, AudioManager.AUDIOFOCUS_REQUEST_GRANTED))

    @Test
    fun aPhoneCallKeepsUsSilent() {
        val busy = listOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_COMMUNICATION)
        busy.forEach { assertFalse(mayOpen(it, AudioManager.AUDIOFOCUS_REQUEST_GRANTED)) }
    }

    @Test
    fun aRefusedFocusKeepsUsSilent() =
        assertFalse(mayOpen(AudioManager.MODE_NORMAL, AudioManager.AUDIOFOCUS_REQUEST_FAILED))

    private fun rerouted(current: Route, next: Route, lost: Boolean): List<String> {
        val order = ArrayList<String>()
        reroute(current, next, lost, { order += "discreet $it" }) { order += "use $it" }
        return order
    }

    @Test
    fun aLostDeviceIsSilencedFirst() {
        assertEquals(
            listOf("discreet true", "discreet true", "use ${Route.Silent}"),
            rerouted(media(buds), Route.Silent, lost = true),
        )
        assertEquals(
            listOf("discreet true", "discreet false", "use ${media(watch)}"),
            rerouted(media(buds), media(watch), lost = true),
        )
    }

    @Test
    fun aChangeOfRouteIsToldBeforeItIsUsed() {
        assertEquals(listOf("discreet false", "use ${media(buds)}"), rerouted(Route.Silent, media(buds), lost = false))
        assertEquals(emptyList<String>(), rerouted(media(buds), media(buds), lost = false))
    }

    @Test
    fun onlyTheDeviceInUseCanBeLost() {
        assertTrue(lost(media(buds), removed = setOf(buds.id), noisy = false))
        assertTrue(lost(media(buds), removed = emptySet(), noisy = true))
        assertFalse(lost(media(buds), removed = setOf(watch.id), noisy = false))
        assertFalse(lost(media(phone), removed = emptySet(), noisy = true))
        assertFalse(lost(Route.Silent, removed = setOf(buds.id), noisy = true))
    }

    @Test
    fun theTrialSoundIsTwoSoftSecondsThatFade() {
        val pcm = tone()
        val samples = List(pcm.size / 2) { ((pcm[it * 2].toInt() and 0xff) or (pcm[it * 2 + 1].toInt() shl 8)) }
        assertEquals(TONE_SAMPLES, samples.size)
        assertEquals(48_000, TONE_SAMPLES)
        assertTrue(samples.max() in 3_000..3_277)
        assertEquals(0, samples.first())
        assertTrue(samples.takeLast(24).all { kotlin.math.abs(it) < 100 })
        assertArrayEquals(pcm, tone())
    }
}

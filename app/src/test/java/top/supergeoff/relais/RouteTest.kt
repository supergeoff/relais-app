package top.supergeoff.relais

import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteTest {
    private val phone = Output(1, Kind.PHONE, "", "Phone")
    private val buds = Output(2, Kind.EARPHONES, "AA", "Buds")
    private val watch = Output(3, Kind.WATCH, "BB", "Watch")

    private fun chosen(output: Output) = Chosen(output.address, output.name)
    private fun media(output: Output) = Route.On(output)

    @Test
    fun theBadgeSaysTheAnswerWhenItCan() {
        assertEquals(Route.Badge, route(Answer.BADGE, null, listOf(phone), badge = true))
        assertEquals(Route.Silent, route(Answer.BADGE, null, listOf(phone), badge = false))
        assertEquals(Route.Silent, route(Answer.SILENT, null, listOf(phone), badge = true))
        assertEquals(media(phone), route(Answer.PHONE, null, listOf(phone), badge = true))
    }

    @Test
    fun aBadgeFoundOrLostIsToldToThePhone() {
        val told = mutableListOf<Boolean>()
        reroute(Route.Silent, Route.Badge, false, told::add) {}
        reroute(Route.Badge, Route.Silent, false, told::add) {}
        assertEquals(listOf(false, true), told)
    }

    @Test
    fun onlyAnAnswerOnThePhoneHasARoute() {
        // Silent stays silent with earphones; the badge line comes later.
        listOf(Answer.SILENT, Answer.BADGE).forEach {
            assertEquals(Route.Silent, route(it, null, listOf(phone, watch, buds)))
            assertEquals(Route.Silent, route(it, chosen(buds), listOf(phone, buds)))
        }
    }

    @Test
    fun theDeviceIsNeededAsSoonAsOneSoundIsOnThePhone() {
        assertTrue(usesPhone(Answer.PHONE, Beep.NONE))
        assertTrue(usesPhone(Answer.SILENT, Beep.PHONE))
        assertFalse(usesPhone(Answer.BADGE, Beep.BADGE))
        assertFalse(usesPhone(Answer.SILENT, Beep.NONE))
    }

    @Test
    fun loudWithThePhoneChosenUsesItEvenWithEarphones() {
        assertEquals(media(phone), route(Answer.PHONE, null, listOf(phone, buds)))
    }

    @Test
    fun aChosenDeviceIsNeverThePhoneEvenWithItsName() {
        // A wired headset has no address and may carry the name of the phone's model.
        val headset = Output(2, Kind.EARPHONES, "", "Phone")
        assertEquals(media(headset), route(Answer.PHONE, chosen(headset), listOf(phone, headset)))
        assertEquals(Route.Silent, route(Answer.PHONE, chosen(headset), listOf(phone)))
    }

    @Test
    fun loudUsesTheChosenDevice() {
        assertEquals(media(buds), route(Answer.PHONE, chosen(buds), listOf(phone, buds)))
        assertEquals(media(watch), route(Answer.PHONE, chosen(watch), listOf(phone, buds, watch)))
    }

    @Test
    fun loudIsSilentWhenTheChosenDeviceIsAbsent() =
        assertEquals(Route.Silent, route(Answer.PHONE, chosen(watch), listOf(phone, buds)))

    @Test
    fun theChosenDeviceIsFoundByNameWhenItsAddressIsHidden() {
        val hidden = buds.copy(address = "")
        assertEquals(media(hidden), route(Answer.PHONE, chosen(buds), listOf(phone, hidden)))
        // Another address is another device, whatever its name.
        assertEquals(Route.Silent, route(Answer.PHONE, chosen(buds), listOf(phone, buds.copy(address = "ZZ"))))
    }

    @Test
    fun anAddressThatAndroidMasksCountsAsHidden() {
        val masked = "XX:XX:XX:XX:EE:FF"
        assertEquals("", shownAddress(masked))
        assertEquals("AA:BB:CC:DD:EE:FF", shownAddress("AA:BB:CC:DD:EE:FF"))
        // Chosen with the permission, listed without it.
        val listed = buds.copy(address = shownAddress(masked))
        assertEquals(media(listed), route(Answer.PHONE, chosen(buds), listOf(phone, listed)))
        // And the other way round.
        assertEquals(media(buds), route(Answer.PHONE, Chosen(shownAddress(masked), buds.name), listOf(phone, buds)))
    }

    private fun device(id: Int, type: Int, address: String = "", watch: Boolean = false, name: String = "d$id") =
        Device(id, type, address, name, watch = watch)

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
    fun aCallOutputIsLeftAsideAndNeverCountsAsEarphones() {
        val found = outputs(
            listOf(
                device(1, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                device(2, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "AA"),
                device(3, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "BB", watch = true),
            ),
        )
        assertEquals(listOf(1), found.map { it.id })
        assertEquals(Route.Silent, route(Answer.SILENT, null, found))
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
}

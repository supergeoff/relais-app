package top.supergeoff.relais

import org.junit.Assert.assertEquals
import org.junit.Test
import relay.webui.LiveEvent

class WatchTest {
    private val log = mutableListOf<String>()
    private var joined = false
    private var now = 0L

    private fun lock(name: String) = object : Hold {
        override fun hold(millis: Long) {
            log += "$name ${millis / 1000}"
        }

        override fun release() {
            log += "$name off"
        }
    }

    private val vigil = Vigil(
        lock("event"), lock("delay"), lock("check"),
        joined = { joined },
        alarm = { log += "alarm $it" },
        listen = { log += "listen $it" },
        checkLive = { log += "look" },
        networkBack = { log += "back" },
        now = { now },
    )

    private fun said(action: () -> Unit): List<String> {
        log.clear()
        action()
        return log.toList()
    }

    private val change = LiveEvent.Changed("c", null, relay.webui.Change.BLOCKED)

    @Test
    fun eachEventHoldsTheProcessorOnceALossUntilTheNextJoin() {
        vigil.live(true)
        assertEquals(listOf("event 45"), said { vigil.event(LiveEvent.Joined) })
        assertEquals(listOf("event 45"), said { vigil.event(change) })
        assertEquals(listOf("event 45"), said { vigil.event(LiveEvent.Lost) })
        assertEquals(emptyList<String>(), said { vigil.event(LiveEvent.Lost) })
        assertEquals(listOf("event 45"), said { vigil.event(LiveEvent.Joined) })
        assertEquals(listOf("event 45"), said { vigil.event(LiveEvent.Lost) })
    }

    private fun heard(kind: relay.webui.Change) = said { vigil.event(LiveEvent.Changed("c", null, kind)) }

    @Test
    fun whatIsOnlyFollowedHoldsShortlyAndNeverCutsALongerHold() {
        vigil.live(true)
        for (kind in listOf(relay.webui.Change.OUTPUT, relay.webui.Change.READ)) {
            now += 100_000
            assertEquals(listOf("event 5"), heard(kind))
        }
        for (kind in listOf(relay.webui.Change.BLOCKED, relay.webui.Change.FINISHED, relay.webui.Change.FAILED)) {
            assertEquals(listOf("event 45"), heard(kind))
        }
        now += 39_000
        assertEquals(emptyList<String>(), heard(relay.webui.Change.OUTPUT))
        now += 1_000
        assertEquals(listOf("event 5"), heard(relay.webui.Change.READ))
        vigil.live(false)
        vigil.live(true)
        assertEquals(listOf("event 5"), heard(relay.webui.Change.OUTPUT))
    }

    @Test
    fun aDelayHoldsTheProcessorWhileItRuns() {
        vigil.live(true)
        assertEquals(listOf("delay 60"), said { vigil.delays(2) })
        assertEquals(listOf("event 45", "delay 60"), said { vigil.event(change) })
        // 0 between two delays, or while what follows one is read: the lock stays 10 s more.
        assertEquals(listOf("delay 10"), said { vigil.delays(0) })
        assertEquals(emptyList<String>(), said { vigil.delays(0) })
        assertEquals(listOf("delay 60"), said { vigil.delays(1) })
    }

    @Test
    fun noDelayNeverTakesTheLock() {
        vigil.live(true)
        assertEquals(emptyList<String>(), said { vigil.delays(0) })
    }

    @Test
    fun stoppingReleasesEverything() {
        assertEquals(listOf("listen true", "alarm true"), said { vigil.live(true) })
        assertEquals(emptyList<String>(), said { vigil.live(true) })
        vigil.delays(1)
        assertEquals(
            listOf("listen false", "alarm false", "event off", "delay off", "check off"),
            said { vigil.live(false) },
        )
        assertEquals(emptyList<String>(), said { vigil.delays(1) })
        assertEquals(emptyList<String>(), said { vigil.alarmed() })
        assertEquals(emptyList<String>(), said { vigil.check() })
        assertEquals(emptyList<String>(), said { vigil.available() })
    }

    @Test
    fun theAlarmLooksAtTheConnectionAndComesBack() {
        vigil.live(true)
        assertEquals(listOf("check 15", "look", "alarm true"), said { vigil.alarmed() })
        assertEquals(listOf("check 15", "look"), said { vigil.check() })
    }

    @Test
    fun theNetworkAlreadyThereDoesNotCutAJoinedConnection() {
        joined = true
        vigil.live(true)
        assertEquals(emptyList<String>(), said { vigil.available() })
        assertEquals(listOf("check 15", "back"), said { vigil.available() })
        vigil.live(false)
        joined = false
        vigil.live(true)
        assertEquals(listOf("check 15", "back"), said { vigil.available() })
    }
}

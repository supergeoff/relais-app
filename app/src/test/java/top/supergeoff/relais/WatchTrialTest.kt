package top.supergeoff.relais

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchTrialTest {
    private val address = "00:11:22:33:44:55"

    @Test
    fun fullAddressesDecideAlone() {
        assertTrue(isWanted(address, "other", address, listOf("Watch")))
        assertFalse(isWanted("66:77:88:99:AA:BB", "Watch", address, listOf("Watch")))
    }

    @Test
    fun aHiddenAddressLeavesTheName() {
        assertTrue(isWanted("", "Watch", address, listOf("My watch", "Watch")))
        assertTrue(isWanted("XX:XX:XX:XX:44:55", "Watch", address, listOf("Watch")))
        assertFalse(isWanted("", "Earphones", address, listOf("Watch")))
        assertFalse(isWanted("", "", address, listOf("")))
    }
}

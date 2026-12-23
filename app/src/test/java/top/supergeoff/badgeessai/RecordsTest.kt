package top.supergeoff.badgeessai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun record(n: Int, outcome: Int = 0, atS: Long = 1000L + n * 60, cause: Int = 0, sent: Int = 0) =
    WakeRecord(
        n = n, cause = cause, outcome = outcome, atS = atS, advMs = 30, connectedMs = 400, encryptedMs = 600,
        subscribedMs = 1000, firstSentMs = 1100, sent = sent, dropped = 0, interval = 12, phy = 2,
        battery = 80, flags = 0, bootMs = 300,
    )

class RecordsTest {
    @Test
    fun missingAndDuplicateBlocksAreCountedBySeq() {
        val c = BlockCounter()
        for (seq in listOf(0, 1, 3, 3, 5)) c.add(seq)
        assertEquals(4, c.received)
        assertEquals(1, c.duplicates)
        assertEquals(2, c.missing(null))
        assertEquals(4, c.missing(8))
        assertEquals(0, BlockCounter().missing(null))
    }

    @Test
    fun aSecondTakeOnTheSameLinkReplacesTheFirst() {
        val log = SessionLog()
        val reception = Reception()
        log.merge(record(1, OUTCOME_RUNNING), 0L)
        for (blocks in listOf(500, 400)) {
            for (seq in 0 until blocks) {
                val block = VoiceBlock(seq, 0, 0, KIND_MIC, ByteArray(160))
                reception.add(block, seq * 20L)
                VoiceTake.put(reception.counter, block)
            }
            reception.ended = true
            log.merge(record(1, 0, sent = blocks), 0L)
            log.update(1, record(1).atS) {
                it.copy(phone = Phone(received = reception.counter.received, span = reception.counter.span, kind = KIND_MIC))
            }
        }
        assertEquals(8, VoiceTake.seconds)
        assertEquals(400, reception.counter.received)
        assertEquals(0, log.rows[0].missing)
    }

    @Test
    fun blocksDroppedByTheBadgeInATakeAreNotAlsoMissing() {
        fun row(received: Int, span: Int, kind: Int) =
            Row(record(1, sent = 400).copy(dropped = 100), 0L, Phone(received = received, span = span, kind = kind))
        // Oldest blocks dropped from a full reserve: holes in the numbering.
        assertEquals(0, row(400, 500, KIND_MIC).missing)
        // Blocks given up at the end: never numbered as received.
        assertEquals(0, row(400, 400, KIND_MIC).missing)
        assertEquals(10, row(390, 500, KIND_MIC).missing)
        assertEquals(100, row(400, 500, KIND_MIC).badgeDropped)
        assertEquals(100, row(400, 500, KIND_SILENCE).missing)
        assertNull(row(400, 500, KIND_SILENCE).badgeDropped)
    }

    @Test
    fun theFinalRecordReplacesTheRunningOneWithoutDuplicate() {
        val log = SessionLog()
        log.merge(record(1, OUTCOME_RUNNING), 5_000L)
        log.update(1, record(1).atS) { it.copy(phone = Phone(received = 10)) }
        assertTrue(log.merge(record(1, 0, sent = 12), 5_000L))
        assertEquals(1, log.rows.size)
        assertEquals(0, log.rows[0].record.outcome)
        assertEquals(10, log.rows[0].phone!!.received)
        assertEquals(2, log.rows[0].missing)
    }

    @Test
    fun aLateRunningRecordDoesNotReplaceTheFinalOne() {
        val log = SessionLog()
        log.merge(record(1), 0L)
        assertFalse(log.merge(record(1, OUTCOME_RUNNING), 0L))
        assertEquals(0, log.rows[0].record.outcome)
    }

    @Test
    fun aResetBadgeDoesNotOverwriteOldSessions() {
        val log = SessionLog()
        log.merge(record(0, atS = 100), 1_000_000L)
        log.merge(record(0, atS = 5), 9_000_000L)
        assertEquals(2, log.rows.size)
    }

    @Test
    fun badgeTimeBecomesPhoneTimeAndStays() {
        val live = record(3, OUTCOME_RUNNING, atS = 500)
        // Received 1000 ms of subscription plus 300 ms of boot after the wake.
        val offset = clockOffset(live, 2_000_000L)
        assertEquals(2_000_000L - 1300 - 500_000, offset)
        val log = SessionLog()
        log.merge(live, offset)
        log.merge(record(2, atS = 400), offset)
        assertEquals(listOf(2, 3), log.rows.map { it.record.n })
        assertEquals(offset + 400_000, log.rows[0].wakeMs)
        log.merge(record(2, atS = 400), offset + 77)
        assertEquals(offset + 400_000, log.rows[0].wakeMs)
    }

    @Test
    fun gapsInNumbersAreMissedWakes() {
        val log = SessionLog()
        for (n in listOf(1, 2, 5, 7)) log.merge(record(n), 0L)
        assertEquals(3, log.missedWakes())
    }

    @Test
    fun silenceForTwoPeriodsIsOnlySuspected() {
        val campaign = Campaign(startedMs = 0, periodMin = 20, count = 2)
        val minute = 60_000L
        assertFalse(campaign.overdue(emptyList(), 40 * minute))
        assertTrue(campaign.overdue(emptyList(), 41 * minute))
        // After its sessions, the badge wakes six times less often.
        val wakes = listOf(20 * minute, 40 * minute)
        assertFalse(campaign.overdue(wakes, 200 * minute))
        assertTrue(campaign.overdue(wakes, 281 * minute))
        // Two sessions and five night wakes: nothing more is expected.
        assertFalse(campaign.overdue(List(7) { it * minute }, 100_000 * minute))
    }

    @Test
    fun runningIsShownAsInterruptedUnlessTheSessionIsActive() {
        assertEquals("interrompu", outcomeText(255, false))
        assertEquals("en cours", outcomeText(255, true))
        assertEquals("complet", outcomeText(0, false))
    }

    @Test
    fun theCsvHasAStableHeaderAndSurvivesAReload() {
        val log = SessionLog()
        log.merge(record(1, sent = 3), 1_000L)
        log.merge(record(2, OUTCOME_RUNNING), 1_000L)
        log.update(1, record(1).atS) {
            it.copy(phone = Phone(3, 0, KIND_MIC, 120, 2000, 90, null, true, false, true, false, true, "16 OS3,1"))
        }
        log.update(2, record(2).atS) { it.copy(phone = Phone(netError = "UnknownHostException")) }
        val csv = log.toCsv()
        val lines = csv.trim().lines()
        assertEquals(CSV_HEADER, lines[0])
        assertEquals(3, lines.size)
        assertTrue(lines.all { line -> line.count { it == ',' } == CSV_HEADER.count { it == ',' } })
        val again = SessionLog.fromCsv(csv)
        assertEquals(csv, again.toCsv())
        assertNull(again.rows[1].phone!!.firstBlockMs)
        assertEquals(CSV_HEADER + "\n", SessionLog().toCsv())
    }
}

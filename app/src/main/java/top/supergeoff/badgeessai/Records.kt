package top.supergeoff.badgeessai

import java.text.SimpleDateFormat
import java.util.BitSet
import java.util.Date
import java.util.Locale

// Computations only, without Android: block counts, record merge, CSV.

/** Blocks of one session, counted by their sequence number. */
class BlockCounter {
    private val seen = BitSet()
    var duplicates = 0
        private set
    val received get() = seen.cardinality()

    /** One past the highest sequence number received. */
    val span get() = seen.length()

    fun add(seq: Int) {
        if (seen[seq]) duplicates++ else seen.set(seq)
    }

    fun missing(sent: Int?) = maxOf(sent ?: 0, span) - received
}

/** Blocks of one link. On USB, several takes follow each other, each one numbered from zero. */
class Reception {
    var counter = BlockCounter()
        private set

    /** First block of the link, kept over the takes. */
    var firstBlockAt: Long? = null
        private set
    var firstAt: Long? = null
        private set
    var lastAt: Long? = null
        private set
    var kind: Int? = null
        private set

    /** Set by the closing block. */
    var ended = false

    fun add(block: VoiceBlock, nowMs: Long) {
        if (ended && block.kind == KIND_MIC) {
            // A new take: the badge also counts `sent` and `dropped` from zero again.
            counter = BlockCounter()
            firstAt = null
            ended = false
        }
        counter.add(block.seq)
        if (firstBlockAt == null) firstBlockAt = nowMs
        if (firstAt == null) firstAt = nowMs
        lastAt = nowMs
        kind = block.kind
    }
}

/** What the phone saw of a session. */
data class Phone(
    val received: Int? = null,
    val duplicates: Int? = null,
    val kind: Int? = null,
    /** From the connection to the first block. */
    val firstBlockMs: Long? = null,
    /** From the first block to the last one. */
    val durationMs: Long? = null,
    val netMs: Long? = null,
    val netError: String? = null,
    val locked: Boolean? = null,
    val doze: Boolean? = null,
    val charging: Boolean? = null,
    val headset: Boolean? = null,
    val exempt: Boolean? = null,
    val android: String = "",
    val span: Int? = null,
    val lightDoze: Boolean? = null,
)

data class Row(val record: WakeRecord, val wakeMs: Long?, val phone: Phone? = null) {
    /** Blocks the badge threw away during a PWR take. They leave holes in the numbering. */
    val badgeDropped: Int? get() = record.dropped.takeIf { phone?.kind == KIND_MIC }

    /** Blocks that never arrived, without those of [badgeDropped]. */
    val missing: Int?
        get() {
            val received = phone?.received ?: return null
            val sent = if (record.outcome == OUTCOME_RUNNING) 0 else record.sent
            return (maxOf(sent, (phone.span ?: 0) - (badgeDropped ?: 0)) - received).coerceAtLeast(0)
        }
}

/** Phone time, in milliseconds, of the badge RTC zero, from the running record received at subscription. */
fun clockOffset(live: WakeRecord, nowMs: Long): Long {
    fun known(ms: Int) = if (ms == TIME_UNKNOWN) 0 else ms
    return nowMs - live.atS * 1000 - known(live.subscribedMs) - known(live.bootMs)
}

fun outcomeText(outcome: Int, active: Boolean) = when (outcome) {
    0 -> "complet"
    1 -> "téléphone absent"
    2 -> "lien perdu"
    3 -> "chiffrement refusé"
    OUTCOME_RUNNING -> if (active) "en cours" else "interrompu"
    else -> "inconnu"
}

data class Campaign(val startedMs: Long, val periodMin: Int, val count: Int) {
    /** No timer wake for two periods. The badge may also be off or out of range. */
    fun overdue(timerWakes: List<Long>, nowMs: Long): Boolean {
        val wakes = timerWakes.filter { it >= startedMs }
        if (wakes.size >= count + NIGHT_WAKES) return false
        val period = periodMin * 60_000L * if (wakes.size >= count) NIGHT_FACTOR else 1
        return nowMs - (wakes.maxOrNull() ?: startedMs) > 2 * period
    }

    private companion object {
        const val NIGHT_WAKES = 5
        const val NIGHT_FACTOR = 6
    }
}

const val CSV_HEADER = "n,at_s,wake_ms,heure,cause,outcome,resultat,adv_ms,connected_ms,encrypted_ms," +
    "subscribed_ms,first_sent_ms,sent,dropped,interval_1250us,phy,battery,flags,boot_ms,received,missing," +
    "duplicates,span,kind,first_block_ms,duration_ms,net_ms,net_error,locked,doze,charging,headset,exempt,android,light_doze,pwr_badge_dropped"

/** All sessions, one per wake. A badge reset restarts `n`, so a wake is identified by `n` and `atS`. */
class SessionLog {
    private val byKey = LinkedHashMap<Pair<Int, Long>, Row>()

    val rows: List<Row> get() = byKey.values.sortedWith(compareBy({ it.wakeMs ?: 0L }, { it.record.n }))

    /** Returns true if something changed. A final record is never replaced by a running one. */
    fun merge(record: WakeRecord, offsetMs: Long?): Boolean {
        val key = record.n to record.atS
        val old = byKey[key]
        if (old != null && record.outcome == OUTCOME_RUNNING && old.record.outcome != OUTCOME_RUNNING) return false
        val wake = old?.wakeMs ?: offsetMs?.let { it + record.atS * 1000 }
        val new = Row(record, wake, old?.phone)
        byKey[key] = new
        return new != old
    }

    fun update(n: Int, atS: Long, change: (Row) -> Row) {
        byKey[n to atS]?.let { byKey[n to atS] = change(it) }
    }

    /** Wakes that certainly happened and never reached the phone: holes in `n`. */
    fun missedWakes() = rows.zipWithNext { a, b -> (b.record.n - a.record.n - 1).coerceAtLeast(0) }.sum()

    fun toCsv(active: Pair<Int, Long>? = null): String {
        val date = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT)
        fun bit(b: Boolean?) = b?.let { if (it) 1 else 0 }
        fun text(s: String?) = s?.replace(Regex("[,\r\n]"), " ")
        return buildString {
            append(CSV_HEADER).append('\n')
            for (row in rows) {
                val r = row.record
                val p = row.phone
                val cells = listOf(
                    r.n, r.atS, row.wakeMs, row.wakeMs?.let { date.format(Date(it)) }, r.cause, r.outcome,
                    outcomeText(r.outcome, active == r.n to r.atS), r.advMs, r.connectedMs, r.encryptedMs,
                    r.subscribedMs, r.firstSentMs, r.sent, r.dropped, r.interval, r.phy, r.battery, r.flags,
                    r.bootMs, p?.received, row.missing, p?.duplicates, p?.span, p?.kind, p?.firstBlockMs,
                    p?.durationMs, p?.netMs, text(p?.netError), bit(p?.locked), bit(p?.doze), bit(p?.charging),
                    bit(p?.headset), bit(p?.exempt), text(p?.android), bit(p?.lightDoze), row.badgeDropped,
                )
                append(cells.joinToString(",") { it?.toString() ?: "" }).append('\n')
            }
        }
    }

    companion object {
        fun fromCsv(csv: String): SessionLog {
            val log = SessionLog()
            val names = CSV_HEADER.split(",")
            for (line in csv.lineSequence().drop(1)) {
                val cells = line.split(",")
                if (cells.size != names.size) continue
                val c = names.zip(cells).toMap()
                fun long(k: String) = c.getValue(k).toLongOrNull()
                fun int(k: String) = c.getValue(k).toIntOrNull()
                fun bool(k: String) = int(k)?.let { it == 1 }
                val record = WakeRecord(
                    int("n") ?: continue, int("cause") ?: continue, int("outcome") ?: continue, long("at_s") ?: continue,
                    int("adv_ms") ?: continue, int("connected_ms") ?: continue, int("encrypted_ms") ?: continue,
                    int("subscribed_ms") ?: continue, int("first_sent_ms") ?: continue, int("sent") ?: continue,
                    int("dropped") ?: continue, int("interval_1250us") ?: continue, int("phy") ?: continue,
                    int("battery") ?: continue, int("flags") ?: continue, int("boot_ms") ?: continue,
                )
                val phone = Phone(
                    int("received"), int("duplicates"), int("kind"), long("first_block_ms"), long("duration_ms"),
                    long("net_ms"), c.getValue("net_error").ifEmpty { null }, bool("locked"), bool("doze"),
                    bool("charging"), bool("headset"), bool("exempt"), c.getValue("android"), int("span"), bool("light_doze"),
                )
                log.byKey[record.n to record.atS] = Row(record, long("wake_ms"), phone.takeIf { it != Phone() })
            }
            return log
        }
    }
}

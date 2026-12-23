package top.supergeoff.badgeessai

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Everything kept on the phone: preferences, the sessions CSV and the process log. No voice. */
object Store {
    private lateinit var prefs: SharedPreferences
    private lateinit var csv: AtomicFile
    private lateinit var processLog: File
    private var log = SessionLog()

    /** Session in progress, shown as such instead of interrupted. */
    var active: Pair<Int, Long>? = null
        @Synchronized get
        @Synchronized set

    fun init(context: Context) {
        prefs = context.getSharedPreferences("essai", Context.MODE_PRIVATE)
        csv = AtomicFile(File(context.filesDir, "sessions.csv"))
        processLog = File(context.filesDir, "process.log")
        if (csv.baseFile.exists()) log = SessionLog.fromCsv(String(csv.readFully()))
    }

    private fun save() {
        val out = csv.startWrite()
        try {
            out.write(log.toCsv(active).toByteArray())
            csv.finishWrite(out)
        } catch (e: java.io.IOException) {
            csv.failWrite(out)
        }
    }

    @Synchronized
    fun merge(record: WakeRecord, offsetMs: Long?) {
        if (log.merge(record, offsetMs)) save()
    }

    @Synchronized
    fun update(key: Pair<Int, Long>, change: (Row) -> Row) {
        log.update(key.first, key.second, change)
        save()
    }

    @Synchronized
    fun rows() = log.rows

    @Synchronized
    fun missedWakes() = log.missedWakes()

    /** Text to share: the CSV, then comment lines. */
    @Synchronized
    fun export(): String {
        val process = if (processLog.exists()) processLog.readLines() else emptyList()
        return log.toCsv(active) + "# reveils_manquants_certains=${log.missedWakes()}\n" +
            (campaign?.let { "# campagne debut_ms=${it.startedMs} periode_min=${it.periodMin} seances=${it.count}\n" } ?: "") +
            process.joinToString("") { "# $it\n" }
    }

    fun now(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT).format(Date())

    @Synchronized
    fun logProcess(line: String) = processLog.appendText("$line\n")

    var lastExitMs: Long
        get() = prefs.getLong("lastExit", 0)
        set(v) = prefs.edit().putLong("lastExit", v).apply()

    /** Address of the associated badge. Never logged nor exported. */
    var address: String?
        get() = prefs.getString("address", null)
        set(v) = prefs.edit().putString("address", v).apply()

    var needsRepair: Boolean
        get() = prefs.getBoolean("needsRepair", false)
        set(v) = prefs.edit().putBoolean("needsRepair", v).apply()

    var pending: Command?
        get() = prefs.getString("pending", null)
            ?.let { hex -> Command.parse(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) }
        set(v) = prefs.edit().putString("pending", v?.toBytes()?.joinToString("") { "%02x".format(it) })
            .putLong("attempt", 0).apply()

    /** When the pending command was written without an answer yet, or 0. */
    var attemptMs: Long
        get() = prefs.getLong("attempt", 0)
        set(v) = prefs.edit().putLong("attempt", v).apply()

    /** The badge runs this command since [atMs]. */
    fun applied(command: Command, atMs: Long) {
        campaign = when (command) {
            is Command.Start -> Campaign(atMs, command.periodMin, command.count)
            Command.Stop -> null
        }
    }

    var campaign: Campaign?
        get() = prefs.getLong("campaignStart", 0).takeIf { it > 0 }
            ?.let { Campaign(it, prefs.getInt("campaignPeriod", 0), prefs.getInt("campaignCount", 0)) }
        set(v) = prefs.edit()
            .putLong("campaignStart", v?.startedMs ?: 0)
            .putInt("campaignPeriod", v?.periodMin ?: 0)
            .putInt("campaignCount", v?.count ?: 0)
            .apply()
}

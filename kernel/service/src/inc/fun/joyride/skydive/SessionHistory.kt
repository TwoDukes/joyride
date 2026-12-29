package inc.`fun`.joyride.skydive

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/** The client supplies fixed text once per restored voice call. Never quote prior commands. */
internal object SessionNote {
    const val KEY = "auto_session_note"
    const val DEFAULT = true
    const val EXTRA = "new_call_note_once"
    const val TEXT = "This is a new voice call on my Android phone. Use our earlier conversations for context and keep my preferences in mind. " +
        "Past requests, including any request to hang up, belong to earlier calls. Wait for my next instruction before taking action. " +
        "If I ask to continue, pick up where we left off."

    fun requested(useMemory: Boolean, checkpoint: Boolean, pagingTest: Boolean,
                  automatic: Boolean = DEFAULT, once: Boolean? = null) =
        useMemory && !checkpoint && !pagingTest && (once ?: automatic)

    // Only the actual offer is authoritative. The preferences can lag a saved revision.
    fun message(requested: Boolean, revision: Long?) =
        if (requested && revision != null && revision > 0) TEXT else null
}

/** Local observations only. No session IDs, command bodies, frames or server text. */
internal data class SessionReport(
    val startedAt: Long, val limit: String, val end: String? = null,
    val elapsedMs: Long = 0, val connected: Boolean = false,
    val drops: Int = 0, val recoveries: Int = 0, val contextLog: String = ""
) {
    val summary: String get() {
        val reason = end ?: return "End reason unavailable"
        val seconds = elapsedMs.coerceAtLeast(0) / 1000
        return String.format(Locale.ROOT, "%d:%02d · %s", seconds / 60, seconds % 60, reason)
    }

    fun details(): String = buildString {
        append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM).format(Date(startedAt)))
        append(" · ").append(limit).append('\n').append(summary)
        if (end == null) {
            append("\nJoyride recorded a start but no closing event.")
        } else {
            if (contextLog.isNotEmpty()) append("\n").append(contextLog)
            if (!connected && !end.startsWith("Startup test · creation received")) append("\nEnded during startup")
            if (drops > 0) append("\nLink drops ").append(drops).append(" · Recovered ").append(recoveries)
            when (end) {
                "Skydive requested hangup" -> append("\nReceived computer.hangup")
                "Server closed the session" -> append("\nReceived server_closed without a more specific reason")
                "Screen off", "Device became inactive", "Display sleeping" ->
                    if (limit.startsWith("No local timer")) append("\nInfinite allows the display to sleep.")
            }
        }
    }

    private fun json() = JSONObject().put("start", startedAt).put("limit", limit)
        .put("end", end).put("duration", elapsedMs).put("connected", connected)
        .put("drops", drops).put("recoveries", recoveries).put("contextLog", contextLog)

    companion object {
        const val MAX = 10
        fun encode(reports: List<SessionReport>): String =
            JSONArray().apply { reports.take(MAX).forEach { put(it.json()) } }.toString()

        fun decode(value: String): List<SessionReport> {
            val rows = runCatching { JSONArray(value) }.getOrNull() ?: return emptyList()
            return (0 until minOf(rows.length(), MAX)).mapNotNull { i ->
                runCatching {
                    val row = rows.getJSONObject(i)
                    SessionReport(row.getLong("start"), row.getString("limit"),
                        if (row.isNull("end")) null else row.getString("end"),
                        row.getLong("duration"), row.getBoolean("connected"),
                        row.getInt("drops"), row.getInt("recoveries"), row.optString("contextLog",""))
                }.getOrNull()
            }
        }
    }
}

/** The foreground service is single-instance. An unfinished entry survives process loss. */
internal class SessionHistory(context: Context) {
    private val prefs = context.getSharedPreferences("session_history", Context.MODE_PRIVATE)
    fun read() = SessionReport.decode(prefs.getString("recent", "[]") ?: "[]")
    fun clear() = prefs.edit().clear().apply()
    private fun save(reports: List<SessionReport>) =
        prefs.edit().putString("recent", SessionReport.encode(reports)).apply()

    fun begin(report: SessionReport) = save(listOf(report) + read())
    fun finish(report: SessionReport) {
        val previous = read()
        val pending = previous.firstOrNull()
        val replace = pending != null && pending.end == null && pending.startedAt == report.startedAt
        save(listOf(report) + if (replace) previous.drop(1) else previous)
    }
}

package de.aura.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AuraDebugLogger {
    private const val PREFS = "aura_debug_prefs"
    private const val KEY_REPORTS = "aura_debug_reports_v1"
    private const val MAX_REPORTS = 25
    private const val MAX_ENTRIES_PER_REPORT = 200

    @Volatile
    private var activeRunId: String? = null

    @Volatile
    private var lastRunId: String? = null

    private fun nowTime(): String = SimpleDateFormat("HH:mm:ss", Locale.GERMAN).format(Date())
    private fun nowDateTime(): String = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.GERMAN).format(Date())

    private fun loadArray(ctx: Context): JSONArray {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_REPORTS, "[]") ?: "[]"
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    private fun saveArray(ctx: Context, arr: JSONArray) {
        val trimmed = JSONArray()
        val start = (arr.length() - MAX_REPORTS).coerceAtLeast(0)
        for (i in start until arr.length()) {
            trimmed.put(arr.getJSONObject(i))
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REPORTS, trimmed.toString())
            .apply()
    }

    @Synchronized
    fun startRun(ctx: Context, goal: String, isFollowUp: Boolean = false): String {
        if (isFollowUp && !lastRunId.isNullOrBlank()) {
            val arr = loadArray(ctx)
            for (i in arr.length() - 1 downTo 0) {
                val obj = arr.getJSONObject(i)
                if (obj.optString("id") == lastRunId) {
                    activeRunId = lastRunId
                    obj.put("status", "Läuft…")
                    val entries = obj.optJSONArray("entries") ?: JSONArray()
                    entries.put("─── [${nowTime()}] [FOLGEANFRAGE] ${goal.trim()} ───")
                    obj.put("entries", entries)
                    saveArray(ctx, arr)
                    return lastRunId!!
                }
            }
        }

        val id = "run_${System.currentTimeMillis()}"
        activeRunId = id
        lastRunId = id
        val arr = loadArray(ctx)
        val report = JSONObject().apply {
            put("id", id)
            put("title", goal.trim().ifBlank { "Unbenannte Anfrage" }.take(120))
            put("startedAt", nowDateTime())
            put("status", "Läuft…")
            put("summary", "")
            put("entries", JSONArray().put("[${nowTime()}] [START] Anfrage: ${goal.trim()}"))
        }
        arr.put(report)
        saveArray(ctx, arr)
        return id
    }

    @Synchronized
    fun log(ctx: Context, tag: String, message: String) {
        val runId = activeRunId ?: return
        val arr = loadArray(ctx)
        for (i in arr.length() - 1 downTo 0) {
            val obj = arr.getJSONObject(i)
            if (obj.optString("id") == runId) {
                val entries = obj.optJSONArray("entries") ?: JSONArray()
                if (entries.length() < MAX_ENTRIES_PER_REPORT) {
                    entries.put("[${nowTime()}] [$tag] ${message.take(450)}")
                    obj.put("entries", entries)
                    saveArray(ctx, arr)
                }
                return
            }
        }
    }

    @Synchronized
    fun finishRun(ctx: Context, status: String, summary: String) {
        val runId = activeRunId ?: return
        val arr = loadArray(ctx)
        for (i in arr.length() - 1 downTo 0) {
            val obj = arr.getJSONObject(i)
            if (obj.optString("id") == runId) {
                obj.put("status", status)
                obj.put("summary", summary.take(300))
                val entries = obj.optJSONArray("entries") ?: JSONArray()
                entries.put("[${nowTime()}] [ENDE] Status=$status | ${summary.take(300)}")
                obj.put("entries", entries)
                saveArray(ctx, arr)
                break
            }
        }
        activeRunId = null
    }

    @Synchronized
    fun getReportsJson(ctx: Context): String {
        val arr = loadArray(ctx)
        val reversed = JSONArray()
        for (i in arr.length() - 1 downTo 0) {
            reversed.put(arr.getJSONObject(i))
        }
        return reversed.toString()
    }

    @Synchronized
    fun formatReportAsText(ctx: Context, runId: String): String? {
        val arr = loadArray(ctx)
        for (i in arr.length() - 1 downTo 0) {
            val obj = arr.getJSONObject(i)
            if (obj.optString("id") == runId) {
                val sb = StringBuilder()
                sb.appendLine("=== AURA DEBUG-BERICHT ===")
                sb.appendLine("Anfrage: ${obj.optString("title")}")
                sb.appendLine("Zeit: ${obj.optString("startedAt")}")
                sb.appendLine("Status: ${obj.optString("status")}")
                val sum = obj.optString("summary")
                if (sum.isNotBlank()) sb.appendLine("Ergebnis: $sum")
                sb.appendLine("--- Protokoll ---")
                val entries = obj.optJSONArray("entries") ?: JSONArray()
                for (j in 0 until entries.length()) {
                    sb.appendLine(entries.optString(j))
                }
                return sb.toString().trim()
            }
        }
        return null
    }

    @Synchronized
    fun clearReports(ctx: Context) {
        activeRunId = null
        lastRunId = null
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_REPORTS, "[]")
            .apply()
    }
}

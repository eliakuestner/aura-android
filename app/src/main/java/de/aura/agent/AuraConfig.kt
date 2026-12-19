package de.aura.agent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AuraConfig(
    val apiKey: String = "",
    val model: String = "gemini-3.5-flash-lite",
    val maxRounds: Int = 10,
    val autoRouting: Boolean = true,
    val visionEnabled: Boolean = true,
    val ttsEnabled: Boolean = false,
    val safetyGuard: Boolean = true,
    val userKnowledge: String = ""
)

data class SessionMemoryEntry(
    val ts: Long,
    val goal: String,
    val summary: String,
    val packageName: String,
    val entities: List<String>
)

object AuraStorage {
    private const val PREFS = "aura_android_prefs"
    private const val KEY_CONFIG = "aura_config"
    private const val KEY_QUOTA_DATE = "aura_quota_date"
    private const val KEY_QUOTA_COUNTS = "aura_quota_counts"
    private const val KEY_MEMORY = "aura_session_memory"
    private const val KEY_APPS_CACHE = "aura_installed_apps"
    private const val KEY_ORB_X = "aura_orb_x"
    private const val KEY_ORB_Y = "aura_orb_y"
    private const val MEMORY_TTL_MS = 45L * 60L * 1000L

    val MODEL_DAILY_LIMITS = mapOf(
        "gemini-4-hydrogen" to 20,
        "gemini-3.5-flash-lite" to 500,
        "gemini-3.1-flash-lite" to 500,
        "gemma-4-26b" to 14400
    )

    val FAST_POOL = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite")
    val FALLBACK_CHAIN = listOf("gemini-3.5-flash-lite", "gemini-3.1-flash-lite", "gemma-4-26b", "gemini-4-hydrogen")

    private val modelCallTimestamps = mutableMapOf<String, MutableList<Long>>()
    private var fastPoolCursor = 0

    @Synchronized
    fun getRecentRpm(model: String): Int {
        val now = System.currentTimeMillis()
        val list = modelCallTimestamps.getOrPut(model) { mutableListOf() }
        list.removeAll { now - it >= 60_000L }
        return list.size
    }

    @Synchronized
    fun recordModelCall(model: String) {
        modelCallTimestamps.getOrPut(model) { mutableListOf() }.add(System.currentTimeMillis())
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveOrbPosition(ctx: Context, x: Int, y: Int) {
        prefs(ctx).edit().putInt(KEY_ORB_X, x).putInt(KEY_ORB_Y, y).apply()
    }

    fun loadOrbPosition(ctx: Context, defaultX: Int, defaultY: Int): Pair<Int, Int> {
        val p = prefs(ctx)
        return Pair(p.getInt(KEY_ORB_X, defaultX), p.getInt(KEY_ORB_Y, defaultY))
    }

    fun scanAndCacheInstalledApps(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val formatted = apps
            .map {
                val label = it.loadLabel(pm).toString().trim()
                val pkg = it.activityInfo.packageName
                "$label ($pkg)"
            }
            .distinct()
            .sortedBy { it.lowercase() }
        val arr = JSONArray(formatted)
        prefs(ctx).edit().putString(KEY_APPS_CACHE, arr.toString()).apply()
        return formatted
    }

    fun getInstalledApps(ctx: Context): List<String> {
        val raw = prefs(ctx).getString(KEY_APPS_CACHE, null)
        if (raw.isNullOrBlank()) return scanAndCacheInstalledApps(ctx)
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) list.add(arr.optString(i))
            if (list.isEmpty()) scanAndCacheInstalledApps(ctx) else list
        } catch (_: Exception) {
            scanAndCacheInstalledApps(ctx)
        }
    }

    fun loadConfig(ctx: Context): AuraConfig {
        val raw = prefs(ctx).getString(KEY_CONFIG, null) ?: return AuraConfig()
        return try {
            val j = JSONObject(raw)
            AuraConfig(
                apiKey = j.optString("apiKey", ""),
                model = j.optString("model", "gemini-3.5-flash-lite"),
                maxRounds = j.optInt("maxRounds", 10).coerceIn(3, 25),
                autoRouting = j.optBoolean("autoRouting", true),
                visionEnabled = j.optBoolean("visionEnabled", true),
                ttsEnabled = j.optBoolean("ttsEnabled", false),
                safetyGuard = j.optBoolean("safetyGuard", true),
                userKnowledge = j.optString("userKnowledge", "")
            )
        } catch (_: Exception) { AuraConfig() }
    }

    fun saveConfig(ctx: Context, cfg: AuraConfig) {
        prefs(ctx).edit().putString(KEY_CONFIG, configToJson(cfg)).apply()
    }

    fun configToJson(cfg: AuraConfig): String = JSONObject().apply {
        put("apiKey", cfg.apiKey)
        put("model", cfg.model)
        put("maxRounds", cfg.maxRounds)
        put("autoRouting", cfg.autoRouting)
        put("visionEnabled", cfg.visionEnabled)
        put("ttsEnabled", cfg.ttsEnabled)
        put("safetyGuard", cfg.safetyGuard)
        put("userKnowledge", cfg.userKnowledge)
    }.toString()

    fun configFromJson(json: String): AuraConfig {
        val j = JSONObject(json)
        return AuraConfig(
            apiKey = j.optString("apiKey", "").trim(),
            model = j.optString("model", "gemini-3.5-flash-lite"),
            maxRounds = j.optInt("maxRounds", 10).coerceIn(3, 25),
            autoRouting = j.optBoolean("autoRouting", true),
            visionEnabled = j.optBoolean("visionEnabled", true),
            ttsEnabled = j.optBoolean("ttsEnabled", false),
            safetyGuard = j.optBoolean("safetyGuard", true),
            userKnowledge = j.optString("userKnowledge", "").trim()
        )
    }

    private fun todayKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    fun getQuotaCounts(ctx: Context): MutableMap<String, Int> {
        val p = prefs(ctx)
        val today = todayKey()
        if (p.getString(KEY_QUOTA_DATE, "") != today) {
            p.edit().putString(KEY_QUOTA_DATE, today).putString(KEY_QUOTA_COUNTS, "{}").apply()
            return mutableMapOf()
        }
        val map = mutableMapOf<String, Int>()
        try {
            val j = JSONObject(p.getString(KEY_QUOTA_COUNTS, "{}") ?: "{}")
            j.keys().forEach { k -> map[k] = j.optInt(k, 0) }
        } catch (_: Exception) {}
        return map
    }

    fun incrementQuota(ctx: Context, model: String) {
        val counts = getQuotaCounts(ctx)
        counts[model] = (counts[model] ?: 0) + 1
        val j = JSONObject()
        counts.forEach { (k, v) -> j.put(k, v) }
        prefs(ctx).edit().putString(KEY_QUOTA_DATE, todayKey()).putString(KEY_QUOTA_COUNTS, j.toString()).apply()
    }

    fun selectModelForPhase(ctx: Context, cfg: AuraConfig, phase: String): String {
        val counts = getQuotaCounts(ctx)
        fun underLimit(m: String): Boolean {
            val lim = MODEL_DAILY_LIMITS[m] ?: return true
            return (counts[m] ?: 0) < lim
        }
        if (cfg.autoRouting) {
            if (phase == "escalate" && underLimit("gemini-4-hydrogen") && getRecentRpm("gemini-4-hydrogen") < 4) {
                return "gemini-4-hydrogen"
            }
            val candidates = FAST_POOL.filter { underLimit(it) && getRecentRpm(it) < 12 }.sortedBy { getRecentRpm(it) }
            if (candidates.isNotEmpty()) {
                if (candidates.size > 1 && getRecentRpm(candidates[0]) == getRecentRpm(candidates[1])) {
                    val picked = candidates[fastPoolCursor % candidates.size]
                    fastPoolCursor++
                    return picked
                }
                return candidates[0]
            }
        } else {
            val manual = cfg.model.ifBlank { "gemini-3.5-flash-lite" }
            if (underLimit(manual)) return manual
        }
        for (fb in FALLBACK_CHAIN) if (underLimit(fb)) return fb
        return "gemini-3.5-flash-lite"
    }

    fun getNextFallbackModel(current: String): String? {
        val idx = FALLBACK_CHAIN.indexOf(current)
        if (idx >= 0 && idx < FALLBACK_CHAIN.size - 1) return FALLBACK_CHAIN[idx + 1]
        return if (current == "gemini-3.5-flash-lite") "gemini-3.1-flash-lite" else null
    }

    fun getSessionMemory(ctx: Context): List<SessionMemoryEntry> {
        val raw = prefs(ctx).getString(KEY_MEMORY, "[]") ?: "[]"
        val now = System.currentTimeMillis()
        val list = mutableListOf<SessionMemoryEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val ts = o.optLong("ts", 0L)
                if (now - ts < MEMORY_TTL_MS) {
                    val ents = mutableListOf<String>()
                    o.optJSONArray("entities")?.let { earr -> for (e in 0 until earr.length()) ents.add(earr.optString(e)) }
                    list.add(SessionMemoryEntry(ts, o.optString("goal"), o.optString("summary"), o.optString("packageName"), ents))
                }
            }
        } catch (_: Exception) {}
        return list
    }

    fun saveSessionMemory(ctx: Context, goal: String, summary: String, packageName: String, entities: List<String>) {
        val current = getSessionMemory(ctx).toMutableList()
        current.add(SessionMemoryEntry(System.currentTimeMillis(), goal.take(180), summary.take(420), packageName.take(120), entities.take(8)))
        val arr = JSONArray()
        current.takeLast(6).forEach { m ->
            arr.put(JSONObject().apply {
                put("ts", m.ts); put("goal", m.goal); put("summary", m.summary)
                put("packageName", m.packageName); put("entities", JSONArray(m.entities))
            })
        }
        prefs(ctx).edit().putString(KEY_MEMORY, arr.toString()).apply()
    }

    fun clearSessionMemory(ctx: Context) {
        prefs(ctx).edit().putString(KEY_MEMORY, "[]").apply()
    }
}

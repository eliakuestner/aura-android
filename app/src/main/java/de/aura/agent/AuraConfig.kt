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
    val model: String = "gemini-3.1-flash-lite",
    val maxRounds: Int = 12,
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
    private const val MEMORY_TTL_MS = 45L * 60L * 1000L
    private const val MAX_PREF_ENTRIES = 15

    const val DEFAULT_MODEL = "gemini-3.1-flash-lite"

    val MODEL_DAILY_LIMITS = mapOf(
        "gemini-3.1-flash-lite" to 500,
        "gemini-3.8-flash" to 250,
        "gemma-4-26b-a4b-it" to 14400,
        "gemma-4-31b-it" to 14400,
        "gemini-3.5-flash-lite" to 500,
        "gemini-4-hydrogen" to 20
    )

    val FAST_POOL = listOf("gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "gemini-3.8-flash")
    val ESCALATION_POOL = listOf("gemini-3.8-flash", "gemma-4-31b-it", "gemini-4-hydrogen")
    val FALLBACK_CHAIN = listOf(
        "gemini-3.1-flash-lite",
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemma-4-26b-a4b-it",
        "gemma-4-31b-it",
        "gemini-4-hydrogen"
    )

    private val modelCallTimestamps = mutableMapOf<String, MutableList<Long>>()
    private val modelCooldownUntilMs = mutableMapOf<String, Long>()
    private var fastPoolCursor = 0

    fun migrateModelId(raw: String): String {
        val m = raw.trim()
        return when {
            m.isBlank() -> DEFAULT_MODEL
            m == "gemma-4-26b" -> "gemma-4-26b-a4b-it"
            m == "gemini-3.6-flash" -> "gemini-3.8-flash"
            m.startsWith("gemini-2.", ignoreCase = true) -> DEFAULT_MODEL
            else -> m
        }
    }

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

    // Circuit Breaker / Smart Cooldown (never shortens an existing longer cooldown)
    @Synchronized
    fun markModelCooldown(model: String, seconds: Long) {
        val newUntil = System.currentTimeMillis() + (seconds.coerceAtLeast(1L) * 1000L)
        val existing = modelCooldownUntilMs[model] ?: 0L
        if (newUntil > existing) {
            modelCooldownUntilMs[model] = newUntil
        }
    }

    @Synchronized
    fun clearModelCooldown(model: String) {
        modelCooldownUntilMs.remove(model)
    }

    @Synchronized
    fun getCooldownRemainingMs(model: String): Long {
        val until = modelCooldownUntilMs[model] ?: return 0L
        val remaining = until - System.currentTimeMillis()
        if (remaining <= 0L) {
            modelCooldownUntilMs.remove(model)
            return 0L
        }
        return remaining
    }

    @Synchronized
    fun isModelCoolingDown(model: String): Boolean = getCooldownRemainingMs(model) > 0L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun scanAndCacheInstalledApps(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val formatted = apps
            .map { "${it.loadLabel(pm).toString().trim()} (${it.activityInfo.packageName})" }
            .distinct()
            .sortedBy { it.lowercase() }
        prefs(ctx).edit().putString(KEY_APPS_CACHE, JSONArray(formatted).toString()).apply()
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
        } catch (_: Exception) { scanAndCacheInstalledApps(ctx) }
    }

    fun loadConfig(ctx: Context): AuraConfig {
        val raw = prefs(ctx).getString(KEY_CONFIG, null) ?: return AuraConfig()
        return try {
            val j = JSONObject(raw)
            val storedModel = j.optString("model", DEFAULT_MODEL)
            val migratedModel = migrateModelId(storedModel)
            val cfg = AuraConfig(
                apiKey = j.optString("apiKey", ""),
                model = migratedModel,
                maxRounds = j.optInt("maxRounds", 12).coerceIn(3, 25),
                autoRouting = j.optBoolean("autoRouting", true),
                visionEnabled = j.optBoolean("visionEnabled", true),
                ttsEnabled = j.optBoolean("ttsEnabled", false),
                safetyGuard = j.optBoolean("safetyGuard", true),
                userKnowledge = j.optString("userKnowledge", "")
            )
            if (migratedModel != storedModel) {
                saveConfig(ctx, cfg)
            }
            cfg
        } catch (_: Exception) { AuraConfig() }
    }

    fun saveConfig(ctx: Context, cfg: AuraConfig) {
        val normalized = cfg.copy(model = migrateModelId(cfg.model))
        prefs(ctx).edit().putString(KEY_CONFIG, configToJson(normalized)).apply()
    }

    fun configToJson(cfg: AuraConfig): String = JSONObject().apply {
        put("apiKey", cfg.apiKey); put("model", migrateModelId(cfg.model)); put("maxRounds", cfg.maxRounds)
        put("autoRouting", cfg.autoRouting); put("visionEnabled", cfg.visionEnabled)
        put("ttsEnabled", cfg.ttsEnabled); put("safetyGuard", cfg.safetyGuard)
        put("userKnowledge", cfg.userKnowledge)
    }.toString()

    fun configFromJson(json: String): AuraConfig {
        val j = JSONObject(json)
        return AuraConfig(
            apiKey = j.optString("apiKey", "").trim(),
            model = migrateModelId(j.optString("model", DEFAULT_MODEL)),
            maxRounds = j.optInt("maxRounds", 12).coerceIn(3, 25),
            autoRouting = j.optBoolean("autoRouting", true),
            visionEnabled = j.optBoolean("visionEnabled", true),
            ttsEnabled = j.optBoolean("ttsEnabled", false),
            safetyGuard = j.optBoolean("safetyGuard", true),
            userKnowledge = j.optString("userKnowledge", "").trim()
        )
    }

    // Persistent preference memory prepended to AuraConfig.userKnowledge (deduplicated, max 15 entries)
    @Synchronized
    fun prependUserPreference(ctx: Context, preference: String): Boolean {
        val clean = preference
            .replace(Regex("\\s+"), " ")
            .trim()
            .removePrefix("-")
            .removePrefix("•")
            .trim()
            .take(180)
        if (clean.length < 4) return false

        val cfg = loadConfig(ctx)
        val existingLines = cfg.userKnowledge
            .lines()
            .map { it.trim().removePrefix("-").removePrefix("•").trim() }
            .filter { it.isNotBlank() }

        if (existingLines.any { it.equals(clean, ignoreCase = true) }) {
            return false
        }

        val combined = (listOf(clean) + existingLines).take(MAX_PREF_ENTRIES)
        val updated = combined.joinToString("\n") { "- $it" }
        saveConfig(ctx, cfg.copy(userKnowledge = updated))
        return true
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
        fun isHealthy(m: String, maxRpm: Int = 12): Boolean =
            underLimit(m) && !isModelCoolingDown(m) && getRecentRpm(m) < maxRpm

        if (cfg.autoRouting) {
            // 1) Escalation pool
            if (phase == "escalate") {
                for (m in ESCALATION_POOL) {
                    val cap = if (m.startsWith("gemini-4", ignoreCase = true)) 4 else 10
                    if (isHealthy(m, cap)) return m
                }
            }
            // 2) Strong priority for #1: gemini-3.1-flash-lite up to 10 RPM
            if (isHealthy("gemini-3.1-flash-lite", 10)) {
                return "gemini-3.1-flash-lite"
            }
            // 3) Healthy models from FAST_POOL (< 12 RPM) sorted by lowest RPM with round-robin tie-break
            val candidates = FAST_POOL.filter { isHealthy(it, 12) }.sortedBy { getRecentRpm(it) }
            if (candidates.isNotEmpty()) {
                if (candidates.size > 1 && getRecentRpm(candidates[0]) == getRecentRpm(candidates[1])) {
                    val picked = candidates[fastPoolCursor % candidates.size]
                    fastPoolCursor++
                    return picked
                }
                return candidates[0]
            }
        } else {
            // Manual mode
            val manual = migrateModelId(cfg.model)
            if (isHealthy(manual, 14)) return manual
        }

        // First healthy fallback (< 14 RPM) from FALLBACK_CHAIN
        for (fb in FALLBACK_CHAIN) {
            if (isHealthy(fb, 14)) return fb
        }

        // All healthy models exhausted or in cooldown -> pick model under daily limit with shortest remaining cooldown
        return FALLBACK_CHAIN.filter { underLimit(it) }.minByOrNull { getCooldownRemainingMs(it) }
            ?: FALLBACK_CHAIN.minByOrNull { getCooldownRemainingMs(it) }
            ?: DEFAULT_MODEL
    }

    // Circular failover across FALLBACK_CHAIN starting at idx + 1.
    // Returns Pair(nextModel, isHealthy) where isHealthy == true means 0 ms immediate failover!
    fun getNextFallbackModel(
        ctx: Context,
        currentModel: String,
        triedThisCall: Set<String>
    ): Pair<String?, Boolean> {
        val counts = getQuotaCounts(ctx)
        fun underLimit(m: String): Boolean {
            val lim = MODEL_DAILY_LIMITS[m] ?: return true
            return (counts[m] ?: 0) < lim
        }

        val n = FALLBACK_CHAIN.size
        val startIdx = (FALLBACK_CHAIN.indexOf(currentModel).let { if (it < 0) 0 else it } + 1) % n

        // 1) First untried model under daily limit without cooldown -> Pair(m, true)
        for (offset in 0 until n) {
            val m = FALLBACK_CHAIN[(startIdx + offset) % n]
            if (m !in triedThisCall && underLimit(m) && !isModelCoolingDown(m)) {
                return Pair(m, true)
            }
        }
        // 2) Otherwise any other model under daily limit without cooldown -> Pair(m, true)
        for (offset in 0 until n) {
            val m = FALLBACK_CHAIN[(startIdx + offset) % n]
            if (m != currentModel && underLimit(m) && !isModelCoolingDown(m)) {
                return Pair(m, true)
            }
        }
        // 3) All in cooldown -> model under daily limit with shortest remaining cooldown -> Pair(soonest, false)
        val soonest = FALLBACK_CHAIN.filter { underLimit(it) && it !in triedThisCall }
            .minByOrNull { getCooldownRemainingMs(it) }
            ?: FALLBACK_CHAIN.filter { underLimit(it) }.minByOrNull { getCooldownRemainingMs(it) }
        return Pair(soonest, false)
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

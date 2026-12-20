package de.aura.agent

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

data class InstalledAppInfo(
    val label: String,
    val packageName: String,
    val isModded: Boolean
)

data class DeviceProfileData(
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val apps: List<InstalledAppInfo>,
    val preferredMusicPkg: String?,
    val preferredYouTubePkg: String?,
    val preferredCalendarPkg: String?,
    val preferredMessengerPkg: String?,
    val preferredMailPkg: String?,
    val preferredBrowserPkg: String?,
    val preferredClockPkg: String?
)

object DeviceProfile {
    private const val PREFS = "aura_android_prefs"
    private const val KEY_PROFILE = "aura_device_profile_v3"

    private val moddedKeywords = listOf("revanced", "vanced", "rvx", "morphe", "extended")

    private fun isModdedPackage(label: String, pkg: String): Boolean {
        val combined = "${label.lowercase()} ${pkg.lowercase()}"
        return moddedKeywords.any { combined.contains(it) }
    }

    fun scanDevice(ctx: Context): DeviceProfileData {
        val pm = ctx.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)

        val seenPkgs = mutableSetOf<String>()
        val apps = mutableListOf<InstalledAppInfo>()
        for (ri in resolved) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (!seenPkgs.add(pkg)) continue
            val label = ri.loadLabel(pm)?.toString()?.trim().orEmpty().ifBlank { pkg }
            apps.add(InstalledAppInfo(label, pkg, isModdedPackage(label, pkg)))
        }
        apps.sortBy { it.label.lowercase() }

        fun pickMusic(): String? {
            return apps.firstOrNull { it.isModded && (it.packageName.contains("music", true) || it.label.contains("yt music", true) || it.label.contains("youtube music", true)) }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.google.android.apps.youtube.music" }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.spotify.music" }?.packageName
                ?: apps.firstOrNull { it.label.contains("music", true) || it.label.contains("musik", true) }?.packageName
        }

        fun pickYouTube(): String? {
            return apps.firstOrNull { it.isModded && it.packageName.contains("youtube", true) && !it.packageName.contains("music", true) }?.packageName
                ?: apps.firstOrNull { it.isModded && it.label.contains("youtube", true) && !it.label.contains("music", true) }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.google.android.youtube" }?.packageName
        }

        fun pickCalendar(): String? {
            return apps.firstOrNull { it.packageName == "com.samsung.android.calendar" }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.google.android.calendar" }?.packageName
                ?: apps.firstOrNull { it.label.contains("kalender", true) || it.label.contains("calendar", true) }?.packageName
        }

        fun pickMessenger(): String? {
            return apps.firstOrNull { it.packageName == "com.whatsapp" }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.whatsapp.w4b" }?.packageName
        }

        fun pickMail(): String? {
            return apps.firstOrNull { it.packageName == "com.google.android.gm" }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.samsung.android.email.provider" }?.packageName
                ?: apps.firstOrNull { it.label.contains("mail", true) }?.packageName
        }

        fun pickBrowser(): String? {
            return apps.firstOrNull { it.packageName == "org.mozilla.firefox" }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.android.chrome" }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.sec.android.app.sbrowser" }?.packageName
        }

        fun pickClock(): String? {
            return apps.firstOrNull { it.packageName == "com.sec.android.app.clockpackage" }?.packageName
                ?: apps.firstOrNull { it.packageName == "com.google.android.deskclock" }?.packageName
                ?: apps.firstOrNull { it.label.equals("uhr", true) || it.label.equals("clock", true) }?.packageName
        }

        val profile = DeviceProfileData(
            manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
            model = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            apps = apps,
            preferredMusicPkg = pickMusic(),
            preferredYouTubePkg = pickYouTube(),
            preferredCalendarPkg = pickCalendar(),
            preferredMessengerPkg = pickMessenger(),
            preferredMailPkg = pickMail(),
            preferredBrowserPkg = pickBrowser(),
            preferredClockPkg = pickClock()
        )

        saveProfile(ctx, profile)
        return profile
    }

    private fun saveProfile(ctx: Context, p: DeviceProfileData) {
        val arr = JSONArray()
        p.apps.forEach { a ->
            arr.put(JSONObject().apply {
                put("l", a.label)
                put("p", a.packageName)
                put("m", a.isModded)
            })
        }
        val j = JSONObject().apply {
            put("man", p.manufacturer)
            put("mod", p.model)
            put("rel", p.androidRelease)
            put("apps", arr)
            put("music", p.preferredMusicPkg ?: "")
            put("yt", p.preferredYouTubePkg ?: "")
            put("cal", p.preferredCalendarPkg ?: "")
            put("msg", p.preferredMessengerPkg ?: "")
            put("mail", p.preferredMailPkg ?: "")
            put("browser", p.preferredBrowserPkg ?: "")
            put("clock", p.preferredClockPkg ?: "")
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PROFILE, j.toString()).apply()
    }

    fun loadProfile(ctx: Context): DeviceProfileData {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PROFILE, null)
        if (raw.isNullOrBlank()) return scanDevice(ctx)
        return try {
            val j = JSONObject(raw)
            val arr = j.optJSONArray("apps") ?: return scanDevice(ctx)
            val apps = mutableListOf<InstalledAppInfo>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                apps.add(InstalledAppInfo(o.optString("l"), o.optString("p"), o.optBoolean("m", false)))
            }
            if (apps.isEmpty()) return scanDevice(ctx)
            DeviceProfileData(
                manufacturer = j.optString("man", Build.MANUFACTURER),
                model = j.optString("mod", Build.MODEL),
                androidRelease = j.optString("rel", Build.VERSION.RELEASE),
                apps = apps,
                preferredMusicPkg = j.optString("music").ifBlank { null },
                preferredYouTubePkg = j.optString("yt").ifBlank { null },
                preferredCalendarPkg = j.optString("cal").ifBlank { null },
                preferredMessengerPkg = j.optString("msg").ifBlank { null },
                preferredMailPkg = j.optString("mail").ifBlank { null },
                preferredBrowserPkg = j.optString("browser").ifBlank { null },
                preferredClockPkg = j.optString("clock").ifBlank { null }
            )
        } catch (_: Exception) { scanDevice(ctx) }
    }

    fun resolveAppPackage(ctx: Context, query: String): InstalledAppInfo? {
        val q = query.trim().lowercase()
        if (q.isBlank()) return null
        val profile = loadProfile(ctx)
        val apps = profile.apps

        apps.firstOrNull { it.packageName.equals(q, ignoreCase = true) }?.let { return it }

        if (q.contains("youtube music") || q == "yt music" || q == "ytm" || q == "musik" || q == "music") {
            profile.preferredMusicPkg?.let { pkg ->
                apps.firstOrNull { it.packageName == pkg }?.let { return it }
            }
        }
        if ((q == "youtube" || q == "yt" || q.contains("revanced") || q.contains("vanced")) && !q.contains("music")) {
            profile.preferredYouTubePkg?.let { pkg ->
                apps.firstOrNull { it.packageName == pkg }?.let { return it }
            }
        }
        if (q == "kalender" || q == "calendar") {
            profile.preferredCalendarPkg?.let { pkg ->
                apps.firstOrNull { it.packageName == pkg }?.let { return it }
            }
        }
        if (q == "whatsapp" || q == "wa") {
            profile.preferredMessengerPkg?.let { pkg ->
                apps.firstOrNull { it.packageName == pkg }?.let { return it }
            }
        }
        if (q == "gmail" || q == "mail" || q == "e-mail" || q == "email") {
            profile.preferredMailPkg?.let { pkg ->
                apps.firstOrNull { it.packageName == pkg }?.let { return it }
            }
        }
        if (q == "uhr" || q == "wecker" || q == "clock") {
            profile.preferredClockPkg?.let { pkg ->
                apps.firstOrNull { it.packageName == pkg }?.let { return it }
            }
        }

        val exactLabels = apps.filter { it.label.lowercase() == q }
        if (exactLabels.isNotEmpty()) {
            return exactLabels.firstOrNull { it.isModded } ?: exactLabels.first()
        }

        val qTokens = q.split(Regex("[\\s._-]+")).filter { it.length >= 2 }
        val scored = apps.mapNotNull { app ->
            val l = app.label.lowercase()
            val p = app.packageName.lowercase()
            var score = 0
            if (l.startsWith(q)) score += 90
            else if (l.contains(q)) score += 75
            else if (p.contains(q)) score += 65
            else if (qTokens.isNotEmpty() && qTokens.all { t -> l.contains(t) || p.contains(t) }) score += 60
            if (score > 0 && app.isModded) score += 10
            if (score > 0) Pair(app, score) else null
        }.sortedWith(compareByDescending<Pair<InstalledAppInfo, Int>> { it.second }.thenBy { it.first.label.length })

        return scored.firstOrNull()?.first
    }

    fun buildCompactPromptSummary(ctx: Context): String {
        val p = loadProfile(ctx)
        fun nameOf(pkg: String?): String {
            if (pkg == null) return "—"
            val app = p.apps.firstOrNull { it.packageName == pkg }
            return if (app != null) "${app.label} ($pkg)" else pkg
        }
        return buildString {
            appendLine("GERÄT: ${p.manufacturer} ${p.model} (Android ${p.androidRelease}) · ${p.apps.size} Apps lokal indexiert")
            appendLine("ERKANNTE STANDARD-APPS: Musik=${nameOf(p.preferredMusicPkg)} | Video=${nameOf(p.preferredYouTubePkg)} | Kalender=${nameOf(p.preferredCalendarPkg)} | Uhr=${nameOf(p.preferredClockPkg)} | Messenger=${nameOf(p.preferredMessengerPkg)} | Mail=${nameOf(p.preferredMailPkg)}")
        }.trim()
    }

    fun getUiSummary(ctx: Context): String {
        val p = loadProfile(ctx)
        val parts = mutableListOf<String>()
        p.preferredMusicPkg?.let { pkg -> p.apps.firstOrNull { it.packageName == pkg }?.let { parts.add("Musik: ${it.label}") } }
        p.preferredYouTubePkg?.let { pkg -> p.apps.firstOrNull { it.packageName == pkg }?.let { parts.add("Video: ${it.label}") } }
        p.preferredCalendarPkg?.let { pkg -> p.apps.firstOrNull { it.packageName == pkg }?.let { parts.add("Kalender: ${it.label}") } }
        p.preferredClockPkg?.let { pkg -> p.apps.firstOrNull { it.packageName == pkg }?.let { parts.add("Uhr: ${it.label}") } }
        return if (parts.isEmpty()) "Gerät bereit für lokale App-Auflösung" else parts.joinToString(" · ")
    }
}

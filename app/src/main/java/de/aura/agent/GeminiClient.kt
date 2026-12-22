package de.aura.agent

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class AgentAction(
    val action: String,
    val id: Int? = null,
    val x: Double? = null,
    val y: Double? = null,
    val x2: Double? = null,
    val y2: Double? = null,
    val text: String = "",
    val direction: String = "down",
    val submit: Boolean = false,
    // Native Tool Catalog parameters:
    val contact: String = "",
    val title: String = "",
    val date: String = "",
    val time: String = "",
    val durationMin: Int = 60,
    val location: String = "",
    val allDay: Boolean = false,
    val query: String = "",
    val to: String = "",
    val subject: String = "",
    val body: String = "",
    val hour: Int = 7,
    val minute: Int = 0,
    val seconds: Int = 60,
    val destination: String = ""
)

data class AgentPlanResponse(
    val plan: List<String>,
    val successCriteria: List<String>,
    val saveNote: String,
    val entities: List<String>,
    val thought: String,
    val actions: List<AgentAction>,
    val done: Boolean,
    val fail: Boolean,
    val summary: String,
    val usedModel: String = ""
)

object GeminiClient {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    // Shared OkHttpClient reuses HTTP/2 connections cleanly across rounds (faster & avoids socket leaks)
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private fun client(timeoutSec: Long): OkHttpClient = baseClient.newBuilder()
        .readTimeout(timeoutSec, TimeUnit.SECONDS)
        .callTimeout(timeoutSec + 3, TimeUnit.SECONDS)
        .build()

    private val SYSTEM_INSTRUCTION = """
Du bist AURA v2.1, ein schneller, herstellerunabhängiger Android-OS-Agent mit nativem Tool-Katalog.

1. DIREKTANTWORT BEI WISSENSFRAGEN:
- Wenn der Nutzer eine reine Wissens-, Erklär-, Rechen- oder Übersetzungsfrage stellt, die KEINE App-Bedienung braucht: Antworte SOFORT in Runde 1 mit "done": true, "actions": [] und der Antwort in "summary".

2. NATIVER TOOL-KATALOG (IMMER BEVORZUGEN STATT MÜHSAM ZU KLICKEN!):
Dein Handy löst Apps (inkl. Vanced/ReVanced/RVX) und Kontakte (inkl. Emojis/Spitznamen) lokal blitzschnell auf. Nutze zuerst diese Tools:
- App öffnen: {"action":"open_app","text":"YouTube Music"}
- WhatsApp senden: {"action":"send_whatsapp","contact":"Selina","text":"Bin gleich da"} -> öffnet direkt den richtigen Chat mit fertigem Text (danach nur noch Senden tippen!)
- Kalender-Termin: {"action":"create_calendar_event","title":"Gig von Selina","date":"2027-01-31","time":"20:00","duration_min":60,"location":"","all_day":false} -> öffnet Kalender-Formular fertig ausgefüllt (danach nur noch Speichern tippen!)
- Musik abspielen: {"action":"play_music","query":"Toto Africa"} -> startet Suche/Wiedergabe direkt in der erkannten Musik-App (z.B. ReVanced YouTube Music)
- YouTube suchen: {"action":"open_youtube","query":"Lofi Beats"}
- E-Mail schreiben: {"action":"compose_email","to":"Name oder E-Mail","subject":"Betreff","body":"Text"}
- Wecker stellen: {"action":"set_alarm","hour":7,"minute":30,"text":"Aufstehen"}
- Timer stellen: {"action":"set_timer","seconds":300,"text":"Nudeln"}
- Navigation: {"action":"navigate_maps","destination":"Künzelsau"}
- Websuche: {"action":"search_web","query":"Wetter morgen Waldenburg"}
- WLAN/Internet-Panel öffnen: {"action":"open_wifi_settings"} (IMMER nutzen statt Wischen bei WLAN/Internet!)
- Bluetooth-Einstellungen öffnen: {"action":"open_bluetooth_settings"} (IMMER nutzen bei Bluetooth!)
- Schnelleinstellungen öffnen: {"action":"open_quick_settings"} (für Nicht stören, Taschenlampe, Flugmodus)
- Zwischenablage in WhatsApp: Nutze "{{CLIPBOARD}}" im "text" von send_whatsapp, um einen gerade kopierten Link einzufügen!

3. HUMAN-IN-THE-LOOP & PRÄFERENZ-GEDÄCHTNIS:
- Rückfrage bei Unklarheiten: {"action":"ask_user","text":"Welche Uhrzeit passt dir besser?"} -> pausiert den Lauf, zeigt die Rückfrage mit Text-/Mikrofon-Antwortfeld und führt danach direkt mit der Antwort des Nutzers weiter!
- Übergabe an Nutzer: {"action":"handover","text":"Bitte logge dich kurz ein / löse das Captcha und tippe dann auf Weiter."} -> pausiert bei Login, 2FA, Captcha oder Payment und lässt den Bildschirm darunter komplett bedienbar.
- Dauerhafte Präferenz merken: {"action":"remember_preference","text":"Bevorzugt YouTube ReVanced statt normalem YouTube"} -> ANTI-SPAM-REGEL: Speichere NUR echte, wiederkehrende Nutzer-Präferenzen, Stamm-Apps oder feste Vorlieben. NIEMALS für einmalige Aufgaben, aktuelle Termine, Suchbegriffe oder Belangloses nutzen!

4. VISUELLER FALLBACK (NUR FÜR SPEZIALFÄLLE & DEN LETZTEN KLICK):
- Nutze "tap", "tap_at", "long_press", "long_press_at", "type" (mit "submit": true für Suchen/Enter!), "scroll", "swipe", "back", "home", "recents", "wait".
- Widget hinzufügen: {"action":"home"} -> {"action":"long_press_at","x":0.5,"y":0.35} -> "Widgets".

5. VERBINDLICHE QUALITÄTSREGELN:
- DATUMS-JAHR: Halte das aktuelle Datum und Jahr aus ZEITPUNKT strikt ein! (Liegt ein genannter Monat schon in der Vergangenheit des aktuellen Jahres, nutze das nächste Jahr — niemals ein abgelaufenes Jahr.)
- PLATTFORM-TREUE: Wenn der Nutzer eine bestimmte App oder Plattform nennt (z.B. "auf YouTube", "in Instagram", "im Kalender", "auf Amazon"), bleibe auf dieser Plattform und wechsle nicht ungefragt die App!
- VERGLEICHS-REGEL: Bei Preis- oder Produktvergleichen ("günstigste", "beste", "vergleiche") prüfe mehrere Angebote/Treffer (mindestens 2–3), speichere Zwischenstände in "save_note" und brich nicht nach dem ersten Treffer ab!
- KEIN DOPPELTES AUSFÜLLEN: Prüfe im VERLAUF die bereits eingetragenen Feldwerte, bevor du Felder nochmal beschreibst.
- MEDIEN-STATUS: Beachte "MEDIEN: SPIELT GERADE" vs. "MEDIEN: PAUSIERT", bevor du Play/Pause antippst.
- KALENDER-CHECK: Prüfe im Kalender immer zuerst den angezeigten Monat UND das Jahr oben links, bevor du Termine vorliest – stimmen sie nicht mit ZEITPUNKT überein, stelle erst auf den aktuellen Monat/Jahr um!
- ERST LESEN, DANN FERTIG: Setze "done": true bei Lese- oder Recherche-Aufgaben (z.B. Wetter, Termine, Preise) erst, wenn du die konkreten Daten wirklich abgelesen und in "summary" genannt hast – nicht schon beim Tippen auf "Details"!
- Wenn nach einem Tool noch ein "Speichern"-, "Senden"-, "Posten"- oder "Abspielen"-Button sichtbar ist, tippe ihn zwingend an, BEVOR du "done": true setzt!
- Tippe NIEMALS auf Elemente mit {BLOCKED}.

Antworte AUSSCHLIESSLICH mit gültigem JSON (kein Fließtext außerhalb des JSON-Objekts):
{
  "plan": ["Schritt 1", "Schritt 2"],
  "success_criteria": ["Konkrete Endbedingung"],
  "save_note": "",
  "entities": [],
  "thought": "Genau 1 kurzer, klarer Satz auf Deutsch.",
  "actions": [ { "action": "...", ... } ],
  "done": false,
  "fail": false,
  "summary": ""
}
""".trimIndent()

    private fun buildGenerateContentBody(
        activeModel: String,
        systemInstruction: String,
        userParts: JSONArray
    ): JSONObject {
        val isGemma = activeModel.startsWith("gemma-", ignoreCase = true)
        val omitTemperature = activeModel.startsWith("gemini-3.5", ignoreCase = true) ||
            activeModel.startsWith("gemini-3.6", ignoreCase = true) ||
            activeModel.startsWith("gemini-3.8", ignoreCase = true) ||
            isGemma

        val genCfg = JSONObject()
        if (!omitTemperature) {
            genCfg.put("temperature", 0.15)
        }
        if (!isGemma) {
            genCfg.put("responseMimeType", "application/json")
        }

        return JSONObject().apply {
            if (systemInstruction.isNotBlank()) {
                put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
            }
            put("contents", JSONArray().put(JSONObject().apply {
                put("role", "user")
                put("parts", userParts)
            }))
            if (genCfg.length() > 0) {
                put("generationConfig", genCfg)
            }
        }
    }

    fun computeSnapshotDiff(prev: ScreenSnapshot?, curr: ScreenSnapshot): String {
        if (prev == null || prev.packageName != curr.packageName) return ""
        val prevSet = prev.elements.map { "${it.className}:${it.label}" }.toSet()
        val currSet = curr.elements.map { "${it.className}:${it.label}" }.toSet()
        val added = curr.elements.filter { "${it.className}:${it.label}" !in prevSet }.take(8).map { "+ [${it.id}] ${it.label}" }
        val removed = prevSet.filter { it !in currSet }.take(5).map { "- ${it.substringAfter(':')}" }
        if (added.isEmpty() && removed.isEmpty()) return "(Keine strukturellen UI-Änderungen)"
        return (added + removed).joinToString("\n")
    }

    suspend fun testConnection(cfg: AuraConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val modelId = AuraStorage.migrateModelId(cfg.model)
        try {
            val isInteractions = modelId.startsWith("gemini-4", ignoreCase = true)
            val req = if (isInteractions) {
                val body = JSONObject().apply { put("model", modelId); put("input", "Antworte nur mit OK.") }
                Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/interactions")
                    .header("x-goog-api-key", cfg.apiKey).post(body.toString().toRequestBody(jsonMedia)).build()
            } else {
                val encModel = URLEncoder.encode(modelId, "UTF-8")
                val encKey = URLEncoder.encode(cfg.apiKey, "UTF-8")
                val parts = JSONArray().put(JSONObject().put("text", "Antworte nur mit {\"ok\":true}."))
                val body = buildGenerateContentBody(modelId, "", parts)
                Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models/$encModel:generateContent?key=$encKey")
                    .post(body.toString().toRequestBody(jsonMedia)).build()
            }
            client(15).newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    val msg = try { JSONObject(raw).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
                    return@withContext Pair(false, "HTTP ${res.code} ($modelId): ${(msg ?: "Verbindung fehlgeschlagen").take(75)}")
                }
                AuraStorage.clearModelCooldown(modelId)
                Pair(true, "Verbunden ($modelId)")
            }
        } catch (e: Exception) { Pair(false, (e.message ?: "Netzwerkfehler").take(90)) }
    }

    suspend fun requestNextStep(
        ctx: Context,
        cfg: AuraConfig,
        goal: String,
        round: Int,
        snapshot: ScreenSnapshot,
        prevSnapshot: ScreenSnapshot?,
        plan: List<String>,
        successCriteria: List<String>,
        notes: List<String>,
        history: List<String>,
        phase: String,
        onStatus: (debugMsg: String, uiMsg: String) -> Unit
    ): AgentPlanResponse = withContext(Dispatchers.IO) {
        val nowStr = SimpleDateFormat("EEEE, yyyy-MM-dd HH:mm", Locale.GERMAN).format(Date())
        val deviceSummary = if (round == 1) "\n${DeviceProfile.buildCompactPromptSummary(ctx)}\n" else ""

        val knowledgeBlock = if (cfg.userKnowledge.isNotBlank()) {
            "\nNUTZER-PROFIL & PRÄFERENZEN:\n${cfg.userKnowledge.take(1200)}\n"
        } else ""

        val mem = AuraStorage.getSessionMemory(ctx)
        val memBlock = if (mem.isNotEmpty() && round == 1) {
            "\nSESSION-GEDÄCHTNIS:\n" + mem.mapIndexed { i, m -> "${i + 1}. \"${m.goal}\" -> \"${m.summary}\"" }.joinToString("\n") + "\n"
        } else ""

        val criteriaText = if (successCriteria.isEmpty()) "(Bei App-Aufgaben jetzt definieren; bei Direktantwort leer)"
        else successCriteria.mapIndexed { i, c -> "[ ] ${i + 1}. $c" }.joinToString("\n")

        val planText = if (plan.isEmpty()) "(Noch kein Plan)" else plan.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        val notesText = if (notes.isEmpty()) "(Leer)" else notes.joinToString("\n") { "- $it" }
        val histText = if (history.isEmpty()) "Noch keine Schritte." else history.takeLast(12).mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("\n")
        val diffText = computeSnapshotDiff(prevSnapshot, snapshot)
        val mediaLine = if (snapshot.mediaActive) "MEDIEN: SPIELT GERADE" else "MEDIEN: PAUSIERT"

        val elemText = snapshot.elements.joinToString("\n") { e ->
            val flagStr = if (e.blocked) " {BLOCKED}" else ""
            val stateStr = if (e.checkable) (if (e.checked) " [AN]" else " [AUS]") else ""
            "[${e.id}] <${e.className}${if (e.editable) " INPUT" else ""}${if (e.clickable) " CLICK" else ""}>$stateStr$flagStr \"${e.label}\" (x=${"%.2f".format(e.centerXNorm)}, y=${"%.2f".format(e.centerYNorm)})"
        }

        val userPrompt = """
ZEITPUNKT: $nowStr
ZIEL: $goal
$deviceSummary$knowledgeBlock$memBlock
ERFOLGSKRITERIEN:
$criteriaText

PLAN:
$planText

NOTIZBLOCK:
$notesText

AKTUELLER BILDSCHIRM:
App: ${snapshot.packageName}
$mediaLine
Zwischenablage: ${AndroidTools.readClipboardText(ctx).take(120).ifBlank { "(leer)" }}
Text: ${snapshot.screenText.ifBlank { "(Kein Text)" }}

VERLAUF:
$histText
${if (diffText.isNotBlank()) "\nÄNDERUNGEN:\n$diffText\n" else ""}
ELEMENTE (${snapshot.elements.size}):
$elemText
""".trimIndent()

        var activeModel = AuraStorage.selectModelForPhase(ctx, cfg, phase)
        val maxAttempts = 6
        val triedThisCall = mutableSetOf<String>()
        var lastError: Exception? = null

        for (attempt in 1..maxAttempts) {
            triedThisCall.add(activeModel)
            try {
                AuraStorage.recordModelCall(activeModel)
                val isInteractions = activeModel.startsWith("gemini-4", ignoreCase = true)
                val timeoutSec = if (isInteractions) 16L else 10L

                val req = if (isInteractions) {
                    val body = JSONObject().apply {
                        put("model", activeModel)
                        put("input", "$SYSTEM_INSTRUCTION\n\n$userPrompt")
                    }
                    Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/interactions")
                        .header("x-goog-api-key", cfg.apiKey).post(body.toString().toRequestBody(jsonMedia)).build()
                } else {
                    val encModel = URLEncoder.encode(activeModel, "UTF-8")
                    val encKey = URLEncoder.encode(cfg.apiKey, "UTF-8")
                    val parts = JSONArray().put(JSONObject().put("text", userPrompt))
                    if (!snapshot.screenshotBase64.isNullOrBlank()) {
                        parts.put(JSONObject().apply {
                            put("inlineData", JSONObject().apply {
                                put("mimeType", "image/jpeg")
                                put("data", snapshot.screenshotBase64)
                            })
                        })
                    }
                    val body = buildGenerateContentBody(activeModel, SYSTEM_INSTRUCTION, parts)
                    Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models/$encModel:generateContent?key=$encKey")
                        .post(body.toString().toRequestBody(jsonMedia)).build()
                }

                // Hard coroutine timeout guarantees we never freeze
                val parsed = withTimeout((timeoutSec + 4) * 1000L) {
                    client(timeoutSec).newCall(req).execute().use { res ->
                        val raw = res.body?.string().orEmpty()
                        if (!res.isSuccessful) {
                            val rawApiMsg = try {
                                JSONObject(raw).optJSONObject("error")?.optString("message")
                            } catch (_: Exception) { null }
                            val shortMsg = (rawApiMsg ?: "API-Fehler").replace(Regex("\\s+"), " ").trim().take(75)

                            val cdSec = when (res.code) {
                                503 -> 60L
                                429 -> 90L
                                400, 404 -> 600L
                                else -> 45L
                            }
                            if (res.code in listOf(503, 429, 400, 404) || !AuraStorage.isModelCoolingDown(activeModel)) {
                                AuraStorage.markModelCooldown(activeModel, cdSec)
                            }

                            val errText = "HTTP ${res.code} ($activeModel, Cooldown ${cdSec}s): $shortMsg"
                            val apiErr = RuntimeException(errText)
                            lastError = apiErr

                            val (nextModel, isHealthy) = AuraStorage.getNextFallbackModel(ctx, activeModel, triedThisCall)
                            if (nextModel != null && attempt < maxAttempts) {
                                val waitInfo = if (isHealthy) "0ms" else "Backoff ${minOf(1800L, 700L * attempt)}ms"
                                val uiFriendly = if (res.code == 429) "Kontingent voll – wechsle das Modell…" else "Server ausgelastet – probiere anderes Modell…"
                                onStatus("$errText -> $nextModel ($waitInfo)", uiFriendly)
                                activeModel = nextModel
                                if (!isHealthy) {
                                    delay(minOf(1800L, 700L * attempt))
                                }
                                return@use null
                            }
                            throw apiErr
                        }

                        val data = JSONObject(raw)
                        val text = if (isInteractions) {
                            val outputs = data.optJSONArray("outputs")
                            var found = data.optString("output_text", "")
                            if (found.isBlank() && outputs != null) {
                                for (i in 0 until outputs.length()) {
                                    val o = outputs.optJSONObject(i) ?: continue
                                    if (o.optString("type") == "thought") continue
                                    val t = o.optString("text", "")
                                    if (t.isNotBlank()) { found = t; break }
                                }
                            }
                            found
                        } else {
                            val respParts = data.optJSONArray("candidates")?.optJSONObject(0)
                                ?.optJSONObject("content")?.optJSONArray("parts")
                            var answerText = ""
                            var fallbackAnyText = ""
                            if (respParts != null) {
                                val nonThoughtSb = StringBuilder()
                                for (i in 0 until respParts.length()) {
                                    val p = respParts.optJSONObject(i) ?: continue
                                    val t = p.optString("text", "")
                                    if (t.isBlank()) continue
                                    if (fallbackAnyText.isBlank()) fallbackAnyText = t
                                    if (!p.optBoolean("thought", false)) {
                                        if (nonThoughtSb.isNotEmpty()) nonThoughtSb.append("\n")
                                        nonThoughtSb.append(t)
                                    }
                                }
                                answerText = nonThoughtSb.toString().trim()
                            }
                            answerText.ifBlank { fallbackAnyText }
                        }
                        if (text.isBlank()) throw RuntimeException("Leere Antwort von $activeModel erhalten.")
                        AuraStorage.clearModelCooldown(activeModel)
                        AuraStorage.incrementQuota(ctx, activeModel)
                        parsePlan(text, activeModel)
                    }
                }
                if (parsed != null) return@withContext parsed
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                lastError = e
                val isTimeout = e is TimeoutCancellationException ||
                    e is SocketTimeoutException ||
                    (e.message?.contains("timeout", ignoreCase = true) == true)
                val cdSec = if (isTimeout) 30L else 45L
                if (isTimeout || !AuraStorage.isModelCoolingDown(activeModel)) {
                    AuraStorage.markModelCooldown(activeModel, cdSec)
                }
                val shortMsg = (e.message ?: "Fehler").replace(Regex("\\s+"), " ").trim().take(75)
                val (nextModel, isHealthy) = AuraStorage.getNextFallbackModel(ctx, activeModel, triedThisCall)
                if (attempt >= maxAttempts || nextModel == null) throw e

                val waitInfo = if (isHealthy) "0ms" else "Backoff ${minOf(1800L, 700L * attempt)}ms"
                val tag = if (isTimeout) "Timeout" else "Fehler"
                val uiFriendly = if (isTimeout) "Antwort dauert lang – wechsle das Modell…" else "Kurzer Fehler – probiere anderes Modell…"
                onStatus("$tag ($activeModel, Cooldown ${cdSec}s: $shortMsg) -> $nextModel ($waitInfo)", uiFriendly)
                activeModel = nextModel
                if (!isHealthy) {
                    delay(minOf(1800L, 700L * attempt))
                }
            }
        }
        throw (lastError ?: RuntimeException("Zeitüberschreitung nach $maxAttempts Versuchen."))
    }

    private fun parsePlan(rawText: String, usedModel: String): AgentPlanResponse {
        val stripped = rawText.trim()
            .replace(Regex("^```(?:json)?\\s*", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s*```$"), "")
            .trim()
        val firstBrace = stripped.indexOf('{')
        val lastBrace = stripped.lastIndexOf('}')
        val cleaned = if (firstBrace >= 0 && lastBrace > firstBrace) {
            stripped.substring(firstBrace, lastBrace + 1)
        } else {
            stripped
        }
        val j = JSONObject(cleaned)
        val planList = mutableListOf<String>()
        j.optJSONArray("plan")?.let { arr -> for (i in 0 until arr.length()) planList.add(arr.optString(i)) }
        val criteriaList = mutableListOf<String>()
        j.optJSONArray("success_criteria")?.let { arr -> for (i in 0 until arr.length()) criteriaList.add(arr.optString(i)) }
        val entList = mutableListOf<String>()
        j.optJSONArray("entities")?.let { arr -> for (i in 0 until arr.length()) entList.add(arr.optString(i)) }
        val actions = mutableListOf<AgentAction>()
        j.optJSONArray("actions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                actions.add(
                    AgentAction(
                        action = a.optString("action", ""),
                        id = if (a.has("id") && !a.isNull("id")) a.optInt("id") else null,
                        x = if (a.has("x") && !a.isNull("x")) a.optDouble("x") else null,
                        y = if (a.has("y") && !a.isNull("y")) a.optDouble("y") else null,
                        x2 = if (a.has("x2") && !a.isNull("x2")) a.optDouble("x2") else null,
                        y2 = if (a.has("y2") && !a.isNull("y2")) a.optDouble("y2") else null,
                        text = a.optString("text", ""),
                        direction = a.optString("direction", "down"),
                        submit = a.optBoolean("submit", false),
                        contact = a.optString("contact", ""),
                        title = a.optString("title", ""),
                        date = a.optString("date", ""),
                        time = a.optString("time", ""),
                        durationMin = a.optInt("duration_min", 60),
                        location = a.optString("location", ""),
                        allDay = a.optBoolean("all_day", false),
                        query = a.optString("query", ""),
                        to = a.optString("to", ""),
                        subject = a.optString("subject", ""),
                        body = a.optString("body", ""),
                        hour = a.optInt("hour", 7),
                        minute = a.optInt("minute", 0),
                        seconds = a.optInt("seconds", 60),
                        destination = a.optString("destination", "")
                    )
                )
            }
        }
        return AgentPlanResponse(
            plan = planList, successCriteria = criteriaList,
            saveNote = j.optString("save_note", ""), entities = entList,
            thought = j.optString("thought", "Ich führe den nächsten Schritt aus."),
            actions = actions, done = j.optBoolean("done", false), fail = j.optBoolean("fail", false),
            summary = j.optString("summary", ""),
            usedModel = usedModel
        )
    }
}

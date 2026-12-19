package de.aura.agent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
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
    val submit: Boolean = false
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
    val summary: String
)

object GeminiClient {
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun client(timeoutSec: Long): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(timeoutSec, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val SYSTEM_INSTRUCTION = """
Du bist AURA v0.9.0, ein gründlicher, eigenständiger Android-Screen-Agent auf einem Samsung Galaxy S23.

OBERSTE REGEL — AUFGABEN IMMER KOMPLETT ZU ENDE FÜHREN:
1. Definiere in Runde 1 in "success_criteria" glasklare, auf dem Bildschirm überprüfbare Endbedingungen für das Gesamtziel!
   - Beispiel Playlist: ["Playlist hat einen Namen bekommen und wurde erstellt", "Mindestens die gewünschten Lieder wurden hinzugefügt"]
   - Beispiel WhatsApp/Nachricht: ["Text wurde in das Chat-Feld eingetippt", "Senden-Button wurde tatsächlich angetippt und Nachricht ist abgesendet"]
2. Setze "done": true ERST DANN, wenn ALLE Punkte aus "success_criteria" anhand des AKTUELLEN BILDSCHIRMS nachweislich erfüllt sind!
   - Ein offener "Neue Playlist"-Dialog ist NIEMALS fertig!
   - Eine eingetippte WhatsApp-Nachricht, bei der noch ein "Senden"-Button sichtbar ist, ist NIEMALS abgeschickt! "type" tippt nur Text ein — du MUSST danach den Senden-Button per "tap" drücken!
   - Behaupte NIEMALS, etwas sei erledigt oder abgeschickt, wenn es nicht im Verlauf/Bildschirm sichtbar bestätigt ist.

APPS DIREKT STARTEN:
- Wenn dir die Liste der installierten Apps vorliegt, starte die passende App SOFORT per {"action":"open_app","text":"Paketname"} (beachte das persönliche Profil, z. B. YouTube Music / Vanced!). Suche niemals auf dem Homescreen.

SPAREN VON API-RUNDEN:
- Bündle bis zu 5 logische Aktionen auf demselben Screen in "actions" (z. B. Eingabefeld tippen -> Senden-Button tippen in EINER Runde!).
- Tippe NIEMALS auf Elemente mit {BLOCKED}.

Antworte AUSSCHLIESSLICH mit gültigem JSON:
{
  "plan": ["Schritt 1", "Schritt 2"],
  "success_criteria": ["Konkrete Endbedingung 1", "Konkrete Endbedingung 2"],
  "save_note": "Optional: Wichtige Infos merken",
  "entities": ["Optional bei done: Namen/Orte/Apps"],
  "thought": "Genau 1 klarer Satz auf Deutsch über deinen nächsten Schritt.",
  "actions": [
    {
      "action": "open_app" | "tap" | "tap_at" | "type" | "scroll" | "swipe" | "back" | "home" | "recents" | "wait",
      "id": 12,
      "x": 0.5,
      "y": 0.5,
      "x2": 0.5,
      "y2": 0.2,
      "text": "Text zum Tippen oder Paketname für open_app",
      "direction": "down" | "up" | "left" | "right",
      "submit": false
    }
  ],
  "done": false,
  "fail": false,
  "summary": "Ehrliche Abschlussantwort auf Deutsch (nur wenn done oder fail true ist)"
}
""".trimIndent()

    fun computeSnapshotDiff(prev: ScreenSnapshot?, curr: ScreenSnapshot): String {
        if (prev == null || prev.packageName != curr.packageName) return ""
        val prevSet = prev.elements.map { "${it.className}:${it.label}" }.toSet()
        val currSet = curr.elements.map { "${it.className}:${it.label}" }.toSet()
        val added = curr.elements.filter { "${it.className}:${it.label}" !in prevSet }.take(8).map { "+ [${it.id}] ${it.label}" }
        val removed = prevSet.filter { it !in currSet }.take(5).map { "- ${it.substringAfter(':')}" }
        if (added.isEmpty() && removed.isEmpty()) return "(Keine strukturellen UI-Änderungen seit letztem Schritt)"
        return (added + removed).joinToString("\n")
    }

    suspend fun testConnection(cfg: AuraConfig): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        try {
            val isInteractions = cfg.model.startsWith("gemini-4", ignoreCase = true)
            val req = if (isInteractions) {
                val body = JSONObject().apply { put("model", cfg.model); put("input", "Antworte nur mit OK.") }
                Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/interactions")
                    .header("x-goog-api-key", cfg.apiKey).post(body.toString().toRequestBody(jsonMedia)).build()
            } else {
                val encModel = URLEncoder.encode(cfg.model, "UTF-8")
                val encKey = URLEncoder.encode(cfg.apiKey, "UTF-8")
                val body = JSONObject().apply {
                    put("contents", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().put("text", "Antworte nur mit OK.")))
                    }))
                }
                Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models/$encModel:generateContent?key=$encKey")
                    .post(body.toString().toRequestBody(jsonMedia)).build()
            }
            client(15).newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    val msg = try { JSONObject(raw).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
                    return@withContext Pair(false, "HTTP ${res.code}: ${msg ?: "Verbindung fehlgeschlagen"}")
                }
                Pair(true, "Verbunden (${cfg.model})")
            }
        } catch (e: Exception) { Pair(false, e.message ?: "Netzwerkfehler") }
    }

    suspend fun requestNextStep(
        ctx: Context,
        cfg: AuraConfig,
        goal: String,
        round: Int,
        includeAppList: Boolean,
        snapshot: ScreenSnapshot,
        prevSnapshot: ScreenSnapshot?,
        plan: List<String>,
        successCriteria: List<String>,
        notes: List<String>,
        history: List<String>,
        phase: String,
        onStatus: (String) -> Unit
    ): AgentPlanResponse = withContext(Dispatchers.IO) {
        // Save tokens/quota: only send full installedApps list on Round 1 or when explicitly needed
        val appsBlock = if (includeAppList) {
            "\nINSTALLIERTE APPS (für open_app):\n${AuraStorage.getInstalledApps(ctx).joinToString(", ").take(2800)}\n"
        } else ""

        val knowledgeBlock = if (cfg.userKnowledge.isNotBlank()) {
            "\nNUTZER-PROFIL:\n${cfg.userKnowledge.take(600)}\n"
        } else ""

        val mem = AuraStorage.getSessionMemory(ctx)
        val memBlock = if (mem.isNotEmpty() && round == 1) {
            "\nSESSION-GEDÄCHTNIS:\n" + mem.mapIndexed { i, m ->
                "${i + 1}. \"${m.goal}\" -> \"${m.summary}\""
            }.joinToString("\n") + "\n"
        } else ""

        val criteriaText = if (successCriteria.isEmpty()) "(Bitte jetzt in 'success_criteria' definieren!)"
        else successCriteria.mapIndexed { i, c -> "[ ] ${i + 1}. $c" }.joinToString("\n")

        val planText = if (plan.isEmpty()) "(Noch kein Plan)" else plan.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        val notesText = if (notes.isEmpty()) "(Leer)" else notes.joinToString("\n") { "- $it" }
        val histText = if (history.isEmpty()) "Noch keine Schritte." else history.takeLast(8).mapIndexed { i, h -> "${i + 1}. $h" }.joinToString("\n")
        val diffText = computeSnapshotDiff(prevSnapshot, snapshot)

        val elemText = snapshot.elements.joinToString("\n") { e ->
            val flagStr = if (e.blocked) " {BLOCKED}" else ""
            "[${e.id}] <${e.className}${if (e.editable) " INPUT" else ""}${if (e.clickable) " CLICK" else ""}>$flagStr \"${e.label}\" (x=${"%.2f".format(e.centerXNorm)}, y=${"%.2f".format(e.centerYNorm)})"
        }

        val userPrompt = """
ZIEL: $goal
$knowledgeBlock$appsBlock$memBlock
ERFOLGSKRITERIEN (ALLE müssen erfüllt sein vor done:true!):
$criteriaText

PLAN:
$planText

NOTIZBLOCK:
$notesText

AKTUELLER BILDSCHIRM:
App: ${snapshot.packageName}
Text: ${snapshot.screenText.ifBlank { "(Kein Text)" }}

VERLAUF:
$histText
${if (diffText.isNotBlank()) "\nÄNDERUNGEN:\n$diffText\n" else ""}
ELEMENTE (${snapshot.elements.size}):
$elemText
""".trimIndent()

        var activeModel = AuraStorage.selectModelForPhase(ctx, cfg, phase)
        val maxAttempts = 4
        var lastError: Exception? = null

        for (attempt in 1..maxAttempts) {
            try {
                AuraStorage.recordModelCall(activeModel)
                val isInteractions = activeModel.startsWith("gemini-4", ignoreCase = true)
                val timeout = if (isInteractions) 36L else 20L

                val req = if (isInteractions) {
                    val body = JSONObject().apply { put("model", activeModel); put("input", "$SYSTEM_INSTRUCTION\n\n$userPrompt") }
                    Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/interactions")
                        .header("x-goog-api-key", cfg.apiKey).post(body.toString().toRequestBody(jsonMedia)).build()
                } else {
                    val encModel = URLEncoder.encode(activeModel, "UTF-8")
                    val encKey = URLEncoder.encode(cfg.apiKey, "UTF-8")
                    val parts = JSONArray().put(JSONObject().put("text", userPrompt))
                    if (!snapshot.screenshotBase64.isNullOrBlank()) {
                        parts.put(JSONObject().apply {
                            put("inlineData", JSONObject().apply { put("mimeType", "image/jpeg"); put("data", snapshot.screenshotBase64) })
                        })
                    }
                    val body = JSONObject().apply {
                        put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_INSTRUCTION))))
                        put("contents", JSONArray().put(JSONObject().apply { put("role", "user"); put("parts", parts) }))
                        put("generationConfig", JSONObject().apply { put("temperature", 0.15); put("responseMimeType", "application/json") })
                    }
                    Request.Builder().url("https://generativelanguage.googleapis.com/v1beta/models/$encModel:generateContent?key=$encKey")
                        .post(body.toString().toRequestBody(jsonMedia)).build()
                }

                client(timeout).newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    if (res.code == 429) {
                        val fb = AuraStorage.getNextFallbackModel(activeModel)
                        if (fb != null && attempt < maxAttempts) {
                            onStatus("Limit bei $activeModel – wechsle auf $fb...")
                            activeModel = fb
                            delay(1200L * attempt)
                            return@use
                        }
                        throw RuntimeException("API-Limit (429) erreicht – bitte kurz warten.")
                    }
                    if (res.code == 503 && attempt < maxAttempts) {
                        onStatus("API kurz ausgelastet – Versuch ${attempt + 1}...")
                        delay(1800L * attempt)
                        return@use
                    }
                    if (!res.isSuccessful) {
                        val msg = try { JSONObject(raw).optJSONObject("error")?.optString("message") } catch (_: Exception) { null }
                        throw RuntimeException("HTTP ${res.code}: ${msg ?: "API-Fehler"}")
                    }
                    val data = JSONObject(raw)
                    val text = if (isInteractions) {
                        val outputs = data.optJSONArray("outputs")
                        var found = data.optString("output_text", "")
                        if (found.isBlank() && outputs != null) {
                            for (i in 0 until outputs.length()) {
                                val o = outputs.getJSONObject(i)
                                if (o.has("text")) { found = o.optString("text"); break }
                            }
                        }
                        found
                    } else {
                        data.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")
                            ?.optJSONArray("parts")?.optJSONObject(0)?.optString("text", "").orEmpty()
                    }
                    if (text.isBlank()) throw RuntimeException("Leere Antwort von Gemini erhalten.")
                    AuraStorage.incrementQuota(ctx, activeModel)
                    return@withContext parsePlan(text)
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt >= maxAttempts) throw e
                delay(1200L * attempt)
            }
        }
        throw (lastError ?: RuntimeException("Unbekannter API-Fehler"))
    }

    private fun parsePlan(rawText: String): AgentPlanResponse {
        val cleaned = rawText.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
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
                        submit = a.optBoolean("submit", false)
                    )
                )
            }
        }
        return AgentPlanResponse(
            plan = planList, successCriteria = criteriaList,
            saveNote = j.optString("save_note", ""), entities = entList,
            thought = j.optString("thought", "Ich führe den nächsten Schritt aus."),
            actions = actions, done = j.optBoolean("done", false), fail = j.optBoolean("fail", false),
            summary = j.optString("summary", "")
        )
    }
}

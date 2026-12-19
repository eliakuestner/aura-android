package de.aura.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.URLEncoder

class AuraAgentEngine(
    private val context: Context,
    private val uiCallback: UiCallback
) {
    interface UiCallback {
        fun onHudUpdate(running: Boolean, round: Int, maxRounds: Int, message: String, phase: String)
        fun onResult(text: String, speak: Boolean)
        fun onToast(text: String, type: String)
        fun onAskConfirm(label: String)
        fun onAskContinue(message: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var currentJob: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null
    private var continueDeferred: CompletableDeferred<Boolean>? = null

    private val sensitiveRe = Regex(
        "\\b(senden|absenden|löschen|delete|remove|kaufen|buy|bestellen|order|bezahlen|pay|teilen|share|anrufen|call)\\b",
        RegexOption.IGNORE_CASE
    )

    fun start(goal: String) {
        stop(silent = true)
        val cfg = AuraStorage.loadConfig(context)
        if (cfg.apiKey.isBlank()) {
            uiCallback.onToast("Kein Gemini API-Key hinterlegt – bitte in der AURA App eintragen.", "error")
            return
        }
        if (AuraAccessibilityService.instance == null) {
            uiCallback.onToast("Bitte zuerst die Bedienungshilfe „AURA Screen Agent“ aktivieren.", "error")
            return
        }
        currentJob = scope.launch { runLoop(goal, cfg) }
    }

    fun stop(silent: Boolean = false) {
        currentJob?.cancel()
        currentJob = null
        confirmDeferred?.complete(false); confirmDeferred = null
        continueDeferred?.complete(false); continueDeferred = null
        if (!silent) {
            uiCallback.onHudUpdate(false, 0, 10, "", "idle")
            uiCallback.onToast("Durch Nutzer gestoppt.", "info")
        }
    }

    fun resolveConfirm(allowed: Boolean) { confirmDeferred?.complete(allowed); confirmDeferred = null }
    fun resolveContinue(wantsMore: Boolean) { continueDeferred?.complete(wantsMore); continueDeferred = null }

    // v0.7.2 Deterministic 0-API-Call Fast-Paths for Android
    private fun resolveFastPath(goal: String): Pair<String, String>? {
        val g = goal.trim()
        val navRe = Regex("(?:navigier(?:e)?|route|weg|fahr(?:e)?|bring(?:e)?\\s+mich)\\s+(?:mich\\s+)?(?:zu|nach|zum|zur|dorthin|da\\s*hin)\\s*(.*)", RegexOption.IGNORE_CASE)
        navRe.find(g)?.let { m ->
            var dest = m.groupValues[1].trim().trimEnd('.', '!', '?')
            if (dest.isBlank() || Regex("^(dorthin|da\\s*hin|hin)$", RegexOption.IGNORE_CASE).matches(dest)) {
                dest = AuraStorage.getSessionMemory(context).lastOrNull()?.entities?.firstOrNull().orEmpty()
            }
            if (dest.length > 1) {
                val url = "https://www.google.com/maps/dir/?api=1&destination=${URLEncoder.encode(dest, "UTF-8")}"
                return Pair(url, "Öffne Google Maps Route nach „$dest“ (Fast-Path).")
            }
        }
        val ytRe = Regex("(?:auf\\s+youtube|youtube)\\s+(?:nach\\s+)?(.+?)(?:\\s+(?:suchen|abspielen|öffnen|finden))?$", RegexOption.IGNORE_CASE)
        ytRe.find(g)?.let { m ->
            val q = m.groupValues[1].replace(Regex("^(nach|für)\\s+", RegexOption.IGNORE_CASE), "").trim()
            if (q.isNotBlank()) {
                return Pair("https://www.youtube.com/results?search_query=${URLEncoder.encode(q, "UTF-8")}", "Öffne YouTube-Suche nach „$q“ (Fast-Path).")
            }
        }
        val searchRe = Regex("^(?:google|suche?\\s+nach|recherchiere)\\s+(.+)", RegexOption.IGNORE_CASE)
        searchRe.find(g)?.let { m ->
            val q = m.groupValues[1].trim()
            if (q.isNotBlank()) {
                return Pair("https://www.google.com/search?q=${URLEncoder.encode(q, "UTF-8")}", "Starte Google-Suche nach „$q“ (Fast-Path).")
            }
        }
        return null
    }

    private suspend fun runLoop(goal: String, cfg: AuraConfig) {
        val plan = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val history = mutableListOf<String>()
        var round = 0
        var maxRounds = cfg.maxRounds
        var verifiedOnce = false
        var escalateNext = false
        var lastActionSig = ""
        var repeatCount = 0
        var prevSnapshot: ScreenSnapshot? = null

        try {
            // Try 0-API-Call Fast-Path first
            resolveFastPath(goal)?.let { (url, reason) ->
                val a11y = AuraAccessibilityService.instance
                if (a11y != null && a11y.openUrlFastPath(url)) {
                    history.add("FAST_PATH -> $url")
                    uiCallback.onHudUpdate(true, 1, maxRounds, reason, "thinking")
                    delay(1400)
                }
            }

            while (true) {
                round++
                if (round > maxRounds) {
                    val def = CompletableDeferred<Boolean>()
                    continueDeferred = def
                    uiCallback.onAskContinue("$maxRounds Schritte erreicht – weitermachen?")
                    val more = def.await()
                    if (!more) {
                        uiCallback.onHudUpdate(false, 0, maxRounds, "", "idle")
                        uiCallback.onToast("Nach $maxRounds Schritten pausiert.", "info")
                        return
                    }
                    maxRounds += 10
                }

                val a11y = AuraAccessibilityService.instance
                    ?: throw RuntimeException("Bedienungshilfe wurde getrennt.")

                uiCallback.onHudUpdate(true, round, maxRounds, "Ich schaue mir deinen Bildschirm an...", "thinking")
                val screenshot = if (cfg.visionEnabled) a11y.takeVisionScreenshotBase64() else null
                val snapshot = a11y.captureScreenSnapshot(screenshot, round)

                val phase = when {
                    escalateNext -> "escalate"
                    verifiedOnce -> "verifying"
                    round == 1 -> "thinking"
                    else -> "acting"
                }
                escalateNext = false

                val response = GeminiClient.requestNextStep(
                    ctx = context, cfg = cfg, goal = goal, snapshot = snapshot,
                    prevSnapshot = prevSnapshot, plan = plan, notes = notes, history = history, phase = phase
                ) { status -> uiCallback.onHudUpdate(true, round, maxRounds, status, "thinking") }

                prevSnapshot = snapshot
                if (plan.isEmpty() && response.plan.isNotEmpty()) plan.addAll(response.plan.take(6))
                if (response.saveNote.isNotBlank()) notes.add(response.saveNote.take(600))
                uiCallback.onHudUpdate(true, round, maxRounds, response.thought, "acting")

                if (response.done) {
                    if (!verifiedOnce && round < maxRounds) {
                        verifiedOnce = true
                        history.add("VERIFIZIERUNGS-CHECK: Prüfe kritisch anhand des Bildschirms, ob das Ziel wirklich vollständig erfüllt ist.")
                        delay(450)
                        continue
                    }
                    val msg = response.summary.ifBlank { "Auftrag erledigt." }
                    AuraStorage.saveSessionMemory(context, goal, msg, snapshot.packageName, response.entities)
                    uiCallback.onHudUpdate(false, round, maxRounds, "", "idle")
                    uiCallback.onResult(msg, cfg.ttsEnabled)
                    return
                }

                if (response.fail) {
                    uiCallback.onHudUpdate(false, round, maxRounds, "", "idle")
                    uiCallback.onToast(response.summary.ifBlank { "Aufgabe konnte nicht abgeschlossen werden." }, "error")
                    return
                }

                val actions = response.actions.take(5)
                val sig = actions.joinToString("|") { "${it.action}:${it.id}:${it.text}" }
                if (actions.isNotEmpty() && sig == lastActionSig) {
                    repeatCount++
                    if (repeatCount >= 2) {
                        history.add("LOOP_BREAKER: Dieselbe Aktion wurde wiederholt ohne Fortschritt. Wähle eine andere Strategie.")
                        escalateNext = true
                        repeatCount = 0
                        continue
                    }
                } else {
                    lastActionSig = sig
                    repeatCount = 0
                }

                if (actions.isEmpty()) {
                    uiCallback.onHudUpdate(false, round, maxRounds, "", "idle")
                    uiCallback.onToast("Keine ausführbare Aktion erhalten.", "error")
                    return
                }

                for (act in actions) {
                    when (act.action) {
                        "tap" -> {
                            val id = act.id ?: continue
                            val label = a11y.getElementLabel(id)
                            if (cfg.safetyGuard && sensitiveRe.containsMatchIn(label)) {
                                val def = CompletableDeferred<Boolean>()
                                confirmDeferred = def
                                uiCallback.onAskConfirm(label)
                                if (!def.await()) { stop(silent = false); return }
                            }
                            val beforeHash = snapshot.screenText.hashCode()
                            val ok = a11y.tapElement(id)
                            delay(350)
                            val afterSnap = a11y.captureScreenSnapshot(null, round)
                            if (!ok || (afterSnap.packageName == snapshot.packageName && afterSnap.screenText.hashCode() == beforeHash && afterSnap.elements.size == snapshot.elements.size)) {
                                a11y.markElementBlocked(id, round + 2)
                                history.add("NO-OP: tap [#$id \"$label\"] hatte keine sichtbare Wirkung (gesperrt für 2 Runden).")
                            } else {
                                history.add("tap [#$id \"$label\"] -> ok")
                            }
                        }
                        "tap_at" -> {
                            val ok = a11y.tapAtNormalized(act.x ?: 0.5, act.y ?: 0.5)
                            history.add("tap_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                        }
                        "type" -> {
                            val id = act.id ?: continue
                            val ok = a11y.typeIntoElement(id, act.text)
                            history.add("type [#$id] \"${act.text.take(28)}\" -> ${if (ok) "ok" else "fail"}")
                        }
                        "scroll" -> { a11y.scrollScreen(act.direction); history.add("scroll ${act.direction}") }
                        "swipe" -> { a11y.swipeNormalized(act.x ?: 0.5, act.y ?: 0.7, act.x2 ?: 0.5, act.y2 ?: 0.25); history.add("swipe") }
                        "back" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); history.add("back") }
                        "home" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); history.add("home") }
                        "recents" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); history.add("recents") }
                        "open_app" -> {
                            val ok = a11y.openAppByName(act.text)
                            history.add("open_app \"${act.text}\" -> ${if (ok) "ok" else "nicht gefunden"}")
                            delay(900)
                        }
                        "wait" -> { delay(1200); history.add("wait") }
                    }
                    delay(380)
                }
                delay(300)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) return
            uiCallback.onHudUpdate(false, round, maxRounds, "", "idle")
            uiCallback.onToast(e.message ?: "Fehler im Agent-Loop.", "error")
        }
    }
}

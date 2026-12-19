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
        fun onHudUpdate(running: Boolean, round: Int, message: String, phase: String)
        fun onResult(text: String, speak: Boolean)
        fun onToast(text: String, type: String)
        fun onAskConfirm(label: String)
        fun onAskContinue(message: String)
    }

    private data class PreviousRunContext(
        val goal: String,
        val summary: String,
        val notes: List<String>
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var currentJob: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null
    private var continueDeferred: CompletableDeferred<Boolean>? = null
    private var lastRunContext: PreviousRunContext? = null

    private val sensitiveRe = Regex(
        "\\b(löschen|delete|remove|kaufen|buy|bestellen|order|bezahlen|pay|anrufen|call)\\b",
        RegexOption.IGNORE_CASE
    )

    fun start(goal: String) = launchGoal(goal, followUp = false)
    fun startFollowUp(followUpGoal: String) = launchGoal(followUpGoal, followUp = true)

    private fun launchGoal(goal: String, followUp: Boolean) {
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
        val prev = if (followUp) lastRunContext else null
        currentJob = scope.launch { runLoop(goal, cfg, prev) }
    }

    fun stop(silent: Boolean = false) {
        currentJob?.cancel(); currentJob = null
        confirmDeferred?.complete(false); confirmDeferred = null
        continueDeferred?.complete(false); continueDeferred = null
        if (!silent) {
            uiCallback.onHudUpdate(false, 0, "", "idle")
            uiCallback.onToast("Gestoppt.", "info")
        }
    }

    fun resolveConfirm(allowed: Boolean) { confirmDeferred?.complete(allowed); confirmDeferred = null }
    fun resolveContinue(wantsMore: Boolean) { continueDeferred?.complete(wantsMore); continueDeferred = null }

    private fun resolveFastPath(goal: String): Pair<String, String>? {
        val g = goal.trim()
        val navRe = Regex("(?:navigier(?:e)?|route|weg|fahr(?:e)?|bring(?:e)?\\s+mich)\\s+(?:mich\\s+)?(?:zu|nach|zum|zur|dorthin|da\\s*hin)\\s*(.*)", RegexOption.IGNORE_CASE)
        navRe.find(g)?.let { m ->
            var dest = m.groupValues[1].trim().trimEnd('.', '!', '?')
            if (dest.isBlank() || Regex("^(dorthin|da\\s*hin|hin)$", RegexOption.IGNORE_CASE).matches(dest)) {
                dest = AuraStorage.getSessionMemory(context).lastOrNull()?.entities?.firstOrNull().orEmpty()
            }
            if (dest.length > 1) {
                return Pair("https://www.google.com/maps/dir/?api=1&destination=${URLEncoder.encode(dest, "UTF-8")}", "Öffne Google Maps Route nach „$dest“.")
            }
        }
        return null
    }

    private suspend fun runLoop(rawGoal: String, cfg: AuraConfig, prevCtx: PreviousRunContext?) {
        val effectiveGoal = if (prevCtx != null) {
            "FOLGEAUFTRAG aufbauend auf vorherigem Auftrag (\"${prevCtx.goal}\" -> Ergebnis: \"${prevCtx.summary}\"): $rawGoal"
        } else rawGoal

        val plan = mutableListOf<String>()
        val successCriteria = mutableListOf<String>()
        val notes = (prevCtx?.notes ?: emptyList()).toMutableList()
        val history = mutableListOf<String>()
        if (prevCtx != null) {
            history.add("KONTEXT: Vorheriger Auftrag war \"${prevCtx.goal}\" (Ergebnis: \"${prevCtx.summary}\"). Führe jetzt den Folgeauftrag direkt weiter.")
        }

        var round = 0
        val hardSafetyCap = 30
        var verifiedOnce = false
        var forceVisionNext = false
        var escalateNext = false
        var lastActionSig = ""
        var stuckStreak = 0
        var prevSnapshot: ScreenSnapshot? = null
        var needAppList = true
        var lastApiCallTs = 0L
        var lastThought = ""

        try {
            if (prevCtx == null) {
                resolveFastPath(rawGoal)?.let { (url, reason) ->
                    val a11y = AuraAccessibilityService.instance
                    if (a11y != null && a11y.openUrlFastPath(url)) {
                        history.add("FAST_PATH -> $url")
                        lastThought = reason
                        uiCallback.onHudUpdate(true, 1, reason, "acting")
                        delay(1400)
                    }
                }
            }

            while (true) {
                round++

                if (stuckStreak >= 3 || round > hardSafetyCap) {
                    val def = CompletableDeferred<Boolean>()
                    continueDeferred = def
                    val promptMsg = if (stuckStreak >= 3) {
                        "Ich komme gerade nicht weiter – trotzdem weitermachen?"
                    } else {
                        "$hardSafetyCap Schritte erreicht – weitermachen?"
                    }
                    uiCallback.onAskContinue(promptMsg)
                    val more = def.await()
                    if (!more) {
                        uiCallback.onHudUpdate(false, 0, "", "idle")
                        uiCallback.onToast("Pausiert.", "info")
                        return
                    }
                    stuckStreak = 0
                    escalateNext = true
                    forceVisionNext = true
                }

                val elapsed = System.currentTimeMillis() - lastApiCallTs
                if (lastApiCallTs > 0 && elapsed < 1100L) delay(1100L - elapsed)

                val a11y = AuraAccessibilityService.instance
                    ?: throw RuntimeException("Bedienungshilfe wurde getrennt.")

                val displayMsg = lastThought.ifBlank { "Ich schaue mir deine Anfrage an…" }
                uiCallback.onHudUpdate(true, round, displayMsg, "thinking")

                val rawSnap = a11y.captureScreenSnapshot(null, round)
                val shouldTakeVision = cfg.visionEnabled && (
                    round == 1 || forceVisionNext || escalateNext || verifiedOnce || rawSnap.elements.size < 6
                )
                forceVisionNext = false
                val snapshot = if (shouldTakeVision) {
                    rawSnap.copy(screenshotBase64 = a11y.takeVisionScreenshotBase64())
                } else rawSnap

                val phase = when {
                    escalateNext -> "escalate"
                    verifiedOnce -> "verifying"
                    round == 1 -> "thinking"
                    else -> "acting"
                }
                escalateNext = false
                lastApiCallTs = System.currentTimeMillis()

                val response = GeminiClient.requestNextStep(
                    ctx = context, cfg = cfg, goal = effectiveGoal, round = round,
                    includeAppList = needAppList, snapshot = snapshot,
                    prevSnapshot = prevSnapshot, plan = plan, successCriteria = successCriteria,
                    notes = notes, history = history, phase = phase
                ) { status -> uiCallback.onHudUpdate(true, round, status, "thinking") }

                needAppList = false
                prevSnapshot = snapshot
                if (plan.isEmpty() && response.plan.isNotEmpty()) plan.addAll(response.plan.take(6))
                if (successCriteria.isEmpty() && response.successCriteria.isNotEmpty()) {
                    successCriteria.addAll(response.successCriteria.take(5))
                }
                if (response.saveNote.isNotBlank()) notes.add(response.saveNote.take(600))
                if (response.thought.isNotBlank()) lastThought = response.thought

                uiCallback.onHudUpdate(true, round, lastThought, "acting")

                if (response.done) {
                    val isDirectAnswer = (round == 1 && prevCtx == null && history.isEmpty() && response.actions.isEmpty())
                    if (!isDirectAnswer && !verifiedOnce) {
                        verifiedOnce = true
                        forceVisionNext = true
                        history.add(
                            "STRENGER VISION-ABSCHLUSS-CHECK: Prüfe den neuen Screenshot kritisch! " +
                            "Sind noch 'Speichern'/'Senden'/'Fertig'-Buttons offen? Stimmt das angezeigte Datum/der Titel? " +
                            "Läuft bei Musik die Wiedergabe wirklich? Falls noch IRGENDETWAS fehlt, setze done:false und erledige den letzten Schritt jetzt!"
                        )
                        delay(450)
                        continue
                    }
                    val msg = response.summary.ifBlank { "Auftrag erledigt." }
                    lastRunContext = PreviousRunContext(rawGoal, msg, notes.toList())
                    AuraStorage.saveSessionMemory(context, rawGoal, msg, snapshot.packageName, response.entities)
                    uiCallback.onHudUpdate(false, round, "", "idle")
                    uiCallback.onResult(msg, cfg.ttsEnabled)
                    return
                }

                if (response.fail) {
                    uiCallback.onHudUpdate(false, round, "", "idle")
                    uiCallback.onToast(response.summary.ifBlank { "Aufgabe konnte nicht abgeschlossen werden." }, "error")
                    return
                }

                val actions = response.actions.take(5)
                val sig = actions.joinToString("|") { "${it.action}:${it.id}:${it.text}" }
                if (actions.isNotEmpty() && sig == lastActionSig) {
                    stuckStreak++
                    history.add("LOOP_HINWEIS: Dieselbe Aktion wurde wiederholt (Versuch $stuckStreak/3). Wähle eine andere Strategie.")
                    escalateNext = true
                    forceVisionNext = true
                } else {
                    lastActionSig = sig
                }

                if (actions.isEmpty()) {
                    uiCallback.onHudUpdate(false, round, "", "idle")
                    uiCallback.onToast("Keine ausführbare Aktion erhalten.", "error")
                    return
                }

                var anyProgress = false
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
                            delay(360)
                            val afterSnap = a11y.captureScreenSnapshot(null, round)
                            val changed = ok && !(afterSnap.packageName == snapshot.packageName &&
                                afterSnap.screenText.hashCode() == beforeHash &&
                                afterSnap.elements.size == snapshot.elements.size)
                            if (!changed) {
                                a11y.markElementBlocked(id, round + 2)
                                history.add("NO-OP: tap [#$id \"$label\"] hatte keine Wirkung (gesperrt für 2 Runden).")
                            } else {
                                anyProgress = true
                                history.add("tap [#$id \"$label\"] -> ok")
                            }
                        }
                        "tap_at" -> {
                            val ok = a11y.tapAtNormalized(act.x ?: 0.5, act.y ?: 0.5)
                            if (ok) anyProgress = true
                            history.add("tap_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                        }
                        "long_press" -> {
                            val id = act.id ?: continue
                            val label = a11y.getElementLabel(id)
                            val ok = a11y.longPressElement(id)
                            if (ok) anyProgress = true
                            history.add("long_press [#$id \"$label\"] -> ${if (ok) "ok" else "fail"}")
                            delay(500)
                        }
                        "long_press_at" -> {
                            val ok = a11y.longPressAtNormalized(act.x ?: 0.5, act.y ?: 0.35)
                            if (ok) anyProgress = true
                            history.add("long_press_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                            delay(500)
                        }
                        "type" -> {
                            val id = act.id ?: continue
                            val ok = a11y.typeIntoElement(id, act.text)
                            if (ok) anyProgress = true
                            history.add("type [#$id] \"${act.text.take(28)}\" -> ${if (ok) "ok" else "fail"}")
                        }
                        "scroll" -> { a11y.scrollScreen(act.direction); anyProgress = true; history.add("scroll ${act.direction}") }
                        "swipe" -> { a11y.swipeNormalized(act.x ?: 0.5, act.y ?: 0.7, act.x2 ?: 0.5, act.y2 ?: 0.25); anyProgress = true; history.add("swipe") }
                        "back" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); anyProgress = true; history.add("back") }
                        "home" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); anyProgress = true; history.add("home") }
                        "recents" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); anyProgress = true; history.add("recents") }
                        "open_app" -> {
                            val ok = a11y.openAppByName(act.text)
                            if (ok) anyProgress = true else needAppList = true
                            history.add("open_app \"${act.text}\" -> ${if (ok) "ok" else "nicht gefunden"}")
                            delay(1000)
                        }
                        "wait" -> { delay(1200); history.add("wait") }
                    }
                    delay(350)
                }

                if (anyProgress) {
                    stuckStreak = 0
                } else {
                    stuckStreak++
                    forceVisionNext = true
                }
                delay(280)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) return
            uiCallback.onHudUpdate(false, round, "", "idle")
            uiCallback.onToast(e.message ?: "Fehler im Agent-Loop.", "error")
        }
    }
}

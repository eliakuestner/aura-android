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

class AuraAgentEngine(
    private val context: Context,
    private val uiCallback: UiCallback
) {
    interface UiCallback {
        fun onHudUpdate(running: Boolean, round: Int, message: String, phase: String, preferTop: Boolean)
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

    private val completionButtonRe = Regex(
        "\\b(senden|send|posten|post|veröffentlichen|speichern|save|fertig|erstellen|create|abspielen|play|zufallswiedergabe|shuffle|bestätigen|confirm)\\b",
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
            uiCallback.onHudUpdate(false, 0, "", "idle", false)
            uiCallback.onToast("Gestoppt.", "info")
        }
    }

    fun resolveConfirm(allowed: Boolean) { confirmDeferred?.complete(allowed); confirmDeferred = null }
    fun resolveContinue(wantsMore: Boolean) { continueDeferred?.complete(wantsMore); continueDeferred = null }

    private fun shouldPlacePillAtTop(snapshot: ScreenSnapshot): Boolean {
        if (snapshot.keyboardOpen) return true
        return snapshot.elements.any { it.editable && it.centerYNorm > 0.60 }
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
        var completionGuardRejects = 0
        var lastActionWasUnsentType = false
        var forceVisionNext = false
        var escalateNext = false
        var lastActionSig = ""
        var stuckStreak = 0
        var prevSnapshot: ScreenSnapshot? = null
        var lastApiCallTs = 0L
        var lastThought = ""
        var finishedCleanly = false

        try {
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
                        finishedCleanly = true
                        uiCallback.onHudUpdate(false, 0, "", "idle", false)
                        uiCallback.onToast("Pausiert.", "info")
                        return
                    }
                    stuckStreak = 0
                    escalateNext = true
                    forceVisionNext = true
                }

                val elapsed = System.currentTimeMillis() - lastApiCallTs
                if (lastApiCallTs > 0 && elapsed < 900L) delay(900L - elapsed)

                val a11y = AuraAccessibilityService.instance
                    ?: throw RuntimeException("Bedienungshilfe wurde getrennt.")

                val rawSnap = a11y.captureScreenSnapshot(null, round)
                val preferTop = shouldPlacePillAtTop(rawSnap)
                val displayMsg = lastThought.ifBlank { "Ich schaue mir deine Anfrage an…" }
                uiCallback.onHudUpdate(true, round, displayMsg, "thinking", preferTop)

                val shouldTakeVision = cfg.visionEnabled && (
                    round == 1 || forceVisionNext || escalateNext || completionGuardRejects > 0 || rawSnap.elements.size < 6
                )
                forceVisionNext = false
                val snapshot = if (shouldTakeVision) {
                    rawSnap.copy(screenshotBase64 = a11y.takeVisionScreenshotBase64())
                } else rawSnap

                val phase = when {
                    escalateNext -> "escalate"
                    completionGuardRejects > 0 -> "verifying"
                    round == 1 -> "thinking"
                    else -> "acting"
                }
                escalateNext = false
                lastApiCallTs = System.currentTimeMillis()

                val response = GeminiClient.requestNextStep(
                    ctx = context, cfg = cfg, goal = effectiveGoal, round = round,
                    snapshot = snapshot, prevSnapshot = prevSnapshot,
                    plan = plan, successCriteria = successCriteria,
                    notes = notes, history = history, phase = phase
                ) { status -> uiCallback.onHudUpdate(true, round, status, "thinking", preferTop) }

                prevSnapshot = snapshot
                if (plan.isEmpty() && response.plan.isNotEmpty()) plan.addAll(response.plan.take(6))
                if (successCriteria.isEmpty() && response.successCriteria.isNotEmpty()) {
                    successCriteria.addAll(response.successCriteria.take(5))
                }
                if (response.saveNote.isNotBlank()) notes.add(response.saveNote.take(600))
                if (response.thought.isNotBlank()) lastThought = response.thought

                uiCallback.onHudUpdate(true, round, lastThought, "acting", preferTop)

                if (response.done) {
                    val isDirectAnswer = (round == 1 && prevCtx == null && history.isEmpty() && response.actions.isEmpty())
                    if (!isDirectAnswer && completionGuardRejects < 2) {
                        val freshSnap = a11y.captureScreenSnapshot(null, round)
                        val openCompletionBtns = freshSnap.elements.filter {
                            !it.blocked && completionButtonRe.containsMatchIn(it.label)
                        }
                        if (lastActionWasUnsentType || openCompletionBtns.isNotEmpty() || completionGuardRejects == 0) {
                            completionGuardRejects++
                            forceVisionNext = true
                            val btnList = openCompletionBtns.take(4).joinToString(", ") { "[#${it.id} \"${it.label}\"]" }
                            val guardReason = buildString {
                                append("HARTER SYSTEM-CHECK (done:true vorerst abgelehnt): ")
                                if (lastActionWasUnsentType) append("Deine letzte Aktion war 'type' ohne Abschicken! ")
                                if (btnList.isNotBlank()) {
                                    append("Auf dem Bildschirm sind noch offene Abschluss-Buttons sichtbar: $btnList. ")
                                    append("Tippe JETZT den passenden Button (z.B. Posten/Senden/Speichern/Abspielen) an, falls der letzte Schritt noch fehlt! ")
                                } else {
                                    append("Prüfe am Screenshot, ob wirklich ALLE Kriterien (Datum, Speichern, Senden, Wiedergabe) erledigt sind. ")
                                }
                                append("Erst wenn wirklich nichts mehr offen ist, antworte erneut mit done:true.")
                            }
                            history.add(guardReason)
                            delay(420)
                            continue
                        }
                    }

                    val msg = response.summary.ifBlank { "Auftrag erledigt." }
                    lastRunContext = PreviousRunContext(rawGoal, msg, notes.toList())
                    AuraStorage.saveSessionMemory(context, rawGoal, msg, snapshot.packageName, response.entities)
                    finishedCleanly = true
                    uiCallback.onHudUpdate(false, round, "", "idle", false)
                    uiCallback.onResult(msg, cfg.ttsEnabled)
                    return
                }

                if (response.fail) {
                    finishedCleanly = true
                    uiCallback.onHudUpdate(false, round, "", "idle", false)
                    uiCallback.onToast(response.summary.ifBlank { "Aufgabe konnte nicht abgeschlossen werden." }, "error")
                    return
                }

                val actions = response.actions.take(5)
                val sig = actions.joinToString("|") { "${it.action}:${it.id}:${it.text}:${it.query}:${it.contact}" }
                if (actions.isNotEmpty() && sig == lastActionSig) {
                    stuckStreak++
                    history.add("LOOP_HINWEIS: Dieselbe Aktion wurde wiederholt (Versuch $stuckStreak/3). Wähle eine andere Strategie.")
                    escalateNext = true
                    forceVisionNext = true
                } else {
                    lastActionSig = sig
                }

                if (actions.isEmpty()) {
                    finishedCleanly = true
                    uiCallback.onHudUpdate(false, round, "", "idle", false)
                    uiCallback.onToast("Keine ausführbare Aktion erhalten.", "error")
                    return
                }

                var anyProgress = false
                for (act in actions) {
                    // --- STAGE 1: NATIVE ANDROID TOOL CATALOG ---
                    val toolRes: ToolExecutionResult? = when (act.action) {
                        "open_app" -> AndroidTools.openApp(context, act.text.ifBlank { act.query })
                        "send_whatsapp" -> AndroidTools.sendWhatsApp(context, act.contact, act.text)
                        "create_calendar_event" -> AndroidTools.createCalendarEvent(
                            context, act.title.ifBlank { act.text }, act.date, act.time, act.durationMin, act.location, act.allDay
                        )
                        "play_music" -> AndroidTools.playMusic(context, act.query.ifBlank { act.text })
                        "open_youtube" -> AndroidTools.openYouTube(context, act.query.ifBlank { act.text })
                        "compose_email" -> AndroidTools.composeEmail(context, act.to.ifBlank { act.contact }, act.subject, act.body.ifBlank { act.text })
                        "set_alarm" -> AndroidTools.setAlarm(context, act.hour, act.minute, act.text.ifBlank { act.title })
                        "set_timer" -> AndroidTools.setTimer(context, act.seconds, act.text.ifBlank { act.title })
                        "navigate_maps" -> AndroidTools.navigateMaps(context, act.destination.ifBlank { act.query }.ifBlank { act.text })
                        "search_web" -> AndroidTools.searchWeb(context, act.query.ifBlank { act.text })
                        else -> null
                    }

                    if (toolRes != null) {
                        history.add(toolRes.log)
                        if (toolRes.askUserDirectly != null) {
                            lastRunContext = PreviousRunContext(rawGoal, toolRes.askUserDirectly, notes.toList())
                            finishedCleanly = true
                            uiCallback.onHudUpdate(false, round, "", "idle", false)
                            uiCallback.onResult(toolRes.askUserDirectly, cfg.ttsEnabled)
                            return
                        }
                        if (toolRes.success) {
                            anyProgress = true
                            lastActionWasUnsentType = false
                            forceVisionNext = true
                        }
                        delay(toolRes.delayAfterMs)
                        continue
                    }

                    // --- STAGE 3: VISUAL ACCESSIBILITY FALLBACK ---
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
                                lastActionWasUnsentType = false
                                history.add("tap [#$id \"$label\"] -> ok")
                            }
                        }
                        "tap_at" -> {
                            val ok = a11y.tapAtNormalized(act.x ?: 0.5, act.y ?: 0.5)
                            if (ok) { anyProgress = true; lastActionWasUnsentType = false }
                            history.add("tap_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                        }
                        "long_press" -> {
                            val id = act.id ?: continue
                            val label = a11y.getElementLabel(id)
                            val ok = a11y.longPressElement(id)
                            if (ok) { anyProgress = true; lastActionWasUnsentType = false }
                            history.add("long_press [#$id \"$label\"] -> ${if (ok) "ok" else "fail"}")
                            delay(500)
                        }
                        "long_press_at" -> {
                            val ok = a11y.longPressAtNormalized(act.x ?: 0.5, act.y ?: 0.35)
                            if (ok) { anyProgress = true; lastActionWasUnsentType = false }
                            history.add("long_press_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                            delay(500)
                        }
                        "type" -> {
                            val id = act.id ?: continue
                            val (typedOk, submittedOk) = a11y.typeIntoElement(id, act.text, act.submit)
                            if (typedOk) anyProgress = true
                            lastActionWasUnsentType = typedOk && !submittedOk
                            val subNote = if (submittedOk) " + IME_ENTER ok" else ""
                            history.add("type [#$id] \"${act.text.take(28)}\" -> ${if (typedOk) "ok$subNote" else "fail"}")
                        }
                        "scroll" -> { a11y.scrollScreen(act.direction); anyProgress = true; history.add("scroll ${act.direction}") }
                        "swipe" -> { a11y.swipeNormalized(act.x ?: 0.5, act.y ?: 0.7, act.x2 ?: 0.5, act.y2 ?: 0.25); anyProgress = true; history.add("swipe") }
                        "back" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); anyProgress = true; history.add("back") }
                        "home" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); anyProgress = true; history.add("home") }
                        "recents" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); anyProgress = true; history.add("recents") }
                        "wait" -> { delay(1200); history.add("wait") }
                    }
                    delay(320)
                }

                if (anyProgress) {
                    stuckStreak = 0
                } else {
                    stuckStreak++
                    forceVisionNext = true
                }
                delay(240)
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) return
            finishedCleanly = true
            uiCallback.onHudUpdate(false, round, "", "idle", false)
            uiCallback.onToast(e.message ?: "Fehler im Agent-Loop.", "error")
        } finally {
            // Absolute guarantee: never leave the purple Thinking overlay stuck on screen!
            if (!finishedCleanly) {
                uiCallback.onHudUpdate(false, round, "", "idle", false)
            }
        }
    }
}

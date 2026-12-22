package de.aura.agent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class AuraAgentEngine(
    private val context: Context,
    private val uiCallback: UiCallback
) {
    interface UiCallback {
        fun onHudUpdate(running: Boolean, round: Int, message: String, phase: String, preferTop: Boolean)
        fun onPauseStateChanged(paused: Boolean, message: String)
        fun onAskUser(question: String)
        fun onHandover(message: String)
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
    private val gateLock = Any()
    private val pendingInterjections = ArrayDeque<String>()

    private var currentJob: Job? = null
    private var confirmDeferred: CompletableDeferred<Boolean>? = null
    private var continueDeferred: CompletableDeferred<Boolean>? = null
    private var pauseDeferred: CompletableDeferred<Boolean>? = null
    private var askUserDeferred: CompletableDeferred<String?>? = null
    private var lastRunContext: PreviousRunContext? = null

    @Volatile
    var isPaused: Boolean = false
        private set

    private val sensitiveRe = Regex(
        "\\b(löschen|delete|remove|kaufen|buy|bestellen|order|bezahlen|pay|anrufen|call|reservier\\w*|buch(?:en|t|e)?|book|reserve)\\b",
        RegexOption.IGNORE_CASE
    )

    private val completionButtonRe = Regex(
        "\\b(senden|send|posten|post|veröffentlichen|speichern|save|fertig|erstellen|create|bestätigen|confirm)\\b",
        RegexOption.IGNORE_CASE
    )
    private val mediaButtonRe = Regex(
        "\\b(abspielen|play|zufallswiedergabe|shuffle)\\b",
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
        currentJob = scope.launch { runLoop(goal, cfg, prev, followUp) }
    }

    fun pause() {
        if (currentJob?.isActive != true) return
        synchronized(gateLock) {
            isPaused = true
            if (pauseDeferred == null || pauseDeferred?.isCompleted == true) {
                pauseDeferred = CompletableDeferred()
            }
        }
        uiCallback.onPauseStateChanged(true, "Pausiert – gib einen Zwischenruf ein oder tippe ▶")
    }

    fun resume() {
        val def: CompletableDeferred<Boolean>?
        synchronized(gateLock) {
            isPaused = false
            def = pauseDeferred
            pauseDeferred = null
        }
        def?.complete(true)
        uiCallback.onPauseStateChanged(false, "Läuft weiter…")
    }

    fun togglePause() {
        if (isPaused) resume() else pause()
    }

    fun injectInterjectionAndResume(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) {
            resume()
            return
        }
        val def: CompletableDeferred<Boolean>?
        synchronized(gateLock) {
            pendingInterjections.addLast(clean)
            isPaused = false
            def = pauseDeferred
            pauseDeferred = null
        }
        def?.complete(true)
        uiCallback.onPauseStateChanged(false, "Zwischenruf: $clean")
    }

    fun stop(silent: Boolean = false) {
        val pDef: CompletableDeferred<Boolean>?
        synchronized(gateLock) {
            isPaused = false
            pendingInterjections.clear()
            pDef = pauseDeferred
            pauseDeferred = null
        }
        pDef?.complete(false)
        askUserDeferred?.complete(null); askUserDeferred = null
        confirmDeferred?.complete(false); confirmDeferred = null
        continueDeferred?.complete(false); continueDeferred = null
        currentJob?.cancel(); currentJob = null
        if (!silent) {
            AuraDebugLogger.finishRun(context, "Gestoppt", "Vom Nutzer über Stopp-Button abgebrochen.")
            uiCallback.onPauseStateChanged(false, "")
            uiCallback.onHudUpdate(false, 0, "", "idle", false)
            uiCallback.onToast("Gestoppt.", "info")
        }
    }

    fun resolveConfirm(allowed: Boolean) { confirmDeferred?.complete(allowed); confirmDeferred = null }
    fun resolveContinue(wantsMore: Boolean) { continueDeferred?.complete(wantsMore); continueDeferred = null }
    fun resolveAskUser(answer: String?) { askUserDeferred?.complete(answer); askUserDeferred = null }

    private fun shouldPlacePillAtTop(snapshot: ScreenSnapshot): Boolean {
        if (snapshot.keyboardOpen) return true
        return snapshot.elements.any { it.editable && it.centerYNorm > 0.60 }
    }

    // Thread-safe pause gate + interjection drainer. Returns true if at least one interjection was drained.
    private suspend fun waitIfPausedOrDrainInterjections(
        history: MutableList<String>,
        recentSigs: MutableList<String>,
        round: Int
    ): Boolean {
        val waitDef: CompletableDeferred<Boolean>? = synchronized(gateLock) {
            if (isPaused) {
                val existing = pauseDeferred
                if (existing == null || existing.isCompleted) {
                    val created = CompletableDeferred<Boolean>()
                    pauseDeferred = created
                    created
                } else {
                    existing
                }
            } else null
        }
        if (waitDef != null) {
            AuraDebugLogger.log(context, "PAUSE", "Pausiert (Runde $round) – warte auf ▶ oder Zwischenruf.")
            uiCallback.onPauseStateChanged(true, "Pausiert – gib einen Zwischenruf ein oder tippe ▶")
            val shouldContinue = waitDef.await()
            if (!shouldContinue) throw CancellationException("Gestoppt während Pause")
            uiCallback.onPauseStateChanged(false, "Läuft weiter…")
        }

        val drained = mutableListOf<String>()
        synchronized(gateLock) {
            while (pendingInterjections.isNotEmpty()) {
                drained.add(pendingInterjections.removeFirst())
            }
        }
        if (drained.isEmpty()) return false

        for (msg in drained) {
            AuraDebugLogger.log(context, "ZWISCHENRUF", msg)
            history.add("WICHTIGER ZWISCHENRUF DES NUTZERS (SOFORT BEACHTEN & PLAN ANPASSEN): \"$msg\"")
        }
        recentSigs.clear()
        return true
    }

    // 5% coordinate quantization: (norm * 20).roundToInt() * 5 -> buckets 0, 5, 10, ..., 100
    private fun quantize5Pct(v: Double?): Int? {
        if (v == null || v.isNaN()) return null
        val norm = if (v in 1.0001..1000.0) v / 1000.0 else v
        return (norm.coerceIn(0.0, 1.0) * 20.0).roundToInt() * 5
    }

    private fun buildNormalizedSig(actions: List<AgentAction>, snapshot: ScreenSnapshot): String {
        return actions.joinToString("|") { act ->
            val elem = act.id?.let { id -> snapshot.elements.firstOrNull { it.id == id } }
            when (act.action) {
                "tap", "tap_at" -> {
                    val qx = quantize5Pct(act.x ?: elem?.centerXNorm)
                    val qy = quantize5Pct(act.y ?: elem?.centerYNorm)
                    val lbl = (elem?.label ?: act.text).trim().lowercase().take(24)
                    if (qx != null && qy != null) "tap@$qx,$qy"
                    else "tap:$lbl"
                }
                "long_press", "long_press_at" -> {
                    val qx = quantize5Pct(act.x ?: elem?.centerXNorm)
                    val qy = quantize5Pct(act.y ?: elem?.centerYNorm)
                    val lbl = (elem?.label ?: act.text).trim().lowercase().take(24)
                    if (qx != null && qy != null) "long@$qx,$qy"
                    else "long:$lbl"
                }
                "swipe" -> "swipe@${quantize5Pct(act.x)},${quantize5Pct(act.y)}->${quantize5Pct(act.x2)},${quantize5Pct(act.y2)}"
                "type" -> "type:${(elem?.label ?: act.id?.toString() ?: "").lowercase().take(18)}:${act.text.trim().lowercase().take(24)}"
                else -> "${act.action}:${act.text.trim().lowercase().take(24)}:${act.query.trim().lowercase().take(24)}:${act.contact.trim().lowercase().take(18)}"
            }
        }
    }

    private suspend fun runLoop(rawGoal: String, initialCfg: AuraConfig, prevCtx: PreviousRunContext?, isFollowUp: Boolean) {
        AuraDebugLogger.startRun(context, rawGoal, isFollowUp = isFollowUp)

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
        var justCopiedToClipboard = false
        var forceVisionNext = false
        var escalateNext = false
        val recentSigs = mutableListOf<String>()
        var calendarFormOpened = false
        var stuckStreak = 0
        var lastFailureReason = ""
        var prevSnapshot: ScreenSnapshot? = null
        var lastApiCallTs = 0L
        var lastThought = ""
        var finishedCleanly = false

        try {
            while (true) {
                round++

                // PAUSE GATE #1: Before every round
                if (waitIfPausedOrDrainInterjections(history, recentSigs, round)) {
                    stuckStreak = 0
                    forceVisionNext = true
                    completionGuardRejects = 0
                }

                if (stuckStreak >= 3 || round > hardSafetyCap) {
                    val def = CompletableDeferred<Boolean>()
                    continueDeferred = def
                    val promptMsg = when {
                        stuckStreak >= 3 && lastFailureReason.isNotBlank() -> "$lastFailureReason – weitermachen?"
                        stuckStreak >= 3 -> "Keine Veränderung nach 3 Versuchen – weitermachen?"
                        else -> "$hardSafetyCap Schritte erreicht – weitermachen?"
                    }
                    AuraDebugLogger.log(context, "STUCK", "Pausiert bei Runde $round: $promptMsg")
                    uiCallback.onAskContinue(promptMsg)
                    val more = def.await()
                    if (!more) {
                        finishedCleanly = true
                        AuraDebugLogger.finishRun(context, "Pausiert", promptMsg)
                        uiCallback.onHudUpdate(false, 0, "", "idle", false)
                        uiCallback.onToast("Pausiert.", "info")
                        return
                    }
                    AuraDebugLogger.log(context, "STUCK", "Nutzer hat 'Weiter' gewählt -> Eskalation aktiv.")
                    stuckStreak = 0
                    escalateNext = true
                    forceVisionNext = true
                }

                val elapsed = System.currentTimeMillis() - lastApiCallTs
                if (lastApiCallTs > 0 && elapsed < 900L) delay(900L - elapsed)

                val a11y = AuraAccessibilityService.instance
                    ?: throw RuntimeException("Bedienungshilfe wurde getrennt.")

                val liveCfg = AuraStorage.loadConfig(context)
                val rawSnap = a11y.captureScreenSnapshot(null, round)
                val preferTop = shouldPlacePillAtTop(rawSnap)
                val displayMsg = lastThought.ifBlank { "Ich schaue mir deine Anfrage an…" }
                uiCallback.onHudUpdate(true, round, displayMsg, "thinking", preferTop)

                val shouldTakeVision = liveCfg.visionEnabled && (
                    round == 1 || forceVisionNext || escalateNext || rawSnap.elements.size < 6
                )
                forceVisionNext = false
                val screenshot = if (shouldTakeVision) a11y.takeVisionScreenshotBase64() else null
                val snapshot = rawSnap.copy(screenshotBase64 = screenshot)

                AuraDebugLogger.log(
                    context,
                    "R$round",
                    "App=${snapshot.packageName} | Elemente=${snapshot.elements.size} | KB=${snapshot.keyboardOpen} | Media=${if (snapshot.mediaActive) "PLAY" else "PAUSE"} | Vision=${screenshot != null}"
                )

                val phase = when {
                    escalateNext -> "escalate"
                    completionGuardRejects > 0 -> "verifying"
                    round == 1 -> "thinking"
                    else -> "acting"
                }
                escalateNext = false
                lastApiCallTs = System.currentTimeMillis()

                val response = GeminiClient.requestNextStep(
                    ctx = context, cfg = liveCfg, goal = effectiveGoal, round = round,
                    snapshot = snapshot, prevSnapshot = prevSnapshot,
                    plan = plan, successCriteria = successCriteria,
                    notes = notes, history = history, phase = phase
                ) { debugStatus, uiStatus ->
                    AuraDebugLogger.log(context, "API", debugStatus)
                    uiCallback.onHudUpdate(true, round, uiStatus, "thinking", preferTop)
                }

                // PAUSE GATE #2: Directly after Gemini response (if paused during thinking -> interjection triggers immediate replan!)
                if (waitIfPausedOrDrainInterjections(history, recentSigs, round)) {
                    stuckStreak = 0
                    forceVisionNext = true
                    completionGuardRejects = 0
                    continue
                }

                prevSnapshot = snapshot
                if (plan.isEmpty() && response.plan.isNotEmpty()) plan.addAll(response.plan.take(6))
                if (successCriteria.isEmpty() && response.successCriteria.isNotEmpty()) {
                    successCriteria.addAll(response.successCriteria.take(5))
                }
                if (response.saveNote.isNotBlank()) notes.add(response.saveNote.take(600))
                if (response.thought.isNotBlank()) lastThought = response.thought

                AuraDebugLogger.log(
                    context,
                    "AI",
                    "[${response.usedModel}] Gedanke: \"${response.thought}\" | done=${response.done} | fail=${response.fail} | Aktionen=${response.actions.size}"
                )
                uiCallback.onHudUpdate(true, round, lastThought, "acting", preferTop)

                if (response.fail) {
                    val msg = response.summary.ifBlank { "Aufgabe konnte nicht abgeschlossen werden." }
                    finishedCleanly = true
                    AuraDebugLogger.finishRun(context, "Fehler", msg)
                    uiCallback.onHudUpdate(false, round, "", "idle", false)
                    uiCallback.onToast(msg, "error")
                    return
                }

                val actions = response.actions.take(5)

                if (actions.isNotEmpty()) {
                    val sig = buildNormalizedSig(actions, snapshot)
                    val isDirectRepeat = recentSigs.lastOrNull() == sig
                    val isPingPong = recentSigs.size >= 2 && recentSigs[recentSigs.size - 2] == sig
                    val repeatCountInWindow = recentSigs.takeLast(6).count { it == sig }
                    if (isDirectRepeat || isPingPong || repeatCountInWindow >= 2) {
                        stuckStreak++
                        lastFailureReason = if (isPingPong) "Ping-Pong-Schleife erkannt" else "Aktion wiederholt sich ohne Fortschritt"
                        AuraDebugLogger.log(context, "LOOP", "${if (isPingPong) "Ping-Pong" else "Wiederholung"} ($stuckStreak/3): $sig")
                        history.add("LOOP_HINWEIS: Diese Aktion/Schleife wiederholt sich (Versuch $stuckStreak/3, Signatur: $sig). Nutze NICHT nochmal dieselbe Aktion, sondern eine andere Strategie oder antworte direkt!")
                        escalateNext = true
                        forceVisionNext = true
                    }
                    recentSigs.add(sig)
                    if (recentSigs.size > 10) recentSigs.removeAt(0)

                    var anyProgress = false
                    var anyActionFailed = false
                    var anyToolNeedsFollowUp = false
                    var interruptedByInterjection = false
                    val onlyPassiveActions = actions.all { it.action == "scroll" || it.action == "wait" }

                    for (act in actions) {
                        // PAUSE GATE #3: Between individual actions in a batch
                        if (waitIfPausedOrDrainInterjections(history, recentSigs, round)) {
                            stuckStreak = 0
                            forceVisionNext = true
                            completionGuardRejects = 0
                            interruptedByInterjection = true
                            break
                        }

                        // --- HUMAN-IN-THE-LOOP & PERSISTENT PREFERENCE TOOLS ---
                        if (act.action == "ask_user") {
                            val question = act.text.ifBlank { response.summary.ifBlank { "Kannst du das kurz präzisieren?" } }
                            AuraDebugLogger.log(context, "HITL", "ask_user: \"$question\"")
                            val def = CompletableDeferred<String?>()
                            askUserDeferred = def
                            uiCallback.onAskUser(question)
                            val answer = def.await()?.trim()
                            askUserDeferred = null
                            if (answer.isNullOrBlank()) {
                                finishedCleanly = true
                                AuraDebugLogger.finishRun(context, "Gestoppt", "Rückfrage abgebrochen: $question")
                                uiCallback.onPauseStateChanged(false, "")
                                uiCallback.onHudUpdate(false, round, "", "idle", false)
                                uiCallback.onToast("Abgebrochen.", "info")
                                return
                            }
                            AuraDebugLogger.log(context, "HITL", "Nutzer-Antwort: \"$answer\"")
                            history.add("NUTZER-ANTWORT auf Rückfrage: \"$answer\"")
                            recentSigs.clear()
                            stuckStreak = 0
                            forceVisionNext = true
                            anyProgress = true
                            interruptedByInterjection = true
                            break
                        }

                        if (act.action == "handover") {
                            val handoverMsg = act.text.ifBlank { "Bitte logge dich kurz ein / löse das Captcha und tippe dann auf Weiter." }
                            AuraDebugLogger.log(context, "HITL", "handover: \"$handoverMsg\"")
                            val def = CompletableDeferred<Boolean>()
                            continueDeferred = def
                            uiCallback.onHandover(handoverMsg)
                            val wantsContinue = def.await()
                            if (!wantsContinue) {
                                finishedCleanly = true
                                AuraDebugLogger.finishRun(context, "Pausiert", "Übergabe abgebrochen: $handoverMsg")
                                uiCallback.onHudUpdate(false, round, "", "idle", false)
                                uiCallback.onToast("Abgebrochen.", "info")
                                return
                            }
                            AuraDebugLogger.log(context, "HITL", "Handover erledigt -> Weiter mit Vision.")
                            history.add("HANDOVER ERLEDIGT: Der Nutzer hat den manuellen Schritt (\"$handoverMsg\") abgeschlossen. Prüfe den neuen Bildschirm und fahre fort.")
                            recentSigs.clear()
                            stuckStreak = 0
                            forceVisionNext = true
                            anyProgress = true
                            interruptedByInterjection = true
                            break
                        }

                        if (act.action == "remember_preference") {
                            val prefText = act.text.ifBlank { act.query }.trim()
                            val saved = AuraStorage.prependUserPreference(context, prefText)
                            AuraDebugLogger.log(context, "PREF", if (saved) "Gespeichert: \"$prefText\"" else "Übersprungen (leer/Duplikat): \"$prefText\"")
                            history.add(if (saved) "remember_preference -> gespeichert: \"$prefText\"" else "remember_preference -> bereits vorhanden/übersprungen")
                            anyProgress = true
                            continue
                        }

                        // --- STAGE 1: NATIVE ANDROID TOOL CATALOG ---
                        val toolRes: ToolExecutionResult? = when (act.action) {
                            "open_app" -> AndroidTools.openApp(context, act.text.ifBlank { act.query })
                            "send_whatsapp" -> {
                                if (justCopiedToClipboard) delay(350)
                                val r = AndroidTools.sendWhatsApp(context, act.contact, act.text, autoAppendClipboard = justCopiedToClipboard)
                                if (r.success) justCopiedToClipboard = false
                                r
                            }
                            "create_calendar_event" -> {
                                calendarFormOpened = true
                                AndroidTools.createCalendarEvent(
                                    context, act.title.ifBlank { act.text }, act.date, act.time, act.durationMin, act.location, act.allDay
                                )
                            }
                            "play_music" -> AndroidTools.playMusic(context, act.query.ifBlank { act.text })
                            "open_youtube" -> AndroidTools.openYouTube(context, act.query.ifBlank { act.text })
                            "compose_email" -> AndroidTools.composeEmail(context, act.to.ifBlank { act.contact }, act.subject, act.body.ifBlank { act.text })
                            "set_alarm" -> AndroidTools.setAlarm(context, act.hour, act.minute, act.text.ifBlank { act.title })
                            "set_timer" -> AndroidTools.setTimer(context, act.seconds, act.text.ifBlank { act.title })
                            "open_wifi_settings" -> AndroidTools.openWifiSettings(context)
                            "open_bluetooth_settings" -> AndroidTools.openBluetoothSettings(context)
                            "navigate_maps" -> AndroidTools.navigateMaps(context, act.destination.ifBlank { act.query }.ifBlank { act.text })
                            "search_web" -> AndroidTools.searchWeb(context, act.query.ifBlank { act.text })
                            else -> null
                        }

                        if (toolRes != null) {
                            AuraDebugLogger.log(context, "TOOL", toolRes.log)
                            history.add(toolRes.log)
                            if (toolRes.askUserDirectly != null) {
                                lastRunContext = PreviousRunContext(rawGoal, toolRes.askUserDirectly, notes.toList())
                                finishedCleanly = true
                                AuraDebugLogger.finishRun(context, "Rückfrage", toolRes.askUserDirectly)
                                uiCallback.onHudUpdate(false, round, "", "idle", false)
                                uiCallback.onResult(toolRes.askUserDirectly, liveCfg.ttsEnabled)
                                return
                            }
                            if (toolRes.success) {
                                anyProgress = true
                                lastActionWasUnsentType = false
                                forceVisionNext = true
                                if (toolRes.needsFollowUpClick) anyToolNeedsFollowUp = true
                            } else {
                                anyActionFailed = true
                                lastFailureReason = "Tool '${act.action}' fehlgeschlagen"
                            }
                            delay(toolRes.delayAfterMs)
                            continue
                        }

                        // --- STAGE 3: VISUAL ACCESSIBILITY FALLBACK ---
                        when (act.action) {
                            "open_quick_settings" -> {
                                val ok = a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                                if (ok) { anyProgress = true; forceVisionNext = true }
                                else anyActionFailed = true
                                AuraDebugLogger.log(context, "SYS", "quick_settings -> $ok")
                                history.add("open_quick_settings -> ${if (ok) "ok" else "fail"}")
                                delay(700)
                            }
                            "tap" -> {
                                val resolvedId = act.id ?: act.text.takeIf { it.isNotBlank() }?.let { a11y.findElementIdByLabel(it) }
                                if (resolvedId != null) {
                                    val label = a11y.getElementLabel(resolvedId)
                                    if (liveCfg.safetyGuard && sensitiveRe.containsMatchIn(label)) {
                                        val def = CompletableDeferred<Boolean>()
                                        confirmDeferred = def
                                        uiCallback.onAskConfirm(label)
                                        if (!def.await()) { stop(silent = false); return }
                                    }
                                    val isCopyBtn = label.contains("kopieren", ignoreCase = true) || label.contains("copy", ignoreCase = true)
                                    val beforeHash = snapshot.screenText.hashCode()
                                    val ok = a11y.tapElement(resolvedId)
                                    delay(380)
                                    if (isCopyBtn && ok) {
                                        justCopiedToClipboard = true
                                        anyProgress = true
                                        AuraDebugLogger.log(context, "TAP", "OK [#$resolvedId \"$label\"] (Clipboard gemerkt)")
                                        history.add("tap [#$resolvedId \"$label\"] -> ok (Link in Zwischenablage)")
                                    } else {
                                        val afterSnap = a11y.captureScreenSnapshot(null, round)
                                        val changed = ok && !(afterSnap.packageName == snapshot.packageName &&
                                            afterSnap.screenText.hashCode() == beforeHash &&
                                            afterSnap.elements.size == snapshot.elements.size)
                                        if (!changed) {
                                            anyActionFailed = true
                                            a11y.markElementBlocked(resolvedId, round + 2)
                                            lastFailureReason = "Klick auf \"$label\" hatte keine Wirkung"
                                            AuraDebugLogger.log(context, "TAP", "NO-OP [#$resolvedId \"$label\"] (ok=$ok)")
                                            history.add("NO-OP: tap [#$resolvedId \"$label\"] hatte keine Wirkung (gesperrt für 2 Runden).")
                                        } else {
                                            anyProgress = true
                                            lastActionWasUnsentType = false
                                            AuraDebugLogger.log(context, "TAP", "OK [#$resolvedId \"$label\"]")
                                            history.add("tap [#$resolvedId \"$label\"] -> ok")
                                        }
                                    }
                                } else if (act.x != null && act.y != null) {
                                    val ok = a11y.tapAtNormalized(act.x, act.y)
                                    if (ok) { anyProgress = true; lastActionWasUnsentType = false; forceVisionNext = true }
                                    else anyActionFailed = true
                                    if (calendarFormOpened && ok) {
                                        calendarFormOpened = false
                                        history.add("HINWEIS: Nach Speichern-Klick schließt sich der Kalender automatisch -> Termin prüfen, NICHT neu anlegen!")
                                    }
                                    AuraDebugLogger.log(context, "TAP_FALLBACK", "id=null -> tap_at (${act.x}, ${act.y}) -> $ok")
                                    history.add("tap_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                                } else {
                                    anyActionFailed = true
                                    lastFailureReason = "Element \"${act.text.ifBlank { "?" }}\" nicht auf dem Bildschirm gefunden"
                                    AuraDebugLogger.log(context, "TAP", "FEHLER: id=null, text=\"${act.text}\", keine Koordinaten!")
                                    history.add("FEHLER: tap ohne gültige id/Koordinaten (text=\"${act.text}\"). Nutze eine existierende Element-ID oder tap_at!")
                                }
                            }
                            "tap_at" -> {
                                val tx = act.x ?: 0.5
                                val ty = act.y ?: 0.5
                                val isWhatsAppBottomRight = snapshot.packageName == "com.whatsapp" &&
                                    ((tx in 0.82..1.0 && ty in 0.85..1.0) || (tx in 820.0..1000.0 && ty in 850.0..1000.0))
                                val hasSendBtn = snapshot.elements.any {
                                    it.label.equals("Senden", true) || it.label.equals("Send", true)
                                }
                                val hasMicBtn = snapshot.elements.any {
                                    it.label.contains("Sprachnachricht", true) || it.label.contains("Voice", true)
                                }
                                if (isWhatsAppBottomRight && hasMicBtn && !hasSendBtn) {
                                    anyActionFailed = true
                                    AuraDebugLogger.log(context, "GUARD", "WhatsApp-Mikrofon-Schutz: tap_at ($tx, $ty) blockiert (kein Senden-Button aktiv).")
                                    history.add("BLOCKIERT: Unten rechts ist aktuell das Sprachnachrichten-Mikrofon (Nachricht bereits gesendet oder Textfeld leer).")
                                } else {
                                    val ok = a11y.tapAtNormalized(tx, ty)
                                    if (ok) { anyProgress = true; lastActionWasUnsentType = false; forceVisionNext = true }
                                    else { anyActionFailed = true; lastFailureReason = "Koordinaten-Klick fehlgeschlagen" }
                                    if (calendarFormOpened && ok) {
                                        calendarFormOpened = false
                                        history.add("HINWEIS: Nach Speichern-Klick schließt sich der Kalender automatisch -> Termin prüfen, NICHT neu anlegen!")
                                    }
                                    AuraDebugLogger.log(context, "TAP_AT", "($tx, $ty) -> $ok")
                                    history.add("tap_at ($tx, $ty) -> ${if (ok) "ok" else "fail"}")
                                }
                            }
                            "long_press" -> {
                                val resolvedId = act.id ?: act.text.takeIf { it.isNotBlank() }?.let { a11y.findElementIdByLabel(it) }
                                if (resolvedId != null) {
                                    val label = a11y.getElementLabel(resolvedId)
                                    val ok = a11y.longPressElement(resolvedId)
                                    if (ok) { anyProgress = true; lastActionWasUnsentType = false; forceVisionNext = true }
                                    else anyActionFailed = true
                                    AuraDebugLogger.log(context, "LONG", "[#$resolvedId \"$label\"] -> $ok")
                                    history.add("long_press [#$resolvedId \"$label\"] -> ${if (ok) "ok" else "fail"}")
                                    delay(500)
                                } else {
                                    anyActionFailed = true
                                    AuraDebugLogger.log(context, "LONG", "FEHLER: id=null, text=\"${act.text}\"")
                                }
                            }
                            "long_press_at" -> {
                                val ok = a11y.longPressAtNormalized(act.x ?: 0.5, act.y ?: 0.35)
                                if (ok) { anyProgress = true; lastActionWasUnsentType = false; forceVisionNext = true }
                                else anyActionFailed = true
                                AuraDebugLogger.log(context, "LONG_AT", "(${act.x}, ${act.y}) -> $ok")
                                history.add("long_press_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                                delay(500)
                            }
                            "type" -> {
                                val res = a11y.typeIntoElement(act.id, act.text, act.submit)
                                val fieldLbl = res.targetLabel.ifBlank { act.id?.let { a11y.getElementLabel(it) } ?: "Fokusfeld" }
                                val loggedVal = act.text.take(80)
                                AuraDebugLogger.log(context, "TYPE", "feld=\"$fieldLbl\" id=${act.id} wert=\"$loggedVal\" | ${res.detail}")
                                if (res.typedOk) anyProgress = true
                                else {
                                    anyActionFailed = true
                                    lastFailureReason = "Texteingabe fehlgeschlagen (${res.detail.take(48)})"
                                }
                                lastActionWasUnsentType = res.typedOk && !res.submittedOk
                                val subNote = if (res.submittedOk) " + IME_ENTER ok" else if (act.submit) " (IME_ENTER nicht unterstützt -> Such-Button/Lupe tippen!)" else ""
                                history.add("type [#${act.id ?: "?"} \"$fieldLbl\"] wert=\"$loggedVal\" -> ${if (res.typedOk) "ok$subNote" else "FAIL (${res.detail})"}")
                            }
                            "scroll" -> {
                                val ok = a11y.scrollScreen(act.direction)
                                if (ok) anyProgress = true else anyActionFailed = true
                                AuraDebugLogger.log(context, "SCROLL", "${act.direction} -> $ok")
                                history.add("scroll ${act.direction} -> ${if (ok) "ok" else "fail"}")
                            }
                            "swipe" -> {
                                if (act.x == null && act.y == null && act.x2 == null && act.y2 == null) {
                                    val ok = a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                                    if (ok) { anyProgress = true; forceVisionNext = true } else anyActionFailed = true
                                    AuraDebugLogger.log(context, "SWIPE_FIX", "Koordinaten null -> GLOBAL_ACTION_QUICK_SETTINGS ($ok)")
                                    history.add("swipe(null) -> Schnelleinstellungen geöffnet ($ok)")
                                } else {
                                    val ok = a11y.swipeNormalized(act.x ?: 0.5, act.y ?: 0.7, act.x2 ?: 0.5, act.y2 ?: 0.25)
                                    if (ok) anyProgress = true else anyActionFailed = true
                                    AuraDebugLogger.log(context, "SWIPE", "(${act.x},${act.y})->(${act.x2},${act.y2}) -> $ok")
                                    history.add("swipe -> ${if (ok) "ok" else "fail"}")
                                }
                            }
                            "back" -> { val ok = a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); if (ok) anyProgress = true else anyActionFailed = true; AuraDebugLogger.log(context, "SYS", "back -> $ok"); history.add("back -> $ok") }
                            "home" -> { val ok = a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); if (ok) anyProgress = true else anyActionFailed = true; AuraDebugLogger.log(context, "SYS", "home -> $ok"); history.add("home -> $ok") }
                            "recents" -> { val ok = a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); if (ok) anyProgress = true else anyActionFailed = true; AuraDebugLogger.log(context, "SYS", "recents -> $ok"); history.add("recents -> $ok") }
                            "wait" -> { delay(1200); AuraDebugLogger.log(context, "WAIT", "1200ms"); history.add("wait") }
                        }
                        delay(340)
                    }

                    if (interruptedByInterjection) continue

                    if (anyProgress && !anyActionFailed) {
                        stuckStreak = 0
                    } else {
                        stuckStreak++
                        forceVisionNext = true
                    }

                    // Smart-Done & anyActionFailed / passive-only batch guard
                    if (response.done && (anyActionFailed || onlyPassiveActions)) {
                        val reason = if (anyActionFailed) {
                            "mindestens eine Teilaktion ist fehlgeschlagen"
                        } else {
                            "Batch bestand nur aus scroll/wait"
                        }
                        AuraDebugLogger.log(context, "GUARD", "done:true abgelehnt ($reason)!")
                        history.add("SYSTEM_CHECK: done:true abgelehnt, weil $reason! Prüfe den aktuellen Bildschirm und führe den fehlenden Schritt wirklich aus.")
                        forceVisionNext = true
                        delay(260)
                        continue
                    }

                    if (response.done && anyProgress && !anyActionFailed && !onlyPassiveActions && !anyToolNeedsFollowUp && !lastActionWasUnsentType) {
                        val msg = response.summary.ifBlank { "Auftrag erledigt." }
                        lastRunContext = PreviousRunContext(rawGoal, msg, notes.toList())
                        AuraStorage.saveSessionMemory(context, rawGoal, msg, snapshot.packageName, response.entities)
                        finishedCleanly = true
                        AuraDebugLogger.finishRun(context, "Erledigt", msg)
                        uiCallback.onHudUpdate(false, round, "", "idle", false)
                        uiCallback.onResult(msg, liveCfg.ttsEnabled)
                        return
                    }

                    delay(240)
                    continue
                }

                // Handle done=true when actions is empty
                if (response.done) {
                    val isDirectAnswer = (round == 1 && prevCtx == null && history.isEmpty())
                    if (!isDirectAnswer && completionGuardRejects < 1) {
                        val freshSnap = a11y.captureScreenSnapshot(null, round)
                        val isMediaApp = freshSnap.packageName.contains("music", true) ||
                            freshSnap.packageName.contains("youtube", true) ||
                            freshSnap.packageName.contains("spotify", true)
                        val openCompletionBtns = freshSnap.elements.filter {
                            !it.blocked && it.label.length <= 28 && (
                                completionButtonRe.containsMatchIn(it.label) ||
                                    (isMediaApp && mediaButtonRe.containsMatchIn(it.label))
                            )
                        }
                        if (lastActionWasUnsentType || openCompletionBtns.isNotEmpty()) {
                            completionGuardRejects++
                            forceVisionNext = true
                            val btnList = openCompletionBtns.take(4).joinToString(", ") { "[#${it.id} \"${it.label}\"]" }
                            val guardReason = buildString {
                                append("HARTER SYSTEM-CHECK (done:true vorerst abgelehnt): ")
                                if (lastActionWasUnsentType) append("Deine letzte Aktion war 'type' ohne Abschicken! ")
                                if (btnList.isNotBlank()) {
                                    append("Auf dem Bildschirm sind noch offene Abschluss-Buttons sichtbar: $btnList. ")
                                    append("Tippe JETZT den passenden Button (z.B. Posten/Senden/Speichern/Abspielen) an, falls der letzte Schritt noch fehlt! ")
                                }
                                append("Erst wenn wirklich nichts mehr offen ist, antworte erneut mit done:true.")
                            }
                            AuraDebugLogger.log(context, "GUARD", "done:true geprüft (#$completionGuardRejects) | offene Buttons: ${btnList.ifBlank { "keine" }}")
                            history.add(guardReason)
                            delay(420)
                            continue
                        }
                    }

                    val msg = response.summary.ifBlank { "Auftrag erledigt." }
                    lastRunContext = PreviousRunContext(rawGoal, msg, notes.toList())
                    AuraStorage.saveSessionMemory(context, rawGoal, msg, snapshot.packageName, response.entities)
                    finishedCleanly = true
                    AuraDebugLogger.finishRun(context, "Erledigt", msg)
                    uiCallback.onHudUpdate(false, round, "", "idle", false)
                    uiCallback.onResult(msg, liveCfg.ttsEnabled)
                    return
                }

                finishedCleanly = true
                AuraDebugLogger.finishRun(context, "Fehler", "Keine ausführbare Aktion erhalten.")
                uiCallback.onHudUpdate(false, round, "", "idle", false)
                uiCallback.onToast("Keine ausführbare Aktion erhalten.", "error")
                return
            }
        } catch (e: Exception) {
            if (e is CancellationException) return
            finishedCleanly = true
            val errMsg = e.message ?: "Fehler im Agent-Loop."
            AuraDebugLogger.finishRun(context, "Fehler", errMsg)
            uiCallback.onHudUpdate(false, round, "", "idle", false)
            uiCallback.onToast(errMsg, "error")
        } finally {
            synchronized(gateLock) {
                isPaused = false
                pendingInterjections.clear()
                pauseDeferred = null
            }
            askUserDeferred = null
            if (!finishedCleanly) {
                uiCallback.onPauseStateChanged(false, "")
                uiCallback.onHudUpdate(false, round, "", "idle", false)
            }
        }
    }
}

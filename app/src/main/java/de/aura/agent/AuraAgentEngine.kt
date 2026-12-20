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

    fun stop(silent: Boolean = false) {
        currentJob?.cancel(); currentJob = null
        confirmDeferred?.complete(false); confirmDeferred = null
        continueDeferred?.complete(false); continueDeferred = null
        if (!silent) {
            AuraDebugLogger.finishRun(context, "Gestoppt", "Vom Nutzer über Stopp-Button abgebrochen.")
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

    private suspend fun runLoop(rawGoal: String, cfg: AuraConfig, prevCtx: PreviousRunContext?, isFollowUp: Boolean) {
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

                val rawSnap = a11y.captureScreenSnapshot(null, round)
                val preferTop = shouldPlacePillAtTop(rawSnap)
                val displayMsg = lastThought.ifBlank { "Ich schaue mir deine Anfrage an…" }
                uiCallback.onHudUpdate(true, round, displayMsg, "thinking", preferTop)

                val shouldTakeVision = cfg.visionEnabled && (
                    round == 1 || forceVisionNext || escalateNext || rawSnap.elements.size < 6
                )
                forceVisionNext = false
                val screenshot = if (shouldTakeVision) a11y.takeVisionScreenshotBase64() else null
                val snapshot = rawSnap.copy(screenshotBase64 = screenshot)

                AuraDebugLogger.log(
                    context,
                    "R$round",
                    "App=${snapshot.packageName} | Elemente=${snapshot.elements.size} | KB=${snapshot.keyboardOpen} | Vision=${screenshot != null}"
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
                    ctx = context, cfg = cfg, goal = effectiveGoal, round = round,
                    snapshot = snapshot, prevSnapshot = prevSnapshot,
                    plan = plan, successCriteria = successCriteria,
                    notes = notes, history = history, phase = phase
                ) { status ->
                    AuraDebugLogger.log(context, "API", status)
                    uiCallback.onHudUpdate(true, round, status, "thinking", preferTop)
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
                    "Gedanke: \"${response.thought}\" | done=${response.done} | fail=${response.fail} | Aktionen=${response.actions.size}"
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
                    val sig = actions.joinToString("|") { "${it.action}:${it.id}:${it.text}:${it.query}:${it.contact}:${it.x}:${it.y}" }
                    val isDirectRepeat = recentSigs.lastOrNull() == sig
                    val isPingPong = recentSigs.size >= 2 && recentSigs[recentSigs.size - 2] == sig
                    val repeatCountInWindow = recentSigs.takeLast(6).count { it == sig }
                    if (isDirectRepeat || isPingPong || repeatCountInWindow >= 2) {
                        stuckStreak++
                        lastFailureReason = if (isPingPong) "Ping-Pong-Schleife erkannt" else "Aktion wiederholt sich ohne Fortschritt"
                        AuraDebugLogger.log(context, "LOOP", "${if (isPingPong) "Ping-Pong" else "Wiederholung"} ($stuckStreak/3): $sig")
                        history.add("LOOP_HINWEIS: Diese Aktion/Schleife wiederholt sich (Versuch $stuckStreak/3). Nutze NICHT nochmal dieselbe Aktion, sondern eine andere Strategie oder antworte direkt!")
                        escalateNext = true
                        forceVisionNext = true
                    }
                    recentSigs.add(sig)
                    if (recentSigs.size > 10) recentSigs.removeAt(0)

                    var anyProgress = false
                    var anyToolNeedsFollowUp = false

                    for (act in actions) {
                        // --- STAGE 1: NATIVE ANDROID TOOL CATALOG ---
                        val toolRes: ToolExecutionResult? = when (act.action) {
                            "open_app" -> AndroidTools.openApp(context, act.text.ifBlank { act.query })
                            "send_whatsapp" -> {
                                if (justCopiedToClipboard) delay(350)
                                val r = AndroidTools.sendWhatsApp(context, act.contact, act.text, autoAppendClipboard = justCopiedToClipboard)
                                if (r.success) justCopiedToClipboard = false
                                r
                            }
                            "create_calendar_event" -> { calendarFormOpened = true; AndroidTools.createCalendarEvent(
                                context, act.title.ifBlank { act.text }, act.date, act.time, act.durationMin, act.location, act.allDay
                            ) }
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
                                uiCallback.onResult(toolRes.askUserDirectly, cfg.ttsEnabled)
                                return
                            }
                            if (toolRes.success) {
                                anyProgress = true
                                lastActionWasUnsentType = false
                                forceVisionNext = true
                                if (toolRes.needsFollowUpClick) anyToolNeedsFollowUp = true
                            } else {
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
                                AuraDebugLogger.log(context, "SYS", "quick_settings -> $ok")
                                history.add("open_quick_settings -> ${if (ok) "ok" else "fail"}")
                                delay(700)
                            }
                            "tap" -> {
                                val resolvedId = act.id ?: act.text.takeIf { it.isNotBlank() }?.let { a11y.findElementIdByLabel(it) }
                                if (resolvedId != null) {
                                    val label = a11y.getElementLabel(resolvedId)
                                    if (cfg.safetyGuard && sensitiveRe.containsMatchIn(label)) {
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
                                    AuraDebugLogger.log(context, "TAP_FALLBACK", "id=null -> tap_at (${act.x}, ${act.y}) -> $ok")
                                    history.add("tap_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                                } else {
                                    lastFailureReason = "Element \"${act.text.ifBlank { "?" }}\" nicht auf dem Bildschirm gefunden"
                                    AuraDebugLogger.log(context, "TAP", "FEHLER: id=null, text=\"${act.text}\", keine Koordinaten!")
                                    history.add("FEHLER: tap ohne gültige id/Koordinaten (text=\"${act.text}\"). Nutze eine existierende Element-ID oder tap_at!")
                                }
                            }
                            "tap_at" -> {
                                val tx = act.x ?: 0.5
                                val ty = act.y ?: 0.5
                                // WhatsApp Voice-Message Protection: prevent tapping bottom-right mic when no "Senden" button exists!
                                val isWhatsAppBottomRight = snapshot.packageName == "com.whatsapp" &&
                                    ((tx in 0.82..1.0 && ty in 0.85..1.0) || (tx in 820.0..1000.0 && ty in 850.0..1000.0))
                                val hasSendBtn = snapshot.elements.any {
                                    it.label.equals("Senden", true) || it.label.equals("Send", true)
                                }
                                val hasMicBtn = snapshot.elements.any {
                                    it.label.contains("Sprachnachricht", true) || it.label.contains("Voice", true)
                                }
                                if (isWhatsAppBottomRight && hasMicBtn && !hasSendBtn) {
                                    AuraDebugLogger.log(context, "GUARD", "WhatsApp-Mikrofon-Schutz: tap_at ($tx, $ty) blockiert (kein Senden-Button aktiv).")
                                    history.add("BLOCKIERT: Unten rechts ist aktuell das Sprachnachrichten-Mikrofon (Nachricht bereits gesendet oder Textfeld leer).")
                                } else {
                                    val ok = a11y.tapAtNormalized(tx, ty)
                                    if (ok) { anyProgress = true; lastActionWasUnsentType = false; forceVisionNext = true }
                                    else lastFailureReason = "Koordinaten-Klick fehlgeschlagen"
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
                                    AuraDebugLogger.log(context, "LONG", "[#$resolvedId \"$label\"] -> $ok")
                                    history.add("long_press [#$resolvedId \"$label\"] -> ${if (ok) "ok" else "fail"}")
                                    delay(500)
                                } else {
                                    AuraDebugLogger.log(context, "LONG", "FEHLER: id=null, text=\"${act.text}\"")
                                }
                            }
                            "long_press_at" -> {
                                val ok = a11y.longPressAtNormalized(act.x ?: 0.5, act.y ?: 0.35)
                                if (ok) { anyProgress = true; lastActionWasUnsentType = false }
                                AuraDebugLogger.log(context, "LONG_AT", "(${act.x}, ${act.y}) -> $ok")
                                history.add("long_press_at (${act.x}, ${act.y}) -> ${if (ok) "ok" else "fail"}")
                                delay(500)
                            }
                            "type" -> {
                                val res = a11y.typeIntoElement(act.id, act.text, act.submit)
                                AuraDebugLogger.log(context, "TYPE", "id=${act.id} text=\"${act.text.take(36)}\" | ${res.detail}")
                                if (res.typedOk) anyProgress = true
                                else lastFailureReason = "Texteingabe fehlgeschlagen (${res.detail.take(48)})"
                                lastActionWasUnsentType = res.typedOk && !res.submittedOk
                                val subNote = if (res.submittedOk) " + IME_ENTER ok" else if (act.submit) " (IME_ENTER nicht unterstützt -> Such-Button/Lupe tippen!)" else ""
                                history.add("type [#${act.id}] \"${act.text.take(28)}\" -> ${if (res.typedOk) "ok$subNote" else "FAIL (${res.detail})"}")
                            }
                            "scroll" -> {
                                a11y.scrollScreen(act.direction); anyProgress = true
                                AuraDebugLogger.log(context, "SCROLL", act.direction)
                                history.add("scroll ${act.direction}")
                            }
                            "swipe" -> {
                                // If Gemini omitted swipe coords (common when trying to open Quick Settings), trigger native Quick Settings!
                                if (act.x == null && act.y == null && act.x2 == null && act.y2 == null) {
                                    val ok = a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                                    if (ok) { anyProgress = true; forceVisionNext = true }
                                    AuraDebugLogger.log(context, "SWIPE_FIX", "Koordinaten null -> GLOBAL_ACTION_QUICK_SETTINGS ($ok)")
                                    history.add("swipe(null) -> Schnelleinstellungen geöffnet ($ok)")
                                } else {
                                    a11y.swipeNormalized(act.x ?: 0.5, act.y ?: 0.7, act.x2 ?: 0.5, act.y2 ?: 0.25); anyProgress = true
                                    AuraDebugLogger.log(context, "SWIPE", "(${act.x},${act.y})->(${act.x2},${act.y2})")
                                    history.add("swipe")
                                }
                            }
                            "back" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); anyProgress = true; AuraDebugLogger.log(context, "SYS", "back"); history.add("back") }
                            "home" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME); anyProgress = true; AuraDebugLogger.log(context, "SYS", "home"); history.add("home") }
                            "recents" -> { a11y.performGlobalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); anyProgress = true; AuraDebugLogger.log(context, "SYS", "recents"); history.add("recents") }
                            "wait" -> { delay(1200); AuraDebugLogger.log(context, "WAIT", "1200ms"); history.add("wait") }
                        }
                        delay(340)
                    }

                    if (anyProgress) {
                        stuckStreak = 0
                    } else {
                        stuckStreak++
                        forceVisionNext = true
                    }

                    // SMART DONE HANDLING:
                    // If Gemini sent done=true together with a final click (e.g. Senden/Speichern) AND no tool still needs a follow-up click,
                    // finish cleanly right away instead of looping back into WhatsApp voice messages or burning extra API quota!
                    if (response.done && anyProgress && !anyToolNeedsFollowUp && !lastActionWasUnsentType) {
                        val msg = response.summary.ifBlank { "Auftrag erledigt." }
                        lastRunContext = PreviousRunContext(rawGoal, msg, notes.toList())
                        AuraStorage.saveSessionMemory(context, rawGoal, msg, snapshot.packageName, response.entities)
                        finishedCleanly = true
                        AuraDebugLogger.finishRun(context, "Erledigt", msg)
                        uiCallback.onHudUpdate(false, round, "", "idle", false)
                        uiCallback.onResult(msg, cfg.ttsEnabled)
                        return
                    }

                    delay(240)
                    continue
                }

                // Handle done=true when actions is empty — ONLY trigger Guard if a real completion button is still visible or type wasn't submitted!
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
                    uiCallback.onResult(msg, cfg.ttsEnabled)
                    return
                }

                finishedCleanly = true
                AuraDebugLogger.finishRun(context, "Fehler", "Keine ausführbare Aktion erhalten.")
                uiCallback.onHudUpdate(false, round, "", "idle", false)
                uiCallback.onToast("Keine ausführbare Aktion erhalten.", "error")
                return
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) return
            finishedCleanly = true
            val errMsg = e.message ?: "Fehler im Agent-Loop."
            AuraDebugLogger.finishRun(context, "Fehler", errMsg)
            uiCallback.onHudUpdate(false, round, "", "idle", false)
            uiCallback.onToast(errMsg, "error")
        } finally {
            if (!finishedCleanly) {
                uiCallback.onHudUpdate(false, round, "", "idle", false)
            }
        }
    }
}

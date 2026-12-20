package de.aura.agent

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.MediaStore
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

data class ToolExecutionResult(
    val success: Boolean,
    val log: String,
    val delayAfterMs: Long = 1100L,
    val askUserDirectly: String? = null
)

object AndroidTools {

    private fun startIntent(ctx: Context, intent: Intent): Boolean {
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openApp(ctx: Context, query: String): ToolExecutionResult {
        val resolved = DeviceProfile.resolveAppPackage(ctx, query)
            ?: return ToolExecutionResult(false, "open_app \"$query\" -> App nicht gefunden", 300L)
        val launch = ctx.packageManager.getLaunchIntentForPackage(resolved.packageName)
            ?: return ToolExecutionResult(false, "open_app \"${resolved.label}\" (${resolved.packageName}) -> Kein Launch-Intent", 300L)
        val ok = startIntent(ctx, launch)
        return ToolExecutionResult(
            success = ok,
            log = "open_app \"${resolved.label}\" (${resolved.packageName}) -> ${if (ok) "ok" else "fail"}",
            delayAfterMs = 1300L
        )
    }

    fun sendWhatsApp(ctx: Context, contactQuery: String, message: String): ToolExecutionResult {
        when (val res = ContactResolver.findPhoneContact(ctx, contactQuery)) {
            is ContactSearchResult.PermissionMissing -> {
                return ToolExecutionResult(
                    success = false,
                    log = "send_whatsapp: Kontakte-Berechtigung fehlt (bitte in AURA-Einstellungen erlauben). Öffne WhatsApp stattdessen visuell.",
                    delayAfterMs = 300L
                )
            }
            is ContactSearchResult.NotFound -> {
                return ToolExecutionResult(
                    success = false,
                    log = "send_whatsapp: Kontakt \"$contactQuery\" nicht in Kontakten gefunden. Nutze open_app(\"WhatsApp\") zur manuellen Suche.",
                    delayAfterMs = 300L
                )
            }
            is ContactSearchResult.Ambiguous -> {
                val names = res.candidates.joinToString(", ") { it.displayName }
                return ToolExecutionResult(
                    success = false,
                    log = "send_whatsapp: Mehrere Kontakte gefunden ($names).",
                    askUserDirectly = "Ich habe mehrere passende Kontakte gefunden: $names. An wen soll die Nachricht gehen?"
                )
            }
            is ContactSearchResult.Found -> {
                val c = res.contact
                val encMsg = URLEncoder.encode(message, "UTF-8")
                val url = "https://api.whatsapp.com/send?phone=${c.phoneWhatsApp}&text=$encMsg"
                val waPkg = DeviceProfile.loadProfile(ctx).preferredMessengerPkg
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    if (!waPkg.isNullOrBlank()) setPackage(waPkg)
                }
                val ok = startIntent(ctx, intent) || startIntent(ctx, Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                return ToolExecutionResult(
                    success = ok,
                    log = "send_whatsapp -> Chat mit \"${c.displayName}\" geöffnet & Text eingetragen. JETZT noch auf den Senden-Button tippen!",
                    delayAfterMs = 1600L
                )
            }
        }
    }

    fun createCalendarEvent(
        ctx: Context,
        title: String,
        dateStr: String,
        timeStr: String,
        durationMin: Int,
        location: String,
        allDay: Boolean
    ): ToolExecutionResult {
        val cal = Calendar.getInstance()
        val lowerDate = dateStr.trim().lowercase()
        var dateParsed = false

        when {
            lowerDate == "heute" || lowerDate == "today" -> { dateParsed = true }
            lowerDate == "morgen" || lowerDate == "tomorrow" -> { cal.add(Calendar.DAY_OF_YEAR, 1); dateParsed = true }
            lowerDate == "übermorgen" -> { cal.add(Calendar.DAY_OF_YEAR, 2); dateParsed = true }
            else -> {
                for (fmt in listOf("yyyy-MM-dd", "dd.MM.yyyy", "dd.MM.")) {
                    try {
                        val parsed = SimpleDateFormat(fmt, Locale.GERMAN).parse(dateStr.trim())
                        if (parsed != null) {
                            val tmp = Calendar.getInstance().apply { time = parsed }
                            if (fmt == "dd.MM.") tmp.set(Calendar.YEAR, cal.get(Calendar.YEAR))
                            cal.set(Calendar.YEAR, tmp.get(Calendar.YEAR))
                            cal.set(Calendar.MONTH, tmp.get(Calendar.MONTH))
                            cal.set(Calendar.DAY_OF_MONTH, tmp.get(Calendar.DAY_OF_MONTH))
                            dateParsed = true
                            break
                        }
                    } catch (_: Exception) {}
                }
            }
        }

        val timeMatch = Regex("(\\d{1,2}):(\\d{2})").find(timeStr)
        val isAllDay = allDay || (timeMatch == null && timeStr.isBlank())
        if (timeMatch != null) {
            cal.set(Calendar.HOUR_OF_DAY, timeMatch.groupValues[1].toInt().coerceIn(0, 23))
            cal.set(Calendar.MINUTE, timeMatch.groupValues[2].toInt().coerceIn(0, 59))
            cal.set(Calendar.SECOND, 0)
        } else {
            cal.set(Calendar.HOUR_OF_DAY, 9)
            cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0)
        }

        val startMs = cal.timeInMillis
        val endMs = startMs + (durationMin.coerceIn(15, 720) * 60_000L)

        val intent = Intent(Intent.ACTION_INSERT).apply {
            data = CalendarContract.Events.CONTENT_URI
            putExtra(CalendarContract.Events.TITLE, title.ifBlank { "Termin" })
            if (dateParsed) {
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
            }
            putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, isAllDay)
            if (location.isNotBlank()) putExtra(CalendarContract.Events.EVENT_LOCATION, location)
        }

        val ok = startIntent(ctx, intent)
        return ToolExecutionResult(
            success = ok,
            log = "create_calendar_event \"$title\" ($dateStr ${if (isAllDay) "Ganztägig" else timeStr}) -> Kalender-Formular fertig ausgefüllt geöffnet. JETZT nur noch auf 'Speichern' tippen!",
            delayAfterMs = 1500L
        )
    }

    fun playMusic(ctx: Context, query: String): ToolExecutionResult {
        val musicPkg = DeviceProfile.loadProfile(ctx).preferredMusicPkg
        val intent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
            putExtra(SearchManager.QUERY, query)
            putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
            if (!musicPkg.isNullOrBlank()) setPackage(musicPkg)
        }
        val ok = startIntent(ctx, intent)
        if (ok) {
            return ToolExecutionResult(
                success = true,
                log = "play_music \"$query\" in ${musicPkg ?: "Standard-Musik-App"} gestartet. Prüfe am Bildschirm, ob Wiedergabe läuft (sonst Play/Shuffle tippen).",
                delayAfterMs = 1800L
            )
        }
        // Fallback: open the detected music app directly
        if (!musicPkg.isNullOrBlank()) {
            ctx.packageManager.getLaunchIntentForPackage(musicPkg)?.let { launch ->
                if (startIntent(ctx, launch)) {
                    return ToolExecutionResult(
                        success = true,
                        log = "Musik-App ($musicPkg) geöffnet (Direkt-Play-Intent nicht unterstützt). Suche jetzt visuell nach \"$query\" und starte die Wiedergabe.",
                        delayAfterMs = 1500L
                    )
                }
            }
        }
        return ToolExecutionResult(false, "play_music \"$query\" -> Keine Musik-App gefunden", 300L)
    }

    fun openYouTube(ctx: Context, query: String): ToolExecutionResult {
        val ytPkg = DeviceProfile.loadProfile(ctx).preferredYouTubePkg
        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
            putExtra(SearchManager.QUERY, query)
            if (!ytPkg.isNullOrBlank()) setPackage(ytPkg)
        }
        val ok = startIntent(ctx, searchIntent) || startIntent(
            ctx,
            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=${URLEncoder.encode(query, "UTF-8")}")).apply {
                if (!ytPkg.isNullOrBlank()) setPackage(ytPkg)
            }
        )
        return ToolExecutionResult(
            success = ok,
            log = "open_youtube \"$query\" (${ytPkg ?: "YouTube"}) -> ${if (ok) "ok" else "fail"}",
            delayAfterMs = 1600L
        )
    }

    fun composeEmail(ctx: Context, to: String, subject: String, body: String): ToolExecutionResult {
        val resolvedEmail = ContactResolver.findEmailAddress(ctx, to) ?: to.trim()
        val uri = Uri.parse("mailto:${Uri.encode(resolvedEmail)}")
        val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
            putExtra(Intent.EXTRA_EMAIL, arrayOf(resolvedEmail))
            if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
            if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
        }
        val ok = startIntent(ctx, intent)
        return ToolExecutionResult(
            success = ok,
            log = "compose_email an \"$resolvedEmail\" (Betreff: \"$subject\") -> Entwurf geöffnet. Prüfe Entwurf und tippe Senden (falls gewünscht).",
            delayAfterMs = 1500L
        )
    }

    fun setAlarm(ctx: Context, hour: Int, minute: Int, label: String): ToolExecutionResult {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
            putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
            if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        val ok = startIntent(ctx, intent)
        return ToolExecutionResult(
            success = ok,
            log = "set_alarm %02d:%02d \"%s\" -> %s".format(hour, minute, label, if (ok) "ok" else "fail"),
            delayAfterMs = 1200L
        )
    }

    fun setTimer(ctx: Context, seconds: Int, label: String): ToolExecutionResult {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
            if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, false)
        }
        val ok = startIntent(ctx, intent)
        return ToolExecutionResult(
            success = ok,
            log = "set_timer ${seconds}s \"$label\" -> ${if (ok) "ok" else "fail"}",
            delayAfterMs = 1200L
        )
    }

    fun navigateMaps(ctx: Context, destination: String): ToolExecutionResult {
        val enc = URLEncoder.encode(destination, "UTF-8")
        val ok = startIntent(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$enc")))
        return ToolExecutionResult(
            success = ok,
            log = "navigate_maps \"$destination\" -> ${if (ok) "ok" else "fail"}",
            delayAfterMs = 1600L
        )
    }

    fun searchWeb(ctx: Context, query: String): ToolExecutionResult {
        val enc = URLEncoder.encode(query, "UTF-8")
        val ok = startIntent(ctx, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=$enc")))
        return ToolExecutionResult(
            success = ok,
            log = "search_web \"$query\" -> ${if (ok) "ok" else "fail"}",
            delayAfterMs = 1500L
        )
    }
}

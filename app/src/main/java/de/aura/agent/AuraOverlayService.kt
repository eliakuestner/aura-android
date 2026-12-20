package de.aura.agent

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale

class AuraOverlayService : Service(), AuraAgentEngine.UiCallback {

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set
        private const val CHANNEL_ID = "aura_overlay_channel"
        private const val NOTIF_ID = 4201
    }

    private lateinit var windowManager: WindowManager
    private lateinit var effectsWebView: WebView
    private lateinit var effectsParams: WindowManager.LayoutParams
    private lateinit var hudWebView: WebView
    private lateinit var hudParams: WindowManager.LayoutParams
    private lateinit var cameraTriggerView: View
    private lateinit var cameraTriggerParams: WindowManager.LayoutParams

    private lateinit var thoughtContainer: LinearLayout
    private lateinit var thoughtTextView: TextView
    private lateinit var thoughtParams: WindowManager.LayoutParams

    private lateinit var engine: AuraAgentEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null

    private fun colorInt(resId: Int, fallbackHex: String): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { ContextCompat.getColor(this, resId) } catch (_: Exception) { Color.parseColor(fallbackHex) }
        } else Color.parseColor(fallbackHex)
    }

    private fun colorHex(resId: Int, fallbackHex: String): String =
        String.format("#%06X", colorInt(resId, fallbackHex) and 0xFFFFFF)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate() {
        super.onCreate()
        isRunning = true
        createNotificationChannel()
        startForeground(NOTIF_ID, buildNotification())

        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale.GERMAN
                tts?.setSpeechRate(1.06f)
            }
        }

        engine = AuraAgentEngine(this, this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val dp = resources.displayMetrics.density

        // WINDOW A: Fullscreen Organic Sweep + Top-Edge Aura + 3D Morph + Edge Glow (100% touch-through)
        effectsWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            visibility = View.GONE
            loadUrl("file:///android_asset/effects.html")
        }
        effectsParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        }
        windowManager.addView(effectsWebView, effectsParams)

        // WINDOW B: Compact Interactive HUD (Prompt Top OR Result Card Bottom — never blocks the rest of the screen!)
        hudWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(OverlayJsBridge(), "AuraBridge")
            loadUrl("file:///android_asset/overlay.html")
        }
        hudParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            (1 * dp).toInt(),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        }
        windowManager.addView(hudWebView, hudParams)

        // WINDOW C: Invisible Punch-Hole Camera Trigger (76x52dp)
        cameraTriggerView = View(this).apply {
            setBackgroundColor(Color.argb(1, 0, 0, 0))
            setOnClickListener { evalHud("window.AuraUI && window.AuraUI.onCameraTap();") }
        }
        cameraTriggerParams = WindowManager.LayoutParams(
            (76 * dp).toInt(),
            (52 * dp).toInt(),
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        }
        windowManager.addView(cameraTriggerView, cameraTriggerParams)

        // WINDOW D: Modern Material You Thought Pill + Centered Red Stop Button Above
        buildNativeThoughtWindow(overlayType, dp)

        AuraAccessibilityService.dodgeOverlayCallback = { placeAtTop ->
            mainHandler.post { positionThoughtPill(placeAtTop) }
        }
    }

    private fun buildNativeThoughtWindow(overlayType: Int, dp: Float) {
        val surfaceColor = colorInt(android.R.color.system_neutral1_900, "#1A1E28")
        val textColor = colorInt(android.R.color.system_neutral1_100, "#E6E8F0")

        thoughtContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            setPadding((14 * dp).toInt(), (4 * dp).toInt(), (14 * dp).toInt(), (4 * dp).toInt())
        }

        // Centered Material 3 Stop FAB (48dp) above the Material You Thought Card
        val stopCircleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#D93025"))
        }
        val stopSize = (48 * dp).toInt()
        val stopBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = stopCircleBg
            elevation = 10 * dp
            layoutParams = LinearLayout.LayoutParams(stopSize, stopSize).apply {
                bottomMargin = (12 * dp).toInt()
            }
            setOnClickListener { engine.stop(silent = false) }
        }
        thoughtContainer.addView(stopBtn)

        // Clean Material 3 Expressive Surface Card (28dp radius, generous padding, no harsh border)
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 28 * dp
            setColor(surfaceColor)
        }
        val cardBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg
            elevation = 12 * dp
            setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        thoughtTextView = TextView(this).apply {
            text = "Ich schaue mir deine Anfrage an…"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setLineSpacing(2 * dp, 1.14f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        cardBox.addView(thoughtTextView)
        thoughtContainer.addView(cardBox)

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) WindowManager.LayoutParams.FLAG_BLUR_BEHIND else 0)

        thoughtParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (54 * dp).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                blurBehindRadius = (24 * dp).toInt()
            }
        }
        windowManager.addView(thoughtContainer, thoughtParams)
    }

    private fun positionThoughtPill(atTop: Boolean) {
        if (thoughtContainer.visibility != View.VISIBLE) return
        val dm = resources.displayMetrics
        val dp = dm.density
        val newGravity = if (atTop) (Gravity.TOP or Gravity.CENTER_HORIZONTAL) else (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        val newY = if (atTop) (dm.heightPixels * 0.28f).toInt() else (54 * dp).toInt()
        if (thoughtParams.gravity != newGravity || thoughtParams.y != newY) {
            thoughtParams.gravity = newGravity
            thoughtParams.y = newY
            try { windowManager.updateViewLayout(thoughtContainer, thoughtParams) } catch (_: Exception) {}
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        AuraAccessibilityService.dodgeOverlayCallback = null
        engine.stop(silent = true)
        speechRecognizer?.destroy()
        tts?.shutdown()
        try { windowManager.removeView(thoughtContainer) } catch (_: Exception) {}
        try { windowManager.removeView(cameraTriggerView) } catch (_: Exception) {}
        try { windowManager.removeView(hudWebView) } catch (_: Exception) {}
        try { windowManager.removeView(effectsWebView) } catch (_: Exception) {}
        hudWebView.destroy()
        effectsWebView.destroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun evalHud(js: String) {
        mainHandler.post { try { hudWebView.evaluateJavascript(js, null) } catch (_: Exception) {} }
    }

    private fun setEffectsMode(mode: String) {
        mainHandler.post {
            effectsWebView.visibility = if (mode == "idle") View.GONE else View.VISIBLE
            try { effectsWebView.evaluateJavascript("window.AuraEffects && window.AuraEffects.setMode(${JSONObject.quote(mode)});", null) } catch (_: Exception) {}
        }
    }

    private fun applyHudWindowMode(mode: String) {
        mainHandler.post {
            val dp = resources.displayMetrics.density
            when (mode) {
                "prompt" -> {
                    hudParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    hudParams.height = (230 * dp).toInt()
                    hudParams.flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) hudParams.fitInsetsTypes = 0
                }
                "result" -> {
                    // Compact bottom window that respects IME insets so keyboard pushes it cleanly upward!
                    hudParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    hudParams.height = (410 * dp).toInt()
                    hudParams.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    hudParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        hudParams.fitInsetsTypes = WindowInsets.Type.ime() or WindowInsets.Type.navigationBars()
                    }
                }
                "confirm" -> {
                    hudParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    hudParams.height = (260 * dp).toInt()
                    hudParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                }
                else -> {
                    hudParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    hudParams.height = (1 * dp).toInt()
                    hudParams.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                }
            }
            try {
                windowManager.updateViewLayout(hudWebView, hudParams)
                if (mode == "prompt" || mode == "result") {
                    hudWebView.isFocusable = true
                    hudWebView.isFocusableInTouchMode = true
                }
            } catch (_: Exception) {}
        }
    }

    override fun onHudUpdate(running: Boolean, round: Int, message: String, phase: String, preferTop: Boolean) {
        val isThinking = running && (phase == "thinking" || phase == "verifying")
        val effectMode = when {
            !running -> "idle"
            isThinking -> "thinking"
            else -> "acting"
        }
        mainHandler.post {
            if (running) {
                thoughtContainer.visibility = View.VISIBLE
                if (message.isNotBlank()) thoughtTextView.text = message
                positionThoughtPill(preferTop)
            } else {
                thoughtContainer.visibility = View.GONE
            }
        }
        setEffectsMode(effectMode)
        evalHud("window.AuraUI && window.AuraUI.setRunning($running);")
    }

    override fun onResult(text: String, speak: Boolean) {
        mainHandler.post { thoughtContainer.visibility = View.GONE }
        setEffectsMode("idle")
        evalHud("window.AuraUI && window.AuraUI.showResult(${JSONObject.quote(text)});")
        if (speak) tts?.speak(text.take(240), TextToSpeech.QUEUE_FLUSH, null, "aura_res")
    }

    // Native Android Toast: 100% touch-through, never blocks the screen after tapping the red X!
    override fun onToast(text: String, type: String) {
        mainHandler.post {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onAskConfirm(label: String) {
        mainHandler.post { thoughtContainer.visibility = View.GONE }
        evalHud("window.AuraUI && window.AuraUI.showConfirm(${JSONObject.quote(label)});")
    }

    override fun onAskContinue(message: String) {
        mainHandler.post { thoughtContainer.visibility = View.GONE }
        evalHud("window.AuraUI && window.AuraUI.showContinue(${JSONObject.quote(message)});")
    }

    private fun releaseRecognizer() {
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
    }

    private fun startNativeVoice(retryCount: Int = 0) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                onToast("Spracherkennung auf diesem Gerät nicht verfügbar.", "error")
                return@post
            }
            releaseRecognizer()
            // Brief delay ensures Android SpeechService binder is cleanly released before re-opening!
            mainHandler.postDelayed({
                try {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                        setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) {
                                setEffectsMode("listening")
                                evalHud("window.AuraUI.setVoiceListening(true);")
                            }
                            override fun onBeginningOfSpeech() {}
                            override fun onRmsChanged(rmsdB: Float) {}
                            override fun onBufferReceived(buffer: ByteArray?) {}
                            override fun onEndOfSpeech() { evalHud("window.AuraUI.setVoiceListening(false);") }
                            override fun onError(error: Int) {
                                releaseRecognizer()
                                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && retryCount < 1) {
                                    mainHandler.postDelayed({ startNativeVoice(retryCount + 1) }, 260L)
                                    return
                                }
                                setEffectsMode("idle")
                                evalHud("window.AuraUI.setVoiceListening(false);")
                            }
                            override fun onPartialResults(partialResults: Bundle?) {
                                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                                if (text.isNotBlank()) evalHud("window.AuraUI.setVoicePartial(${JSONObject.quote(text)});")
                            }
                            override fun onResults(results: Bundle?) {
                                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                                releaseRecognizer()
                                if (text.isBlank()) setEffectsMode("idle")
                                evalHud("window.AuraUI.setVoiceResult(${JSONObject.quote(text)});")
                            }
                            override fun onEvent(eventType: Int, params: Bundle?) {}
                        })
                    }
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    }
                    speechRecognizer?.startListening(intent)
                } catch (_: Exception) {
                    releaseRecognizer()
                    setEffectsMode("idle")
                    evalHud("window.AuraUI.setVoiceListening(false);")
                }
            }, 140L)
        }
    }

    private fun stopNativeVoice() {
        mainHandler.post {
            releaseRecognizer()
            setEffectsMode("idle")
            evalHud("window.AuraUI.setVoiceListening(false);")
        }
    }

    inner class OverlayJsBridge {
        @JavascriptInterface
        fun getDynamicColorsJson(): String {
            return JSONObject().apply {
                put("surface", colorHex(android.R.color.system_neutral1_900, "#1A1E28"))
                put("surfaceHigh", colorHex(android.R.color.system_neutral2_800, "#252B38"))
                put("primary", colorHex(android.R.color.system_accent1_200, "#A8C7FA"))
                put("onPrimary", colorHex(android.R.color.system_accent1_800, "#062E6F"))
                put("secondaryContainer", colorHex(android.R.color.system_neutral2_700, "#2E3543"))
                put("onSecondaryContainer", colorHex(android.R.color.system_neutral1_100, "#D8E2F3"))
            }.toString()
        }

        @JavascriptInterface fun setHudWindowMode(mode: String) = applyHudWindowMode(mode)
        @JavascriptInterface fun startAgent(goal: String) = engine.start(goal)
        @JavascriptInterface fun startFollowUp(goal: String) = engine.startFollowUp(goal)
        @JavascriptInterface fun stopAgent() = engine.stop(silent = false)
        @JavascriptInterface fun resolveConfirm(allowed: Boolean) = engine.resolveConfirm(allowed)
        @JavascriptInterface fun resolveContinue(wantsMore: Boolean) = engine.resolveContinue(wantsMore)
        @JavascriptInterface fun startVoiceInput() = startNativeVoice()
        @JavascriptInterface fun stopVoiceInput() = stopNativeVoice()
        @JavascriptInterface fun copyText(text: String) {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("AURA", text))
            onToast("Antwort kopiert.", "success")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "AURA Overlay", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("AURA v2.0.3 bereit")
            .setContentText("Tippe auf die Frontkamera, um AURA zu starten.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}

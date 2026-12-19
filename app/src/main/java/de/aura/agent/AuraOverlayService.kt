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
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.TextView
import androidx.core.app.NotificationCompat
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
    private lateinit var stopButtonView: TextView
    private lateinit var stopButtonParams: WindowManager.LayoutParams
    private lateinit var engine: AuraAgentEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null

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

        // WINDOW A: Fullscreen Organic Aura + 3D Morphing Field + Edge Glow (100% touch-through)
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

        // WINDOW B: HUD (Prompt Top, Thought Pill & Result Bottom) — 100% touch-through while agent acts!
        hudWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            visibility = View.GONE
            addJavascriptInterface(OverlayJsBridge(), "AuraBridge")
            loadUrl("file:///android_asset/overlay.html")
        }
        hudParams = WindowManager.LayoutParams(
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
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        }
        windowManager.addView(hudWebView, hudParams)

        // WINDOW C: Invisible Punch-Hole Camera Trigger (64x44dp)
        cameraTriggerView = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { evalHud("window.AuraUI && window.AuraUI.onCameraTap();") }
        }
        cameraTriggerParams = WindowManager.LayoutParams(
            (64 * dp).toInt(),
            (44 * dp).toInt(),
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

        // WINDOW D: Dedicated Red Circular Stop Button (✕) — only visible while agent is running
        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#EF4444"))
            setStroke((1.5f * dp).toInt(), Color.parseColor("#FCA5A5"))
        }
        stopButtonView = TextView(this).apply {
            text = "✕"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = circleBg
            elevation = 10 * dp
            visibility = View.GONE
            setOnClickListener { engine.stop(silent = false) }
        }
        val stopSize = (42 * dp).toInt()
        stopButtonParams = WindowManager.LayoutParams(
            stopSize,
            stopSize,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            x = (22 * dp).toInt()
            y = (62 * dp).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        }
        windowManager.addView(stopButtonView, stopButtonParams)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        engine.stop(silent = true)
        speechRecognizer?.destroy()
        tts?.shutdown()
        try { windowManager.removeView(stopButtonView) } catch (_: Exception) {}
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

    private fun updateOverlayBounds(visible: Boolean, needsInput: Boolean, needsTouch: Boolean) {
        mainHandler.post {
            hudWebView.visibility = if (visible) View.VISIBLE else View.GONE
            hudParams.flags = when {
                needsInput -> WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                needsTouch -> WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                else -> WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            }
            try {
                windowManager.updateViewLayout(hudWebView, hudParams)
                if (needsInput) {
                    hudWebView.isFocusable = true
                    hudWebView.isFocusableInTouchMode = true
                }
            } catch (_: Exception) {}
        }
    }

    override fun onHudUpdate(running: Boolean, round: Int, maxRounds: Int, message: String, phase: String) {
        val effectMode = when {
            !running -> "idle"
            phase == "thinking" || phase == "verifying" -> "thinking"
            else -> "acting"
        }
        mainHandler.post {
            stopButtonView.visibility = if (running) View.VISIBLE else View.GONE
        }
        setEffectsMode(effectMode)
        evalHud("window.AuraUI && window.AuraUI.setRunning($running, $round, $maxRounds, ${JSONObject.quote(message)}, ${JSONObject.quote(phase)});")
    }

    override fun onResult(text: String, speak: Boolean) {
        mainHandler.post { stopButtonView.visibility = View.GONE }
        setEffectsMode("idle")
        evalHud("window.AuraUI && window.AuraUI.showResult(${JSONObject.quote(text)});")
        if (speak) tts?.speak(text.take(240), TextToSpeech.QUEUE_FLUSH, null, "aura_res")
    }

    override fun onToast(text: String, type: String) {
        evalHud("window.AuraUI && window.AuraUI.showToast(${JSONObject.quote(text)}, ${JSONObject.quote(type)});")
    }

    override fun onAskConfirm(label: String) {
        evalHud("window.AuraUI && window.AuraUI.showConfirm(${JSONObject.quote(label)});")
    }

    override fun onAskContinue(message: String) {
        evalHud("window.AuraUI && window.AuraUI.showContinue(${JSONObject.quote(message)});")
    }

    private fun startNativeVoice() {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                onToast("Spracherkennung auf diesem Gerät nicht verfügbar.", "error")
                return@post
            }
            speechRecognizer?.destroy()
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
                        setEffectsMode("idle")
                        evalHud("window.AuraUI.setVoiceListening(false);")
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        if (text.isNotBlank()) evalHud("window.AuraUI.setVoicePartial(${JSONObject.quote(text)});")
                    }
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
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
        }
    }

    private fun stopNativeVoice() {
        mainHandler.post {
            try { speechRecognizer?.stopListening(); speechRecognizer?.cancel() } catch (_: Exception) {}
            setEffectsMode("idle")
            evalHud("window.AuraUI.setVoiceListening(false);")
        }
    }

    inner class OverlayJsBridge {
        @JavascriptInterface fun setOverlayMode(visible: Boolean, needsInput: Boolean, needsTouch: Boolean) =
            updateOverlayBounds(visible, needsInput, needsTouch)
        @JavascriptInterface fun startAgent(goal: String) = engine.start(goal)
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
            .setContentTitle("AURA v1.0 bereit")
            .setContentText("Tippe auf die Frontkamera, um AURA zu starten.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}

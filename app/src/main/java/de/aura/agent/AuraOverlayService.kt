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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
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
    private lateinit var webView: WebView
    private lateinit var layoutParams: WindowManager.LayoutParams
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

        webView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(OverlayJsBridge(), "AuraBridge")
            loadUrl("file:///android_asset/overlay.html")
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val dp = resources.displayMetrics.density
        layoutParams = WindowManager.LayoutParams(
            (96 * dp).toInt(),
            (96 * dp).toInt(),
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (4 * dp).toInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }

        windowManager.addView(webView, layoutParams)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        engine.stop(silent = true)
        speechRecognizer?.destroy()
        tts?.shutdown()
        try { windowManager.removeView(webView) } catch (_: Exception) {}
        webView.destroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun evalJs(js: String) {
        mainHandler.post { try { webView.evaluateJavascript(js, null) } catch (_: Exception) {} }
    }

    private fun updateOverlayBounds(expanded: Boolean, needsInput: Boolean) {
        mainHandler.post {
            val dp = resources.displayMetrics.density
            if (expanded) {
                layoutParams.width = WindowManager.LayoutParams.MATCH_PARENT
                layoutParams.height = (380 * dp).toInt()
            } else {
                layoutParams.width = (96 * dp).toInt()
                layoutParams.height = (96 * dp).toInt()
            }
            layoutParams.flags = if (needsInput) {
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
            try {
                windowManager.updateViewLayout(webView, layoutParams)
                if (needsInput) {
                    webView.isFocusable = true
                    webView.isFocusableInTouchMode = true
                    webView.requestFocus()
                }
            } catch (_: Exception) {}
        }
    }

    override fun onHudUpdate(running: Boolean, round: Int, maxRounds: Int, message: String, phase: String) {
        evalJs("window.AuraUI && window.AuraUI.setRunning($running, $round, $maxRounds, ${JSONObject.quote(message)}, ${JSONObject.quote(phase)});")
    }

    override fun onResult(text: String, speak: Boolean) {
        evalJs("window.AuraUI && window.AuraUI.showResult(${JSONObject.quote(text)});")
        if (speak) tts?.speak(text.take(240), TextToSpeech.QUEUE_FLUSH, null, "aura_res")
    }

    override fun onToast(text: String, type: String) {
        evalJs("window.AuraUI && window.AuraUI.showToast(${JSONObject.quote(text)}, ${JSONObject.quote(type)});")
    }

    override fun onAskConfirm(label: String) {
        evalJs("window.AuraUI && window.AuraUI.showConfirm(${JSONObject.quote(label)});")
    }

    override fun onAskContinue(message: String) {
        evalJs("window.AuraUI && window.AuraUI.showContinue(${JSONObject.quote(message)});")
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
                    override fun onReadyForSpeech(params: Bundle?) { evalJs("window.AuraUI.setVoiceListening(true);") }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { evalJs("window.AuraUI.setVoiceListening(false);") }
                    override fun onError(error: Int) { evalJs("window.AuraUI.setVoiceListening(false);") }
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        evalJs("window.AuraUI.setVoiceResult(${JSONObject.quote(text)});")
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
            }
            speechRecognizer?.startListening(intent)
        }
    }

    inner class OverlayJsBridge {
        @JavascriptInterface fun setOverlayMode(expanded: Boolean, needsInput: Boolean) = updateOverlayBounds(expanded, needsInput)
        @JavascriptInterface fun startAgent(goal: String) = engine.start(goal)
        @JavascriptInterface fun stopAgent() = engine.stop(silent = false)
        @JavascriptInterface fun resolveConfirm(allowed: Boolean) = engine.resolveConfirm(allowed)
        @JavascriptInterface fun resolveContinue(wantsMore: Boolean) = engine.resolveContinue(wantsMore)
        @JavascriptInterface fun startVoiceInput() = startNativeVoice()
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
            .setContentTitle("AURA v0.7.2 aktiv")
            .setContentText("Tippe auf den schwebenden Orb, um einen Auftrag zu starten.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}

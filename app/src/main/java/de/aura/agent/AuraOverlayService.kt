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
import android.view.View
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
    private lateinit var effectsWebView: WebView
    private lateinit var effectsParams: WindowManager.LayoutParams
    private lateinit var hudWebView: WebView
    private lateinit var hudParams: WindowManager.LayoutParams
    private lateinit var engine: AuraAgentEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null

    private var savedOrbX = 0
    private var savedOrbY = 0
    private var dragStartX = 0
    private var dragStartY = 0
    private var isExpanded = false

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

        // WINDOW A: Fullscreen Edge-to-Edge Effects Layer (Touch-through!)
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
        }
        windowManager.addView(effectsWebView, effectsParams)

        // WINDOW B: Floating Orb & HUD
        val dm = resources.displayMetrics
        val dp = dm.density
        val orbBoxPx = (116 * dp).toInt()
        val defaultX = (dm.widthPixels - orbBoxPx) / 2
        val defaultY = (12 * dp).toInt()
        val (px, py) = AuraStorage.loadOrbPosition(this, defaultX, defaultY)
        savedOrbX = px.coerceIn(0, (dm.widthPixels - orbBoxPx).coerceAtLeast(0))
        savedOrbY = py.coerceIn(0, (dm.heightPixels - orbBoxPx).coerceAtLeast(0))

        hudWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(OverlayJsBridge(), "AuraBridge")
            loadUrl("file:///android_asset/overlay.html")
        }

        hudParams = WindowManager.LayoutParams(
            orbBoxPx,
            orbBoxPx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = savedOrbX
            y = savedOrbY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }
        windowManager.addView(hudWebView, hudParams)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        engine.stop(silent = true)
        speechRecognizer?.destroy()
        tts?.shutdown()
        try { windowManager.removeView(hudWebView) } catch (_: Exception) {}
        try { windowManager.removeView(effectsWebView) } catch (_: Exception) {}
        hudWebView.destroy()
        effectsWebView.destroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun evalHud(js: String) {
        mainHandler.post { try { hudWebView.evaluateJavascript(js, null) } catch (_: Exception) {} }
    }

    private fun evalEffects(js: String) {
        mainHandler.post { try { effectsWebView.evaluateJavascript(js, null) } catch (_: Exception) {} }
    }

    private fun updateOverlayBounds(expanded: Boolean, needsInput: Boolean) {
        mainHandler.post {
            isExpanded = expanded
            val dm = resources.displayMetrics
            val dp = dm.density
            val orbBoxPx = (116 * dp).toInt()
            if (expanded) {
                hudParams.width = WindowManager.LayoutParams.MATCH_PARENT
                hudParams.height = (380 * dp).toInt()
                hudParams.x = 0
                hudParams.y = savedOrbY.coerceAtMost((dm.heightPixels * 0.45f).toInt())
            } else {
                hudParams.width = orbBoxPx
                hudParams.height = orbBoxPx
                hudParams.x = savedOrbX
                hudParams.y = savedOrbY
            }
            hudParams.flags = if (needsInput) {
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            } else {
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
            try {
                windowManager.updateViewLayout(hudWebView, hudParams)
                if (needsInput) {
                    hudWebView.isFocusable = true
                    hudWebView.isFocusableInTouchMode = true
                    hudWebView.requestFocus()
                }
            } catch (_: Exception) {}
        }
    }

    override fun onHudUpdate(running: Boolean, round: Int, maxRounds: Int, message: String, phase: String) {
        val isThinking = running && (phase == "thinking" || phase == "verifying")
        mainHandler.post {
            effectsWebView.visibility = if (running) View.VISIBLE else View.GONE
            val dm = resources.displayMetrics
            val xRatio = if (isExpanded) 0.5 else ((savedOrbX + 58 * dm.density) / dm.widthPixels.coerceAtLeast(1)).toDouble()
            val yRatio = ((savedOrbY + 58 * dm.density) / dm.heightPixels.coerceAtLeast(1)).toDouble()
            evalEffects("window.AuraEffects && window.AuraEffects.setState($running, $isThinking, $xRatio, $yRatio);")
        }
        evalHud("window.AuraUI && window.AuraUI.setRunning($running, $round, $maxRounds, ${JSONObject.quote(message)}, ${JSONObject.quote(phase)});")
    }

    override fun onResult(text: String, speak: Boolean) {
        mainHandler.post { effectsWebView.visibility = View.GONE }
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
                    override fun onReadyForSpeech(params: Bundle?) { evalHud("window.AuraUI.setVoiceListening(true);") }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { evalHud("window.AuraUI.setVoiceListening(false);") }
                    override fun onError(error: Int) { evalHud("window.AuraUI.setVoiceListening(false);") }
                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                        evalHud("window.AuraUI.setVoiceResult(${JSONObject.quote(text)});")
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
        @JavascriptInterface fun onDragStart() {
            mainHandler.post { dragStartX = savedOrbX; dragStartY = savedOrbY }
        }
        @JavascriptInterface fun onDragMove(dxCss: Float, dyCss: Float) {
            mainHandler.post {
                if (isExpanded) return@post
                val dm = resources.displayMetrics
                val dp = dm.density
                val orbBoxPx = (116 * dp).toInt()
                savedOrbX = (dragStartX + (dxCss * dp).toInt()).coerceIn(0, (dm.widthPixels - orbBoxPx).coerceAtLeast(0))
                savedOrbY = (dragStartY + (dyCss * dp).toInt()).coerceIn(0, (dm.heightPixels - orbBoxPx).coerceAtLeast(0))
                hudParams.x = savedOrbX
                hudParams.y = savedOrbY
                try { windowManager.updateViewLayout(hudWebView, hudParams) } catch (_: Exception) {}
            }
        }
        @JavascriptInterface fun onDragEnd() {
            mainHandler.post { AuraStorage.saveOrbPosition(this@AuraOverlayService, savedOrbX, savedOrbY) }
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
            .setContentTitle("AURA v0.8.0 aktiv")
            .setContentText("Tippe auf den schwebenden Orb, um einen Auftrag zu starten.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}

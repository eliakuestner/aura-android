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
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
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
    private lateinit var pauseBtn: ImageView
    private lateinit var inputRow: LinearLayout
    private lateinit var overlayInput: EditText
    private lateinit var overlayMicBtn: ImageView
    private lateinit var thoughtParams: WindowManager.LayoutParams

    private lateinit var engine: AuraAgentEngine
    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var speechRecognizer: SpeechRecognizer? = null

    private var voiceTarget: String = "hud" // "hud" | "overlay_input"
    private var inputMode: String = "none"    // "none" | "interject" | "ask_user"
    private var lastPreferTop: Boolean = false
    private var effectsActive: Boolean = false

    // Screenshot self-hide state
    private var hiddenForCapture: Boolean = false
    private var savedEffectsVis: Int = View.GONE
    private var savedHudVis: Int = View.VISIBLE
    private var savedThoughtVis: Int = View.GONE
    private var savedCamVis: Int = View.VISIBLE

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

        // WINDOW A: Fullscreen Organic Sweep + Top-Edge Aura + 3D Morph + Edge Glow (smoothly fades in/out)
        effectsWebView = WebView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            alpha = 0f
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

        // WINDOW B: Compact Interactive HUD (Prompt Top OR Result Card Bottom OR Handover/Confirm Pill)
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

        // WINDOW D: Material You Thought Pill + Vector Pause/Play & Stop + Zwischenruf / ask_user Bar
        buildNativeThoughtWindow(overlayType, dp)

        AuraAccessibilityService.dodgeOverlayCallback = { placeAtTop ->
            mainHandler.post {
                lastPreferTop = placeAtTop
                if (inputMode == "none") positionThoughtPill(placeAtTop)
            }
        }
        AuraAccessibilityService.setOverlayHiddenForCaptureCallback = { hidden ->
            setOverlayHiddenForCapture(hidden)
        }
    }

    private suspend fun setOverlayHiddenForCapture(hidden: Boolean) {
        val done = CompletableDeferred<Unit>()
        mainHandler.post {
            if (hidden && !hiddenForCapture) {
                hiddenForCapture = true
                effectsWebView.animate().cancel()
                savedEffectsVis = if (effectsActive) View.VISIBLE else View.GONE
                savedHudVis = hudWebView.visibility
                savedThoughtVis = thoughtContainer.visibility
                savedCamVis = cameraTriggerView.visibility
                effectsWebView.visibility = View.INVISIBLE
                hudWebView.visibility = View.INVISIBLE
                thoughtContainer.visibility = View.INVISIBLE
                cameraTriggerView.visibility = View.INVISIBLE
            } else if (!hidden && hiddenForCapture) {
                hiddenForCapture = false
                effectsWebView.visibility = savedEffectsVis
                effectsWebView.alpha = if (savedEffectsVis == View.VISIBLE) 1f else 0f
                hudWebView.visibility = savedHudVis
                thoughtContainer.visibility = savedThoughtVis
                cameraTriggerView.visibility = savedCamVis
            }
            done.complete(Unit)
        }
        withTimeoutOrNull(300L) { done.await() }
    }

    private fun styleCircleIconBtn(view: ImageView, iconRes: Int, bgColor: Int, iconTint: Int) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bgColor)
        }
        view.setImageResource(iconRes)
        view.setColorFilter(iconTint)
    }

    private fun buildNativeThoughtWindow(overlayType: Int, dp: Float) {
        val surfaceColor = colorInt(android.R.color.system_neutral1_900, "#1A1E28")
        val surfaceHighColor = colorInt(android.R.color.system_neutral2_800, "#252B38")
        val primaryColor = colorInt(android.R.color.system_accent1_200, "#A8C7FA")
        val onPrimaryColor = colorInt(android.R.color.system_accent1_800, "#062E6F")
        val textColor = colorInt(android.R.color.system_neutral1_100, "#E6E8F0")
        val mutedColor = Color.parseColor("#A0A8B8")

        // Generous padding + clipChildren/clipToPadding = false completely eliminates rectangular shadow corner artifacts!
        thoughtContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.TRANSPARENT)
            clipChildren = false
            clipToPadding = false
            visibility = View.GONE
            setPadding((18 * dp).toInt(), (18 * dp).toInt(), (18 * dp).toInt(), (26 * dp).toInt())
        }

        val fabRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            clipChildren = false
            clipToPadding = false
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8 * dp).toInt()
            }
        }
        val fabSize = (48 * dp).toInt()
        val fabPad = (12 * dp).toInt()

        pauseBtn = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(fabPad, fabPad, fabPad, fabPad)
            elevation = 4 * dp
            contentDescription = "Pause"
            layoutParams = LinearLayout.LayoutParams(fabSize, fabSize).apply {
                rightMargin = (14 * dp).toInt()
            }
            setOnClickListener {
                if (inputMode == "ask_user") submitOverlayInput()
                else engine.togglePause()
            }
        }
        styleCircleIconBtn(pauseBtn, R.drawable.ic_aura_pause, surfaceHighColor, textColor)
        fabRow.addView(pauseBtn)

        val stopBtn = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(fabPad, fabPad, fabPad, fabPad)
            elevation = 4 * dp
            contentDescription = "Stopp"
            layoutParams = LinearLayout.LayoutParams(fabSize, fabSize)
            setOnClickListener {
                if (inputMode == "ask_user") {
                    hideKeyboard(overlayInput)
                    if (voiceTarget == "overlay_input") stopNativeVoice()
                    inputMode = "none"
                    engine.resolveAskUser(null)
                } else {
                    engine.stop(silent = false)
                }
            }
        }
        styleCircleIconBtn(stopBtn, R.drawable.ic_aura_close, Color.parseColor("#D93025"), Color.WHITE)
        fabRow.addView(stopBtn)
        thoughtContainer.addView(fabRow)

        // Material 3 Expressive Surface Card — clean 28dp rounded corners, soft unclipped shadow
        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 28 * dp
            setColor(surfaceColor)
        }
        val cardBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            background = cardBg
            elevation = 6 * dp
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

        // Collapsible Input Row (Zwischenruf when paused OR direct Answer when ask_user)
        val inputBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24 * dp
            setColor(surfaceHighColor)
        }
        inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            background = inputBg
            visibility = View.GONE
            setPadding((14 * dp).toInt(), (5 * dp).toInt(), (5 * dp).toInt(), (5 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (12 * dp).toInt()
            }
        }

        overlayInput = EditText(this).apply {
            hint = "Zwischenruf eingeben…"
            setHintTextColor(mutedColor)
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setBackgroundColor(Color.TRANSPARENT)
            maxLines = 3
            imeOptions = EditorInfo.IME_ACTION_SEND
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submitOverlayInput()
                    true
                } else false
            }
        }
        inputRow.addView(overlayInput)

        val btnSmall = (40 * dp).toInt()
        val smallPad = (10 * dp).toInt()

        overlayMicBtn = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(smallPad, smallPad, smallPad, smallPad)
            contentDescription = "Mikrofon"
            layoutParams = LinearLayout.LayoutParams(btnSmall, btnSmall).apply {
                leftMargin = (6 * dp).toInt()
            }
            setOnClickListener {
                if (speechRecognizer != null && voiceTarget == "overlay_input") {
                    stopNativeVoice()
                } else {
                    startNativeVoice(target = "overlay_input")
                }
            }
        }
        styleCircleIconBtn(overlayMicBtn, R.drawable.ic_aura_mic, colorInt(android.R.color.system_neutral2_700, "#2E3543"), textColor)
        inputRow.addView(overlayMicBtn)

        val sendBtn = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(smallPad, smallPad, smallPad, smallPad)
            contentDescription = "Senden"
            layoutParams = LinearLayout.LayoutParams(btnSmall, btnSmall).apply {
                leftMargin = (6 * dp).toInt()
            }
            setOnClickListener { submitOverlayInput() }
        }
        styleCircleIconBtn(sendBtn, R.drawable.ic_aura_send, primaryColor, onPrimaryColor)
        inputRow.addView(sendBtn)

        cardBox.addView(inputRow)
        thoughtContainer.addView(cardBox)

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

        thoughtParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (28 * dp).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) fitInsetsTypes = 0
        }
        windowManager.addView(thoughtContainer, thoughtParams)
    }

    private fun submitOverlayInput() {
        val text = overlayInput.text?.toString()?.trim().orEmpty()
        val mode = inputMode
        if (voiceTarget == "overlay_input") stopNativeVoice()
        overlayInput.setText("")
        hideKeyboard(overlayInput)
        if (mode == "ask_user") {
            if (text.isBlank()) {
                onToast("Bitte gib eine kurze Antwort ein.", "info")
                return
            }
            setThoughtInputMode("none")
            engine.resolveAskUser(text)
        } else {
            setThoughtInputMode("none")
            engine.injectInterjectionAndResume(text)
        }
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {}
    }

    private fun positionThoughtPill(atTop: Boolean) {
        if (!hiddenForCapture && thoughtContainer.visibility != View.VISIBLE) return
        val dm = resources.displayMetrics
        val dp = dm.density
        val newGravity = if (atTop) (Gravity.TOP or Gravity.CENTER_HORIZONTAL) else (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        val newY = if (atTop) (dm.heightPixels * 0.25f).toInt() else (28 * dp).toInt()
        if (thoughtParams.gravity != newGravity || thoughtParams.y != newY) {
            thoughtParams.gravity = newGravity
            thoughtParams.y = newY
            try { windowManager.updateViewLayout(thoughtContainer, thoughtParams) } catch (_: Exception) {}
        }
    }

    private fun setThoughtInputMode(mode: String) {
        val dp = resources.displayMetrics.density
        val surfaceHighColor = colorInt(android.R.color.system_neutral2_800, "#252B38")
        val primaryColor = colorInt(android.R.color.system_accent1_200, "#A8C7FA")
        val onPrimaryColor = colorInt(android.R.color.system_accent1_800, "#062E6F")
        val textColor = colorInt(android.R.color.system_neutral1_100, "#E6E8F0")

        inputMode = mode
        val interactive = (mode == "interject" || mode == "ask_user")
        if (interactive) {
            if (mode == "interject") {
                pauseBtn.visibility = View.VISIBLE
                pauseBtn.contentDescription = "Weiter"
                styleCircleIconBtn(pauseBtn, R.drawable.ic_aura_play, primaryColor, onPrimaryColor)
                overlayInput.hint = "Zwischenruf eingeben…"
            } else {
                pauseBtn.visibility = View.GONE
                overlayInput.hint = "Deine Antwort…"
            }
            inputRow.visibility = View.VISIBLE
            if (hiddenForCapture) savedThoughtVis = View.VISIBLE else thoughtContainer.visibility = View.VISIBLE
            thoughtParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            thoughtParams.y = (6 * dp).toInt()
            thoughtParams.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            thoughtParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                thoughtParams.fitInsetsTypes = WindowInsets.Type.ime() or WindowInsets.Type.navigationBars()
            }
            setEffectsMode("idle")
        } else {
            hideKeyboard(overlayInput)
            if (voiceTarget == "overlay_input") stopNativeVoice()
            overlayInput.setText("")
            inputRow.visibility = View.GONE
            pauseBtn.visibility = View.VISIBLE
            pauseBtn.contentDescription = "Pause"
            styleCircleIconBtn(pauseBtn, R.drawable.ic_aura_pause, surfaceHighColor, textColor)
            thoughtParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                thoughtParams.fitInsetsTypes = 0
            }
            val dm = resources.displayMetrics
            thoughtParams.gravity = if (lastPreferTop) (Gravity.TOP or Gravity.CENTER_HORIZONTAL) else (Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            thoughtParams.y = if (lastPreferTop) (dm.heightPixels * 0.25f).toInt() else (28 * dp).toInt()
        }
        try { windowManager.updateViewLayout(thoughtContainer, thoughtParams) } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        AuraAccessibilityService.dodgeOverlayCallback = null
        AuraAccessibilityService.setOverlayHiddenForCaptureCallback = null
        engine.stop(silent = true)
        releaseRecognizer()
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

    // Smooth native Alpha Fade-In / Fade-Out for wake-up & sleep transitions!
    private fun setEffectsMode(mode: String) {
        mainHandler.post {
            val wantActive = (mode != "idle")
            effectsActive = wantActive
            try {
                effectsWebView.evaluateJavascript(
                    "window.AuraEffects && window.AuraEffects.setMode(${JSONObject.quote(mode)});",
                    null
                )
            } catch (_: Exception) {}

            if (hiddenForCapture) {
                savedEffectsVis = if (wantActive) View.VISIBLE else View.GONE
                return@post
            }

            effectsWebView.animate().cancel()
            if (wantActive) {
                if (effectsWebView.visibility != View.VISIBLE) {
                    effectsWebView.alpha = 0f
                    effectsWebView.visibility = View.VISIBLE
                }
                if (effectsWebView.alpha < 0.99f) {
                    effectsWebView.animate()
                        .alpha(1f)
                        .setDuration(380L)
                        .setInterpolator(DecelerateInterpolator())
                        .start()
                }
            } else {
                if (effectsWebView.visibility == View.VISIBLE) {
                    effectsWebView.animate()
                        .alpha(0f)
                        .setDuration(280L)
                        .setInterpolator(DecelerateInterpolator())
                        .withEndAction {
                            if (!effectsActive && !hiddenForCapture) {
                                effectsWebView.visibility = View.GONE
                            }
                        }
                        .start()
                }
            }
        }
    }

    private fun applyHudWindowMode(mode: String) {
        mainHandler.post {
            val dp = resources.displayMetrics.density
            when (mode) {
                "prompt" -> {
                    hudParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    hudParams.height = (260 * dp).toInt()
                    hudParams.flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) hudParams.fitInsetsTypes = 0
                }
                "result" -> {
                    hudParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    hudParams.height = (430 * dp).toInt()
                    hudParams.flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    hudParams.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        hudParams.fitInsetsTypes = WindowInsets.Type.ime() or WindowInsets.Type.navigationBars()
                    }
                }
                "confirm" -> {
                    hudParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    hudParams.height = (235 * dp).toInt()
                    hudParams.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) hudParams.fitInsetsTypes = 0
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
            !running || inputMode != "none" -> "idle"
            isThinking -> "thinking"
            else -> "acting"
        }
        mainHandler.post {
            lastPreferTop = preferTop
            val targetVis = if (running) View.VISIBLE else View.GONE
            if (hiddenForCapture) savedThoughtVis = targetVis
            else thoughtContainer.visibility = targetVis
            if (running) {
                if (message.isNotBlank()) thoughtTextView.text = message
                if (inputMode == "none") positionThoughtPill(preferTop)
            } else if (inputMode != "none") {
                setThoughtInputMode("none")
            }
        }
        setEffectsMode(effectMode)
        evalHud("window.AuraUI && window.AuraUI.setRunning($running);")
    }

    override fun onPauseStateChanged(paused: Boolean, message: String) {
        mainHandler.post {
            if (message.isNotBlank()) thoughtTextView.text = message
            if (paused) setThoughtInputMode("interject")
            else if (inputMode == "interject") setThoughtInputMode("none")
        }
    }

    override fun onAskUser(question: String) {
        mainHandler.post {
            thoughtTextView.text = question
            setThoughtInputMode("ask_user")
            setEffectsMode("idle")
        }
    }

    override fun onHandover(message: String) {
        mainHandler.post {
            if (inputMode != "none") setThoughtInputMode("none")
            if (hiddenForCapture) savedThoughtVis = View.GONE
            else thoughtContainer.visibility = View.GONE
            setEffectsMode("idle")
        }
        evalHud("window.AuraUI && window.AuraUI.showHandover(${JSONObject.quote(message)});")
    }

    override fun onResult(text: String, speak: Boolean) {
        mainHandler.post {
            if (inputMode != "none") setThoughtInputMode("none")
            if (hiddenForCapture) savedThoughtVis = View.GONE
            else thoughtContainer.visibility = View.GONE
        }
        setEffectsMode("idle")
        evalHud("window.AuraUI && window.AuraUI.showResult(${JSONObject.quote(text)});")
        if (speak) tts?.speak(text.take(240), TextToSpeech.QUEUE_FLUSH, null, "aura_res")
    }

    override fun onToast(text: String, type: String) {
        mainHandler.post { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    override fun onAskConfirm(label: String) {
        mainHandler.post {
            if (inputMode != "none") setThoughtInputMode("none")
            if (hiddenForCapture) savedThoughtVis = View.GONE
            else thoughtContainer.visibility = View.GONE
        }
        evalHud("window.AuraUI && window.AuraUI.showConfirm(${JSONObject.quote(label)});")
    }

    override fun onAskContinue(message: String) {
        mainHandler.post {
            if (inputMode != "none") setThoughtInputMode("none")
            if (hiddenForCapture) savedThoughtVis = View.GONE
            else thoughtContainer.visibility = View.GONE
        }
        evalHud("window.AuraUI && window.AuraUI.showContinue(${JSONObject.quote(message)});")
    }

    private fun releaseRecognizer() {
        try { speechRecognizer?.cancel() } catch (_: Exception) {}
        try { speechRecognizer?.destroy() } catch (_: Exception) {}
        speechRecognizer = null
    }

    private fun setOverlayMicVisual(active: Boolean) {
        val bg = if (active) Color.parseColor("#10B981") else colorInt(android.R.color.system_neutral2_700, "#2E3543")
        val fg = if (active) Color.WHITE else colorInt(android.R.color.system_neutral1_100, "#E6E8F0")
        styleCircleIconBtn(overlayMicBtn, R.drawable.ic_aura_mic, bg, fg)
    }

    private fun startNativeVoice(target: String = "hud", retryCount: Int = 0) {
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                onToast("Spracherkennung auf diesem Gerät nicht verfügbar.", "error")
                return@post
            }
            voiceTarget = target
            releaseRecognizer()
            mainHandler.postDelayed({
                try {
                    speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                        setRecognitionListener(object : RecognitionListener {
                            override fun onReadyForSpeech(params: Bundle?) {
                                setEffectsMode("listening")
                                if (voiceTarget == "overlay_input") {
                                    setOverlayMicVisual(true)
                                    overlayInput.hint = "Ich höre zu…"
                                } else {
                                    evalHud("window.AuraUI.setVoiceListening(true);")
                                }
                            }
                            override fun onBeginningOfSpeech() {}
                            override fun onRmsChanged(rmsdB: Float) {}
                            override fun onBufferReceived(buffer: ByteArray?) {}
                            override fun onEndOfSpeech() {
                                if (voiceTarget == "overlay_input") setOverlayMicVisual(false)
                                else evalHud("window.AuraUI.setVoiceListening(false);")
                            }
                            override fun onError(error: Int) {
                                releaseRecognizer()
                                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY && retryCount < 1) {
                                    mainHandler.postDelayed({ startNativeVoice(target, retryCount + 1) }, 260L)
                                    return
                                }
                                setEffectsMode("idle")
                                if (voiceTarget == "overlay_input") {
                                    setOverlayMicVisual(false)
                                    overlayInput.hint = if (inputMode == "ask_user") "Deine Antwort…" else "Zwischenruf eingeben…"
                                } else {
                                    evalHud("window.AuraUI.setVoiceListening(false);")
                                }
                            }
                            override fun onPartialResults(partialResults: Bundle?) {
                                val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                                if (text.isBlank()) return
                                if (voiceTarget == "overlay_input") {
                                    overlayInput.setText(text)
                                    overlayInput.setSelection(text.length)
                                } else {
                                    evalHud("window.AuraUI.setVoicePartial(${JSONObject.quote(text)});")
                                }
                            }
                            override fun onResults(results: Bundle?) {
                                val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                                releaseRecognizer()
                                setEffectsMode("idle")
                                if (voiceTarget == "overlay_input") {
                                    setOverlayMicVisual(false)
                                    overlayInput.hint = if (inputMode == "ask_user") "Deine Antwort…" else "Zwischenruf eingeben…"
                                    if (text.isNotBlank()) {
                                        overlayInput.setText(text)
                                        submitOverlayInput()
                                    }
                                } else {
                                    evalHud("window.AuraUI.setVoiceResult(${JSONObject.quote(text)});")
                                }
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
                    if (voiceTarget == "overlay_input") setOverlayMicVisual(false)
                    else evalHud("window.AuraUI.setVoiceListening(false);")
                }
            }, 140L)
        }
    }

    private fun stopNativeVoice() {
        mainHandler.post {
            releaseRecognizer()
            setEffectsMode("idle")
            if (voiceTarget == "overlay_input") {
                setOverlayMicVisual(false)
                overlayInput.hint = if (inputMode == "ask_user") "Deine Antwort…" else "Zwischenruf eingeben…"
            } else {
                evalHud("window.AuraUI.setVoiceListening(false);")
            }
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
        @JavascriptInterface fun startVoiceInput() = startNativeVoice("hud")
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
            .setContentTitle("AURA v2.1.1 bereit")
            .setContentText("Tippe auf die Frontkamera, um AURA zu starten.")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }
}

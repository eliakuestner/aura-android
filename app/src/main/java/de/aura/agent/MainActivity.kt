package de.aura.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            addJavascriptInterface(SettingsBridge(), "SettingsBridge")
            loadUrl("file:///android_asset/settings.html")
        }
        setContentView(webView)
        requestRuntimePermissions()
    }

    override fun onResume() {
        super.onResume()
        webView.evaluateJavascript("window.onAppResume && window.onAppResume();", null)
    }

    private fun requestRuntimePermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
        }
    }

    inner class SettingsBridge {
        @JavascriptInterface fun getConfigJson(): String = AuraStorage.configToJson(AuraStorage.loadConfig(this@MainActivity))
        @JavascriptInterface fun saveConfigJson(json: String) = AuraStorage.saveConfig(this@MainActivity, AuraStorage.configFromJson(json))
        @JavascriptInterface fun getStatusJson(): String {
            val counts = AuraStorage.getQuotaCounts(this@MainActivity)
            val mem = AuraStorage.getSessionMemory(this@MainActivity)
            return JSONObject().apply {
                put("hasOverlay", Settings.canDrawOverlays(this@MainActivity))
                put("hasAccessibility", AuraAccessibilityService.instance != null)
                put("overlayRunning", AuraOverlayService.isRunning)
                put("hydrogenCount", counts["gemini-4-hydrogen"] ?: 0)
                put("flashCount", counts["gemini-3.5-flash-lite"] ?: 0)
                put("memoryCount", mem.size)
            }.toString()
        }
        @JavascriptInterface fun requestOverlayPermission() {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        @JavascriptInterface fun requestAccessibilityPermission() {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        @JavascriptInterface fun toggleOverlay() {
            if (AuraOverlayService.isRunning) {
                stopService(Intent(this@MainActivity, AuraOverlayService::class.java))
            } else {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    requestOverlayPermission(); return
                }
                val svc = Intent(this@MainActivity, AuraOverlayService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc) else startService(svc)
            }
        }
        @JavascriptInterface fun clearMemory() = AuraStorage.clearSessionMemory(this@MainActivity)
        @JavascriptInterface fun testApi(json: String) {
            val cfg = AuraStorage.configFromJson(json)
            scope.launch {
                val (ok, msg) = GeminiClient.testConnection(cfg)
                webView.evaluateJavascript("window.onApiTestResult && window.onApiTestResult($ok, ${JSONObject.quote(msg)});", null)
            }
        }
    }
}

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
        // Ensure installed apps inventory is cached on first launch
        AuraStorage.getInstalledApps(this)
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
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
    }

    private fun colorHex(resId: Int): String = String.format("#%06X", ContextCompat.getColor(this, resId) and 0xFFFFFF)

    inner class SettingsBridge {
        @JavascriptInterface
        fun getDynamicColorsJson(): String {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return "{}"
            return try {
                JSONObject().apply {
                    put("bg", colorHex(android.R.color.system_neutral1_900))
                    put("surface", colorHex(android.R.color.system_neutral1_800))
                    put("surfaceHigh", colorHex(android.R.color.system_neutral2_800))
                    put("primary", colorHex(android.R.color.system_accent1_200))
                    put("onPrimary", colorHex(android.R.color.system_accent1_800))
                    put("primaryContainer", colorHex(android.R.color.system_accent1_700))
                    put("onPrimaryContainer", colorHex(android.R.color.system_accent1_100))
                }.toString()
            } catch (_: Exception) { "{}" }
        }

        @JavascriptInterface fun getConfigJson(): String = AuraStorage.configToJson(AuraStorage.loadConfig(this@MainActivity))
        @JavascriptInterface fun saveConfigJson(json: String) = AuraStorage.saveConfig(this@MainActivity, AuraStorage.configFromJson(json))
        @JavascriptInterface fun rescanApps(): Int = AuraStorage.scanAndCacheInstalledApps(this@MainActivity).size

        @JavascriptInterface
        fun getStatusJson(): String {
            val counts = AuraStorage.getQuotaCounts(this@MainActivity)
            val mem = AuraStorage.getSessionMemory(this@MainActivity)
            val appsCount = AuraStorage.getInstalledApps(this@MainActivity).size
            return JSONObject().apply {
                put("hasOverlay", Settings.canDrawOverlays(this@MainActivity))
                put("hasAccessibility", AuraAccessibilityService.instance != null)
                put("overlayRunning", AuraOverlayService.isRunning)
                put("installedAppsCount", appsCount)
                put("flash35Count", counts["gemini-3.5-flash-lite"] ?: 0)
                put("flash31Count", counts["gemini-3.1-flash-lite"] ?: 0)
                put("hydrogenCount", counts["gemini-4-hydrogen"] ?: 0)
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
                if (!Settings.canDrawOverlays(this@MainActivity)) { requestOverlayPermission(); return }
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

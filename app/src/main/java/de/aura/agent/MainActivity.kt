package de.aura.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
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
        DeviceProfile.loadProfile(this)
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
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CONTACTS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) ActivityCompat.requestPermissions(this, needed.toTypedArray(), 101)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        webView.evaluateJavascript("window.onAppResume && window.onAppResume();", null)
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
        @JavascriptInterface fun rescanApps(): Int = DeviceProfile.scanDevice(this@MainActivity).apps.size

        @JavascriptInterface
        fun getStatusJson(): String {
            val counts = AuraStorage.getQuotaCounts(this@MainActivity)
            val mem = AuraStorage.getSessionMemory(this@MainActivity)
            val profile = DeviceProfile.loadProfile(this@MainActivity)
            return JSONObject().apply {
                put("hasOverlay", Settings.canDrawOverlays(this@MainActivity))
                put("hasAccessibility", AuraAccessibilityService.instance != null)
                put("hasContacts", ContactResolver.hasContactsPermission(this@MainActivity))
                put("overlayRunning", AuraOverlayService.isRunning)
                put("installedAppsCount", profile.apps.size)
                put("deviceSummary", DeviceProfile.getUiSummary(this@MainActivity))
                val gemma26 = counts["gemma-4-26b-a4b-it"] ?: 0
                val gemma31 = counts["gemma-4-31b-it"] ?: 0
                put("flash31Count", counts["gemini-3.1-flash-lite"] ?: 0)
                put("flash38Count", counts["gemini-3.8-flash"] ?: 0)
                put("gemma26Count", gemma26)
                put("gemma31Count", gemma31)
                put("gemma4Count", gemma26 + gemma31)
                put("flash35Count", counts["gemini-3.5-flash-lite"] ?: 0)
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
        @JavascriptInterface fun requestContactsPermission() {
            ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.READ_CONTACTS), 102)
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
        @JavascriptInterface fun getDebugReportsJson(): String = AuraDebugLogger.getReportsJson(this@MainActivity)
        @JavascriptInterface fun clearDebugReports() = AuraDebugLogger.clearReports(this@MainActivity)
        @JavascriptInterface fun copyDebugReport(runId: String): Boolean {
            val txt = AuraDebugLogger.formatReportAsText(this@MainActivity, runId) ?: return false
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("AURA Debug", txt))
            runOnUiThread { Toast.makeText(this@MainActivity, "Debug-Bericht kopiert.", Toast.LENGTH_SHORT).show() }
            return true
        }
        @JavascriptInterface fun testApi(json: String) {
            val cfg = AuraStorage.configFromJson(json)
            scope.launch {
                val (ok, msg) = GeminiClient.testConnection(cfg)
                webView.evaluateJavascript("window.onApiTestResult && window.onApiTestResult($ok, ${JSONObject.quote(msg)});", null)
            }
        }
    }
}

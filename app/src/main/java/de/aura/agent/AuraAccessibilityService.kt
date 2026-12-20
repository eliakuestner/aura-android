package de.aura.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

data class UiElement(
    val id: Int,
    val className: String,
    val label: String,
    val clickable: Boolean,
    val editable: Boolean,
    val blocked: Boolean,
    val rect: Rect,
    val centerXNorm: Double,
    val centerYNorm: Double
)

data class ScreenSnapshot(
    val packageName: String,
    val screenText: String,
    val elements: List<UiElement>,
    val screenshotBase64: String? = null,
    val keyboardOpen: Boolean = false
)

data class TypeResult(
    val typedOk: Boolean,
    val submittedOk: Boolean,
    val detail: String
)

class AuraAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AuraAccessibilityService? = null
            private set

        @Volatile
        var dodgeOverlayCallback: ((Boolean) -> Unit)? = null
    }

    private val nodeMap = mutableMapOf<Int, AccessibilityNodeInfo>()
    private val blockedSignatures = mutableMapOf<String, Int>()
    private var lastKeyboardOpen = false

    override fun onServiceConnected() { super.onServiceConnected(); instance = this }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val kbNow = isKeyboardOpen()
        if (kbNow != lastKeyboardOpen) {
            lastKeyboardOpen = kbNow
            dodgeOverlayCallback?.invoke(kbNow)
        }
    }

    override fun onInterrupt() {}
    override fun onDestroy() { super.onDestroy(); if (instance === this) instance = null }

    fun isKeyboardOpen(): Boolean {
        return try {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Exception) { false }
    }

    fun markElementBlocked(id: Int, untilRound: Int) {
        blockedSignatures[getElementLabel(id)] = untilRound
    }

    fun captureScreenSnapshot(screenshotBase64: String? = null, currentRound: Int = 1): ScreenSnapshot {
        nodeMap.clear()
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val kbOpen = isKeyboardOpen()

        val root = rootInActiveWindow ?: return ScreenSnapshot(
            packageName = "unknown", screenText = "(Kein aktives Fenster erkannt)",
            elements = emptyList(), screenshotBase64 = screenshotBase64, keyboardOpen = kbOpen
        )

        val pkg = root.packageName?.toString() ?: "unknown"
        val elements = mutableListOf<UiElement>()
        val textParts = mutableListOf<String>()
        var idCounter = 1

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 28 || elements.size >= 85) return
            if (!node.isVisibleToUser) return

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
            val label = (text.ifBlank { desc }.ifBlank { hint }).replace(Regex("\\s+"), " ").take(72)

            if (text.isNotBlank() && textParts.size < 60) textParts.add(text.take(120))

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val validBounds = rect.width() >= 8 && rect.height() >= 8 &&
                rect.bottom > 0 && rect.top < screenH && rect.right > 0 && rect.left < screenW

            val isInteractive = node.isClickable || node.isEditable || node.isCheckable || node.isScrollable || node.isLongClickable
            if (validBounds && isInteractive && (label.isNotBlank() || node.isEditable)) {
                val id = idCounter++
                nodeMap[id] = node
                val shortClass = node.className?.toString()?.substringAfterLast('.') ?: "View"
                val finalLabel = label.ifBlank { "(Eingabefeld)" }
                val isBlocked = (blockedSignatures[finalLabel.take(36)] ?: 0) >= currentRound
                elements.add(
                    UiElement(
                        id = id, className = shortClass, label = finalLabel,
                        clickable = node.isClickable, editable = node.isEditable, blocked = isBlocked,
                        rect = rect,
                        centerXNorm = rect.exactCenterX().toDouble() / screenW.toDouble(),
                        centerYNorm = rect.exactCenterY().toDouble() / screenH.toDouble()
                    )
                )
            }
            for (i in 0 until node.childCount) traverse(node.getChild(i), depth + 1)
        }

        traverse(root, 0)
        return ScreenSnapshot(pkg, textParts.distinct().joinToString(" · ").take(1800), elements, screenshotBase64, kbOpen)
    }

    suspend fun takeVisionScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(4500L) {
            suspendCancellableCoroutine { cont ->
                try {
                    takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(screenshot.hardwareBuffer, screenshot.colorSpace)
                                screenshot.hardwareBuffer.close()
                                if (hwBitmap == null) { if (cont.isActive) cont.resume(null); return }
                                val soft = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap.recycle()
                                val targetW = 480
                                val scale = targetW.toFloat() / soft.width.coerceAtLeast(1)
                                val scaled = if (scale < 1f) Bitmap.createScaledBitmap(soft, targetW, (soft.height * scale).toInt().coerceAtLeast(1), true) else soft
                                if (scaled !== soft) soft.recycle()
                                val baos = ByteArrayOutputStream()
                                scaled.compress(Bitmap.CompressFormat.JPEG, 65, baos)
                                scaled.recycle()
                                if (cont.isActive) cont.resume(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                            } catch (_: Exception) { if (cont.isActive) cont.resume(null) }
                        }
                        override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
                    })
                } catch (_: Exception) { if (cont.isActive) cont.resume(null) }
            }
        }
    }

    fun findElementIdByLabel(query: String): Int? {
        val q = query.trim().lowercase()
        if (q.isBlank()) return null
        var exactId: Int? = null
        var partialId: Int? = null
        for ((id, node) in nodeMap) {
            val t = node.text?.toString()?.trim()?.lowercase().orEmpty()
            val d = node.contentDescription?.toString()?.trim()?.lowercase().orEmpty()
            if (t == q || d == q) { exactId = id; break }
            if (partialId == null && (t.contains(q) || d.contains(q))) { partialId = id }
        }
        return exactId ?: partialId
    }

    fun getElementLabel(id: Int): String {
        val n = nodeMap[id] ?: return "#$id"
        return (n.text?.toString() ?: n.contentDescription?.toString() ?: "#$id").take(36)
    }

    fun openUrlFastPath(url: String): Boolean {
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
            true
        } catch (_: Exception) { false }
    }

    private suspend fun withSmartDodge(targetY: Float, block: suspend () -> Boolean): Boolean {
        val screenH = resources.displayMetrics.heightPixels.toFloat().coerceAtLeast(1f)
        val collidesBottom = targetY > screenH * 0.65f
        if (collidesBottom) {
            dodgeOverlayCallback?.invoke(true)
            delay(110)
        }
        return try {
            block()
        } finally {
            if (collidesBottom && !isKeyboardOpen()) {
                delay(220)
                dodgeOverlayCallback?.invoke(false)
            }
        }
    }

    suspend fun tapElement(id: Int): Boolean {
        val node = nodeMap[id] ?: return false
        if (node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val r = Rect(); node.getBoundsInScreen(r)
        return withSmartDodge(r.exactCenterY()) { dispatchTap(r.exactCenterX(), r.exactCenterY(), 65L) }
    }

    suspend fun tapAtNormalized(x: Double, y: Double): Boolean {
        val dm = resources.displayMetrics
        val px = if (x in 0.0..1.0) (x * dm.widthPixels).toFloat() else x.toFloat()
        val py = if (y in 0.0..1.0) (y * dm.heightPixels).toFloat() else y.toFloat()
        return withSmartDodge(py) { dispatchTap(px, py, 65L) }
    }

    suspend fun longPressElement(id: Int): Boolean {
        val node = nodeMap[id] ?: return false
        if (node.isLongClickable && node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
        val r = Rect(); node.getBoundsInScreen(r)
        return withSmartDodge(r.exactCenterY()) { dispatchTap(r.exactCenterX(), r.exactCenterY(), 780L) }
    }

    suspend fun longPressAtNormalized(x: Double, y: Double): Boolean {
        val dm = resources.displayMetrics
        val px = if (x in 0.0..1.0) (x * dm.widthPixels).toFloat() else x.toFloat()
        val py = if (y in 0.0..1.0) (y * dm.heightPixels).toFloat() else y.toFloat()
        return withSmartDodge(py) { dispatchTap(px, py, 780L) }
    }

    private fun findEditableChild(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 5) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findEditableChild(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    suspend fun typeIntoElement(id: Int?, text: String, submit: Boolean = false): TypeResult {
        val focusedNode = try { rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: Exception) { null }
        val mappedNode = if (id != null) nodeMap[id] else null

        // Resolve the actual editable EditText: prefer editable mapped node -> editable child -> already-focused input!
        val target: AccessibilityNodeInfo = when {
            mappedNode != null && mappedNode.isEditable -> mappedNode
            mappedNode != null && findEditableChild(mappedNode) != null -> findEditableChild(mappedNode)!!
            focusedNode != null && focusedNode.isEditable -> focusedNode
            mappedNode != null -> mappedNode
            focusedNode != null -> focusedNode
            else -> return TypeResult(false, false, "Kein Eingabefeld gefunden (id=$id, focus=null)")
        }

        val targetClass = target.className?.toString()?.substringAfterLast('.') ?: "View"

        // Only tap the field if it is NOT already focused (prevents accidental unfocus/overlay collision!)
        if (!target.isFocused) {
            val r = Rect(); target.getBoundsInScreen(r)
            if (r.width() > 4 && r.height() > 4) {
                withSmartDodge(r.exactCenterY()) { dispatchTap(r.exactCenterX(), r.exactCenterY(), 65L) }
                delay(180)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            delay(100)
        }

        // Method 1: Native ACTION_SET_TEXT
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        var typedOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        var methodUsed = "SET_TEXT"

        // Method 2: Fallback via focused node if mapped node rejected SET_TEXT
        if (!typedOk && focusedNode != null && focusedNode !== target) {
            typedOk = focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (typedOk) methodUsed = "FOCUS_SET_TEXT"
        }

        // Method 3: Clipboard + ACTION_PASTE fallback (essential for custom search bars like YouTube Music / ReVanced!)
        if (!typedOk) {
            try {
                val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cb.setPrimaryClip(ClipData.newPlainText("AURA_INPUT", text))
                delay(80)
                val pasteNode = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: target
                typedOk = pasteNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                methodUsed = if (typedOk) "CLIPBOARD_PASTE" else "SET_TEXT+PASTE_FAIL"
            } catch (e: Exception) {
                methodUsed = "PASTE_ERR(${e.message?.take(30)})"
            }
        }

        // Submit via native ACTION_IME_ENTER if requested
        var submittedOk = false
        if (typedOk && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            delay(200)
            val submitNode = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: target
            submittedOk = submitNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        val detail = "target=$targetClass focused=${target.isFocused} method=$methodUsed typed=$typedOk submitReq=$submit imeEnter=$submittedOk"
        return TypeResult(typedOk, submittedOk, detail)
    }

    suspend fun scrollScreen(direction: String): Boolean {
        val dm = resources.displayMetrics
        val w = dm.widthPixels.toFloat(); val h = dm.heightPixels.toFloat()
        return when (direction.lowercase()) {
            "up" -> dispatchSwipe(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.72f, 340L)
            "left" -> dispatchSwipe(w * 0.80f, h * 0.45f, w * 0.20f, h * 0.45f, 320L)
            "right" -> dispatchSwipe(w * 0.20f, h * 0.45f, w * 0.80f, h * 0.45f, 320L)
            else -> dispatchSwipe(w * 0.5f, h * 0.66f, w * 0.5f, h * 0.24f, 340L)
        }
    }

    suspend fun swipeNormalized(x1: Double, y1: Double, x2: Double, y2: Double): Boolean {
        val dm = resources.displayMetrics
        val px1 = if (x1 in 0.0..1.0) (x1 * dm.widthPixels).toFloat() else x1.toFloat()
        val py1 = if (y1 in 0.0..1.0) (y1 * dm.heightPixels).toFloat() else y1.toFloat()
        val px2 = if (x2 in 0.0..1.0) (x2 * dm.widthPixels).toFloat() else x2.toFloat()
        val py2 = if (y2 in 0.0..1.0) (y2 * dm.heightPixels).toFloat() else y2.toFloat()
        return dispatchSwipe(px1, py1, px2, py2, 360L)
    }

    fun openAppByName(query: String): Boolean {
        val q = query.trim().lowercase()
        val pm = packageManager
        pm.getLaunchIntentForPackage(query.trim())?.let { intent ->
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            return true
        }
        val mainIntent = Intent(Intent.ACTION_MAIN, null).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val exact = apps.firstOrNull { it.loadLabel(pm).toString().trim().lowercase() == q }
        val fuzzy = exact ?: apps.firstOrNull {
            val label = it.loadLabel(pm).toString().lowercase()
            val pkg = it.activityInfo.packageName.lowercase()
            label.contains(q) || pkg.contains(q)
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(fuzzy.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return true
    }

    private suspend fun dispatchTap(x: Float, y: Float, durationMs: Long): Boolean = withTimeoutOrNull(3000L) {
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x, y) }
            val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs)).build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }
    } ?: false

    private suspend fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean = withTimeoutOrNull(3000L) {
        suspendCancellableCoroutine { cont ->
            val path = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
            val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs)).build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(true) }
                override fun onCancelled(gestureDescription: GestureDescription?) { if (cont.isActive) cont.resume(false) }
            }, null)
            if (!ok && cont.isActive) cont.resume(false)
        }
    } ?: false
}

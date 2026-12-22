package de.aura.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.AudioManager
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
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
    val checkable: Boolean,
    val checked: Boolean,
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
    val keyboardOpen: Boolean = false,
    val mediaActive: Boolean = false
)

data class TypeResult(
    val typedOk: Boolean,
    val submittedOk: Boolean,
    val detail: String,
    val targetLabel: String = ""
)

class AuraAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: AuraAccessibilityService? = null
            private set

        @Volatile
        var dodgeOverlayCallback: ((Boolean) -> Unit)? = null

        @Volatile
        var setOverlayHiddenForCaptureCallback: (suspend (Boolean) -> Unit)? = null
    }

    private val nodeMap = mutableMapOf<Int, AccessibilityNodeInfo>()
    private val labelMap = mutableMapOf<Int, String>()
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

    fun isMediaPlaying(): Boolean = try {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.isMusicActive
    } catch (_: Exception) { false }

    fun isKeyboardOpen(): Boolean {
        return try {
            windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        } catch (_: Exception) { false }
    }

    fun markElementBlocked(id: Int, untilRound: Int) {
        blockedSignatures[getElementLabel(id)] = untilRound
    }

    // Collects text from clickable One UI containers whose label lives in a child TextView (e.g. "Speichern", "Abbrechen")
    private fun collectDescendantLabel(node: AccessibilityNodeInfo, maxDepth: Int = 3): String {
        val parts = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null || d > maxDepth || parts.size >= 3) return
            val t = n.text?.toString()?.trim().orEmpty()
            val c = n.contentDescription?.toString()?.trim().orEmpty()
            val chosen = t.ifBlank { c }
            if (chosen.isNotBlank() && chosen !in parts) parts.add(chosen)
            for (i in 0 until n.childCount) walk(n.getChild(i), d + 1)
        }
        for (i in 0 until node.childCount) walk(node.getChild(i), 1)
        return parts.joinToString(" ").replace(Regex("\\s+"), " ").take(72)
    }

    fun captureScreenSnapshot(screenshotBase64: String? = null, currentRound: Int = 1): ScreenSnapshot {
        nodeMap.clear()
        labelMap.clear()
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val kbOpen = isKeyboardOpen()

        // Multi-window scan: collect ALL visible application & system windows so popups (e.g. Calendar autocomplete)
        // never hide the main window's "Speichern" / "Abbrechen" buttons underneath!
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            val allWins = windows.orEmpty()
                .filter {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        it.type == AccessibilityWindowInfo.TYPE_SYSTEM
                }
                .sortedByDescending { it.layer }
            for (w in allWins) {
                val r = w.root ?: continue
                val p = r.packageName?.toString().orEmpty()
                if (p == "de.aura.agent") continue
                if (roots.none { it == r }) roots.add(r)
            }
        } catch (_: Exception) {}

        val activeRoot = rootInActiveWindow
        if (activeRoot != null && activeRoot.packageName?.toString() != "de.aura.agent" && roots.none { it == activeRoot }) {
            roots.add(0, activeRoot)
        }

        if (roots.isEmpty()) {
            return ScreenSnapshot(
                packageName = activeRoot?.packageName?.toString() ?: "unknown",
                screenText = "(Kein aktives Fenster erkannt)",
                elements = emptyList(),
                screenshotBase64 = screenshotBase64,
                keyboardOpen = kbOpen,
                mediaActive = isMediaPlaying()
            )
        }

        val launcherPkgs = setOf("com.sec.android.app.launcher", "com.google.android.apps.nexuslauncher", "com.android.launcher3")
        val activePkg = activeRoot?.packageName?.toString().orEmpty()
        val hasRealAppWindow = roots.any {
            val p = it.packageName?.toString().orEmpty()
            p.isNotBlank() && p != "com.android.systemui" && p !in launcherPkgs
        }
        val filteredRoots = if (hasRealAppWindow) {
            roots.filter { it.packageName?.toString().orEmpty() !in launcherPkgs }
        } else roots

        val pkg = when {
            activePkg.isNotBlank() && activePkg != "de.aura.agent" && activePkg != "com.android.systemui" &&
                (!hasRealAppWindow || activePkg !in launcherPkgs) -> activePkg
            else -> filteredRoots.firstOrNull { it.packageName?.toString() != "com.android.systemui" }?.packageName?.toString()
                ?: filteredRoots.firstOrNull()?.packageName?.toString()
                ?: "unknown"
        }

        val elements = mutableListOf<UiElement>()
        val textParts = mutableListOf<String>()
        val seenBoundsLabels = mutableSetOf<String>()
        var idCounter = 1

        fun traverse(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 28 || elements.size >= 95) return
            if (!node.isVisibleToUser) return

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
            var label = (text.ifBlank { desc }.ifBlank { hint }).replace(Regex("\\s+"), " ").take(72)

            if (text.isNotBlank() && textParts.size < 65) textParts.add(text.take(120))

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val validBounds = rect.width() >= 8 && rect.height() >= 8 &&
                rect.bottom > 0 && rect.top < screenH && rect.right > 0 && rect.left < screenW

            val isInteractive = node.isClickable || node.isEditable || node.isCheckable || node.isScrollable || node.isLongClickable

            // If clickable container has no own label (One UI Pill buttons like "Speichern"), pull label from children!
            if (validBounds && isInteractive && label.isBlank() && !node.isEditable && node.childCount in 1..6) {
                label = collectDescendantLabel(node, 3)
            }

            if (validBounds && isInteractive && (label.isNotBlank() || node.isEditable)) {
                val finalLabel = label.ifBlank { "(Eingabefeld)" }
                val dedupKey = "${finalLabel.lowercase()}|${rect.centerX() / 24}|${rect.centerY() / 24}"
                if (seenBoundsLabels.add(dedupKey)) {
                    val id = idCounter++
                    nodeMap[id] = node
                    labelMap[id] = finalLabel
                    val shortClass = node.className?.toString()?.substringAfterLast('.') ?: "View"
                    val isBlocked = (blockedSignatures[finalLabel.take(36)] ?: 0) >= currentRound
                    elements.add(
                        UiElement(
                            id = id, className = shortClass, label = finalLabel,
                            clickable = node.isClickable, editable = node.isEditable, checkable = node.isCheckable, checked = node.isChecked, blocked = isBlocked,
                            rect = rect,
                            centerXNorm = rect.exactCenterX().toDouble() / screenW.toDouble(),
                            centerYNorm = rect.exactCenterY().toDouble() / screenH.toDouble()
                        )
                    )
                }
            }
            for (i in 0 until node.childCount) traverse(node.getChild(i), depth + 1)
        }

        for (r in filteredRoots) traverse(r, 0)
        return ScreenSnapshot(pkg, textParts.distinct().joinToString(" · ").take(1800), elements, screenshotBase64, kbOpen, isMediaPlaying())
    }

    suspend fun takeVisionScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        // Hide all AURA overlay views for ~100ms so Gemini never reads our own UI in the screenshot
        setOverlayHiddenForCaptureCallback?.invoke(true)
        delay(100L)
        return try {
            withTimeoutOrNull(4500L) {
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
                                    val targetW = 420
                                    val scale = targetW.toFloat() / soft.width.coerceAtLeast(1)
                                    val scaled = if (scale < 1f) Bitmap.createScaledBitmap(soft, targetW, (soft.height * scale).toInt().coerceAtLeast(1), true) else soft
                                    if (scaled !== soft) soft.recycle()
                                    val baos = ByteArrayOutputStream()
                                    scaled.compress(Bitmap.CompressFormat.JPEG, 58, baos)
                                    scaled.recycle()
                                    if (cont.isActive) cont.resume(Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP))
                                } catch (_: Exception) { if (cont.isActive) cont.resume(null) }
                            }
                            override fun onFailure(errorCode: Int) { if (cont.isActive) cont.resume(null) }
                        })
                    } catch (_: Exception) { if (cont.isActive) cont.resume(null) }
                }
            }
        } finally {
            withContext(NonCancellable) {
                setOverlayHiddenForCaptureCallback?.invoke(false)
            }
        }
    }

    fun findElementIdByLabel(query: String): Int? {
        val q = query.trim().lowercase()
        if (q.isBlank()) return null
        var exactId: Int? = null
        var partialId: Int? = null
        for ((id, lbl) in labelMap) {
            val l = lbl.lowercase()
            if (l == q) { exactId = id; break }
            if (partialId == null && l.contains(q)) { partialId = id }
        }
        return exactId ?: partialId
    }

    fun getElementLabel(id: Int): String {
        labelMap[id]?.let { return it.take(36) }
        val n = nodeMap[id] ?: return "#$id"
        return (n.text?.toString() ?: n.contentDescription?.toString() ?: "#$id").take(36)
    }

    // Properly scales 0.0..1.0 normalized coords, 0..1000 Gemini grid coords, OR raw pixel coords!
    private fun toScreenCoord(value: Double, screenDim: Int): Float {
        val px = when {
            value in 0.0..1.0 -> (value * screenDim).toFloat()
            value in 1.0001..1000.0 -> ((value / 1000.0) * screenDim).toFloat()
            else -> value.toFloat()
        }
        return px.coerceIn(2f, (screenDim - 2).toFloat().coerceAtLeast(2f))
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
        val px = toScreenCoord(x, dm.widthPixels)
        val py = toScreenCoord(y, dm.heightPixels)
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
        val px = toScreenCoord(x, dm.widthPixels)
        val py = toScreenCoord(y, dm.heightPixels)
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

        val target: AccessibilityNodeInfo = when {
            mappedNode != null && mappedNode.isEditable -> mappedNode
            mappedNode != null && findEditableChild(mappedNode) != null -> findEditableChild(mappedNode)!!
            focusedNode != null && focusedNode.isEditable -> focusedNode
            mappedNode != null -> mappedNode
            focusedNode != null -> focusedNode
            else -> return TypeResult(false, false, "Kein Eingabefeld gefunden (id=$id, focus=null)")
        }

        val targetClass = target.className?.toString()?.substringAfterLast('.') ?: "View"
        val hintLbl = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) target.hintText?.toString()?.trim().orEmpty() else ""
        val targetLabel = (id?.let { labelMap[it] }.orEmpty()
            .ifBlank { target.contentDescription?.toString()?.trim().orEmpty() }
            .ifBlank { hintLbl }
            .ifBlank { targetClass }).take(36)

        if (!target.isFocused) {
            val r = Rect(); target.getBoundsInScreen(r)
            if (r.width() > 4 && r.height() > 4) {
                withSmartDodge(r.exactCenterY()) { dispatchTap(r.exactCenterX(), r.exactCenterY(), 65L) }
                delay(180)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            delay(100)
        }

        var typedOk = false
        var methodUsed = "SET_TEXT"
        if (text.trim() == "{{CLIPBOARD}}") {
            val pasteNode = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: target
            typedOk = pasteNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            methodUsed = if (typedOk) "DIRECT_PASTE" else "DIRECT_PASTE_FAIL"
        } else {
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            typedOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!typedOk && focusedNode != null && focusedNode !== target) {
                typedOk = focusedNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (typedOk) methodUsed = "FOCUS_SET_TEXT"
            }
        }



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

        var submittedOk = false
        if (typedOk && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            delay(200)
            val submitNode = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: target
            submittedOk = submitNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        val detail = "target=$targetClass focused=${target.isFocused} method=$methodUsed typed=$typedOk submitReq=$submit imeEnter=$submittedOk"
        return TypeResult(typedOk, submittedOk, detail, targetLabel)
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
        val px1 = toScreenCoord(x1, dm.widthPixels)
        val py1 = toScreenCoord(y1, dm.heightPixels)
        val px2 = toScreenCoord(x2, dm.widthPixels)
        val py2 = toScreenCoord(y2, dm.heightPixels)
        return dispatchSwipe(px1, py1, px2, py2, 360L)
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

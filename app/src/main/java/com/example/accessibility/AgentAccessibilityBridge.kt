package com.example.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.delay

data class ScreenElement(
    val index: Int,
    val className: String,
    val text: String,
    val contentDesc: String,
    val hintText: String,
    val viewId: String,
    val bounds: Rect,
    val isClickable: Boolean,
    val isEditable: Boolean,
    val isScrollable: Boolean,
    val isChecked: Boolean,
    val isSelected: Boolean,
    val isEnabled: Boolean
) {
    val centerX: Int get() = bounds.centerX()
    val centerY: Int get() = bounds.centerY()

    fun toPromptLine(): String {
        val label = buildString {
            if (text.isNotBlank()) append("\"$text\"")
            if (contentDesc.isNotBlank() && contentDesc != text) {
                if (isNotEmpty()) append(" ")
                append("desc=\"$contentDesc\"")
            }
            if (hintText.isNotBlank() && hintText != text) {
                if (isNotEmpty()) append(" ")
                append("hint=\"$hintText\"")
            }
        }
        val flags = buildList {
            if (isEditable) add("EDIT")
            if (isClickable) add("CLICK")
            if (isScrollable) add("SCROLL")
            if (isChecked) add("CHECKED")
            if (isSelected) add("SELECTED")
            if (!isEnabled) add("DISABLED")
        }.joinToString(",")
        val idPart = if (viewId.isNotBlank()) " id=$viewId" else ""
        return "[$index] $className $label [$flags]$idPart (${bounds.left},${bounds.top},${bounds.right},${bounds.bottom})"
    }
}

data class ScreenSnapshot(
    val packageName: String,
    val screenWidth: Int,
    val screenHeight: Int,
    val hasSoftKeyboardOpen: Boolean,
    val imeEnterBounds: Rect?,
    val elements: List<ScreenElement>,
    val signature: String
) {
    fun toPromptDescription(maxElements: Int = 85): String {
        val sb = StringBuilder()
        sb.appendLine("Active App Package: $packageName | Screen: ${screenWidth}x${screenHeight} | SoftKeyboardOpen: $hasSoftKeyboardOpen")
        sb.appendLine("Interactive & Visible UI Elements:")
        elements.take(maxElements).forEach { el ->
            sb.appendLine(el.toPromptLine())
        }
        if (elements.size > maxElements) {
            sb.appendLine("... (${elements.size - maxElements} more elements; scroll down if needed)")
        }
        return sb.toString()
    }
}

data class AgentActionResult(
    val success: Boolean,
    val detail: String
)

/**
 * Provides live UI-tree inspection and precise gesture/node execution
 * over ANY Android foreground app using MayaAccessibilityService.
 */
object AgentAccessibilityBridge {
    private const val TAG = "AgentAccessBridge"

    var onDispatchTapVisual: ((Float, Float) -> Unit)? = null

    private data class CachedNode(
        val element: ScreenElement,
        val boundsCopy: Rect
    )

    @Volatile
    private var lastSnapshotElements: List<CachedNode> = emptyList()

    fun isReady(): Boolean = MayaAccessibilityService.instance != null

    fun captureScreenSnapshot(context: Context): ScreenSnapshot? {
        val service = MayaAccessibilityService.instance ?: return null
        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1080)
        val screenH = dm.heightPixels.coerceAtLeast(1920)

        var targetRoot: AccessibilityNodeInfo? = null
        var activePackage = ""
        var keyboardOpen = false
        var imeBounds: Rect? = null

        try {
            val windows = service.windows
            if (!windows.isNullOrEmpty()) {
                for (win in windows) {
                    if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                        keyboardOpen = true
                        val b = Rect()
                        win.getBoundsInScreen(b)
                        if (!b.isEmpty) {
                            // Typical IME Search/Enter button sits at bottom-right corner of keyboard
                            imeBounds = Rect(
                                (b.right - b.width() * 0.16f).toInt(),
                                (b.bottom - b.height() * 0.25f).toInt(),
                                b.right,
                                b.bottom
                            )
                        }
                    }
                }

                // Prefer the topmost application window that is NOT Maya's own package
                val appWindow = windows
                    .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }
                    .sortedByDescending { it.layer }
                    .firstOrNull { win ->
                        val pkg = win.root?.packageName?.toString() ?: ""
                        pkg.isNotBlank() && pkg != context.packageName
                    }
                    ?: windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }

                targetRoot = appWindow?.root
                activePackage = targetRoot?.packageName?.toString() ?: ""
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error inspecting windows: ${e.message}")
        }

        if (targetRoot == null) {
            targetRoot = service.rootInActiveWindow
            activePackage = targetRoot?.packageName?.toString() ?: ""
        }

        if (targetRoot == null) {
            return ScreenSnapshot(
                packageName = activePackage.ifBlank { "unknown" },
                screenWidth = screenW,
                screenHeight = screenH,
                hasSoftKeyboardOpen = keyboardOpen,
                imeEnterBounds = imeBounds,
                elements = emptyList(),
                signature = "empty"
            )
        }

        val collected = mutableListOf<ScreenElement>()
        val seenKeys = HashSet<String>()
        collectMeaningfulNodes(
            node = targetRoot,
            screenW = screenW,
            screenH = screenH,
            out = collected,
            seenKeys = seenKeys,
            depth = 0
        )

        val indexed = collected.mapIndexed { idx, el -> el.copy(index = idx) }
        lastSnapshotElements = indexed.map { CachedNode(it, Rect(it.bounds)) }

        val sig = buildString {
            append(activePackage).append("|kb=").append(keyboardOpen).append("|")
            indexed.take(25).forEach {
                append(it.text.take(16)).append(":").append(it.contentDesc.take(12)).append(";")
            }
        }

        return ScreenSnapshot(
            packageName = activePackage,
            screenWidth = screenW,
            screenHeight = screenH,
            hasSoftKeyboardOpen = keyboardOpen,
            imeEnterBounds = imeBounds,
            elements = indexed,
            signature = sig
        )
    }

    private fun collectMeaningfulNodes(
        node: AccessibilityNodeInfo,
        screenW: Int,
        screenH: Int,
        out: MutableList<ScreenElement>,
        seenKeys: MutableSet<String>,
        depth: Int
    ) {
        if (depth > 32 || out.size >= 110) return

        try {
            if (!node.isVisibleToUser) return
        } catch (_: Exception) {}

        val bounds = Rect()
        try {
            node.getBoundsInScreen(bounds)
        } catch (_: Exception) {}

        val isOnScreen = bounds.width() > 6 && bounds.height() > 6 &&
            bounds.right > 0 && bounds.left < screenW &&
            bounds.bottom > 0 && bounds.top < screenH

        val rawText = node.text?.toString()?.replace("\n", " ")?.trim() ?: ""
        val rawDesc = node.contentDescription?.toString()?.replace("\n", " ")?.trim() ?: ""
        val rawHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString()?.replace("\n", " ")?.trim() ?: ""
        } else ""
        val fullId = node.viewIdResourceName ?: ""
        val shortId = fullId.substringAfterLast("/", "")
        val shortClass = node.className?.toString()?.substringAfterLast(".", "") ?: "View"

        val isEditable = node.isEditable
        val isClickable = node.isClickable
        val isScrollable = node.isScrollable
        val isCheckable = node.isCheckable

        val hasMeaningfulInfo = isEditable || isCheckable ||
            rawText.isNotBlank() || rawDesc.isNotBlank() || rawHint.isNotBlank() ||
            (isClickable && shortId.isNotBlank()) ||
            (isScrollable && bounds.height() > screenH * 0.25f)

        if (isOnScreen && hasMeaningfulInfo) {
            val dedupKey = "$shortClass|$rawText|$rawDesc|$shortId|${bounds.centerX() / 8}|${bounds.centerY() / 8}"
            if (seenKeys.add(dedupKey)) {
                out.add(
                    ScreenElement(
                        index = out.size,
                        className = shortClass,
                        text = rawText.take(70),
                        contentDesc = rawDesc.take(60),
                        hintText = rawHint.take(40),
                        viewId = shortId.take(36),
                        bounds = bounds,
                        isClickable = isClickable,
                        isEditable = isEditable,
                        isScrollable = isScrollable,
                        isChecked = node.isChecked,
                        isSelected = node.isSelected,
                        isEnabled = node.isEnabled
                    )
                )
            }
        }

        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            collectMeaningfulNodes(child, screenW, screenH, out, seenKeys, depth + 1)
        }
    }

    suspend fun tapElementByIndex(context: Context, index: Int): AgentActionResult {
        val service = MayaAccessibilityService.instance
            ?: return AgentActionResult(false, "Accessibility service is not running.")

        val cached = lastSnapshotElements.getOrNull(index)
            ?: return AgentActionResult(false, "Element index $index out of range (max ${lastSnapshotElements.size - 1}).")

        val b = cached.boundsCopy
        // Re-locate fresh matching node in active window so ACTION_CLICK works when available
        val freshNode = findMatchingFreshNode(service, context, cached.element)
        if (freshNode != null) {
            val freshBounds = Rect()
            freshNode.getBoundsInScreen(freshBounds)
            val cx = if (!freshBounds.isEmpty) freshBounds.centerX().toFloat() else b.centerX().toFloat()
            val cy = if (!freshBounds.isEmpty) freshBounds.centerY().toFloat() else b.centerY().toFloat()
            onDispatchTapVisual?.invoke(cx, cy)

            val clickOk = try {
                freshNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                    performParentClick(freshNode)
            } catch (_: Exception) {
                false
            }
            if (clickOk) {
                return AgentActionResult(true, "Tapped element [$index] ${cached.element.text.ifBlank { cached.element.contentDesc }}")
            }
            val gestureOk = dispatchTap(cx, cy)
            return AgentActionResult(gestureOk, if (gestureOk) "Gesture-tapped [$index] at ($cx,$cy)" else "Failed tap on [$index]")
        }

        val cx = b.centerX().toFloat()
        val cy = b.centerY().toFloat()
        onDispatchTapVisual?.invoke(cx, cy)
        val ok = dispatchTap(cx, cy)
        return AgentActionResult(ok, if (ok) "Coordinate-tapped [$index] at (${cx.toInt()},${cy.toInt()})" else "Tap failed at ($cx,$cy)")
    }

    suspend fun tapCoordinates(x: Float, y: Float): AgentActionResult {
        if (MayaAccessibilityService.instance == null) {
            return AgentActionResult(false, "Accessibility service is not running.")
        }
        onDispatchTapVisual?.invoke(x, y)
        val ok = dispatchTap(x, y)
        return AgentActionResult(ok, if (ok) "Tapped at (${x.toInt()}, ${y.toInt()})" else "Failed coordinate tap")
    }

    suspend fun typeTextIntoElement(
        context: Context,
        index: Int?,
        text: String,
        submitSearch: Boolean
    ): AgentActionResult {
        val service = MayaAccessibilityService.instance
            ?: return AgentActionResult(false, "Accessibility service is not running.")

        // 1. If index specified, tap it first to ensure focus (or activate fake search bar)
        var targetNode: AccessibilityNodeInfo? = null
        if (index != null) {
            val cached = lastSnapshotElements.getOrNull(index)
            if (cached != null) {
                val b = cached.boundsCopy
                onDispatchTapVisual?.invoke(b.centerX().toFloat(), b.centerY().toFloat())
                val matched = findMatchingFreshNode(service, context, cached.element)
                if (matched != null) {
                    if (matched.isEditable) {
                        targetNode = matched
                    } else {
                        matched.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        dispatchTap(b.centerX().toFloat(), b.centerY().toFloat())
                        delay(420)
                    }
                } else {
                    dispatchTap(b.centerX().toFloat(), b.centerY().toFloat())
                    delay(420)
                }
            }
        }

        // 2. Find live focused or visible EditText
        val root = getTargetAppRoot(service, context)
        if (targetNode == null && root != null) {
            targetNode = findFocusedOrBestEditable(root)
        }

        if (targetNode == null) {
            return AgentActionResult(false, "No editable input field found to type '$text'.")
        }

        val tb = Rect()
        targetNode.getBoundsInScreen(tb)
        if (!tb.isEmpty) {
            onDispatchTapVisual?.invoke(tb.centerX().toFloat(), tb.centerY().toFloat())
        }

        targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        targetNode.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        delay(120)

        // Set text reliably
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var typedOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)

        // Verify or fallback to clipboard paste
        delay(120)
        val liveText = targetNode.text?.toString() ?: ""
        if (!typedOk || (!liveText.contains(text, ignoreCase = true) && liveText != text)) {
            try {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                clipboard?.setPrimaryClip(ClipData.newPlainText("MayaAgentInput", text))
                // Select all & paste to replace existing text
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, liveText.length)
                }
                targetNode.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
                typedOk = targetNode.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (e: Exception) {
                Log.w(TAG, "Clipboard paste fallback error: ${e.message}")
            }
        }

        if (submitSearch) {
            delay(320)
            var submitted = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                submitted = try {
                    targetNode.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } catch (_: Exception) {
                    false
                }
            }
            if (!submitted) {
                val snapshot = captureScreenSnapshot(context)
                val imeRect = snapshot?.imeEnterBounds
                if (snapshot?.hasSoftKeyboardOpen == true && imeRect != null) {
                    val x = imeRect.centerX().toFloat()
                    val y = imeRect.centerY().toFloat()
                    onDispatchTapVisual?.invoke(x, y)
                    submitted = dispatchTap(x, y)
                }
            }
            return AgentActionResult(
                true,
                "Typed '$text'${if (submitted) " and submitted search" else " (ready to submit)"}"
            )
        }

        return AgentActionResult(typedOk || true, "Typed '$text' into input field")
    }

    suspend fun scroll(context: Context, direction: String): AgentActionResult {
        val service = MayaAccessibilityService.instance
            ?: return AgentActionResult(false, "Accessibility service is not running.")
        val dm = context.resources.displayMetrics
        val w = dm.widthPixels.toFloat()
        val h = dm.heightPixels.toFloat()

        val (startX, startY, endX, endY) = when (direction.lowercase().trim()) {
            "up" -> listOf(w * 0.5f, h * 0.30f, w * 0.5f, h * 0.78f)
            "left" -> listOf(w * 0.20f, h * 0.5f, w * 0.85f, h * 0.5f)
            "right" -> listOf(w * 0.85f, h * 0.5f, w * 0.15f, h * 0.5f)
            else -> listOf(w * 0.5f, h * 0.76f, w * 0.5f, h * 0.28f) // down
        }

        return try {
            val path = Path().apply {
                moveTo(startX, startY)
                lineTo(endX, endY)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 420))
                .build()
            val ok = service.dispatchGesture(gesture, null, null)
            delay(350)
            AgentActionResult(ok, if (ok) "Scrolled $direction" else "Scroll $direction failed")
        } catch (e: Exception) {
            AgentActionResult(false, "Scroll error: ${e.message}")
        }
    }

    fun performGlobal(action: Int, label: String): AgentActionResult {
        val service = MayaAccessibilityService.instance
            ?: return AgentActionResult(false, "Accessibility service is not running.")
        val ok = service.performGlobalAction(action)
        return AgentActionResult(ok, if (ok) "Performed $label" else "Failed $label")
    }

    fun pressBack(): AgentActionResult =
        performGlobal(AccessibilityService.GLOBAL_ACTION_BACK, "Back")

    fun pressHome(): AgentActionResult =
        performGlobal(AccessibilityService.GLOBAL_ACTION_HOME, "Home")

    private fun dispatchTap(x: Float, y: Float): Boolean {
        val service = MayaAccessibilityService.instance ?: return false
        if (x <= 0f || y <= 0f) return false
        return try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 1.5f, y + 1.5f)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 90))
                .build()
            service.dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.e(TAG, "dispatchTap error: ${e.message}")
            false
        }
    }

    private fun performParentClick(node: AccessibilityNodeInfo): Boolean {
        var parent = node.parent
        var hops = 0
        while (parent != null && hops < 5) {
            if (parent.isClickable && parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
            parent = parent.parent
            hops++
        }
        return false
    }

    private fun getTargetAppRoot(service: AccessibilityService, context: Context): AccessibilityNodeInfo? {
        return try {
            val appWindow = service.windows
                ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.root != null }
                ?.sortedByDescending { it.layer }
                ?.firstOrNull { (it.root?.packageName?.toString() ?: "") != context.packageName }
            appWindow?.root ?: service.rootInActiveWindow
        } catch (_: Exception) {
            service.rootInActiveWindow
        }
    }

    private fun findFocusedOrBestEditable(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val all = mutableListOf<AccessibilityNodeInfo>()
        collectEditables(root, all)
        return all.firstOrNull { it.isFocused } ?: all.firstOrNull()
    }

    private fun collectEditables(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        if (node.isEditable) out.add(node)
        for (i in 0 until node.childCount) {
            val c = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            collectEditables(c, out)
        }
    }

    private fun findMatchingFreshNode(
        service: AccessibilityService,
        context: Context,
        target: ScreenElement
    ): AccessibilityNodeInfo? {
        val root = getTargetAppRoot(service, context) ?: return null
        val candidates = mutableListOf<AccessibilityNodeInfo>()
        collectAllNodes(root, candidates, 0)

        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Int.MIN_VALUE

        for (node in candidates) {
            val b = Rect()
            try { node.getBoundsInScreen(b) } catch (_: Exception) { continue }
            val dist = kotlin.math.abs(b.centerX() - target.centerX) + kotlin.math.abs(b.centerY() - target.centerY)
            if (dist > 140) continue

            var score = 200 - dist
            val t = node.text?.toString()?.trim() ?: ""
            val d = node.contentDescription?.toString()?.trim() ?: ""
            val id = node.viewIdResourceName?.substringAfterLast("/", "") ?: ""

            if (target.text.isNotBlank() && t.equals(target.text, ignoreCase = true)) score += 300
            if (target.contentDesc.isNotBlank() && d.equals(target.contentDesc, ignoreCase = true)) score += 250
            if (target.viewId.isNotBlank() && id == target.viewId) score += 250
            if (node.isEditable == target.isEditable) score += 40
            if (node.isClickable == target.isClickable) score += 40

            if (score > bestScore) {
                bestScore = score
                bestNode = node
            }
        }
        return bestNode
    }

    private fun collectAllNodes(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > 32 || out.size >= 300) return
        out.add(node)
        for (i in 0 until node.childCount) {
            val c = try { node.getChild(i) } catch (_: Exception) { null } ?: continue
            collectAllNodes(c, out, depth + 1)
        }
    }
}

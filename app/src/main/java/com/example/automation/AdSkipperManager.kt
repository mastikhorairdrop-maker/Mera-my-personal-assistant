package com.example.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import com.example.accessibility.MayaAccessibilityService
import com.example.settings.UserSettingsManager
import com.example.ui.AgentTaskOverlayManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Smart Full-Screen Interstitial & Rewarded Ad Auto-Skipper.
 *
 * Handles:
 * 1. Standard close/skip Accessibility nodes (`×`, `✕`, `Close`, `Skip`, `Not interested`, SDK view IDs).
 * 2. Strict blocklist so `Install`, `GET`, `Google Play`, `Interested`, `Download`, `Open` are NEVER tapped.
 * 3. API 30+ real-time screenshot corner analysis to spot tiny circular `×` buttons inside WebView/Unity/AppLovin ads
 *    (like the Canva dark overlay with a small top-right `×` or delayed-close countdown ads).
 * 4. Safe waiting & retry loop for countdown ads where `×` appears after 5–30 seconds.
 */
object AdSkipperManager {
    private const val TAG = "AdSkipperManager"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val screenshotExecutor = Executors.newSingleThreadExecutor()

    private val _skippedCount = MutableStateFlow(0)
    val skippedCount: StateFlow<Int> = _skippedCount.asStateFlow()

    private val _statusText = MutableStateFlow("Ready")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    private val _isAdGuardActive = MutableStateFlow(true)
    val isAdGuardActive: StateFlow<Boolean> = _isAdGuardActive.asStateFlow()

    private var lastAutoCheckMs = 0L
    private var lastActionMs = 0L
    private var visualCaptureInFlight = false
    private var activeManualWatchToken = 0

    // Never tap these — they open Play Store or advertiser pages!
    private val DANGEROUS_LABELS = listOf(
        "install", "get", "google play", "download", "open", "interested",
        "buy", "shop now", "learn more", "try now", "play now", "claim",
        "sign up", "subscribe", "visit", "view", "इंस्टॉल", "डाउनलोड", "खरीदें"
    )

    // Safe close/skip texts
    private val CLOSE_EXACT_TEXTS = setOf(
        "×", "✕", "✖", "✗", "✘", "x", "close", "skip", "skip ad", "skip video",
        "dismiss", "no thanks", "close ad", "close video", "स्किप", "बंद करें",
        "बंद", "हटाएं", "छोड़ें", "नहीं चाहिए"
    )

    private val SAFE_CLOSE_ID_TOKENS = listOf(
        "close_button", "skip_button", "iv_close", "ad_close", "btn_close",
        "dismiss_button", "close_btn", "interstitial_close", "mraid_close",
        "tt_video_ad_close", "al_close", "ia_clickable_close_button",
        "unity_close", "chartboost_close", "vungle_close", "fb_close",
        "skip_ad", "skip_icon", "close_icon", "close_container", "exo_close",
        "ad_skip", "close_view", "iv_skip", "reward_close", "btn_skip"
    )

    private val IGNORED_PACKAGES = setOf(
        "com.android.vending", // Play Store itself
        "com.android.settings",
        "com.android.systemui",
        "com.android.launcher",
        "com.google.android.apps.nexuslauncher",
        "com.miui.home",
        "com.oppo.launcher",
        "com.coloros.launcher",
        "com.whatsapp",
        "com.instagram.android",
        "com.android.dialer",
        "com.google.android.dialer"
    )

    fun init(context: Context) {
        val enabled = UserSettingsManager.getAdAutoSkipEnabled(context)
        _isAdGuardActive.value = enabled
        _statusText.value = if (enabled) "AdGuard Mode ON" else "AdGuard Mode OFF"
    }

    fun isEnabled(context: Context): Boolean = UserSettingsManager.getAdAutoSkipEnabled(context)

    fun setEnabled(context: Context, enabled: Boolean) {
        UserSettingsManager.setAdAutoSkipEnabled(context, enabled)
        _isAdGuardActive.value = enabled
        if (!enabled) {
            activeManualWatchToken++
            _isScanning.value = false
        }
        _statusText.value = if (enabled) "AdGuard Mode ON" else "AdGuard Mode OFF"
    }

    /**
     * Instantly activates AdGuard Mode (auto-skip ON + immediate scan for any visible ad on screen).
     * Returns true if Accessibility Service is active to immediately scan & dismiss ads.
     */
    fun activateAdGuardMode(context: Context, scanNow: Boolean = true): Boolean {
        setEnabled(context, true)
        val service = MayaAccessibilityService.instance
        if (scanNow && service != null) {
            startManualSkipWatch(context, maxDurationMs = 15000L)
        }
        return service != null
    }

    fun deactivateAdGuardMode(context: Context) {
        setEnabled(context, false)
    }

    /**
     * Passive hook called from MayaAccessibilityService.onAccessibilityEvent.
     * Lightweight and throttled so it never hurts phone performance or gaming FPS.
     */
    fun onAccessibilityScreenEvent(
        service: AccessibilityService,
        packageName: String,
        className: String
    ) {
        if (!UserSettingsManager.getAdAutoSkipEnabled(service)) return
        if (packageName == service.packageName) return
        if (IGNORED_PACKAGES.contains(packageName)) return

        val now = System.currentTimeMillis()
        if (now - lastAutoCheckMs < 1400L) return
        if (now - lastActionMs < 1800L) return
        lastAutoCheckMs = now

        val root = try { service.rootInActiveWindow } catch (_: Exception) { null } ?: return
        val looksLikeAd = isLikelyAdScreen(root, packageName, className)
        if (!looksLikeAd) return

        // Attempt instant node-based skip first
        if (trySkipUsingNodes(service, root)) {
            return
        }

        // Fallback to visual top-corner X detection (for WebView/Unity/Canva ads without accessible X text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tryVisualCornerClose(service, allowBackFallbackAfterNoClose = false)
        }
    }

    /**
     * Explicitly triggered by voice ("ऐड स्किप करो" / "skip ad") or button.
     * Keeps retrying for up to 24 seconds so countdown ads (like Screenshot 2) get skipped
     * the moment the `×` appears — without ever clicking `Install` or `GET`.
     */
    fun startManualSkipWatch(context: Context, maxDurationMs: Long = 24000L, onResult: ((Boolean, String) -> Unit)? = null) {
        val service = MayaAccessibilityService.instance
        if (service == null) {
            _statusText.value = "Accessibility service needed"
            onResult?.invoke(false, "ऐड स्किप करने के लिए Accessibility Service चालू करें।")
            return
        }

        val token = ++activeManualWatchToken
        val startMs = System.currentTimeMillis()
        _isScanning.value = true
        _statusText.value = "Scanning ad for close button..."

        fun poll(attempt: Int) {
            if (token != activeManualWatchToken) return
            val inst = MayaAccessibilityService.instance
            if (inst == null) {
                _isScanning.value = false
                onResult?.invoke(false, "Accessibility service बंद हो गई।")
                return
            }

            val root = try { inst.rootInActiveWindow } catch (_: Exception) { null }
            if (root != null && trySkipUsingNodes(inst, root)) {
                _isScanning.value = false
                onResult?.invoke(true, "ऐड स्किप कर दिया बाबू!")
                return
            }

            val elapsed = System.currentTimeMillis() - startMs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && attempt % 2 == 0) {
                tryVisualCornerClose(inst, allowBackFallbackAfterNoClose = false) { clicked ->
                    if (clicked && token == activeManualWatchToken) {
                        _isScanning.value = false
                        onResult?.invoke(true, "ऐड का क्रॉस (×) ढूँढकर स्किप कर दिया!")
                    } else if (token == activeManualWatchToken && elapsed < maxDurationMs) {
                        _statusText.value = "Waiting for ad timer (${elapsed / 1000}s)..."
                        mainHandler.postDelayed({ poll(attempt + 1) }, 950L)
                    } else if (token == activeManualWatchToken) {
                        // Safe last resort after waiting full countdown: press system BACK
                        inst.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                        _isScanning.value = false
                        _statusText.value = "Pressed Back to exit ad"
                        onResult?.invoke(true, "क्रॉस बटन नहीं मिला, इसलिए बैक दबाकर ऐड बंद करने की कोशिश की।")
                    }
                }
                return
            }

            if (elapsed >= maxDurationMs) {
                inst.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                _isScanning.value = false
                _statusText.value = "Pressed Back to exit ad"
                onResult?.invoke(true, "बैक दबाकर ऐड से बाहर आने की कोशिश की।")
                return
            }

            _statusText.value = "Waiting for skip button (${elapsed / 1000}s)..."
            mainHandler.postDelayed({ poll(attempt + 1) }, 850L)
        }

        poll(0)
    }

    /**
     * Quick single-pass check used by GamePlayerAgent when an ad pops up after game over.
     */
    fun trySkipOnce(service: AccessibilityService, onDone: ((Boolean) -> Unit)? = null) {
        val root = try { service.rootInActiveWindow } catch (_: Exception) { null }
        if (root != null && trySkipUsingNodes(service, root)) {
            onDone?.invoke(true)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tryVisualCornerClose(service, allowBackFallbackAfterNoClose = false) { clicked ->
                onDone?.invoke(clicked)
            }
        } else {
            onDone?.invoke(false)
        }
    }

    fun isLikelyAdScreen(root: AccessibilityNodeInfo, packageName: String, className: String = ""): Boolean {
        val lowerCls = className.lowercase()
        val lowerPkg = packageName.lowercase()

        // 1. Known full-screen ad Activity class names
        val adClassHints = listOf(
            "adactivity", "interstitial", "rewarded", "applovin", "unityads",
            "vungle", "ironsource", "pangle", "mbridge", "chartboost",
            "fullscreenad", "admob", "bytedance.sdk.openadsdk", "inmobi",
            "startapp", "adcolony", "mopub", "maxad"
        )
        if (adClassHints.any { lowerCls.contains(it) || lowerPkg.contains(it) }) return true

        // 2. Scan visible text/desc signals without clicking anything
        var hasInstallOrGet = false
        var hasAdBadge = false
        var hasFeedbackPill = false
        var hasSkipOrCountdown = false

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0
        while (stack.isNotEmpty() && visited < 120) {
            val node = stack.removeFirst()
            visited++
            val t = (node.text?.toString() ?: "").trim().lowercase()
            val d = (node.contentDescription?.toString() ?: "").trim().lowercase()
            val id = (node.viewIdResourceName ?: "").lowercase()

            if (t == "install" || t == "get" || t == "इंस्टॉल" || t == "google play") hasInstallOrGet = true
            if (t == "ad" || d == "ad" || d.contains("adchoices") || t.contains("adchoices") || id.contains("ad_badge") || id.contains("ad_choices")) hasAdBadge = true
            if (t == "not interested" || t == "interested" || d == "not interested") hasFeedbackPill = true
            if (t.contains("skip ad") || t.contains("skip in") || t.contains("reward in") || d.contains("close ad")) hasSkipOrCountdown = true
            if (SAFE_CLOSE_ID_TOKENS.any { id.contains(it) } && (hasInstallOrGet || hasAdBadge)) return true

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        return (hasInstallOrGet && (hasAdBadge || hasFeedbackPill || hasSkipOrCountdown)) ||
            (hasFeedbackPill && hasAdBadge) ||
            hasSkipOrCountdown
    }

    private fun isDangerousNode(text: String, desc: String): Boolean {
        val t = text.trim().lowercase()
        val d = desc.trim().lowercase()
        // Never reject exact "not interested" — that's the safe dismiss option!
        if (t == "not interested" || d == "not interested") return false
        return DANGEROUS_LABELS.any { label ->
            t == label || d == label || (label.length >= 5 && (t.contains(label) || d.contains(label)))
        }
    }

    private fun trySkipUsingNodes(service: AccessibilityService, root: AccessibilityNodeInfo): Boolean {
        val dm = service.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels

        var bestCloseNode: AccessibilityNodeInfo? = null
        var bestCloseScore = 0
        var notInterestedNode: AccessibilityNodeInfo? = null

        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var visited = 0

        while (stack.isNotEmpty() && visited < 220) {
            val node = stack.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue

            val text = (node.text?.toString() ?: "").trim()
            val desc = (node.contentDescription?.toString() ?: "").trim()
            val lowerT = text.lowercase()
            val lowerD = desc.lowercase()
            val resId = (node.viewIdResourceName ?: "").lowercase()

            if (isDangerousNode(lowerT, lowerD)) {
                continue
            }

            val b = Rect()
            node.getBoundsInScreen(b)
            if (b.isEmpty || b.width() <= 4 || b.height() <= 4) {
                for (i in 0 until node.childCount) node.getChild(i)?.let { stack.add(it) }
                continue
            }

            val inTopCorner = b.centerY() < screenH * 0.20f &&
                (b.centerX() > screenW * 0.72f || b.centerX() < screenW * 0.28f)
            val isSmallButton = b.width() < screenW * 0.30f && b.height() < screenH * 0.14f

            // Track "Not interested" pill as fallback (seen in Screenshot 1!)
            if (lowerT == "not interested" || lowerD == "not interested" ||
                lowerT.contains("not interested") || lowerD.contains("not interested")
            ) {
                notInterestedNode = node
            }

            var score = 0
            if (SAFE_CLOSE_ID_TOKENS.any { resId.contains(it) }) score += 90
            if (CLOSE_EXACT_TEXTS.contains(lowerT) || CLOSE_EXACT_TEXTS.contains(lowerD)) score += 100
            if (lowerD.contains("close") || lowerD.contains("skip") || lowerD.contains("dismiss")) score += 70
            if (lowerT.contains("skip ad") || lowerT.contains("skip video") || lowerT == "close ad") score += 85

            // Small unlabelled clickable ImageView/Button sitting precisely in top-right/top-left corner of an ad
            val cls = node.className?.toString()?.lowercase() ?: ""
            if (score == 0 && inTopCorner && isSmallButton && node.isClickable &&
                b.width() in 24..(screenW * 0.16f).toInt() &&
                b.height() in 24..(screenH * 0.10f).toInt() &&
                (cls.contains("image") || cls.contains("button") || cls.contains("view")) &&
                lowerT.isEmpty() && lowerD.isEmpty()
            ) {
                // Prefer top-right strongly (where Canva/AppLovin/AdMob put ×)
                score = if (b.centerX() > screenW * 0.75f) 45 else 25
            }

            if (score > 0 && inTopCorner) score += 35

            if (score > bestCloseScore) {
                bestCloseScore = score
                bestCloseNode = node
            }

            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { stack.add(it) }
            }
        }

        // Prefer real close/skip button
        if (bestCloseNode != null && bestCloseScore >= 45) {
            val b = Rect()
            bestCloseNode.getBoundsInScreen(b)
            if (clickNodeOrBounds(service, bestCloseNode, b)) {
                recordSkipSuccess("Tapped ad close button")
                return true
            }
        }

        // Fallback: "Not interested" pill (safe dismissal on Screenshot 1)
        if (notInterestedNode != null) {
            val b = Rect()
            notInterestedNode.getBoundsInScreen(b)
            if (clickNodeOrBounds(service, notInterestedNode, b)) {
                recordSkipSuccess("Dismissed ad via 'Not interested'")
                return true
            }
        }

        return false
    }

    private fun clickNodeOrBounds(
        service: AccessibilityService,
        node: AccessibilityNodeInfo,
        bounds: Rect
    ): Boolean {
        val x = bounds.centerX().toFloat()
        val y = bounds.centerY().toFloat()
        if (x <= 0f || y <= 0f) return false

        AgentTaskOverlayManager.showTapPulse(service, x, y)
        var clicked = MayaAccessibilityService.dispatchGestureClick(x, y)
        if (!clicked && node.isClickable) {
            clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
        if (!clicked) {
            var parent = node.parent
            while (parent != null && !clicked) {
                if (parent.isClickable) {
                    clicked = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                parent = parent.parent
            }
        }
        return clicked
    }

    /**
     * API 30+ Visual Screenshot Corner Scanner:
     * Locates circular `×` close badges in the top-right (primary) and top-left corners
     * (matching Screenshot 1's small white `×` inside a dark translucent circle at ~x=91%, y=7%).
     */
    private fun tryVisualCornerClose(
        service: AccessibilityService,
        allowBackFallbackAfterNoClose: Boolean,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onComplete?.invoke(false)
            return
        }
        if (visualCaptureInFlight) {
            onComplete?.invoke(false)
            return
        }
        visualCaptureInFlight = true

        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var softBmp: Bitmap? = null
                        var hwBmp: Bitmap? = null
                        var foundPoint: Pair<Float, Float>? = null
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            hwBmp = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                            buffer.close()

                            if (softBmp != null) {
                                // Scan top-right first (most interstitial/rewarded ads put × here)
                                foundPoint = detectCrossButtonInRegion(
                                    bmp = softBmp,
                                    xStartFrac = 0.78f,
                                    xEndFrac = 0.98f,
                                    yStartFrac = 0.03f,
                                    yEndFrac = 0.16f
                                ) ?: detectCrossButtonInRegion(
                                    bmp = softBmp,
                                    xStartFrac = 0.02f,
                                    xEndFrac = 0.22f,
                                    yStartFrac = 0.03f,
                                    yEndFrac = 0.16f
                                )
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Screenshot analysis error: ${e.message}")
                        } finally {
                            softBmp?.recycle()
                            hwBmp?.recycle()
                            visualCaptureInFlight = false
                        }

                        mainHandler.post {
                            if (foundPoint != null) {
                                val (fx, fy) = foundPoint!!
                                AgentTaskOverlayManager.showTapPulse(service, fx, fy)
                                val ok = MayaAccessibilityService.dispatchGestureClick(fx, fy)
                                if (ok) {
                                    recordSkipSuccess("Tapped visual × close icon")
                                }
                                onComplete?.invoke(ok)
                            } else {
                                if (allowBackFallbackAfterNoClose) {
                                    service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                                    recordSkipSuccess("Pressed Back to dismiss ad")
                                    onComplete?.invoke(true)
                                } else {
                                    onComplete?.invoke(false)
                                }
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        visualCaptureInFlight = false
                        Log.w(TAG, "takeScreenshot failed with code $errorCode")
                        mainHandler.post { onComplete?.invoke(false) }
                    }
                }
            )
        } catch (e: Exception) {
            visualCaptureInFlight = false
            Log.w(TAG, "Could not start screenshot capture: ${e.message}")
            onComplete?.invoke(false)
        }
    }

    /**
     * Fast diagonal-X detector over a corner region of the full screen bitmap.
     * Detects both:
     * - White/bright `×` on a dark/translucent circular badge (like Screenshot 1!)
     * - Dark `×` on a white/light circular badge.
     */
    private fun detectCrossButtonInRegion(
        bmp: Bitmap,
        xStartFrac: Float,
        xEndFrac: Float,
        yStartFrac: Float,
        yEndFrac: Float
    ): Pair<Float, Float>? {
        val w = bmp.width
        val h = bmp.height
        val x0 = (w * xStartFrac).toInt().coerceIn(0, w - 1)
        val x1 = (w * xEndFrac).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * yStartFrac).toInt().coerceIn(0, h - 1)
        val y1 = (h * yEndFrac).toInt().coerceIn(y0 + 1, h)

        // Step stride keeps CPU cost under ~4ms even on 1080x2400 displays
        val radiusCandidates = listOf(
            (min(w, h) * 0.015f).toInt().coerceAtLeast(10),
            (min(w, h) * 0.022f).toInt().coerceAtLeast(14)
        )
        val stride = (min(w, h) * 0.008f).toInt().coerceAtLeast(6)

        var bestScore = 0f
        var bestX = -1
        var bestY = -1

        fun lum(px: Int): Float {
            return 0.299f * Color.red(px) + 0.587f * Color.green(px) + 0.114f * Color.blue(px)
        }

        for (r in radiusCandidates) {
            for (cy in (y0 + r)..(y1 - r) step stride) {
                for (cx in (x0 + r)..(x1 - r) step stride) {
                    val centerLum = lum(bmp.getPixel(cx, cy))

                    // Sample 4 cardinal midpoints (inside the badge, BETWEEN the X arms)
                    val gapOffset = (r * 0.72f).toInt().coerceAtLeast(4)
                    val topGap = lum(bmp.getPixel(cx, (cy - gapOffset).coerceIn(0, h - 1)))
                    val botGap = lum(bmp.getPixel(cx, (cy + gapOffset).coerceIn(0, h - 1)))
                    val leftGap = lum(bmp.getPixel((cx - gapOffset).coerceIn(0, w - 1), cy))
                    val rightGap = lum(bmp.getPixel((cx + gapOffset).coerceIn(0, w - 1), cy))
                    val avgGap = (topGap + botGap + leftGap + rightGap) / 4f

                    val centerContrast = abs(centerLum - avgGap)
                    if (centerContrast < 75f) continue

                    val isBrightX = centerLum > avgGap
                    var diagMatch = 0f
                    var diagSamples = 0

                    // Check both diagonals (↘ and ↙) out to 0.72*r
                    for (t in listOf(0.35f, 0.55f, 0.75f)) {
                        val d = (r * t).toInt().coerceAtLeast(2)
                        val pts = listOf(
                            bmp.getPixel((cx - d).coerceIn(0, w - 1), (cy - d).coerceIn(0, h - 1)),
                            bmp.getPixel((cx + d).coerceIn(0, w - 1), (cy + d).coerceIn(0, h - 1)),
                            bmp.getPixel((cx + d).coerceIn(0, w - 1), (cy - d).coerceIn(0, h - 1)),
                            bmp.getPixel((cx - d).coerceIn(0, w - 1), (cy + d).coerceIn(0, h - 1))
                        )
                        for (p in pts) {
                            val pl = lum(p)
                            val diff = if (isBrightX) (pl - avgGap) else (avgGap - pl)
                            if (diff > 55f) diagMatch += 1f
                            diagSamples++
                        }
                    }

                    // Ensure outer cardinal points aren't just a huge solid rectangle/button
                    val gapSpread = listOf(
                        abs(topGap - avgGap), abs(botGap - avgGap),
                        abs(leftGap - avgGap), abs(rightGap - avgGap)
                    ).maxOrNull() ?: 99f
                    if (gapSpread > 45f) continue

                    // Check roughly uniform color around the diagonal X arms (rejects colorful Google Play icons!)
                    val satCheckPx = bmp.getPixel(cx, cy)
                    val sat = maxOf(Color.red(satCheckPx), Color.green(satCheckPx), Color.blue(satCheckPx)) -
                        minOf(Color.red(satCheckPx), Color.green(satCheckPx), Color.blue(satCheckPx))
                    if (sat > 55) continue

                    val ratio = diagMatch / diagSamples.coerceAtLeast(1)
                    if (ratio >= 0.72f) {
                        val score = ratio * 100f + centerContrast * 0.45f - hypot(
                            (cx - w * 0.91f).toDouble(),
                            (cy - h * 0.07f).toDouble()
                        ).toFloat() * 0.01f
                        if (score > bestScore) {
                            bestScore = score
                            bestX = cx
                            bestY = cy
                        }
                    }
                }
            }
        }

        if (bestX > 0 && bestY > 0 && bestScore > 110f) {
            Log.d(TAG, "Detected visual × close button at ($bestX, $bestY), score=$bestScore")
            return Pair(bestX.toFloat(), bestY.toFloat())
        }
        return null
    }

    private fun recordSkipSuccess(reason: String) {
        lastActionMs = System.currentTimeMillis()
        _skippedCount.value += 1
        _statusText.value = "$reason (#${_skippedCount.value})"
        Log.i(TAG, "Ad skipped (#${_skippedCount.value}): $reason")
    }
}

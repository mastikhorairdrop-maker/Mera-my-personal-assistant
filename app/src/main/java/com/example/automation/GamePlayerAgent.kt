package com.example.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.example.accessibility.MayaAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

enum class RunnerLane(val index: Int, val label: String) {
    LEFT(0, "L"),
    CENTER(1, "C"),
    RIGHT(2, "R");

    companion object {
        fun fromIndex(i: Int): RunnerLane = entries.firstOrNull { it.index == i } ?: CENTER
    }
}

enum class GameAction(val label: String) {
    HOLD("HOLD"),
    LEFT("← LEFT"),
    RIGHT("RIGHT →"),
    JUMP("↑ JUMP"),
    ROLL("↓ ROLL")
}

data class GameBotUiState(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val gameName: String = "Subway Surfers",
    val currentLane: RunnerLane = RunnerLane.CENTER,
    val lastAction: GameAction = GameAction.HOLD,
    val dodgesCount: Int = 0,
    val elapsedSeconds: Int = 0,
    val statusMessage: String = "Ready"
)

/**
 * Real-time Computer-Vision Game-Playing Brain for 3-lane endless runners (Subway Surfers, Temple Run, etc.).
 *
 * Key upgrades over blind swipe bots:
 * - True API 30+ AccessibilityService.takeScreenshot() analysis (no MediaProjection popup).
 * - Perspective-corrected 3-lane obstacle scoring using:
 *     1) Red/orange barrier stripe density
 *     2) Bold saturated train-car front/roof contrast vs track baseline
 *     3) Temporal motion-diff energy (detects fast approaching obstacles)
 *     4) Gold coin reward bonus (safely prefers coin lanes)
 * - Strict lane-boundary & anti-spam rules:
 *     - Tracks LEFT / CENTER / RIGHT lane explicitly
 *     - NEVER swipes LEFT from lane LEFT or RIGHT from lane RIGHT
 *     - Holds steady when current lane is clear instead of endlessly flailing
 *     - Enforces cooldowns between moves so animations finish cleanly
 * - Auto-triggers AdSkipperManager if a full-screen game ad appears.
 */
object GamePlayerAgent {
    private const val TAG = "GamePlayerAgent"
    private const val FRAME_INTERVAL_MS = 230L
    private const val LANE_SWIPE_COOLDOWN_MS = 330L
    private const val JUMP_ROLL_COOLDOWN_MS = 520L
    private const val SAMPLE_COLS = 36
    private const val SAMPLE_ROWS = 48

    private val mainHandler = Handler(Looper.getMainLooper())
    private val visionExecutor = Executors.newSingleThreadExecutor()

    private val _state = MutableStateFlow(GameBotUiState())
    val state: StateFlow<GameBotUiState> = _state.asStateFlow()

    private var currentLane = RunnerLane.CENTER
    private var lastMoveTimeMs = 0L
    private var lastJumpRollTimeMs = 0L
    private var lastAction = GameAction.HOLD
    private var consecutiveSameAction = 0
    private var startTimeMs = 0L
    private var lastAdCheckMs = 0L
    private var captureInFlight = false
    private var loopToken = 0
    private var prevLumaGrid: FloatArray? = null
    private var appContext: Context? = null

    // Floating HUD Overlay
    private var hudWindowManager: WindowManager? = null
    private var hudRoot: LinearLayout? = null
    private var hudStatusText: TextView? = null
    private var hudMetricsText: TextView? = null
    private var hudPauseBtn: Button? = null
    private var hudShowing = false

    fun isRunning(): Boolean = _state.value.isRunning

    fun start(context: Context, gameName: String = "Subway Surfers", launchIfInstalled: Boolean = true): Boolean {
        appContext = context.applicationContext
        val service = MayaAccessibilityService.instance
        if (service == null) {
            _state.value = _state.value.copy(
                isRunning = false,
                statusMessage = "Enable Accessibility Service first"
            )
            return false
        }

        if (launchIfInstalled) {
            launchGamePackage(context, gameName)
        }

        val token = ++loopToken
        currentLane = RunnerLane.CENTER
        lastAction = GameAction.HOLD
        consecutiveSameAction = 0
        lastMoveTimeMs = 0L
        lastJumpRollTimeMs = 0L
        startTimeMs = System.currentTimeMillis()
        prevLumaGrid = null

        _state.value = GameBotUiState(
            isRunning = true,
            isPaused = false,
            gameName = gameName,
            currentLane = RunnerLane.CENTER,
            lastAction = GameAction.HOLD,
            dodgesCount = 0,
            elapsedSeconds = 0,
            statusMessage = "Watching lanes..."
        )

        showHudOverlay(context.applicationContext)
        mainHandler.postDelayed({ scheduleNextTick(token) }, 900L)
        Log.i(TAG, "GamePlayerAgent started for '$gameName'")
        return true
    }

    fun togglePause() {
        val current = _state.value
        if (!current.isRunning) return
        val nextPaused = !current.isPaused
        _state.value = current.copy(
            isPaused = nextPaused,
            statusMessage = if (nextPaused) "Paused" else "Watching lanes..."
        )
        updateHud()
    }

    fun stop(reason: String = "Stopped") {
        loopToken++
        captureInFlight = false
        prevLumaGrid = null
        _state.value = _state.value.copy(
            isRunning = false,
            isPaused = false,
            statusMessage = reason
        )
        hideHudOverlay()
        Log.i(TAG, "GamePlayerAgent stopped: $reason")
    }

    private fun launchGamePackage(context: Context, gameName: String) {
        val lower = gameName.lowercase()
        val pm = context.packageManager
        val known = when {
            lower.contains("subway") || lower.contains("सबवे") -> "com.kiloo.subwaysurf"
            lower.contains("temple") || lower.contains("टेम्पल") -> "com.imangi.templerun2"
            lower.contains("talking tom") -> "com.outfit7.talkingtomgoldrun"
            lower.contains("ludo") -> "com.ludo.king"
            else -> null
        }
        val intent = known?.let { pm.getLaunchIntentForPackage(it) }
        if (intent != null) {
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Could not launch $known: ${e.message}")
            }
        }
    }

    private fun scheduleNextTick(token: Int) {
        if (token != loopToken || !_state.value.isRunning) return

        val elapsedSec = ((System.currentTimeMillis() - startTimeMs) / 1000L).toInt()
        _state.value = _state.value.copy(elapsedSeconds = elapsedSec)
        updateHud()

        if (_state.value.isPaused) {
            mainHandler.postDelayed({ scheduleNextTick(token) }, 400L)
            return
        }

        val service = MayaAccessibilityService.instance
        if (service == null) {
            stop("Accessibility disconnected")
            return
        }

        // Periodically skip any interstitial/game-over ads cleanly
        val now = System.currentTimeMillis()
        if (now - lastAdCheckMs > 2500L) {
            lastAdCheckMs = now
            val root = try { service.rootInActiveWindow } catch (_: Exception) { null }
            val pkg = root?.packageName?.toString() ?: ""
            if (root != null && pkg != service.packageName && AdSkipperManager.isLikelyAdScreen(root, pkg)) {
                _state.value = _state.value.copy(statusMessage = "Skipping ad...")
                updateHud()
                AdSkipperManager.trySkipOnce(service)
                mainHandler.postDelayed({ scheduleNextTick(token) }, 700L)
                return
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            analyzeFrameAndAct(service, token)
        } else {
            // Legacy API < 30 fallback: gentle balanced lane patrol without spamming one direction
            val legacyAction = computeLegacyFallbackAction(now)
            executeGameAction(service, legacyAction, "Balanced patrol")
            mainHandler.postDelayed({ scheduleNextTick(token) }, 850L)
        }
    }

    private fun analyzeFrameAndAct(service: AccessibilityService, token: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (captureInFlight) {
            mainHandler.postDelayed({ scheduleNextTick(token) }, 120L)
            return
        }
        captureInFlight = true

        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                visionExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var hwBmp: Bitmap? = null
                        var softBmp: Bitmap? = null
                        var decision = FrameDecision(GameAction.HOLD, "Lane clear")
                        try {
                            val buffer = screenshot.hardwareBuffer
                            hwBmp = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                            buffer.close()
                            if (softBmp != null) {
                                decision = evaluateRunnerFrame(softBmp)
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Frame analysis warning: ${e.message}")
                        } finally {
                            softBmp?.recycle()
                            hwBmp?.recycle()
                            captureInFlight = false
                        }

                        mainHandler.post {
                            if (token == loopToken && _state.value.isRunning && !_state.value.isPaused) {
                                if (decision.action != GameAction.HOLD) {
                                    executeGameAction(service, decision.action, decision.reason)
                                } else {
                                    lastAction = GameAction.HOLD
                                    consecutiveSameAction = 0
                                    _state.value = _state.value.copy(
                                        lastAction = GameAction.HOLD,
                                        statusMessage = decision.reason
                                    )
                                    updateHud()
                                }
                            }
                            mainHandler.postDelayed({ scheduleNextTick(token) }, FRAME_INTERVAL_MS)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        captureInFlight = false
                        Log.w(TAG, "Game screenshot failed: $errorCode")
                        mainHandler.postDelayed({ scheduleNextTick(token) }, 350L)
                    }
                }
            )
        } catch (e: Exception) {
            captureInFlight = false
            mainHandler.postDelayed({ scheduleNextTick(token) }, 350L)
        }
    }

    private data class FrameDecision(val action: GameAction, val reason: String)

    private data class LaneMetrics(
        var nearRisk: Float = 0f,
        var midRisk: Float = 0f,
        var barrierRisk: Float = 0f,
        var lowBarrierScore: Float = 0f,
        var highHazardScore: Float = 0f,
        var coinBonus: Float = 0f,
        var totalRisk: Float = 0f
    )

    private fun evaluateRunnerFrame(bmp: Bitmap): FrameDecision {
        val w = bmp.width
        val h = bmp.height
        if (w < 100 || h < 100) return FrameDecision(GameAction.HOLD, "Frame too small")

        // Downsample the playable corridor (x: 10%..90%, y: 24%..74%) into 36x48 grid
        val xStart = (w * 0.10f).toInt()
        val xEnd = (w * 0.90f).toInt()
        val yStart = (h * 0.24f).toInt()
        val yEnd = (h * 0.74f).toInt()

        val lumaGrid = FloatArray(SAMPLE_COLS * SAMPLE_ROWS)
        val prevGrid = prevLumaGrid
        val lanes = arrayOf(LaneMetrics(), LaneMetrics(), LaneMetrics())
        val laneCounts = IntArray(3)
        val nearCounts = IntArray(3)
        val midCounts = IntArray(3)

        var brightGreenButtonPixels = 0

        for (ry in 0 until SAMPLE_ROWS) {
            val yFrac = ry.toFloat() / (SAMPLE_ROWS - 1).toFloat()
            val py = yStart + ((yEnd - yStart) * yFrac).toInt()

            // Perspective narrowing: tracks converge slightly toward the top vanishing point!
            val halfSpan = 0.50f - (1f - yFrac) * 0.14f
            val leftBound = 0.50f - halfSpan
            val rightBound = 0.50f + halfSpan

            for (cx in 0 until SAMPLE_COLS) {
                val xFracInBand = cx.toFloat() / (SAMPLE_COLS - 1).toFloat()
                val px = xStart + ((xEnd - xStart) * xFracInBand).toInt()
                val color = bmp.getPixel(px.coerceIn(0, w - 1), py.coerceIn(0, h - 1))

                val r = Color.red(color)
                val g = Color.green(color)
                val b = Color.blue(color)
                val luma = 0.299f * r + 0.587f * g + 0.114f * b
                val idx = ry * SAMPLE_COLS + cx
                lumaGrid[idx] = luma

                // Detect Subway Surfers green PLAY / RESUME overlay button (near bottom center)
                if (yFrac > 0.72f && xFracInBand in 0.30f..0.70f && g > 155 && r < 100 && b < 110) {
                    brightGreenButtonPixels++
                }

                // Map pixel into perspective-corrected lane 0/1/2
                val normX = (xFracInBand - leftBound) / (rightBound - leftBound).coerceAtLeast(0.05f)
                if (normX < 0f || normX > 1f) continue
                val laneIdx = (normX * 3f).toInt().coerceIn(0, 2)
                laneCounts[laneIdx]++

                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                val sat = maxC - minC

                // Temporal frame difference detects fast-approaching obstacles/trains
                val motion = if (prevGrid != null && idx < prevGrid.size) {
                    abs(luma - prevGrid[idx]) / 255f
                } else 0f

                // 1. Red/orange Subway Surfers hazard barriers & front bumpers
                val isBarrierRed = (r > 165 && g < 95 && b < 95) || (r > 200 && g in 80..150 && b < 70)
                // 2. Bold saturated train car bodies (blue/green/yellow-orange/dark-red large blocks)
                val isTrainBody = (sat > 85 && luma < 175 && !(r > 195 && g > 175 && b < 85)) || (luma < 48)
                // 3. Gold coins (bright warm yellow!)
                val isCoinGold = (r > 200 && g > 165 && b < 95)
                // 4. Local horizontal edge contrast
                val leftLuma = if (cx > 0) lumaGrid[idx - 1] else luma
                val edgeStrength = abs(luma - leftLuma) / 255f

                var pixelRisk = motion * 0.9f + edgeStrength * 0.35f
                if (isBarrierRed) {
                    pixelRisk += 1.85f
                    lanes[laneIdx].barrierRisk += 1f
                }
                if (isTrainBody) {
                    pixelRisk += 0.95f
                }
                if (isCoinGold) {
                    lanes[laneIdx].coinBonus += 1f
                    pixelRisk *= 0.55f
                }

                // Vertical zone weighting (closer = much higher priority)
                if (yFrac >= 0.52f) {
                    lanes[laneIdx].nearRisk += pixelRisk
                    nearCounts[laneIdx]++
                    if (isBarrierRed) lanes[laneIdx].lowBarrierScore += 1f
                } else if (yFrac >= 0.22f) {
                    lanes[laneIdx].midRisk += pixelRisk
                    midCounts[laneIdx].also { midCounts[laneIdx] = it + 1 }
                    if (isTrainBody || isBarrierRed) lanes[laneIdx].highHazardScore += 1f
                }
            }
        }

        prevLumaGrid = lumaGrid

        // Normalize per-lane scores so side perspective difference never biases toward LEFT or RIGHT!
        for (i in 0..2) {
            val nCnt = nearCounts[i].coerceAtLeast(1).toFloat()
            val mCnt = midCounts[i].coerceAtLeast(1).toFloat()
            val totCnt = laneCounts[i].coerceAtLeast(1).toFloat()
            lanes[i].nearRisk /= nCnt
            lanes[i].midRisk /= mCnt
            lanes[i].barrierRisk /= totCnt
            lanes[i].lowBarrierScore /= nCnt
            lanes[i].highHazardScore /= mCnt
            lanes[i].coinBonus /= totCnt
            lanes[i].totalRisk = (lanes[i].nearRisk * 1.45f) + (lanes[i].midRisk * 0.95f) +
                (lanes[i].barrierRisk * 2.2f) - (lanes[i].coinBonus * 0.85f)
        }

        val now = System.currentTimeMillis()
        val canSwipeLane = (now - lastMoveTimeMs) >= LANE_SWIPE_COOLDOWN_MS
        val canJumpOrRoll = (now - lastJumpRollTimeMs) >= JUMP_ROLL_COOLDOWN_MS

        // If a big green Play button appears (post-crash screen), gently tap it to keep running!
        if (brightGreenButtonPixels > 38 && canSwipeLane) {
            currentLane = RunnerLane.CENTER
            val tapX = w * 0.5f
            val tapY = h * 0.84f
            MayaAccessibilityService.instance?.let { dispatchTap(it, tapX, tapY) }
            lastMoveTimeMs = now
            return FrameDecision(GameAction.HOLD, "Resumed game")
        }

        val curIdx = currentLane.index
        val cur = lanes[curIdx]

        // Hazard threshold tuned to avoid twitchy needless swiping while dodging real trains/barriers
        val dangerThreshold = 0.78f
        val significantImprovement = 0.16f

        if (cur.totalRisk < dangerThreshold && cur.nearRisk < 0.72f) {
            return FrameDecision(GameAction.HOLD, "Clear (${currentLane.label})")
        }

        // First check if it's a low jumpable barrier right in front of us in the current lane
        if (canJumpOrRoll && cur.lowBarrierScore > 0.14f && cur.highHazardScore < 0.45f) {
            return FrameDecision(GameAction.JUMP, "Jump barrier")
        }

        // Choose safest reachable adjacent lane (strictly respecting LEFT/RIGHT wall bounds!)
        val candidateLanes = mutableListOf<RunnerLane>()
        if (curIdx > 0) candidateLanes.add(RunnerLane.fromIndex(curIdx - 1))
        if (curIdx < 2) candidateLanes.add(RunnerLane.fromIndex(curIdx + 1))

        val safestNeighbor = candidateLanes.minByOrNull { lanes[it.index].totalRisk }
        if (safestNeighbor != null && canSwipeLane) {
            val neighborRisk = lanes[safestNeighbor.index].totalRisk
            val moveDir = if (safestNeighbor.index < curIdx) GameAction.LEFT else GameAction.RIGHT

            // Anti-spam check: prevent ping-ponging unless hazard truly warrants it
            val improvement = cur.totalRisk - neighborRisk
            if (improvement > significantImprovement || cur.nearRisk > 1.05f) {
                return FrameDecision(
                    moveDir,
                    "Dodge → ${safestNeighbor.label}"
                )
            }
        }

        // If adjacent lanes are also risky, jump over barrier or roll under overhead gate
        if (canJumpOrRoll) {
            return if (cur.lowBarrierScore >= cur.highHazardScore * 0.55f) {
                FrameDecision(GameAction.JUMP, "Emergency jump")
            } else {
                FrameDecision(GameAction.ROLL, "Roll under obstacle")
            }
        }

        return FrameDecision(GameAction.HOLD, "Waiting cooldown")
    }

    private fun computeLegacyFallbackAction(now: Long): GameAction {
        // Never swipe repeatedly into the same edge on API < 30!
        if (now - lastMoveTimeMs < 750L) return GameAction.HOLD
        return when (currentLane) {
            RunnerLane.LEFT -> GameAction.RIGHT
            RunnerLane.RIGHT -> GameAction.LEFT
            RunnerLane.CENTER -> {
                when ((now / 1000L).toInt() % 4) {
                    0 -> GameAction.JUMP
                    1 -> GameAction.LEFT
                    2 -> GameAction.ROLL
                    else -> GameAction.RIGHT
                }
            }
        }
    }

    private fun executeGameAction(service: AccessibilityService, action: GameAction, reason: String) {
        val now = System.currentTimeMillis()
        // Final hard boundary guard so we NEVER swipe past outer lanes!
        val safeAction = when {
            action == GameAction.LEFT && currentLane == RunnerLane.LEFT -> GameAction.JUMP
            action == GameAction.RIGHT && currentLane == RunnerLane.RIGHT -> GameAction.JUMP
            action == lastAction && consecutiveSameAction >= 2 && (action == GameAction.LEFT || action == GameAction.RIGHT) -> {
                GameAction.JUMP
            }
            else -> action
        }

        val dm = service.resources.displayMetrics
        val cx = dm.widthPixels * 0.5f
        val cy = dm.heightPixels * 0.56f
        val dist = min(dm.widthPixels, dm.heightPixels) * 0.28f

        val dispatched = when (safeAction) {
            GameAction.LEFT -> {
                val ok = dispatchSwipe(service, cx, cy, cx - dist, cy, 105L)
                if (ok) currentLane = RunnerLane.fromIndex((currentLane.index - 1).coerceAtLeast(0))
                ok
            }
            GameAction.RIGHT -> {
                val ok = dispatchSwipe(service, cx, cy, cx + dist, cy, 105L)
                if (ok) currentLane = RunnerLane.fromIndex((currentLane.index + 1).coerceAtMost(2))
                ok
            }
            GameAction.JUMP -> dispatchSwipe(service, cx, cy, cx, cy - dist, 110L)
            GameAction.ROLL -> dispatchSwipe(service, cx, cy, cx, cy + dist, 110L)
            GameAction.HOLD -> true
        }

        if (dispatched && safeAction != GameAction.HOLD) {
            if (safeAction == GameAction.JUMP || safeAction == GameAction.ROLL) {
                lastJumpRollTimeMs = now
            } else {
                lastMoveTimeMs = now
            }
            if (safeAction == lastAction) consecutiveSameAction++ else consecutiveSameAction = 1
            lastAction = safeAction

            val cur = _state.value
            _state.value = cur.copy(
                currentLane = currentLane,
                lastAction = safeAction,
                dodgesCount = cur.dodgesCount + 1,
                statusMessage = reason
            )
            updateHud()
        }
    }

    private fun dispatchSwipe(
        service: AccessibilityService,
        x1: Float, y1: Float,
        x2: Float, y2: Float,
        durationMs: Long
    ): Boolean {
        return try {
            val path = Path().apply {
                moveTo(x1, y1)
                lineTo(x2, y2)
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs))
                .build()
            service.dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            Log.w(TAG, "Swipe error: ${e.message}")
            false
        }
    }

    private fun dispatchTap(service: AccessibilityService, x: Float, y: Float): Boolean {
        return MayaAccessibilityService.dispatchGestureClick(x, y)
    }

    // --- Minimal Draggable Floating Game Bot HUD ---

    @SuppressLint("ClickableViewAccessibility")
    private fun showHudOverlay(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) return
        mainHandler.post {
            if (hudShowing && hudRoot != null) {
                updateHud()
                return@post
            }
            try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                hudWindowManager = wm
                val d = context.resources.displayMetrics.density
                fun dp(v: Int): Int = (v * d).toInt()

                val bg = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(Color.parseColor("#E6101322"))
                    setStroke(dp(1), Color.parseColor("#9900E5FF"))
                }

                val root = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = bg
                    setPadding(dp(12), dp(6), dp(8), dp(6))
                }

                val infoCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                }

                val titleTv = TextView(context).apply {
                    text = "🎮 GAME AI • Watching"
                    setTextColor(Color.parseColor("#00E5FF"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    setTypeface(Typeface.DEFAULT_BOLD)
                }
                hudStatusText = titleTv

                val metricsTv = TextView(context).apply {
                    text = "Lane C • 0 dodges • 0s"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                }
                hudMetricsText = metricsTv

                infoCol.addView(titleTv)
                infoCol.addView(metricsTv)

                val pauseBtn = Button(context).apply {
                    text = "⏸"
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    minWidth = 0
                    minimumWidth = dp(38)
                    minHeight = dp(34)
                    minimumHeight = dp(34)
                    setPadding(dp(6), 0, dp(6), 0)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(Color.parseColor("#334155"))
                    }
                    setOnClickListener { togglePause() }
                }
                hudPauseBtn = pauseBtn

                val stopBtn = Button(context).apply {
                    text = "✕"
                    setTextColor(Color.parseColor("#FF8A80"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    minWidth = 0
                    minimumWidth = dp(38)
                    minHeight = dp(34)
                    minimumHeight = dp(34)
                    setPadding(dp(6), 0, dp(6), 0)
                    background = GradientDrawable().apply {
                        cornerRadius = dp(10).toFloat()
                        setColor(Color.parseColor("#44FF5252"))
                    }
                    setOnClickListener { stop("Stopped by user") }
                }

                val gap1 = View(context).apply { layoutParams = LinearLayout.LayoutParams(dp(8), 1) }
                val gap2 = View(context).apply { layoutParams = LinearLayout.LayoutParams(dp(5), 1) }

                root.addView(infoCol)
                root.addView(gap1)
                root.addView(pauseBtn)
                root.addView(gap2)
                root.addView(stopBtn)

                val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    layoutFlag,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    x = dp(16)
                    y = dp(90)
                }

                var ix = 0
                var iy = 0
                var tx = 0f
                var ty = 0f
                infoCol.setOnTouchListener { _, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            ix = params.x; iy = params.y; tx = event.rawX; ty = event.rawY; true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            params.x = (ix + (event.rawX - tx)).toInt()
                            params.y = (iy + (event.rawY - ty)).toInt()
                            try { wm.updateViewLayout(root, params) } catch (_: Exception) {}
                            true
                        }
                        else -> false
                    }
                }

                wm.addView(root, params)
                hudRoot = root
                hudShowing = true
            } catch (e: Exception) {
                Log.w(TAG, "Could not show game HUD: ${e.message}")
            }
        }
    }

    private fun updateHud() {
        mainHandler.post {
            if (!hudShowing) return@post
            val st = _state.value
            hudStatusText?.text = "🎮 ${st.lastAction.label} • ${st.statusMessage}"
            hudMetricsText?.text = "Lane ${st.currentLane.label} • ${st.dodgesCount} dodges • ${st.elapsedSeconds}s"
            hudPauseBtn?.text = if (st.isPaused) "▶" else "⏸"
        }
    }

    private fun hideHudOverlay() {
        mainHandler.post {
            if (!hudShowing || hudRoot == null) return@post
            try {
                hudWindowManager?.removeViewImmediate(hudRoot)
            } catch (_: Exception) {
                try { hudWindowManager?.removeView(hudRoot) } catch (_: Exception) {}
            } finally {
                hudRoot = null
                hudShowing = false
            }
        }
    }
}

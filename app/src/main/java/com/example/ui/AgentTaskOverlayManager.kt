package com.example.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.example.agent.AgentStepStatus
import com.example.agent.AgentTaskUiState
import kotlin.math.abs

/**
 * Floating Agent Task Progress HUD overlay (matching the video's MYRA floating step-by-step card)
 * plus a crisp animated tap cursor pulse whenever Maya taps on another app.
 */
object AgentTaskOverlayManager {
    private const val TAG = "AgentTaskOverlay"
    private val mainHandler = Handler(Looper.getMainLooper())

    private var windowManager: WindowManager? = null
    private var cardRoot: LinearLayout? = null
    private var cardParams: WindowManager.LayoutParams? = null
    private var isShowing = false

    private var goalText: TextView? = null
    private var activeStepText: TextView? = null
    private var stepCounterText: TextView? = null
    private var progressBar: ProgressBar? = null
    private var stepsContainer: LinearLayout? = null
    private var stepsScroll: ScrollView? = null
    private var confirmBanner: LinearLayout? = null
    private var confirmTitleText: TextView? = null
    private var pauseButton: Button? = null

    private var onPauseToggle: (() -> Unit)? = null
    private var onStopTask: (() -> Unit)? = null
    private var onConfirmAction: ((Boolean) -> Unit)? = null
    private var autoDismissRunnable: Runnable? = null

    fun setCallbacks(
        onPauseToggle: () -> Unit,
        onStopTask: () -> Unit,
        onConfirmAction: (Boolean) -> Unit
    ) {
        this.onPauseToggle = onPauseToggle
        this.onStopTask = onStopTask
        this.onConfirmAction = onConfirmAction
    }

    fun isOverlayPermitted(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(context)
        } else {
            true
        }
    }

    fun showOrUpdate(context: Context, state: AgentTaskUiState) {
        if (!isOverlayPermitted(context)) return

        mainHandler.post {
            autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
            autoDismissRunnable = null

            if (!isShowing || cardRoot == null) {
                createAndAttachCard(context)
            }
            bindState(context, state)

            if (!state.isActive && state.finalSummary != null) {
                autoDismissRunnable = Runnable { hide() }
                mainHandler.postDelayed(autoDismissRunnable!!, 9000L)
            }
        }
    }

    fun hide() {
        mainHandler.post {
            autoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
            autoDismissRunnable = null
            if (!isShowing || cardRoot == null) return@post
            try {
                windowManager?.removeViewImmediate(cardRoot)
            } catch (_: Exception) {
                try { windowManager?.removeView(cardRoot) } catch (_: Exception) {}
            } finally {
                cardRoot = null
                cardParams = null
                isShowing = false
            }
        }
    }

    fun showTapPulse(context: Context, x: Float, y: Float) {
        if (!isOverlayPermitted(context)) return
        if (x <= 0f || y <= 0f) return

        mainHandler.post {
            try {
                val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val density = context.resources.displayMetrics.density
                val boxSize = (84 * density).toInt()
                val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                }

                val params = WindowManager.LayoutParams(
                    boxSize,
                    boxSize,
                    layoutFlag,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    this.x = (x - boxSize / 2f).toInt()
                    this.y = (y - boxSize / 2f).toInt()
                }

                val pulseView = TapPulseView(context)
                wm.addView(pulseView, params)
                pulseView.start {
                    mainHandler.post {
                        try { wm.removeViewImmediate(pulseView) } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "showTapPulse error: ${e.message}")
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createAndAttachCard(context: Context) {
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager = wm
            val density = context.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()

            val cardWidth = (context.resources.displayMetrics.widthPixels * 0.84f)
                .toInt()
                .coerceIn(dp(260), dp(360))

            val rootBg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#EE11131D"))
                setStroke(dp(1), Color.parseColor("#8800E5FF"))
            }

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = rootBg
                setPadding(dp(14), dp(12), dp(14), dp(12))
                elevation = dp(10).toFloat()
            }

            // Header row (Draggable)
            val headerRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val brandView = TextView(context).apply {
                text = "✨ MAYA AGENT"
                setTextColor(Color.parseColor("#00E5FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(Typeface.DEFAULT_BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val pauseBtn = Button(context).apply {
                text = "Pause"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                isAllCaps = false
                setPadding(dp(8), dp(2), dp(8), dp(2))
                minWidth = 0
                minimumWidth = dp(48)
                minHeight = dp(32)
                minimumHeight = dp(32)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#334155"))
                }
                setOnClickListener { onPauseToggle?.invoke() }
            }
            pauseButton = pauseBtn

            val stopBtn = Button(context).apply {
                text = "✕"
                setTextColor(Color.parseColor("#FF8A80"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(8), dp(2), dp(8), dp(2))
                minWidth = 0
                minimumWidth = dp(36)
                minHeight = dp(32)
                minimumHeight = dp(32)
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#44FF5252"))
                }
                setOnClickListener {
                    onStopTask?.invoke()
                    hide()
                }
            }

            val btnSpacer = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(6), 1)
            }

            headerRow.addView(brandView)
            headerRow.addView(pauseBtn)
            headerRow.addView(btnSpacer)
            headerRow.addView(stopBtn)
            root.addView(headerRow)

            // Goal text
            val gText = TextView(context).apply {
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(6))
            }
            goalText = gText
            root.addView(gText)

            // Active step + counter row
            val activeRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val aText = TextView(context).apply {
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setTypeface(Typeface.DEFAULT_BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            activeStepText = aText

            val cText = TextView(context).apply {
                setTextColor(Color.parseColor("#00E5FF"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(Typeface.DEFAULT_BOLD)
                setPadding(dp(8), 0, 0, 0)
            }
            stepCounterText = cText
            activeRow.addView(aText)
            activeRow.addView(cText)
            root.addView(activeRow)

            // Progress bar
            val pBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = false
                max = 100
                progress = 10
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(5)
                ).apply {
                    topMargin = dp(6)
                    bottomMargin = dp(8)
                }
            }
            progressBar = pBar
            root.addView(pBar)

            // Scrollable steps history
            val scroll = ScrollView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(120)
                )
            }
            val listCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }
            stepsContainer = listCol
            scroll.addView(listCol)
            stepsScroll = scroll
            root.addView(scroll)

            // Confirmation banner (hidden unless awaiting sensitive payment/checkout approval)
            val confirmBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#2A210B"))
                    setStroke(dp(1), Color.parseColor("#FFD600"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8)
                }
            }

            val cTitle = TextView(context).apply {
                setTextColor(Color.parseColor("#FFD600"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setTypeface(Typeface.DEFAULT_BOLD)
                setPadding(0, 0, 0, dp(6))
            }
            confirmTitleText = cTitle

            val confirmActions = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val confirmYesBtn = Button(context).apply {
                text = "✓ Confirm & Proceed"
                setTextColor(Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTypeface(Typeface.DEFAULT_BOLD)
                isAllCaps = false
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#00E676"))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
                setOnClickListener { onConfirmAction?.invoke(true) }
            }
            val confirmGap = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(dp(8), 1)
            }
            val confirmNoBtn = Button(context).apply {
                text = "Cancel"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                isAllCaps = false
                background = GradientDrawable().apply {
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor("#475569"))
                }
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 0.7f)
                setOnClickListener { onConfirmAction?.invoke(false) }
            }
            confirmActions.addView(confirmYesBtn)
            confirmActions.addView(confirmGap)
            confirmActions.addView(confirmNoBtn)
            confirmBox.addView(cTitle)
            confirmBox.addView(confirmActions)
            confirmBanner = confirmBox
            root.addView(confirmBox)

            val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                cardWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                layoutFlag,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(48)
            }

            // Drag support on header
            var initialX = 0
            var initialY = 0
            var touchX = 0f
            var touchY = 0f
            headerRow.setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        initialX = params.x
                        initialY = params.y
                        touchX = event.rawX
                        touchY = event.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - touchX
                        val dy = event.rawY - touchY
                        if (abs(dx) > 4 || abs(dy) > 4) {
                            params.x = (initialX + dx).toInt()
                            params.y = (initialY + dy).toInt()
                            try { wm.updateViewLayout(root, params) } catch (_: Exception) {}
                        }
                        true
                    }
                    else -> false
                }
            }

            wm.addView(root, params)
            cardRoot = root
            cardParams = params
            isShowing = true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach AgentTaskOverlay card: ${e.message}")
        }
    }

    private fun bindState(context: Context, state: AgentTaskUiState) {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * density).toInt()

        goalText?.text = state.goal
        activeStepText?.text = state.currentStepTitle.ifBlank {
            state.finalSummary ?: "Planning next step..."
        }
        val total = state.estimatedTotalSteps.coerceAtLeast(state.currentStepNumber).coerceAtLeast(1)
        stepCounterText?.text = "${state.currentStepNumber} / $total steps"
        progressBar?.progress = ((state.currentStepNumber.toFloat() / total.toFloat()) * 100f)
            .toInt()
            .coerceIn(5, 100)

        pauseButton?.text = if (state.isPaused) "Resume" else if (state.isActive) "Pause" else "Done"
        pauseButton?.visibility = if (state.isActive) View.VISIBLE else View.GONE

        if (state.awaitingConfirmation) {
            confirmBanner?.visibility = View.VISIBLE
            confirmTitleText?.text = state.confirmationPrompt.ifBlank {
                "Checkout / critical step ready. Confirm to continue?"
            }
        } else {
            confirmBanner?.visibility = View.GONE
        }

        stepsContainer?.let { container ->
            container.removeAllViews()
            state.stepHistory.forEach { step ->
                val prefix = when (step.status) {
                    AgentStepStatus.COMPLETED -> "✅"
                    AgentStepStatus.RUNNING -> "⏳"
                    AgentStepStatus.FAILED -> "❌"
                    AgentStepStatus.AWAITING_CONFIRMATION -> "⚠️"
                    AgentStepStatus.PENDING -> "⬜"
                }
                val color = when (step.status) {
                    AgentStepStatus.COMPLETED -> Color.parseColor("#E2E8F0")
                    AgentStepStatus.RUNNING -> Color.parseColor("#00E5FF")
                    AgentStepStatus.FAILED -> Color.parseColor("#FF8A80")
                    AgentStepStatus.AWAITING_CONFIRMATION -> Color.parseColor("#FFD600")
                    AgentStepStatus.PENDING -> Color.parseColor("#94A3B8")
                }
                val itemTv = TextView(context).apply {
                    text = "$prefix ${step.title}"
                    setTextColor(color)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(2), 0, dp(2))
                }
                container.addView(itemTv)
            }
            stepsScroll?.post {
                stepsScroll?.fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private class TapPulseView(context: Context) : View(context) {
        private var fraction = 0f
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f * resources.displayMetrics.density
            color = Color.parseColor("#00E5FF")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#55FF007F")
        }

        fun start(onEnd: () -> Unit) {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 520L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    fraction = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : android.animation.Animator.AnimatorListener {
                    override fun onAnimationStart(animation: android.animation.Animator) {}
                    override fun onAnimationEnd(animation: android.animation.Animator) { onEnd() }
                    override fun onAnimationCancel(animation: android.animation.Animator) { onEnd() }
                    override fun onAnimationRepeat(animation: android.animation.Animator) {}
                })
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val maxR = (width / 2f) * 0.9f
            val r = (maxR * 0.25f) + (maxR * 0.75f * fraction)
            val alpha = ((1f - fraction) * 255).toInt().coerceIn(0, 255)
            ringPaint.alpha = alpha
            fillPaint.alpha = (alpha * 0.45f).toInt()
            canvas.drawCircle(cx, cy, r * 0.65f, fillPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
        }
    }
}

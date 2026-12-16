package com.example.agent

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.example.BuildConfig
import com.example.accessibility.AgentAccessibilityBridge
import com.example.accessibility.AgentActionResult
import com.example.accessibility.MayaAccessibilityService
import com.example.accessibility.ScreenSnapshot
import com.example.emotion.MayaMood
import com.example.live.MayaSpeaker
import com.example.settings.UserSettingsManager
import com.example.tools.ToolExecutionEngine
import com.example.ui.AgentTaskOverlayManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

@Serializable
private data class AgentDecision(
    val thought: String = "",
    val stepTitle: String = "",
    val estimatedTotalSteps: Int = 10,
    val action: String = "WAIT",
    val packageNameOrApp: String = "",
    val url: String = "",
    val elementIndex: Int? = null,
    val xPercent: Float? = null,
    val yPercent: Float? = null,
    val text: String = "",
    val submitSearch: Boolean = true,
    val direction: String = "down",
    val confirmationQuestion: String = "",
    val finalMessage: String = ""
)

/**
 * MayaTaskAgent executes complex, arbitrary, multi-step tasks autonomously across ANY Android app
 * using live Accessibility UI-Tree observation + Gemini 2.5 Flash structured reasoning +
 * visual Step-by-Step Progress HUD + self-correction retries.
 */
object MayaTaskAgent {
    private const val TAG = "MayaTaskAgent"
    private const val PLANNER_MODEL = "gemini-2.5-flash"
    private const val MAX_STEPS = 24

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .writeTimeout(12, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow(AgentTaskUiState())
    val state: StateFlow<AgentTaskUiState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var pendingConfirmation: CompletableDeferred<Boolean>? = null

    private var appContext: Context? = null

    fun isRunning(): Boolean = _state.value.isActive

    fun isAwaitingConfirmation(): Boolean = _state.value.awaitingConfirmation

    fun confirmPendingAction(approved: Boolean) {
        val deferred = pendingConfirmation
        if (deferred != null && !deferred.isCompleted) {
            deferred.complete(approved)
        }
        _state.value = _state.value.copy(awaitingConfirmation = false, confirmationPrompt = "")
        appContext?.let { AgentTaskOverlayManager.showOrUpdate(it, _state.value) }
    }

    fun togglePause() {
        val current = _state.value
        if (!current.isActive) return
        val nextPaused = !current.isPaused
        _state.value = current.copy(
            isPaused = nextPaused,
            statusBadge = if (nextPaused) "PAUSED" else "RUNNING"
        )
        appContext?.let { AgentTaskOverlayManager.showOrUpdate(it, _state.value) }
    }

    fun stopTask(reason: String = "टास्क रोक दिया गया।") {
        activeJob?.cancel()
        activeJob = null
        pendingConfirmation?.complete(false)
        pendingConfirmation = null
        _state.value = _state.value.copy(
            isActive = false,
            isPaused = false,
            awaitingConfirmation = false,
            statusBadge = "STOPPED",
            finalSummary = reason
        )
        appContext?.let { ctx ->
            AgentTaskOverlayManager.showOrUpdate(ctx, _state.value)
        }
    }

    fun dismissSummary() {
        _state.value = AgentTaskUiState()
        AgentTaskOverlayManager.hide()
    }

    fun startTask(
        context: Context,
        goal: String,
        onCompleteSpeak: ((String) -> Unit)? = null
    ) {
        val app = context.applicationContext
        appContext = app

        if (!MayaAccessibilityService.isServiceRunning()) {
            val msg = "बाबू, मल्टी-स्टेप टास्क ऑटोमैटिक पूरा करने के लिए कृपया 'Maya Automation Service' एक्सेसिबिलिटी चालू कर दीजिए!"
            MayaSpeaker.speak(app, msg, flush = true, mood = MayaMood.LOVING)
            MayaAccessibilityService.openAccessibilitySettings(app)
            return
        }

        val apiKey = resolveApiKey(app)
        if (apiKey.isBlank()) {
            val msg = "बाबू, बड़े मल्टी-स्टेप टास्क चलाने के लिए कृपया Settings में Gemini API Key डाल दीजिए!"
            MayaSpeaker.speak(app, msg, flush = true, mood = MayaMood.LOVING)
            return
        }

        activeJob?.cancel()
        pendingConfirmation?.complete(false)
        pendingConfirmation = null

        AgentAccessibilityBridge.onDispatchTapVisual = { x, y ->
            AgentTaskOverlayManager.showTapPulse(app, x, y)
        }
        AgentTaskOverlayManager.setCallbacks(
            onPauseToggle = { togglePause() },
            onStopTask = { stopTask("यूज़र के कहने पर टास्क रोक दिया गया।") },
            onConfirmAction = { approved -> confirmPendingAction(approved) }
        )

        val initial = AgentTaskUiState(
            isActive = true,
            isPaused = false,
            goal = goal.trim(),
            currentStepTitle = "Understanding goal & inspecting screen...",
            currentStepNumber = 1,
            estimatedTotalSteps = 10,
            stepHistory = listOf(
                AgentStepItem(
                    id = 1,
                    title = "Analyze goal and inspect screen",
                    status = AgentStepStatus.RUNNING
                )
            ),
            statusBadge = "RUNNING"
        )
        _state.value = initial
        AgentTaskOverlayManager.showOrUpdate(app, initial)

        activeJob = scope.launch {
            runAgentLoop(app, goal.trim(), apiKey, onCompleteSpeak)
        }
    }

    private suspend fun runAgentLoop(
        context: Context,
        goal: String,
        apiKey: String,
        onCompleteSpeak: ((String) -> Unit)?
    ) {
        val toolEngine = ToolExecutionEngine(context)
        val stepsLog = mutableListOf<AgentStepItem>()
        val executionTrace = mutableListOf<String>()
        var lastSignature = ""
        var sameScreenStreak = 0
        var consecutiveFailures = 0

        try {
            // Brief startup yield so initial spoken confirmation doesn't collide
            delay(450)

            for (stepNum in 1..MAX_STEPS) {
                if (!scope.isActive || activeJob?.isCancelled == true) return

                // Respect Pause toggle
                while (_state.value.isPaused && scope.isActive) {
                    delay(350)
                }

                val snapshot = AgentAccessibilityBridge.captureScreenSnapshot(context)
                if (snapshot == null) {
                    val err = "एक्सेसिबिलिटी सर्विस डिस्कनेक्ट हो गई है, इसलिए टास्क रुक गया।"
                    finishWithFailure(context, stepsLog, err, onCompleteSpeak)
                    return
                }

                if (snapshot.signature == lastSignature) {
                    sameScreenStreak++
                } else {
                    sameScreenStreak = 0
                    lastSignature = snapshot.signature
                }

                val stuckWarning = when {
                    sameScreenStreak >= 2 -> "CRITICAL WARNING: Screen did NOT change after the last $sameScreenStreak actions! Do NOT repeat the exact same tap/index. Scroll to reveal new elements, dismiss any popup/dialog, tap different coordinates, or try an alternate button/search bar."
                    consecutiveFailures >= 2 -> "WARNING: Multiple recent actions failed. Re-inspect available element indices carefully or scroll."
                    else -> ""
                }

                val decision = requestNextDecision(
                    apiKey = apiKey,
                    goal = goal,
                    stepNum = stepNum,
                    maxSteps = MAX_STEPS,
                    snapshot = snapshot,
                    history = executionTrace.takeLast(12),
                    stuckWarning = stuckWarning
                )

                if (decision == null) {
                    consecutiveFailures++
                    val failStep = AgentStepItem(
                        id = stepNum,
                        title = "Retrying screen analysis...",
                        status = AgentStepStatus.FAILED
                    )
                    stepsLog.add(failStep)
                    executionTrace.add("Step $stepNum: Planner timeout/parse failure")
                    emitProgress(
                        context = context,
                        goal = goal,
                        currentTitle = "Retrying next action...",
                        stepNum = stepNum,
                        estimatedTotal = _state.value.estimatedTotalSteps,
                        steps = stepsLog
                    )
                    if (consecutiveFailures >= 4) {
                        finishWithFailure(
                            context,
                            stepsLog,
                            "माफ कीजिए बाबू, नेटवर्क धीमा होने की वजह से आगे का स्टेप प्लान नहीं हो पाया।",
                            onCompleteSpeak
                        )
                        return
                    }
                    delay(900)
                    continue
                }

                val stepTitle = decision.stepTitle.ifBlank { "${decision.action} step $stepNum" }
                val estTotal = decision.estimatedTotalSteps.coerceIn(stepNum, MAX_STEPS)

                // Handle terminal DONE
                if (decision.action.equals("DONE", ignoreCase = true)) {
                    stepsLog.add(AgentStepItem(stepNum, stepTitle, AgentStepStatus.COMPLETED))
                    val summary = decision.finalMessage.ifBlank {
                        "बॉस, आपका पूरा टास्क मैंने बिना किसी गलती के पूरा कर दिया है!"
                    }
                    finishWithSuccess(context, stepsLog, stepNum, summary, onCompleteSpeak)
                    return
                }

                // Handle terminal FAIL
                if (decision.action.equals("FAIL", ignoreCase = true)) {
                    stepsLog.add(AgentStepItem(stepNum, stepTitle, AgentStepStatus.FAILED))
                    val err = decision.finalMessage.ifBlank {
                        "बाबू, यह टास्क आगे नहीं बढ़ पा रहा है: ${decision.thought}"
                    }
                    finishWithFailure(context, stepsLog, err, onCompleteSpeak)
                    return
                }

                // Handle sensitive confirmation (e.g. final "Place Order" / real-money payment)
                if (decision.action.equals("CONFIRM_BEFORE_FINAL_ACTION", ignoreCase = true)) {
                    val q = decision.confirmationQuestion.ifBlank {
                        "पेमेंट / ऑर्डर कन्फर्म स्क्रीन तैयार है। क्या मैं आगे बढ़ूँ?"
                    }
                    val confirmItem = AgentStepItem(
                        id = stepNum,
                        title = stepTitle,
                        status = AgentStepStatus.AWAITING_CONFIRMATION
                    )
                    stepsLog.add(confirmItem)
                    _state.value = _state.value.copy(
                        isActive = true,
                        awaitingConfirmation = true,
                        confirmationPrompt = q,
                        currentStepTitle = stepTitle,
                        currentStepNumber = stepNum,
                        estimatedTotalSteps = estTotal,
                        stepHistory = stepsLog.toList(),
                        statusBadge = "CONFIRM"
                    )
                    AgentTaskOverlayManager.showOrUpdate(context, _state.value)
                    MayaSpeaker.speak(context, "बाबू, $q", flush = true, mood = MayaMood.LOVING)

                    val waitDeferred = CompletableDeferred<Boolean>()
                    pendingConfirmation = waitDeferred
                    val approved = try {
                        waitDeferred.await()
                    } catch (_: Exception) {
                        false
                    }
                    pendingConfirmation = null

                    if (!approved) {
                        stepsLog[stepsLog.lastIndex] = confirmItem.copy(status = AgentStepStatus.FAILED)
                        finishWithSuccess(
                            context,
                            stepsLog,
                            stepNum,
                            "ठीक है बाबू, मैंने फाइनल पेमेंट से ठीक पहले ऑर्डर रोक दिया है! स्क्रीन पर सब कुछ तैयार है।",
                            onCompleteSpeak
                        )
                        return
                    }

                    // User confirmed -> tap the target element/coords right away if provided!
                    stepsLog[stepsLog.lastIndex] = confirmItem.copy(status = AgentStepStatus.RUNNING)
                    emitProgress(context, goal, "Confirming final step...", stepNum, estTotal, stepsLog)
                    val finalTapResult = when {
                        decision.elementIndex != null ->
                            AgentAccessibilityBridge.tapElementByIndex(context, decision.elementIndex)
                        decision.xPercent != null && decision.yPercent != null ->
                            AgentAccessibilityBridge.tapCoordinates(
                                decision.xPercent * snapshot.screenWidth,
                                decision.yPercent * snapshot.screenHeight
                            )
                        else -> AgentActionResult(true, "User confirmed checkout screen")
                    }
                    stepsLog[stepsLog.lastIndex] = confirmItem.copy(
                        status = if (finalTapResult.success) AgentStepStatus.COMPLETED else AgentStepStatus.FAILED
                    )
                    delay(1200)
                    executionTrace.add("Step $stepNum ($stepTitle): Confirmed & executed -> ${finalTapResult.detail}")
                    continue
                }

                // Regular action execution
                val runningStep = AgentStepItem(stepNum, stepTitle, AgentStepStatus.RUNNING)
                stepsLog.add(runningStep)
                emitProgress(context, goal, stepTitle, stepNum, estTotal, stepsLog)

                val result = executeDecision(context, toolEngine, snapshot, decision)
                if (result.success) {
                    consecutiveFailures = 0
                    stepsLog[stepsLog.lastIndex] = runningStep.copy(
                        status = AgentStepStatus.COMPLETED,
                        detail = result.detail
                    )
                } else {
                    consecutiveFailures++
                    stepsLog[stepsLog.lastIndex] = runningStep.copy(
                        status = AgentStepStatus.FAILED,
                        detail = result.detail
                    )
                }

                executionTrace.add("Step $stepNum [${decision.action}] '$stepTitle' -> ok=${result.success} (${result.detail})")
                emitProgress(context, goal, stepTitle, stepNum, estTotal, stepsLog)

                val postDelayMs = when (decision.action.uppercase()) {
                    "OPEN_APP", "OPEN_URL" -> 1650L
                    "TYPE_TEXT" -> if (decision.submitSearch) 1250L else 650L
                    "WAIT" -> 1500L
                    "SCROLL" -> 700L
                    else -> 950L
                }
                delay(postDelayMs)
            }

            finishWithSuccess(
                context,
                stepsLog,
                MAX_STEPS,
                "बाबू, मैंने सभी मुख्य स्टेप्स पूरे कर दिए हैं। आप स्क्रीन पर रिज़ल्ट देख सकते हो!",
                onCompleteSpeak
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Agent loop crashed: ${e.message}", e)
            finishWithFailure(
                context,
                stepsLog,
                "बाबू, टास्क चलाते समय एक छोटी सी समस्या आ गई: ${e.message}",
                onCompleteSpeak
            )
        }
    }

    private suspend fun executeDecision(
        context: Context,
        toolEngine: ToolExecutionEngine,
        snapshot: ScreenSnapshot,
        d: AgentDecision
    ): AgentActionResult {
        return when (d.action.uppercase().trim()) {
            "OPEN_APP" -> {
                val target = d.packageNameOrApp.ifBlank { d.text }
                if (target.isBlank()) {
                    AgentActionResult(false, "No app name supplied for OPEN_APP")
                } else {
                    val res = toolEngine.execute("openApp", buildJsonObject { put("packageName", target) })
                    val ok = !res.startsWith("Could not", ignoreCase = true) && !res.startsWith("Error", ignoreCase = true)
                    AgentActionResult(ok, res)
                }
            }
            "OPEN_URL" -> {
                val url = d.url.ifBlank { d.text }
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    AgentActionResult(true, "Opened URL $url")
                } catch (e: Exception) {
                    AgentActionResult(false, "Failed to open URL: ${e.message}")
                }
            }
            "TAP_INDEX" -> {
                val idx = d.elementIndex
                    ?: return AgentActionResult(false, "Missing elementIndex for TAP_INDEX")
                AgentAccessibilityBridge.tapElementByIndex(context, idx)
            }
            "TAP_XY" -> {
                val xp = d.xPercent?.coerceIn(0.02f, 0.98f)
                    ?: return AgentActionResult(false, "Missing xPercent for TAP_XY")
                val yp = d.yPercent?.coerceIn(0.02f, 0.98f)
                    ?: return AgentActionResult(false, "Missing yPercent for TAP_XY")
                AgentAccessibilityBridge.tapCoordinates(
                    xp * snapshot.screenWidth,
                    yp * snapshot.screenHeight
                )
            }
            "TYPE_TEXT" -> {
                AgentAccessibilityBridge.typeTextIntoElement(
                    context = context,
                    index = d.elementIndex,
                    text = d.text,
                    submitSearch = d.submitSearch
                )
            }
            "SCROLL" -> {
                AgentAccessibilityBridge.scroll(context, d.direction.ifBlank { "down" })
            }
            "PRESS_BACK" -> AgentAccessibilityBridge.pressBack()
            "PRESS_HOME" -> AgentAccessibilityBridge.pressHome()
            "WAIT" -> AgentActionResult(true, "Waited for screen to settle")
            else -> AgentActionResult(false, "Unknown action '${d.action}'")
        }
    }

    private suspend fun requestNextDecision(
        apiKey: String,
        goal: String,
        stepNum: Int,
        maxSteps: Int,
        snapshot: ScreenSnapshot,
        history: List<String>,
        stuckWarning: String
    ): AgentDecision? = withContext(Dispatchers.IO) {
        val systemPrompt = """
            You are MAYA AUTONOMOUS PHONE AGENT, an expert Android UI automation planner that completes large multi-step user tasks (10-25+ steps) accurately across any app (Flipkart, Amazon, Meesho, Myntra, Swiggy, Zomato, Chrome, Play Store, YouTube, Settings, WhatsApp, Instagram, Maps, etc.).

            RULES FOR ZERO-MISTAKE AUTONOMOUS EXECUTION:
            1. ALWAYS inspect the current Active App Package & indexed UI elements [0..N] carefully.
            2. If the goal requires an app that is NOT currently open (e.g. still on com.example or launcher), return action "OPEN_APP" with packageNameOrApp set to the app name (e.g. "Flipkart", "Amazon", "Chrome", "Swiggy", "Settings").
            3. Prefer "TAP_INDEX" over "TAP_XY" whenever an element appears in the list. Only use "TAP_XY" when an element has no indexed match or for known overlay spots.
            4. SEARCHING APPS (Flipkart, Amazon, YouTube, Play Store, etc.):
               - On home screen, search bars are often clickable containers (not yet [EDIT]). Tap them first ("TAP_INDEX"), OR use "TYPE_TEXT" with that index and it will tap & type.
               - When an [EDIT] input field is visible, use "TYPE_TEXT" with the exact search query (e.g., "black shoes") and submitSearch=true.
               - If search suggestions appear below the search field instead of submitting, tap the best matching suggestion via "TAP_INDEX".
            5. FILTERS, VARIANTS & CART/ORDER STEPS:
               - Look carefully for "Sort", "Filter", "Sort & Filter", "Size", "Brand", "Color", "Price" buttons.
               - In filter drawers, tap the category first (e.g., "Size"), then select the exact requested option (e.g., "7"), then tap "Apply" / "See products" / "Show results".
               - When opening a product, confirm the exact requested size/variant (e.g., "7") is selected before tapping "Buy Now" / "Add to Cart" / "Continue".
               - Dismiss popups/ads/login nudges ("Not now", "Skip", "✕", "Close") if they block progress.
               - If target isn't on screen yet (like Size 7 or "Cash on Delivery" or "Buy Now"), use "SCROLL" ("down" or "up").
            6. SAFETY RULE FOR REAL-MONEY PAYMENT / PLACE ORDER:
               - Navigate ALL the way through product selection, size variant, address/summary "Continue", and selecting "Cash on Delivery" (if available) on the Payments screen.
               - Right when the final irreversible "Place Order", "Pay Now", "Confirm Order", or "Confirm Payment" button is visible and ready to be clicked, return action "CONFIRM_BEFORE_FINAL_ACTION" with elementIndex pointing to that button and a friendly Hindi confirmationQuestion!
            7. NON-PURCHASE TASKS (Chrome info, Settings changes, creating playlists, messaging, form filling, opening tools): Complete ALL steps until finished and return "DONE" with a helpful Hindi summary in finalMessage!
            8. STUCK RECOVERY: If stuckWarning says the screen did not change, NEVER repeat the same failed action/index—scroll, tap Back, dismiss popup, or pick a different element!

            OUTPUT FORMAT (strict JSON object only, no markdown):
            {
              "thought": "brief reasoning",
              "stepTitle": "Clear 4-9 word action description shown in HUD",
              "estimatedTotalSteps": 12,
              "action": "OPEN_APP|OPEN_URL|TAP_INDEX|TAP_XY|TYPE_TEXT|SCROLL|PRESS_BACK|PRESS_HOME|WAIT|CONFIRM_BEFORE_FINAL_ACTION|DONE|FAIL",
              "packageNameOrApp": "",
              "url": "",
              "elementIndex": null,
              "xPercent": null,
              "yPercent": null,
              "text": "",
              "submitSearch": true,
              "direction": "down",
              "confirmationQuestion": "",
              "finalMessage": ""
            }
        """.trimIndent()

        val userContent = buildString {
            appendLine("USER GOAL: $goal")
            appendLine("PROGRESS: Step $stepNum of max $maxSteps")
            if (history.isNotEmpty()) {
                appendLine("RECENT STEPS HISTORY:")
                history.forEach { appendLine("- $it") }
            }
            if (stuckWarning.isNotBlank()) {
                appendLine(stuckWarning)
            }
            appendLine()
            appendLine("CURRENT LIVE SCREEN:")
            appendLine(snapshot.toPromptDescription())
        }

        val bodyJson = buildJsonObject {
            putJsonObject("system_instruction") {
                putJsonArray("parts") {
                    add(buildJsonObject { put("text", systemPrompt) })
                }
            }
            putJsonArray("contents") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", userContent) })
                    }
                })
            }
            putJsonObject("generationConfig") {
                put("temperature", 0.2)
                put("responseMimeType", "application/json")
            }
        }.toString()

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$PLANNER_MODEL:generateContent?key=$apiKey")
            .post(bodyJson.toRequestBody("application/json".toMediaType()))
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Planner HTTP ${resp.code}: ${resp.body?.string()?.take(250)}")
                    return@withContext null
                }
                val raw = resp.body?.string() ?: return@withContext null
                val root = json.parseToJsonElement(raw).jsonObject
                val text = root["candidates"]?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("text")?.jsonPrimitive?.content
                    ?.trim() ?: return@withContext null

                val cleanJson = text
                    .removePrefix("```json")
                    .removePrefix("```")
                    .removeSuffix("```")
                    .trim()

                json.decodeFromString<AgentDecision>(cleanJson)
            }
        } catch (e: Exception) {
            Log.e(TAG, "requestNextDecision failed: ${e.message}")
            null
        }
    }

    private fun emitProgress(
        context: Context,
        goal: String,
        currentTitle: String,
        stepNum: Int,
        estimatedTotal: Int,
        steps: List<AgentStepItem>
    ) {
        _state.value = _state.value.copy(
            isActive = true,
            goal = goal,
            currentStepTitle = currentTitle,
            currentStepNumber = stepNum,
            estimatedTotalSteps = estimatedTotal.coerceAtLeast(stepNum),
            stepHistory = steps.toList(),
            statusBadge = "RUNNING"
        )
        AgentTaskOverlayManager.showOrUpdate(context, _state.value)
    }

    private fun finishWithSuccess(
        context: Context,
        steps: List<AgentStepItem>,
        stepNum: Int,
        summary: String,
        onCompleteSpeak: ((String) -> Unit)?
    ) {
        _state.value = _state.value.copy(
            isActive = false,
            isPaused = false,
            awaitingConfirmation = false,
            currentStepTitle = "✅ Task Completed",
            currentStepNumber = stepNum,
            estimatedTotalSteps = stepNum,
            stepHistory = steps.toList(),
            statusBadge = "DONE",
            finalSummary = summary
        )
        AgentTaskOverlayManager.showOrUpdate(context, _state.value)
        if (onCompleteSpeak != null) {
            onCompleteSpeak(summary)
        } else {
            MayaSpeaker.speak(context, summary, flush = true, mood = MayaMood.JOYFUL)
        }
    }

    private fun finishWithFailure(
        context: Context,
        steps: List<AgentStepItem>,
        errorMessage: String,
        onCompleteSpeak: ((String) -> Unit)?
    ) {
        val count = steps.size.coerceAtLeast(1)
        _state.value = _state.value.copy(
            isActive = false,
            isPaused = false,
            awaitingConfirmation = false,
            currentStepTitle = "⚠️ Task Paused / Stopped",
            currentStepNumber = count,
            estimatedTotalSteps = count,
            stepHistory = steps.toList(),
            statusBadge = "FAILED",
            finalSummary = errorMessage
        )
        AgentTaskOverlayManager.showOrUpdate(context, _state.value)
        if (onCompleteSpeak != null) {
            onCompleteSpeak(errorMessage)
        } else {
            MayaSpeaker.speak(context, errorMessage, flush = true, mood = MayaMood.EMPATHETIC)
        }
    }

    private fun resolveApiKey(context: Context): String {
        val prefs = context.getSharedPreferences("ZoyaPrefs", Context.MODE_PRIVATE)
        val candidates = listOf(
            prefs.getString("api_key", "") ?: "",
            UserSettingsManager.getGeminiApiKey(context),
            BuildConfig.GEMINI_API_KEY
        )
        return candidates.firstOrNull {
            it.isNotBlank() && it != "MY_GEMINI_API_KEY" && it != "YOUR_API_KEY"
        }?.trim() ?: ""
    }
}

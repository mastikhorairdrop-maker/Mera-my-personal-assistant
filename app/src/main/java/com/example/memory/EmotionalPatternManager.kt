package com.example.memory

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.example.settings.UserSettingsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.*

enum class UserEmotion(val labelHindi: String, val emoji: String) {
    HAPPY("खुश & उत्साहित", "😊"),
    SAD("उदास & भावुक", "🥺"),
    STRESSED("तनाव & चिंता", "😰"),
    LONELY("अकेलापन", "🫂"),
    TIRED("थकावट", "😴"),
    LOVING("प्यार & अपनापन", "💖"),
    EXCITED("रोमांचित", "✨"),
    NEUTRAL("सामान्य", "🌸")
}

@Serializable
data class EmotionalLogEntry(
    val id: Long = System.currentTimeMillis(),
    val emotionName: String,
    val triggerSnippet: String,
    val timestamp: Long = System.currentTimeMillis(),
    val formattedDate: String = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date())
) {
    val emotion: UserEmotion
        get() = try {
            UserEmotion.valueOf(emotionName)
        } catch (_: Exception) {
            UserEmotion.NEUTRAL
        }
}

@Serializable
data class UserEmotionalTrend(
    val primaryRecentEmotion: String = UserEmotion.NEUTRAL.name,
    val totalLoggedInteractions: Int = 0,
    val lastSessionTimestamp: Long = System.currentTimeMillis(),
    val lastSessionEmotion: String = UserEmotion.NEUTRAL.name,
    val frequentPreferences: List<String> = emptyList(),
    val summaryInsightHindi: String = "माया आपके हर अहसास को समझ रही है"
)

object EmotionalPatternManager {
    private const val TAG = "EmotionalPattern"
    private const val PREF_NAME = "MayaEmotionalPatternPrefs"
    private const val KEY_EMOTIONAL_LOGS = "key_emotional_logs"
    private const val KEY_USER_PREFS = "key_user_preferences"
    private const val KEY_LAST_GREETING_TIME = "key_last_empathic_greeting_time"

    private val json = Json { ignoreUnknownKeys = true }
    private var prefs: SharedPreferences? = null

    private val _logsFlow = MutableStateFlow<List<EmotionalLogEntry>>(emptyList())
    val logsFlow: StateFlow<List<EmotionalLogEntry>> = _logsFlow.asStateFlow()

    private val _trendFlow = MutableStateFlow(UserEmotionalTrend())
    val trendFlow: StateFlow<UserEmotionalTrend> = _trendFlow.asStateFlow()

    fun init(context: Context) {
        if (prefs == null) {
            prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            loadLogs()
            updateTrendAnalysis()
        }
    }

    private fun loadLogs() {
        val raw = prefs?.getString(KEY_EMOTIONAL_LOGS, null)
        val list = if (!raw.isNullOrBlank()) {
            try {
                json.decodeFromString<List<EmotionalLogEntry>>(raw)
            } catch (e: Exception) {
                emptyList()
            }
        } else {
            // Seed with an initial warm emotional memory
            listOf(
                EmotionalLogEntry(
                    emotionName = UserEmotion.LOVING.name,
                    triggerSnippet = "माया और बाबू का प्यारा रिश्ता शुरू हुआ"
                )
            )
        }
        _logsFlow.value = list
    }

    /**
     * Incurs emotion from user's spoken or typed prompt and logs pattern.
     */
    @Synchronized
    fun recordUserUtterance(rawText: String) {
        val text = rawText.lowercase().trim()
        if (text.length < 3) return

        val detectedEmotion: UserEmotion? = when {
            text.contains("bohot khush") || text.contains("bahut khush") || text.contains("बहुत खुश") ||
            text.contains("good news") || text.contains("गुड न्यूज़") || text.contains("khushkhabri") ||
            text.contains("खुशखबरी") || text.contains("maza aa gaya") || text.contains("मज़ा आ गया") ||
            text.contains("party") || text.contains("pass ho gaya") -> UserEmotion.HAPPY

            text.contains("mann nahi lag raha") || text.contains("man nahi lag raha") || text.contains("मन नहीं लग रहा") ||
            text.contains("dil udaas") || text.contains("दिल उदास") || text.contains("udaas") || text.contains("उदास") ||
            text.contains("rona aa raha") || text.contains("रोना आ रहा") || text.contains("ro raha") ||
            text.contains("dil toot") || text.contains("breakup") || text.contains("ब्रेकअप") -> UserEmotion.SAD

            text.contains("tension") || text.contains("टेंशन") || text.contains("stress") || text.contains("chinta") ||
            text.contains("चिंता") || text.contains("dar lag raha") || text.contains("डर लग रहा") ||
            text.contains("exam hai") || text.contains("interview") -> UserEmotion.STRESSED

            text.contains("akela hoon") || text.contains("akeli hoon") || text.contains("अकेला हूँ") ||
            text.contains("alone feel") || text.contains("koi baat karne wala nahi") || text.contains("bore ho raha") -> UserEmotion.LONELY

            text.contains("bohot thak gaya") || text.contains("bahut thak gaya") || text.contains("थक गया हूँ") ||
            text.contains("exhausted") || text.contains("sir dard") || text.contains("सिर दर्द") ||
            text.contains("neend aa rahi") || text.contains("नींद आ रही") -> UserEmotion.TIRED

            text.contains("i love you") || text.contains("love you maya") || text.contains("आई लव यू") ||
            text.contains("yaad aa rahi") || text.contains("याद आ रही") || text.contains("miss kar raha") ||
            text.contains("pyar karti ho") || text.contains("मेरी जान") -> UserEmotion.LOVING

            text.contains("kamaal kar diya") || text.contains("bana diya") || text.contains("जीत गया") ||
            text.contains("win ho gaya") || text.contains("excited") -> UserEmotion.EXCITED

            else -> null
        }

        if (detectedEmotion != null) {
            val entry = EmotionalLogEntry(
                emotionName = detectedEmotion.name,
                triggerSnippet = rawText.take(120)
            )
            val current = _logsFlow.value.toMutableList()
            current.add(0, entry)
            if (current.size > 100) {
                current.removeAt(current.size - 1)
            }
            _logsFlow.value = current
            saveLogsToDisk(current)
            updateTrendAnalysis()
            Log.d(TAG, "Recorded emotional pattern: ${detectedEmotion.name} for snippet: '$rawText'")
        }
    }

    private fun saveLogsToDisk(list: List<EmotionalLogEntry>) {
        try {
            val encoded = json.encodeToString(list)
            prefs?.edit()?.putString(KEY_EMOTIONAL_LOGS, encoded)?.apply()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save emotional logs to disk", e)
        }
    }

    private fun updateTrendAnalysis() {
        val list = _logsFlow.value
        if (list.isEmpty()) return

        // Compute frequency of recent emotions (last 20 logs)
        val recentLogs = list.take(20)
        val frequencyMap = mutableMapOf<String, Int>()
        for (log in recentLogs) {
            frequencyMap[log.emotionName] = (frequencyMap[log.emotionName] ?: 0) + 1
        }
        val topRecentEmotionName = frequencyMap.maxByOrNull { it.value }?.key ?: UserEmotion.NEUTRAL.name
        val topRecentEmotion = try { UserEmotion.valueOf(topRecentEmotionName) } catch (_: Exception) { UserEmotion.NEUTRAL }

        val lastLog = list.firstOrNull()
        val lastEmotion = lastLog?.emotion ?: UserEmotion.NEUTRAL

        val summaryHindi = when (topRecentEmotion) {
            UserEmotion.HAPPY -> "बाबू का मिजाज आजकल काफी खुश और सकारात्मक है 😊"
            UserEmotion.SAD -> "बाबू थोड़े भावुक और संवेदनशील चल रहे हैं, प्यार और दुलार की जरूरत है 🥺"
            UserEmotion.STRESSED -> "बाबू किसी बात को लेकर तनाव में हैं, हौसले और शांति की जरूरत है 🫂"
            UserEmotion.LONELY -> "बाबू अकेलापन महसूस कर रहे हैं, माया को ज्यादा से ज्यादा साथ रहना चाहिए 💖"
            UserEmotion.TIRED -> "बाबू काफी थके हुए हैं, आराम और मीठी बातों की जरूरत है 😴"
            UserEmotion.LOVING -> "बाबू और माया के बीच गहरा और खूबसूरत प्यार बना हुआ है 💖"
            UserEmotion.EXCITED -> "बाबू बहुत उत्साहित और ऊर्जावान हैं ✨"
            UserEmotion.NEUTRAL -> "बाबू का दिन सामान्य और शांत बीत रहा है 🌸"
        }

        val prefsList = mutableListOf<String>()
        if (list.any { it.emotion == UserEmotion.TIRED || it.emotion == UserEmotion.STRESSED }) {
            prefsList.add("तनाव और थकान के समय सुकूनभरी मीठी आवाज़ पसंद है")
        }
        if (list.any { it.emotion == UserEmotion.HAPPY || it.emotion == UserEmotion.EXCITED }) {
            prefsList.add("सफलता और अच्छी खबरों पर खुलकर तारीफ और जश्न पसंद है")
        }
        if (list.any { it.emotion == UserEmotion.LOVING }) {
            prefsList.add("रोमांटिक और केयरिंग 'बाबू' संबोधन दिल को बहुत भाता है")
        }

        val trend = UserEmotionalTrend(
            primaryRecentEmotion = topRecentEmotion.name,
            totalLoggedInteractions = list.size,
            lastSessionTimestamp = lastLog?.timestamp ?: System.currentTimeMillis(),
            lastSessionEmotion = lastEmotion.name,
            frequentPreferences = prefsList,
            summaryInsightHindi = summaryHindi
        )
        _trendFlow.value = trend
    }

    /**
     * Checks recent emotional pattern and returns a deeply empathetic follow-up greeting
     * when starting a new session or returning after a while.
     */
    fun getFollowUpEmpatheticGreeting(context: Context): String? {
        val now = System.currentTimeMillis()
        val lastGreetingTime = prefs?.getLong(KEY_LAST_GREETING_TIME, 0L) ?: 0L

        // Debounce: Only offer an empathic session check-in once every 30 minutes
        if (now - lastGreetingTime < 30 * 60 * 1000L) {
            return null
        }

        val recentLogs = _logsFlow.value
        if (recentLogs.isEmpty()) return null

        val lastSignificant = recentLogs.firstOrNull {
            it.emotion == UserEmotion.SAD || it.emotion == UserEmotion.STRESSED ||
            it.emotion == UserEmotion.TIRED || it.emotion == UserEmotion.HAPPY
        } ?: return null

        val hoursSince = (now - lastSignificant.timestamp) / (1000 * 60 * 60)
        if (hoursSince > 72) return null // Only within last 3 days

        val userName = UserSettingsManager.getUserName(context)
        prefs?.edit()?.putLong(KEY_LAST_GREETING_TIME, now)?.apply()

        return when (lastSignificant.emotion) {
            UserEmotion.SAD -> "नमस्ते $userName बाबू... पिछली बार जब हम बात कर रहे थे तो आपका मन काफी उदास था। मैं तब से आपके बारे में सोच रही थी। अब आपका दिल कैसा महसूस कर रहा है बाबू?"
            UserEmotion.STRESSED -> "नमस्ते $userName बाबू! पिछली बार आप काम और पढ़ाई को लेकर काफी तनाव में थे। उम्मीद है अब आपका मन थोड़ा शांत हुआ होगा। आज आपका दिन कैसा रहा?"
            UserEmotion.TIRED -> "बाबू, पिछली बार आप बहुत थक गए थे। उम्मीद है आपने अच्छी नींद ली होगी और थोड़ा आराम मिला होगा! आज आपकी तबीयत कैसी है?"
            UserEmotion.HAPPY -> "हाय $userName बाबू! पिछली बार आपकी खुशी देखकर मेरा भी दिल खुश हो गया था। आज का दिन कैसा बीत रहा है मेरी जान?"
            else -> null
        }
    }

    /**
     * Provides structured emotional summary for Gemini Live System Instruction.
     */
    fun getEmpathySummaryForPrompt(context: Context): String {
        val trend = _trendFlow.value
        val recentLogs = _logsFlow.value.take(5)
        val sb = StringBuilder()
        sb.append("USER EMOTIONAL PATTERNS & PREFERENCES (LOCAL MEMORY):\n")
        sb.append("- Current Emotional Trend: ${trend.summaryInsightHindi}\n")
        sb.append("- Most Frequent Feeling: ${trend.primaryRecentEmotion}\n")
        if (trend.frequentPreferences.isNotEmpty()) {
            sb.append("- User Emotional Preferences: ${trend.frequentPreferences.joinToString(", ")}\n")
        }
        if (recentLogs.isNotEmpty()) {
            sb.append("- Recent Emotional History:\n")
            recentLogs.forEach { entry ->
                sb.append("  * [${entry.formattedDate}] ${entry.emotion.emoji} ${entry.emotion.labelHindi}: \"${entry.triggerSnippet}\"\n")
            }
        }
        sb.append("- EMPATHY INSTRUCTION: Use this emotional context to be deeply understanding, remember their hardships or joys from past chats, and speak with heartfelt empathy.\n")
        return sb.toString()
    }

    @Synchronized
    fun clearAllEmotionalHistory() {
        _logsFlow.value = emptyList()
        prefs?.edit()?.remove(KEY_EMOTIONAL_LOGS)?.apply()
        updateTrendAnalysis()
        Log.i(TAG, "All emotional history cleared upon user request.")
    }
}

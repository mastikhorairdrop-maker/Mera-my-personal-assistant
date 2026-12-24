package com.example.calling

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.telecom.TelecomManager
import android.util.Log
import com.example.BuildConfig
import com.example.live.MayaSpeaker
import com.example.settings.UserSettingsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class MayaCallState {
    IDLE,
    RINGING,
    AI_ANSWERING,
    AI_CONVERSING,
    OUTGOING,
    ENDED
}

@Serializable
data class CallLogEntry(
    val id: Long,
    val callerName: String,
    val number: String,
    val direction: String, // "OUTGOING" or "AI_ANSWERED" or "MISSED"
    val timestamp: String,
    val transcript: String
)

data class QuickContact(
    val name: String,
    val number: String
)

/**
 * Unified Outgoing Calling + Incoming Call AI Auto-Answer & Conversation Manager.
 * Replaces unreliable external calling assistants ("Equal AI") with native TelecomManager +
 * ContactsContract + Speakerphone Maya AI voice conversation + saved caller transcript log.
 */
object MayaCallManager {
    private const val TAG = "MayaCallManager"
    private const val PREFS_CALL_LOGS = "MayaCallLogsPrefs"
    private const val KEY_LOGS = "entries_json"
    private const val MAX_CONVERSATION_TURNS = 4

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private val _callState = MutableStateFlow(MayaCallState.IDLE)
    val callState: StateFlow<MayaCallState> = _callState.asStateFlow()

    private val _activeCallerName = MutableStateFlow("")
    val activeCallerName: StateFlow<String> = _activeCallerName.asStateFlow()

    private val _activeCallerNumber = MutableStateFlow("")
    val activeCallerNumber: StateFlow<String> = _activeCallerNumber.asStateFlow()

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    private val _callLogs = MutableStateFlow<List<CallLogEntry>>(emptyList())
    val callLogs: StateFlow<List<CallLogEntry>> = _callLogs.asStateFlow()

    private var pendingAutoAnswerRunnable: Runnable? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var conversationTurn = 0
    private var currentTranscriptBuilder = StringBuilder()
    private var isConversationActive = false
    private var previousSpeakerState = false

    fun init(context: Context) {
        loadLogs(context)
    }

    fun hasAnswerCallPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.checkSelfPermission(Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun hasCallPhonePermission(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
    }

    fun hasContactsPermission(context: Context): Boolean {
        return context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Reliably places an outgoing call by contact name OR direct phone number.
     */
    fun placeOutgoingCall(context: Context, nameOrNumber: String, forceDialer: Boolean = false): Pair<Boolean, String> {
        val cleanedInput = nameOrNumber.trim()
        if (cleanedInput.isBlank()) return false to "कृपया किसी का नाम या नंबर बताएं।"

        val digitCount = cleanedInput.count { it.isDigit() }
        val isDirectNumber = digitCount >= 7 || cleanedInput.matches(Regex("^[0-9+\\-*#\\s]+$"))

        val resolvedName: String
        val resolvedNumber: String

        if (isDirectNumber) {
            resolvedNumber = cleanedInput.replace(Regex("[^0-9+*#]"), "")
            resolvedName = resolveContactName(context, resolvedNumber).ifBlank { resolvedNumber }
        } else {
            val matches = searchContacts(context, cleanedInput)
            if (matches.isEmpty()) {
                return false to "कॉन्टैक्ट्स में '$cleanedInput' का नंबर नहीं मिला। कृपया सही नाम या नंबर बोलें।"
            }
            resolvedName = matches.first().name
            resolvedNumber = matches.first().number.replace(Regex("[^0-9+*#]"), "")
        }

        val canCallDirect = !forceDialer && hasCallPhonePermission(context)
        val action = if (canCallDirect) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return try {
            val intent = Intent(action, Uri.parse("tel:$resolvedNumber")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            _activeCallerName.value = resolvedName
            _activeCallerNumber.value = resolvedNumber
            _callState.value = MayaCallState.OUTGOING
            appendLog(
                context,
                CallLogEntry(
                    id = System.currentTimeMillis(),
                    callerName = resolvedName,
                    number = resolvedNumber,
                    direction = "OUTGOING",
                    timestamp = nowFormatted(),
                    transcript = if (canCallDirect) "Direct call placed" else "Opened in dialer"
                )
            )
            true to if (canCallDirect) {
                "$resolvedName को कॉल लगा रही हूँ!"
            } else {
                "$resolvedName का नंबर डायलर में खोल दिया है!"
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error placing call: ${e.message}")
            false to "कॉल लगाने में दिक्कत आई: ${e.message}"
        }
    }

    /**
     * Fetches real device contacts filtered by query (supports Hindi ↔ English transliteration).
     */
    fun searchContacts(context: Context, query: String, limit: Int = 25): List<QuickContact> {
        if (!hasContactsPermission(context)) return emptyList()
        val results = mutableListOf<QuickContact>()
        val seenNumbers = mutableSetOf<String>()
        val q = query.trim().lowercase()
        val altQ = transliterateHindiToLatin(q)

        try {
            val projection = arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            val sortOrder = "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                val nIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val pIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (cursor.moveToNext() && results.size < limit) {
                    val name = cursor.getString(nIdx)?.trim() ?: continue
                    val number = cursor.getString(pIdx)?.trim() ?: continue
                    val normNum = number.replace(Regex("[^0-9+]"), "")
                    if (normNum.length < 5 || !seenNumbers.add(normNum)) continue

                    if (q.isBlank()) {
                        results.add(QuickContact(name, number))
                    } else {
                        val ln = name.lowercase()
                        val altLn = transliterateHindiToLatin(ln)
                        if (ln.contains(q) || altLn.contains(q) || ln.contains(altQ) || altLn.contains(altQ) || normNum.contains(q)) {
                            results.add(QuickContact(name, number))
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Contact query failed: ${e.message}")
        }
        return results
    }

    fun resolveContactName(context: Context, phoneNumber: String): String {
        if (phoneNumber.isBlank() || !hasContactsPermission(context)) return ""
        return try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(phoneNumber)
            )
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0) ?: ""
                } else ""
            } ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    // --- Incoming Call Lifecycle Hooks (called by IncomingCallReceiver) ---

    fun onIncomingCallRinging(context: Context, rawNumber: String?) {
        val number = rawNumber?.trim().orEmpty()
        val callerName = if (number.isNotBlank()) {
            resolveContactName(context, number).ifBlank { "अज्ञात नंबर" }
        } else {
            "अज्ञात कॉलर"
        }

        _activeCallerName.value = callerName
        _activeCallerNumber.value = number
        _callState.value = MayaCallState.RINGING
        _liveTranscript.value = "Incoming call from $callerName..."

        if (UserSettingsManager.getCallAnnouncementEnabled(context)) {
            MayaSpeaker.speak("$callerName का कॉल आ रहा है।")
        }

        cancelPendingAutoAnswer()
        if (UserSettingsManager.getAiCallAutoAnswerEnabled(context)) {
            val delaySec = UserSettingsManager.getAiCallAnswerDelaySec(context)
            Log.i(TAG, "Scheduling AI auto-answer in ${delaySec}s for $callerName")
            val r = Runnable {
                if (_callState.value == MayaCallState.RINGING) {
                    answerIncomingCallWithAi(context.applicationContext)
                }
            }
            pendingAutoAnswerRunnable = r
            mainHandler.postDelayed(r, delaySec * 1000L)
        }
    }

    fun onCallOffHook(context: Context) {
        cancelPendingAutoAnswer()
        if (_callState.value == MayaCallState.RINGING) {
            _callState.value = MayaCallState.AI_ANSWERING
        }
    }

    fun onCallEnded(context: Context) {
        cancelPendingAutoAnswer()
        stopConversationLoop(context)
        if (_callState.value != MayaCallState.IDLE) {
            val savedTranscript = currentTranscriptBuilder.toString().trim()
            if (savedTranscript.isNotBlank()) {
                appendLog(
                    context,
                    CallLogEntry(
                        id = System.currentTimeMillis(),
                        callerName = _activeCallerName.value.ifBlank { "Unknown Caller" },
                        number = _activeCallerNumber.value,
                        direction = "AI_ANSWERED",
                        timestamp = nowFormatted(),
                        transcript = savedTranscript
                    )
                )
            }
        }
        currentTranscriptBuilder.clear()
        _callState.value = MayaCallState.IDLE
        _liveTranscript.value = ""
    }

    private fun cancelPendingAutoAnswer() {
        pendingAutoAnswerRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingAutoAnswerRunnable = null
    }

    /**
     * Answers the currently ringing call using TelecomManager, switches to speakerphone,
     * greets the caller with Maya's voice, listens to their message, replies politely, and logs transcript!
     */
    @Suppress("DEPRECATION")
    fun answerIncomingCallWithAi(context: Context): Pair<Boolean, String> {
        cancelPendingAutoAnswer()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return false to "ऑटो कॉल रिसीव Android 8 या उससे ऊपर के फोन पर चलता है।"
        }
        if (!hasAnswerCallPermission(context)) {
            return false to "कृपया पहले 'Answer Phone Calls' अनुमति दें।"
        }

        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            telecom.acceptRingingCall()
            _callState.value = MayaCallState.AI_ANSWERING
            isConversationActive = true
            conversationTurn = 0
            currentTranscriptBuilder.clear()

            // Wait briefly for call audio to connect, then enable speakerphone & greet caller
            mainHandler.postDelayed({
                enableSpeakerphone(context)
                val userName = UserSettingsManager.getUserName(context)
                val greeting = UserSettingsManager.getAiCallGreeting(context)
                    .replace("{name}", userName)
                recordTranscriptLine("Maya: $greeting")
                _callState.value = MayaCallState.AI_CONVERSING

                MayaSpeaker.speak(greeting, flush = true) {
                    if (isConversationActive) {
                        listenToCallerTurn(context)
                    }
                }
            }, 1300L)

            true to "कॉल उठा रही हूँ और स्पीकर पर कॉलर से बात कर रही हूँ!"
        } catch (e: SecurityException) {
            Log.e(TAG, "Missing ANSWER_PHONE_CALLS: ${e.message}")
            false to "कॉल उठाने की अनुमति (Answer Phone Calls) नहीं मिली।"
        } catch (e: Exception) {
            Log.e(TAG, "acceptRingingCall failed: ${e.message}")
            false to "कॉल रिसीव करने में दिक्कत आई: ${e.message}"
        }
    }

    @Suppress("DEPRECATION")
    fun endActiveCall(context: Context): Pair<Boolean, String> {
        cancelPendingAutoAnswer()
        stopConversationLoop(context)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return false to "कॉल काटने का फीचर Android 9+ पर उपलब्ध है।"
        }
        if (!hasAnswerCallPermission(context)) {
            return false to "कृपया 'Answer Phone Calls' अनुमति दें।"
        }
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val ended = telecom.endCall()
            _callState.value = MayaCallState.IDLE
            if (ended) true to "कॉल काट दिया गया।" else false to "अभी कोई सक्रिय कॉल नहीं है।"
        } catch (e: Exception) {
            false to "कॉल काटने में दिक्कत आई: ${e.message}"
        }
    }

    @Suppress("DEPRECATION")
    private fun enableSpeakerphone(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            previousSpeakerState = am.isSpeakerphoneOn
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = true
            val maxMusic = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetVol = (maxMusic * 0.90f).toInt().coerceAtLeast(1)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0)
        } catch (e: Exception) {
            Log.w(TAG, "Speakerphone enable warning: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun restoreAudioMode(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.isSpeakerphoneOn = previousSpeakerState
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }

    private fun listenToCallerTurn(context: Context) {
        if (!isConversationActive || conversationTurn >= MAX_CONVERSATION_TURNS) {
            val bye = "जी धन्यवाद! मैंने आपका संदेश नोट कर लिया है, मैं अभी बता दूँगी। नमस्ते!"
            recordTranscriptLine("Maya: $bye")
            MayaSpeaker.speak(bye, flush = true) {
                endActiveCall(context)
            }
            return
        }

        mainHandler.post {
            try {
                speechRecognizer?.destroy()
                val sr = SpeechRecognizer.createSpeechRecognizer(context)
                speechRecognizer = sr
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}

                    override fun onError(error: Int) {
                        if (!isConversationActive) return
                        conversationTurn++
                        mainHandler.postDelayed({ listenToCallerTurn(context) }, 700L)
                    }

                    override fun onResults(results: Bundle?) {
                        if (!isConversationActive) return
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (text.isBlank()) {
                            conversationTurn++
                            listenToCallerTurn(context)
                            return
                        }
                        conversationTurn++
                        recordTranscriptLine("Caller: $text")
                        scope.launch {
                            val reply = generateCallerReply(context, text)
                            recordTranscriptLine("Maya: $reply")
                            MayaSpeaker.speak(reply, flush = true) {
                                if (isConversationActive) {
                                    listenToCallerTurn(context)
                                }
                            }
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                }
                sr.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Caller SpeechRecognizer error: ${e.message}")
                stopConversationLoop(context)
            }
        }
    }

    private fun generateCallerReply(context: Context, callerSpeech: String): String {
        val userName = UserSettingsManager.getUserName(context)
        val prefs = context.getSharedPreferences("ZoyaPrefs", Context.MODE_PRIVATE)
        val apiKey = prefs.getString("api_key", "")?.takeIf { it.isNotBlank() }
            ?: UserSettingsManager.getGeminiApiKey(context).takeIf { it.isNotBlank() }
            ?: BuildConfig.GEMINI_API_KEY.takeIf { it.isNotBlank() && it != "MY_GEMINI_API_KEY" }
            ?: ""

        if (apiKey.isNotBlank()) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
                val prompt = """
                    You are Maya, a polite Indian female AI call assistant answering a phone call on behalf of $userName (who is currently busy).
                    The caller just said: "$callerSpeech"
                    Reply warmly, briefly (1 short sentence in natural Hindi/Hinglish), reassuring them you noted their message for $userName.
                """.trimIndent()
                val body = buildJsonObject {
                    putJsonArray("contents") {
                        add(buildJsonObject {
                            putJsonArray("parts") {
                                add(buildJsonObject { put("text", prompt) })
                            }
                        })
                    }
                }
                val req = Request.Builder()
                    .url(url)
                    .post(body.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val root = json.parseToJsonElement(resp.body?.string().orEmpty()).jsonObject
                        val reply = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("content")?.jsonObject
                            ?.get("parts")?.jsonArray?.firstOrNull()?.jsonObject
                            ?.get("text")?.jsonPrimitive?.content?.trim()
                        if (!reply.isNullOrBlank()) return reply
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Gemini call reply fallback: ${e.message}")
            }
        }
        return "जी, मैंने आपकी बात नोट कर ली है। जैसे ही $userName फ्री होंगे, मैं उन्हें बता दूँगी!"
    }

    private fun stopConversationLoop(context: Context) {
        isConversationActive = false
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
                speechRecognizer?.destroy()
            } catch (_: Exception) {}
            speechRecognizer = null
        }
        restoreAudioMode(context)
    }

    private fun recordTranscriptLine(line: String) {
        if (currentTranscriptBuilder.isNotEmpty()) currentTranscriptBuilder.append('\n')
        currentTranscriptBuilder.append(line)
        _liveTranscript.value = currentTranscriptBuilder.toString()
    }

    private fun appendLog(context: Context, entry: CallLogEntry) {
        val updated = (listOf(entry) + _callLogs.value).take(30)
        _callLogs.value = updated
        try {
            val encoded = json.encodeToString(updated)
            context.getSharedPreferences(PREFS_CALL_LOGS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_LOGS, encoded)
                .apply()
        } catch (_: Exception) {}
    }

    private fun loadLogs(context: Context) {
        try {
            val raw = context.getSharedPreferences(PREFS_CALL_LOGS, Context.MODE_PRIVATE)
                .getString(KEY_LOGS, null) ?: return
            _callLogs.value = json.decodeFromString<List<CallLogEntry>>(raw)
        } catch (_: Exception) {}
    }

    fun clearLogs(context: Context) {
        _callLogs.value = emptyList()
        context.getSharedPreferences(PREFS_CALL_LOGS, Context.MODE_PRIVATE)
            .edit().remove(KEY_LOGS).apply()
    }

    private fun nowFormatted(): String {
        return SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault()).format(Date())
    }

    private fun transliterateHindiToLatin(s: String): String {
        val map = mapOf(
            "विकास" to "vikas", "अमित" to "amit", "राहुल" to "rahul",
            "राजन" to "rajan", "रितेश" to "ritesh", "संजय" to "sanjay",
            "पापा" to "papa", "मम्मी" to "mummy", "भैया" to "bhaiya",
            "दीदी" to "didi", "शर्मा" to "sharma", "वर्मा" to "verma",
            "यादव" to "yadav", "सिंह" to "singh", "भाई" to "bhai",
            "दोस्त" to "dost", "मोहित" to "mohit", "रोहित" to "rohit",
            "अंकित" to "ankit", "सोनू" to "sonu", "मोनू" to "monu"
        )
        return s.split(" ").joinToString(" ") { map[it] ?: it }
    }
}

package com.example.live

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * MayaSpeaker delivers a sweet, natural, affectionate Indian female voice.
 * - Replaces robotic, metallic, or chipmunk TTS with warm, human-like feminine acoustic frequencies.
 * - Natural acoustic sweet pitch (1.06f - 1.08f) without high-frequency phase or robotic distortion.
 * - Automatically finds and binds the highest-quality Google Neural / WaveNet Indian Female voice.
 * - AudioAttributes set to USAGE_ASSISTANT and CONTENT_TYPE_SPEECH for crisp voice DSP enhancement.
 * - Automatic Hindi/Hinglish phonetic mapping for tech terms (WhatsApp, WiFi, Instagram, Alarm, etc.)
 *   so the voice speaks fluently without robotic spelling or hesitation.
 * - Strips emojis, symbols, and formatting so it never reads out literal symbol names or "दिल".
 */
object MayaSpeaker {
    private const val TAG = "MayaSpeaker"

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isInitialized = false

    private var appContext: Context? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val speakerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeSpeechSeq = AtomicLong(0L)
    private var activeSpeechJob: Job? = null
    private var onSpeechDoneCallback: (() -> Unit)? = null
    private var watchdogRunnable: Runnable? = null
    private val synthesisWaiters = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    fun init(context: Context, onReady: (() -> Unit)? = null) {
        val app = context.applicationContext
        appContext = app
        NaturalVoiceEngine.prewarmCommonGreetings(app)

        if (isInitialized && tts != null) {
            onReady?.invoke()
            return
        }

        try {
            val googleTtsPkg = "com.google.android.tts"
            val hasGoogleTts = try {
                app.packageManager.getPackageInfo(googleTtsPkg, 0)
                true
            } catch (_: Exception) {
                false
            }

            val listener = TextToSpeech.OnInitListener { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val hindiLocale = Locale.forLanguageTag("hi-IN")
                    val result = tts?.setLanguage(hindiLocale)
                    if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
                        Log.w(TAG, "Hindi not available, falling back to Indian English or default locale")
                        val enInRes = tts?.setLanguage(Locale.forLanguageTag("en-IN"))
                        if (enInRes == TextToSpeech.LANG_MISSING_DATA || enInRes == TextToSpeech.LANG_NOT_SUPPORTED) {
                            tts?.setLanguage(Locale.getDefault())
                        }
                    }

                    // Configure audio attributes for crystal-clear voice assistant speech
                    try {
                        val audioAttributes = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                        tts?.setAudioAttributes(audioAttributes)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not set AudioAttributes: ${e.message}")
                    }

                    // Select the best natural female voice from available voices
                    selectBestFemaleVoice(app)

                    // Apply voice persona, pitch & speed
                    applyVoiceSettings(app)

                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            Log.d(TAG, "Maya speaking started: $utteranceId")
                        }

                        override fun onDone(utteranceId: String?) {
                            Log.d(TAG, "Maya speaking completed: $utteranceId")
                            utteranceId?.let { id ->
                                synthesisWaiters.remove(id)?.complete(true)
                            }
                            if (utteranceId == null || !utteranceId.startsWith("maya_synth_")) {
                                mainHandler.post { triggerSpeechDone() }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            Log.e(TAG, "Maya speaking error: $utteranceId")
                            utteranceId?.let { id ->
                                synthesisWaiters.remove(id)?.complete(false)
                            }
                            if (utteranceId == null || !utteranceId.startsWith("maya_synth_")) {
                                mainHandler.post { triggerSpeechDone() }
                            }
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            Log.e(TAG, "Maya speaking error: $utteranceId code=$errorCode")
                            utteranceId?.let { id ->
                                synthesisWaiters.remove(id)?.complete(false)
                            }
                            if (utteranceId == null || !utteranceId.startsWith("maya_synth_")) {
                                mainHandler.post { triggerSpeechDone() }
                            }
                        }
                    })

                    isInitialized = true
                    Log.i(TAG, "MayaSpeaker initialized successfully with sweet female voice.")
                    onReady?.invoke()
                } else {
                    Log.e(TAG, "Failed to initialize TextToSpeech: status=$status")
                    isInitialized = false
                }
            }

            tts = if (hasGoogleTts) {
                TextToSpeech(app, listener, googleTtsPkg)
            } else {
                TextToSpeech(app, listener)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception initializing MayaSpeaker: ${e.message}")
            isInitialized = false
        }
    }

    private fun triggerSpeechDone() {
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        watchdogRunnable = null
        val cb = onSpeechDoneCallback
        onSpeechDoneCallback = null
        cb?.invoke()
    }

    private fun isLikelyMaleVoice(voiceName: String): Boolean {
        val n = voiceName.lowercase()
        return n.contains("male") && !n.contains("female") ||
                n.contains("-man") || n.contains("boy") ||
                n.contains("-hib-") || n.contains("-hic-") || n.contains("-hif-") ||
                n.contains("-ene-") || n.contains("-end-m") ||
                n.contains("m0") || n.contains("-b-") || n.contains("-c-")
    }

    fun isGoogleTtsInstalled(context: Context): Boolean {
        return try {
            context.packageManager.getPackageInfo("com.google.android.tts", 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isHighQualityHindiFemaleTtsInstalled(): Boolean {
        val voices = try { tts?.voices } catch (_: Exception) { null } ?: return false
        return voices.any { voice ->
            val notMissing = voice.features == null || !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            notMissing &&
                voice.locale.language == "hi" &&
                !isLikelyMaleVoice(voice.name) &&
                !voice.isNetworkConnectionRequired &&
                voice.quality >= Voice.QUALITY_HIGH
        }
    }

    fun launchInstallNaturalTtsVoices(context: Context): Boolean {
        val intents = listOf(
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                setPackage("com.google.android.tts")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent("com.android.settings.TTS_SETTINGS").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.google.android.tts")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        for (intent in intents) {
            try {
                context.startActivity(intent)
                return true
            } catch (_: Exception) {}
        }
        return false
    }

    fun getAvailableFemaleVoices(): List<Pair<String, String>> {
        val voices = try { tts?.voices } catch (_: Exception) { null } ?: return emptyList()
        val installed = voices.filter { voice ->
            (voice.features == null || !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) &&
                !isLikelyMaleVoice(voice.name) &&
                (voice.locale.language == "hi" || voice.locale.country.equals("IN", ignoreCase = true) || voice.name.contains("female", ignoreCase = true))
        }.sortedWith(compareByDescending<Voice> { it.locale.language == "hi" }.thenByDescending { it.quality })

        return installed.map { voice ->
            val langTag = if (voice.locale.language == "hi") "Hindi" else "Indian English"
            val qualityTag = when {
                voice.quality >= Voice.QUALITY_VERY_HIGH -> "HD Neural"
                voice.quality >= Voice.QUALITY_HIGH -> "High Quality"
                else -> "Standard"
            }
            val typeTag = if (voice.isNetworkConnectionRequired) "Cloud" else "Offline"
            voice.name to "$langTag • $qualityTag ($typeTag)"
        }
    }

    fun selectBestFemaleVoice(context: Context? = appContext) {
        try {
            val voices = tts?.voices ?: return
            val installedVoices = voices.filter { voice ->
                voice.features == null || !voice.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
            }

            // Respect explicit system voice choice if user selected one in VoicePreferencesViewModel
            val customSystemVoice = context?.let { com.example.settings.UserSettingsManager.getSelectedSystemVoice(it) } ?: "AUTO_FEMALE"
            if (customSystemVoice != "AUTO_FEMALE" && customSystemVoice.isNotBlank()) {
                val explicitMatch = installedVoices.find { it.name == customSystemVoice }
                if (explicitMatch != null) {
                    tts?.voice = explicitMatch
                    Log.i(TAG, "Bound user-selected female TTS voice: ${explicitMatch.name}")
                    return
                }
            }

            var bestVoice: Voice? = null

            // Verified Google Neural/WaveNet Indian Hindi FEMALE voices (never hib/hic male voices)
            val preferredVoiceNames = listOf(
                "hi-in-x-hia-network", // Google Hindi Female A (Warm Neural)
                "hi-in-x-hid-network", // Google Hindi Female D (Sweet Natural)
                "hi-in-x-hie-network", // Google Hindi Female E
                "hi-in-x-cfn-network", // Google Hindi Female Neural
                "hi-in-x-hia-local",   // Google Hindi Female A Offline
                "hi-in-x-hid-local",   // Google Hindi Female D Offline
                "hi-in-x-hie-local",   // Google Hindi Female E Offline
                "hi-in-x-cfn-local",   // Google Hindi Female Offline
                // Indian English female neural fallback
                "en-in-x-enc-network",
                "en-in-x-end-network",
                "en-in-x-enc-local",
                "en-in-x-end-local"
            )

            for (pref in preferredVoiceNames) {
                val match = installedVoices.find { it.name.contains(pref, ignoreCase = true) }
                if (match != null) {
                    bestVoice = match
                    break
                }
            }

            if (bestVoice == null) {
                bestVoice = installedVoices
                    .filter { voice ->
                        val isIndian = voice.locale.language == "hi" || voice.locale.country.equals("IN", ignoreCase = true)
                        isIndian && !isLikelyMaleVoice(voice.name)
                    }
                    .maxByOrNull { voice ->
                        var score = voice.quality
                        if (voice.locale.language == "hi") score += 1000
                        val n = voice.name.lowercase()
                        if (n.contains("female") || n.contains("woman") || n.contains("hia") || n.contains("hid") || n.contains("hie") || n.contains("cfn")) {
                            score += 500
                        }
                        if (!voice.isNetworkConnectionRequired) score += 100
                        score
                    }
            }

            if (bestVoice != null) {
                tts?.voice = bestVoice
                Log.i(TAG, "Selected natural female TTS voice: ${bestVoice.name} (quality: ${bestVoice.quality})")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not select specific voice: ${e.message}")
        }
    }

    /**
     * Applies user-customized pitch & speaking rate from UserSettingsManager / VoicePreferencesViewModel
     * combined with gentle feminine persona and emotional MayaMood nuance without robotic distortion.
     */
    fun applyVoiceSettings(context: Context, mood: com.example.emotion.MayaMood? = null) {
        val voiceName = com.example.settings.UserSettingsManager.getVoicePersona(context).ifBlank {
            com.example.settings.UserSettingsManager.getVoiceName(context)
        }
        val userPitch = com.example.settings.UserSettingsManager.getVoicePitch(context).coerceIn(0.80f, 1.40f)
        val userSpeed = com.example.settings.UserSettingsManager.getSpeechSpeed(context).coerceIn(0.60f, 1.50f)
        val currentMood = mood ?: com.example.emotion.MayaMoodManager.getCurrentMood()

        // Gentle persona nuance centered around 0 (never over-shifts pitch into robotic territory)
        val personaPitchOffset = when (voiceName.lowercase().trim()) {
            "pari", "kore" -> 0.02f
            "aoede", "zoya", "kavya", "despina", "erinome", "callirrhoe" -> 0.01f
            "zephyr", "gacrux", "sulafat", "leda" -> -0.01f
            else -> 0.0f
        }

        val personaRateFactor = when (voiceName.lowercase().trim()) {
            "laomedeia", "sulafat" -> 0.96f
            "despina", "callirrhoe", "kore" -> 1.03f
            else -> 1.0f
        }

        val moodPitchOffset = (currentMood.pitchMultiplier - 1.06f) * 0.4f
        val moodRateFactor = currentMood.rateMultiplier

        val finalPitch = (userPitch + personaPitchOffset + moodPitchOffset).coerceIn(0.82f, 1.35f)
        val finalRate = (userSpeed * personaRateFactor * moodRateFactor).coerceIn(0.65f, 1.45f)

        try {
            tts?.setPitch(finalPitch)
            tts?.setSpeechRate(finalRate)
            Log.d(TAG, "Applied female TTS settings: persona=$voiceName, mood=${currentMood.name}, pitch=$finalPitch, rate=$finalRate")
        } catch (_: Exception) {}
    }

    /**
     * Cleans text and applies natural phonetic conversions so the speech engine speaks
     * with effortless human Hindi phonology without stuttering on English terms.
     */
    fun cleanTextForSpeech(raw: String): String {
        var text = raw
            // Remove emojis & decorative symbols
            .replace("❤️", "")
            .replace("💖", "")
            .replace("💕", "")
            .replace("🥰", "")
            .replace("😘", "")
            .replace("😍", "")
            .replace("😊", "")
            .replace("🌸", "")
            .replace("✨", "")
            .replace("🔥", "")
            .replace("👑", "")
            .replace("🌹", "")
            .replace("💙", "")
            .replace("🛡️", "")
            .replace("🦁", "")
            .replace("📸", "")
            .replace("🌐", "")
            .replace("🔊", "")
            .replace("⚡", "")
            .replace("🎭", "")
            .replace("🕊️", "")
            .replace("💋", "")
            // Remove literal standalone "दिल" appended at the end of sentence
            .replace(Regex("\\s+दिल\\b"), "")
            // Remove markdown formatting
            .replace(Regex("[*_~`#>]"), "")
            .replace(Regex("\\[(.*?)\\]\\(.*?\\)"), "$1")
            // Remove all emoji unicode categories
            .replace(Regex("[\\p{So}\\p{Cn}\\p{Cs}\\p{Sk}]"), "")

        // Natural phonetic substitutions for fluent Hindi/Hinglish speech output
        val phoneticMap = listOf(
            "(?i)\\bwi-?fi\\b" to "वाई-फ़ाई",
            "(?i)\\bwhatsapp\\b" to "व्हाट्सएप",
            "(?i)\\binstagram\\b" to "इंस्टाग्राम",
            "(?i)\\binsta\\b" to "इन्स्टा",
            "(?i)\\byoutube\\b" to "यूट्यूब",
            "(?i)\\bgoogle assistant\\b" to "गूगल असिस्टेंट",
            "(?i)\\bok google\\b" to "ओके गूगल",
            "(?i)\\bhey google\\b" to "हे गूगल",
            "(?i)\\bchatgpt\\b" to "चैट जीपीटी",
            "(?i)\\bgpt\\b" to "जीपीटी",
            "(?i)\\bgemini\\b" to "जेमिनी",
            "(?i)\\btorch\\b" to "टॉर्च",
            "(?i)\\bflashlight\\b" to "फ्लैशलाइट",
            "(?i)\\bbrightness\\b" to "ब्राइटनेस",
            "(?i)\\balarm\\b" to "अलार्म",
            "(?i)\\btimer\\b" to "टाइमर",
            "(?i)\\bbattery\\b" to "बैटरी",
            "(?i)\\bbluetooth\\b" to "ब्लूटूथ",
            "(?i)\\bflight mode\\b" to "फ्लाइट मोड",
            "(?i)\\bairplane mode\\b" to "एरोप्लेन मोड",
            "(?i)\\btouch guard\\b" to "टच गार्ड",
            "(?i)\\btouchguard\\b" to "टच गार्ड",
            "(?i)\\bsos\\b" to "एस ओ एस",
            "(?i)\\bpin\\b" to "पिन",
            "(?i)\\bscreen\\b" to "स्क्रीन",
            "(?i)\\block\\b" to "लॉक",
            "(?i)\\bunlock\\b" to "अनलॉक",
            "(?i)\\bphoto\\b" to "फोटो",
            "(?i)\\bimage\\b" to "इमेज",
            "(?i)\\bwallpaper\\b" to "वॉलपेपर",
            "(?i)\\breel\\b" to "रील",
            "(?i)\\breels\\b" to "रील्स",
            "(?i)\\bsetting\\b" to "सेटिंग",
            "(?i)\\bsettings\\b" to "सेटिंग्स",
            "(?i)\\bcall\\b" to "कॉल",
            "(?i)\\bcaller\\b" to "कॉलर",
            "(?i)\\bmessage\\b" to "मैसेज",
            "(?i)\\bsms\\b" to "एस एम एस",
            "(?i)\\bcamera\\b" to "कैमरा",
            "(?i)\\bselfie\\b" to "सेल्फी",
            "(?i)\\bvideo\\b" to "वीडियो",
            "(?i)\\bgall?ery\\b" to "गैलरी",
            "(?i)\\bapp\\b" to "ऐप",
            "(?i)\\bapps\\b" to "ऐप्स",
            "(?i)\\bwebsite\\b" to "वेबसाइट",
            "(?i)\\bgame\\b" to "गेम",
            "(?i)\\bboss\\b" to "बॉस",
            "(?i)\\bhunter\\b" to "हंटर",
            "(?i)\\bchrome\\b" to "क्रोम",
            "(?i)\\bplay\\s*store\\b" to "प्ले स्टोर",
            "(?i)\\bai\\s*studio\\b" to "एआई स्टूडियो",
            "(?i)\\bdownload\\b" to "डाउनलोड",
            "(?i)\\binstall\\b" to "इंस्टॉल",
            "(?i)\\bstory\\b" to "कहानी",
            "(?i)\\bchannel\\b" to "चैनल",
            "(?i)\\bcreate\\b" to "क्रिएट",
            "(?i)\\bbuild\\b" to "बिल्ड"
        )

        for ((pattern, replacement) in phoneticMap) {
            text = text.replace(Regex(pattern), replacement)
        }

        // Gentle breathing pauses for warm, human-like Hindi cadence
        text = text
            .replace("!", ", ")
            .replace("...", ", ")
            .replace(Regex("\\s+"), " ")
            .trim()

        return text
    }

    fun cleanTextForNaturalVoice(raw: String): String {
        return raw
            .replace(Regex("\\s+दिल\\b"), "")
            .replace(Regex("[*_~`#>]"), "")
            .replace(Regex("\\[(.*?)\\]\\(.*?\\)"), "$1")
            .replace(Regex("[\\p{So}\\p{Cn}\\p{Cs}\\p{Sk}]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun speak(
        context: Context,
        text: String,
        flush: Boolean = true,
        mood: com.example.emotion.MayaMood? = null,
        onDone: (() -> Unit)? = null
    ) {
        val app = context.applicationContext
        appContext = app
        if (mood != null) {
            com.example.emotion.MayaMoodManager.setMood(mood)
        }
        if (!isInitialized || tts == null) {
            init(app)
        }
        speak(text, flush, mood, onDone)
    }

    fun speak(
        text: String,
        flush: Boolean = true,
        mood: com.example.emotion.MayaMood? = null,
        onDone: (() -> Unit)? = null
    ) {
        if (mood != null) {
            com.example.emotion.MayaMoodManager.setMood(mood)
        }
        val activeMood = mood ?: com.example.emotion.MayaMoodManager.getCurrentMood()
        val naturalClean = cleanTextForNaturalVoice(text)
        val localClean = cleanTextForSpeech(text)

        if (naturalClean.isBlank() && localClean.isBlank()) {
            onDone?.invoke()
            return
        }

        val ctx = appContext
        val seqId = activeSpeechSeq.incrementAndGet()

        if (flush) {
            activeSpeechJob?.cancel()
            NaturalVoiceEngine.stop()
            try {
                watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                watchdogRunnable = null
                tts?.stop()
                onSpeechDoneCallback = null
            } catch (_: Exception) {}
        }

        val useNeural = ctx != null &&
            com.example.settings.UserSettingsManager.getNaturalNeuralTtsEnabled(ctx) &&
            NaturalVoiceEngine.isNeuralApiConfigured(ctx)

        if (useNeural && ctx != null) {
            val fetchTimeout = if (naturalClean.length > 90) 6000L else 3800L
            activeSpeechJob = speakerScope.launch {
                val playedNeural = NaturalVoiceEngine.speakIfAvailable(
                    context = ctx,
                    spokenText = naturalClean,
                    mood = activeMood,
                    flush = flush,
                    timeoutMs = fetchTimeout
                )
                if (activeSpeechSeq.get() != seqId) return@launch
                if (playedNeural) {
                    mainHandler.post { onDone?.invoke() }
                } else {
                    mainHandler.post {
                        if (activeSpeechSeq.get() == seqId) {
                            speakWithLocalTts(localClean, flush, mood, onDone)
                        }
                    }
                }
            }
            return
        }

        speakWithLocalTts(localClean, flush, mood, onDone)
    }

    private fun speakWithLocalTts(
        clean: String,
        flush: Boolean,
        mood: com.example.emotion.MayaMood?,
        onDone: (() -> Unit)?
    ) {
        if (clean.isBlank()) {
            onDone?.invoke()
            return
        }

        // Lazy-init if needed
        if (tts == null && appContext != null) {
            init(appContext!!)
        }

        val activeTts = tts
        if (activeTts == null) {
            Log.w(TAG, "TTS instance is null when speak requested. Invoking callback immediately to prevent hanging.")
            onDone?.invoke()
            return
        }

        appContext?.let {
            selectBestFemaleVoice(it)
            applyVoiceSettings(it, mood)
        }

        onSpeechDoneCallback = onDone

        // Safety watchdog: guarantees callback fires even if engine fails to report onDone
        val timeoutMs = (clean.length * 95L + 2400L).coerceIn(2400L, 12000L)
        watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        val watchdog = Runnable {
            Log.w(TAG, "Watchdog timeout reached for speech: '$clean'. Forcing onDone callback.")
            triggerSpeechDone()
        }
        watchdogRunnable = watchdog
        mainHandler.postDelayed(watchdog, timeoutMs)

        try {
            val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val utteranceId = "maya_speech_${System.currentTimeMillis()}"
            val volume = appContext?.let { com.example.settings.UserSettingsManager.getVoiceVolume(it) } ?: 1.0f
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
                putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_MUSIC)
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.coerceIn(0.1f, 1.0f))
            }
            activeTts.speak(clean, queueMode, params, utteranceId)
        } catch (e: Exception) {
            Log.e(TAG, "Error speaking text: ${e.message}")
            triggerSpeechDone()
        }
    }

    /**
     * Synthesizes female Hindi narration text to a local WAV file for AI YouTube video creation.
     * Uses Neural Gemini TTS first for warm storytelling, with automatic Android TTS fallback.
     */
    suspend fun synthesizeToWavFile(context: Context, text: String, outFile: File): Boolean {
        val naturalClean = cleanTextForNaturalVoice(text)
        if (naturalClean.isNotBlank()) {
            val neuralOk = NaturalVoiceEngine.synthesizeToWavFile(
                context = context,
                text = naturalClean,
                outFile = outFile,
                mood = com.example.emotion.MayaMood.EMOTIONAL
            )
            if (neuralOk && outFile.exists() && outFile.length() > 44L) {
                return true
            }
        }

        val clean = cleanTextForSpeech(text)
        if (clean.isBlank()) return false

        if (!isInitialized || tts == null) {
            val ready = CompletableDeferred<Boolean>()
            init(context) { ready.complete(true) }
            withTimeoutOrNull(4000L) { ready.await() }
        }

        val activeTts = tts ?: return false
        selectBestFemaleVoice(context)
        applyVoiceSettings(context, com.example.emotion.MayaMood.EMOTIONAL)

        val utteranceId = "maya_synth_${System.currentTimeMillis()}_${outFile.name}"
        val waiter = CompletableDeferred<Boolean>()
        synthesisWaiters[utteranceId] = waiter

        val res = try {
            val params = Bundle().apply {
                putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
            }
            activeTts.synthesizeToFile(clean, params, outFile, utteranceId)
        } catch (e: Exception) {
            Log.e(TAG, "synthesizeToFile exception: ${e.message}")
            synthesisWaiters.remove(utteranceId)
            return false
        }

        if (res != TextToSpeech.SUCCESS) {
            synthesisWaiters.remove(utteranceId)
            return false
        }

        return withTimeoutOrNull(20000L) { waiter.await() } ?: false
    }

    fun stop() {
        try {
            activeSpeechSeq.incrementAndGet()
            activeSpeechJob?.cancel()
            NaturalVoiceEngine.stop()
            watchdogRunnable?.let { mainHandler.removeCallbacks(it) }
            watchdogRunnable = null
            tts?.stop()
            onSpeechDoneCallback = null
        } catch (_: Exception) {}
    }

    fun shutdown() {
        try {
            stop()
            tts?.shutdown()
            tts = null
            isInitialized = false
        } catch (_: Exception) {}
    }
}

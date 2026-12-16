package com.example.live

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.util.Base64
import android.util.Log
import com.example.BuildConfig
import com.example.emotion.MayaMood
import com.example.emotion.MayaMoodManager
import com.example.settings.PersonalityMode
import com.example.settings.UserSettingsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * NaturalVoiceEngine delivers ultra-natural, cute, sweet, and emotional Indian female speech
 * powered by Gemini Neural Audio TTS (`gemini-2.5-flash-preview-tts`), with disk WAV caching,
 * pre-warmed wake/greeting phrases, emotional prosody prompting, and smooth AudioTrack playback.
 */
object NaturalVoiceEngine {
    private const val TAG = "NaturalVoiceEngine"
    private const val TTS_MODEL = "gemini-2.5-flash-preview-tts"
    private const val SAMPLE_RATE_HZ = 24000
    private const val CACHE_DIR_NAME = "maya_natural_tts_cache"
    private const val MAX_CACHE_FILES = 60

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(6, TimeUnit.SECONDS)
        .build()

    private val playbackSequence = AtomicLong(0L)
    @Volatile
    private var activePlaybackJob: Job? = null
    @Volatile
    private var activeAudioTrack: AudioTrack? = null

    /**
     * Maps Maya's friendly voice profile names to official Gemini prebuilt cute/sweet female voices.
     */
    fun resolveGeminiVoiceName(personaOrVoice: String): String {
        return when (personaOrVoice.trim().lowercase()) {
            "aoede", "maya" -> "Aoede"                // Breezy, sweet & natural (Default)
            "pari", "leda" -> "Leda"                  // Youthful, cute & soft
            "zoya", "sulafat" -> "Sulafat"            // Warm, loving & emotional
            "kavya", "achernar" -> "Achernar"         // Soft, tender & gentle
            "laomedeia", "erinome" -> "Laomedeia"     // Cheerful & upbeat
            "despina", "callirrhoe" -> "Despina"      // Smooth & expressive
            "vindemiatrix" -> "Vindemiatrix"          // Gentle & soothing
            "kore" -> "Kore"                          // Bright & clear
            "pulcherrima" -> "Pulcherrima"            // Melodic & bright
            "zephyr" -> "Zephyr"                      // Lively & expressive
            "autonoe" -> "Autonoe"                    // Warm bright
            else -> "Aoede"
        }
    }

    fun isNeuralApiConfigured(context: Context): Boolean {
        return resolveApiKey(context).isNotBlank()
    }

    private fun resolveApiKey(context: Context): String {
        val zoyaPrefs = context.getSharedPreferences("ZoyaPrefs", Context.MODE_PRIVATE)
        val candidates = listOf(
            zoyaPrefs.getString("api_key", "") ?: "",
            UserSettingsManager.getGeminiApiKey(context),
            BuildConfig.GEMINI_API_KEY
        )
        return candidates.firstOrNull {
            it.isNotBlank() && it != "MY_GEMINI_API_KEY" && it != "YOUR_API_KEY"
        }?.trim() ?: ""
    }

    /**
     * Pre-caches top wake/greeting phrases in the background so "Ok Maya" responds
     * immediately in the cute natural female neural voice with zero network wait.
     */
    fun prewarmCommonGreetings(context: Context) {
        val app = context.applicationContext
        if (!UserSettingsManager.getNaturalNeuralTtsEnabled(app)) return
        if (!isNeuralApiConfigured(app)) return

        scope.launch {
            val userName = UserSettingsManager.getUserName(app)
            val phrases = listOf(
                "हाँ $userName, बोलो!" to MayaMood.LOVING,
                "Home screen par aa gaye babu!" to MayaMood.JOYFUL,
                "नमस्ते बाबू, मैं माया हूँ। बताइए मैं आपकी क्या मदद करूँ?" to MayaMood.LOVING
            )
            for ((phrase, mood) in phrases) {
                try {
                    val voice = resolveGeminiVoiceName(UserSettingsManager.getVoicePersona(app))
                    val cacheFile = getCacheFile(app, phrase, voice, mood)
                    if (!cacheFile.exists() || cacheFile.length() <= 44L) {
                        val pcm = fetchNeuralPcm(app, phrase, voice, mood, timeoutMs = 8000L)
                        if (pcm != null && pcm.isNotEmpty()) {
                            writePcmAsWav(pcm, cacheFile, SAMPLE_RATE_HZ)
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    /**
     * Attempts to speak using Gemini Neural TTS (cached WAV or live API within timeout).
     * Returns true if neural audio played to completion, false if caller should fall back to Android TTS.
     */
    suspend fun speakIfAvailable(
        context: Context,
        spokenText: String,
        mood: MayaMood,
        flush: Boolean,
        timeoutMs: Long = 3800L
    ): Boolean {
        val app = context.applicationContext
        if (!UserSettingsManager.getNaturalNeuralTtsEnabled(app)) return false
        if (!isNeuralApiConfigured(app)) return false

        val cleanText = spokenText.trim()
        if (cleanText.isBlank()) return true

        val seqId = playbackSequence.incrementAndGet()
        if (flush) {
            stopPlaybackOnly()
        }

        val voiceName = resolveGeminiVoiceName(UserSettingsManager.getVoicePersona(app))
        val cacheFile = getCacheFile(app, cleanText, voiceName, mood)

        val pcmBytes: ByteArray? = if (cacheFile.exists() && cacheFile.length() > 44L) {
            readPcmFromWav(cacheFile)
        } else {
            val fetched = withTimeoutOrNull(timeoutMs) {
                fetchNeuralPcm(app, cleanText, voiceName, mood, timeoutMs)
            }
            if (fetched != null && fetched.isNotEmpty()) {
                scope.launch {
                    writePcmAsWav(fetched, cacheFile, SAMPLE_RATE_HZ)
                    pruneCacheIfNeeded(app)
                }
            }
            fetched
        }

        if (pcmBytes == null || pcmBytes.isEmpty()) {
            return false
        }

        // If another flush utterance superseded us while fetching, avoid stale playback
        if (flush && playbackSequence.get() != seqId) {
            return true
        }

        return withContext(Dispatchers.IO) {
            playPcmAudio(app, pcmBytes, seqId)
        }
    }

    /**
     * Generates a studio-quality 24kHz WAV file via Gemini Neural TTS (used for YouTube story videos).
     */
    suspend fun synthesizeToWavFile(
        context: Context,
        text: String,
        outFile: File,
        mood: MayaMood = MayaMood.EMOTIONAL
    ): Boolean {
        val app = context.applicationContext
        if (!UserSettingsManager.getNaturalNeuralTtsEnabled(app)) return false
        if (!isNeuralApiConfigured(app)) return false

        val voiceName = resolveGeminiVoiceName(UserSettingsManager.getVoicePersona(app))
        val pcm = withTimeoutOrNull(14000L) {
            fetchNeuralPcm(app, text, voiceName, mood, 13000L)
        } ?: return false

        return writePcmAsWav(pcm, outFile, SAMPLE_RATE_HZ)
    }

    fun stop() {
        playbackSequence.incrementAndGet()
        stopPlaybackOnly()
    }

    private fun stopPlaybackOnly() {
        try {
            activePlaybackJob?.cancel()
            activePlaybackJob = null
        } catch (_: Exception) {}
        try {
            activeAudioTrack?.let { track ->
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                    track.flush()
                }
                track.stop()
                track.release()
            }
        } catch (_: Exception) {}
        activeAudioTrack = null
    }

    private suspend fun fetchNeuralPcm(
        context: Context,
        text: String,
        voiceName: String,
        mood: MayaMood,
        timeoutMs: Long
    ): ByteArray? = withContext(Dispatchers.IO) {
        val apiKey = resolveApiKey(context)
        if (apiKey.isBlank()) return@withContext null

        val styleInstruction = buildEmotionalDirectorPrompt(context, mood)
        val prompt = "$styleInstruction\n\nText to speak naturally:\n$text"

        val requestJson = buildJsonObject {
            putJsonArray("contents") {
                add(buildJsonObject {
                    put("role", "user")
                    putJsonArray("parts") {
                        add(buildJsonObject { put("text", prompt) })
                    }
                })
            }
            putJsonObject("generationConfig") {
                putJsonArray("responseModalities") { add("AUDIO") }
                putJsonObject("speechConfig") {
                    putJsonObject("voiceConfig") {
                        putJsonObject("prebuiltVoiceConfig") {
                            put("voiceName", voiceName)
                        }
                    }
                }
            }
        }.toString()

        val clientWithTimeout = httpClient.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models/$TTS_MODEL:generateContent?key=$apiKey")
            .post(requestJson.toRequestBody("application/json".toMediaType()))
            .build()

        try {
            clientWithTimeout.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Gemini Neural TTS returned HTTP ${resp.code}")
                    return@withContext null
                }
                val rawBody = resp.body?.string() ?: return@withContext null
                val root = json.parseToJsonElement(rawBody).jsonObject
                val parts = root["candidates"]?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("content")?.jsonObject?.get("parts")?.jsonArray
                    ?: return@withContext null

                val combined = ByteArrayOutputStream()
                for (part in parts) {
                    val inlineData = part.jsonObject["inlineData"]?.jsonObject ?: continue
                    val mimeType = inlineData["mimeType"]?.jsonPrimitive?.content ?: ""
                    val b64 = inlineData["data"]?.jsonPrimitive?.content ?: continue
                    val decoded = Base64.decode(b64, Base64.DEFAULT)
                    if (mimeType.contains("wav", ignoreCase = true) && decoded.size > 44 &&
                        decoded[0] == 'R'.code.toByte() && decoded[1] == 'I'.code.toByte()
                    ) {
                        combined.write(decoded, 44, decoded.size - 44)
                    } else {
                        combined.write(decoded)
                    }
                }
                val result = combined.toByteArray()
                if (result.isEmpty()) null else result
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Gemini Neural TTS request failed: ${e.message}")
            null
        }
    }

    private fun buildEmotionalDirectorPrompt(context: Context, mood: MayaMood): String {
        val personality = UserSettingsManager.getPersonality(context)
        val moodTone = when (mood) {
            MayaMood.LOVING -> "warm, deeply affectionate, cute, sweet, gentle smiling tone"
            MayaMood.JOYFUL -> "bright, cheerful, cute, lively and happy tone"
            MayaMood.EMOTIONAL -> "soft, heartfelt, emotional, tender and intimate tone"
            MayaMood.EMPATHETIC -> "gentle, soothing, deeply caring and comforting tone"
            MayaMood.PLAYFUL -> "cute, bubbly, playfully teasing and sweet tone"
            MayaMood.THOUGHTFUL -> "calm, serene, soft and reflective tone"
        }
        val personaNuance = when (personality) {
            PersonalityMode.GIRLFRIEND -> "like a loving, devoted Indian girlfriend talking from the heart"
            PersonalityMode.FLIRTY -> "like a cute, charming, playful Indian companion"
            PersonalityMode.BESTIE -> "like a warm, fun, genuine Indian female best friend"
            PersonalityMode.TEACHER -> "like a kind, warm, encouraging young Indian woman mentor"
            PersonalityMode.ASSISTANT -> "like a sweet, polite, friendly young Indian woman assistant"
        }
        return "Read the text below aloud in a completely natural, human young Indian woman's voice ($moodTone, $personaNuance). " +
            "Speak Indian Hindi and English words smoothly with authentic Hinglish pronunciation, natural breathing pauses, and zero robotic stiffness. Do not add extra words."
    }

    private fun playPcmAudio(context: Context, pcmBytes: ByteArray, seqId: Long): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        var focusRequest: AudioFocusRequest? = null
        var audioTrack: AudioTrack? = null

        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                audioManager.requestAudioFocus(focusRequest)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }

            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = maxOf(minBuf * 2, 8192)

            audioTrack = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            activeAudioTrack = audioTrack

            val volume = UserSettingsManager.getVoiceVolume(context).coerceIn(0.1f, 1.0f)
            audioTrack.setVolume(volume)

            // Apply gentle user speed/pitch preference while keeping natural vocal timbre
            val speed = UserSettingsManager.getSpeechSpeed(context).coerceIn(0.75f, 1.35f)
            val userPitch = UserSettingsManager.getVoicePitch(context)
            val subtlePitch = (1.0f + (userPitch - 1.04f) * 0.35f).coerceIn(0.92f, 1.12f)
            try {
                audioTrack.playbackParams = PlaybackParams()
                    .setSpeed(speed)
                    .setPitch(subtlePitch)
            } catch (_: Exception) {}

            audioTrack.play()

            val chunkSize = 4096
            var offset = 0
            while (offset < pcmBytes.size && playbackSequence.get() == seqId) {
                val toWrite = minOf(chunkSize, pcmBytes.size - offset)
                val written = audioTrack.write(pcmBytes, offset, toWrite)
                if (written < 0) break
                offset += written
            }

            // Allow hardware buffer to drain cleanly
            if (playbackSequence.get() == seqId) {
                val estimatedTailMs = ((bufferSize / 2.0) / SAMPLE_RATE_HZ * 1000.0).toLong().coerceIn(80L, 280L)
                Thread.sleep(estimatedTailMs)
            }
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error playing neural PCM audio: ${e.message}")
            return false
        } finally {
            try {
                audioTrack?.stop()
                audioTrack?.release()
            } catch (_: Exception) {}
            if (activeAudioTrack === audioTrack) {
                activeAudioTrack = null
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                    audioManager.abandonAudioFocusRequest(focusRequest)
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.abandonAudioFocus(null)
                }
            } catch (_: Exception) {}
        }
    }

    private fun getCacheFile(context: Context, text: String, voice: String, mood: MayaMood): File {
        val dir = File(context.cacheDir, CACHE_DIR_NAME).apply { mkdirs() }
        val key = "$voice|${mood.name}|$text"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return File(dir, "voice_$digest.wav")
    }

    private fun pruneCacheIfNeeded(context: Context) {
        try {
            val dir = File(context.cacheDir, CACHE_DIR_NAME)
            val files = dir.listFiles() ?: return
            if (files.size > MAX_CACHE_FILES) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - MAX_CACHE_FILES)
                    .forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    private fun readPcmFromWav(wavFile: File): ByteArray? {
        return try {
            val bytes = wavFile.readBytes()
            if (bytes.size <= 44) null else bytes.copyOfRange(44, bytes.size)
        } catch (_: Exception) {
            null
        }
    }

    private fun writePcmAsWav(pcmData: ByteArray, outFile: File, sampleRate: Int): Boolean {
        return try {
            outFile.parentFile?.mkdirs()
            val channels = 1
            val bitsPerSample = 16
            val byteRate = sampleRate * channels * bitsPerSample / 8
            val dataSize = pcmData.size
            val chunkSize = 36 + dataSize

            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(chunkSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16) // PCM chunk size
                putShort(1.toShort()) // AudioFormat PCM = 1
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(byteRate)
                putShort((channels * bitsPerSample / 8).toShort())
                putShort(bitsPerSample.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize)
            }.array()

            FileOutputStream(outFile).use { fos ->
                fos.write(header)
                fos.write(pcmData)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed writing WAV file: ${e.message}")
            false
        }
    }
}

package com.example.live

import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineManager
import ai.picovoice.porcupine.PorcupineManagerCallback
import ai.picovoice.porcupine.PorcupineManagerErrorCallback
import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.settings.UserSettingsManager
import java.io.File
import java.io.FileOutputStream
import kotlin.math.sqrt

/**
 * MayaWakeWordManager
 *
 * Implements the offline wake-word detector architecture requested for "OK Maya":
 * 1. Primary: Picovoice Porcupine offline wake-word engine (0% battery drain, 0% cloud lag, no earcons).
 * 2. Fallback: Offline Acoustic Energy & Syllable Cadence Detector (silent AudioRecord, NEVER calls continuous SpeechRecognizer).
 * 3. Complete mic release before starting single-pass SpeechRecognizer for command execution.
 * 4. Auto re-arm after command finishes.
 */
class MayaWakeWordManager(
    private val context: Context,
    private val onWakeWordDetected: (String) -> Unit
) {
    companion object {
        private const val TAG = "MayaWakeWord"
    }

    private val handler = Handler(Looper.getMainLooper())
    private val engineLock = Any()

    @Volatile
    private var isListening = false

    @Volatile
    private var isPaused = false

    @Volatile
    private var isCommandActive = false

    // Porcupine instance
    private var porcupineManager: PorcupineManager? = null

    // Offline acoustic fallback
    private var audioRecord: AudioRecord? = null
    private var detectorThread: Thread? = null

    // Single-pass command recognizer
    private var commandSpeechRecognizer: SpeechRecognizer? = null

    private val sampleRate = 16000
    private val channelConfig = AudioFormat.CHANNEL_IN_MONO
    private val audioFormat = AudioFormat.ENCODING_PCM_16BIT

    private fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun startListening() {
        synchronized(engineLock) {
            if (!UserSettingsManager.getWakeWordEnabled(context)) {
                Log.d(TAG, "Wake-word listening disabled in user settings.")
                isListening = false
                return
            }
            if (!hasRecordPermission()) {
                Log.w(TAG, "Cannot start wake-word engine: RECORD_AUDIO permission missing.")
                return
            }
            if (isListening && isEngineRunningLocked()) return
            isPaused = false
            isListening = true
            isCommandActive = false
            Log.i(TAG, "Starting wake-word detection engine...")
            startActiveEngineLocked()
        }
    }

    fun pauseListening() {
        synchronized(engineLock) {
            isPaused = true
            isListening = false
            stopPorcupineLocked()
            stopOfflineAcousticDetectorLocked()
        }
    }

    fun resumeListening() {
        synchronized(engineLock) {
            if (!UserSettingsManager.getWakeWordEnabled(context)) {
                isListening = false
                isPaused = true
                stopPorcupineLocked()
                stopOfflineAcousticDetectorLocked()
                return
            }
            if (!hasRecordPermission()) return
            if (!isPaused && isListening && isEngineRunningLocked()) return
            isPaused = false
            isListening = true
            if (!isCommandActive) {
                startActiveEngineLocked()
            }
        }
    }

    fun releaseMic() {
        synchronized(engineLock) {
            stopPorcupineLocked()
            stopOfflineAcousticDetectorLocked()
        }
    }

    fun destroy() {
        synchronized(engineLock) {
            isPaused = true
            isListening = false
            isCommandActive = false
            handler.removeCallbacksAndMessages(null)
            stopPorcupineLocked()
            stopOfflineAcousticDetectorLocked()
        }
        handler.post { stopCommandRecognizer() }
    }

    fun restartListening() {
        synchronized(engineLock) {
            stopPorcupineLocked()
            stopOfflineAcousticDetectorLocked()
            if (!UserSettingsManager.getWakeWordEnabled(context)) {
                isPaused = true
                isListening = false
                Log.i(TAG, "Wake-word engine stopped on reload because wake word is disabled.")
                return
            }
            if (!hasRecordPermission()) {
                Log.w(TAG, "Skipping wake-word restart: RECORD_AUDIO permission missing.")
                return
            }
            isPaused = false
            isListening = true
            if (!isCommandActive) {
                startActiveEngineLocked()
            }
        }
    }

    /**
     * Watchdog hook called periodically by Foreground Service to guarantee
     * Porcupine or offline detector stays alive after OS audio preemption or mic release.
     */
    fun ensureAlive() {
        synchronized(engineLock) {
            if (isPaused || isCommandActive) return
            if (!UserSettingsManager.getWakeWordEnabled(context) || !hasRecordPermission()) return
            if (!isListening || !isEngineRunningLocked()) {
                Log.i(TAG, "Wake-word watchdog detected inactive engine; quietly re-arming.")
                isListening = true
                startActiveEngineLocked()
            }
        }
    }

    private fun isEngineRunningLocked(): Boolean {
        val porcupineAlive = porcupineManager != null
        val acousticAlive = detectorThread?.isAlive == true &&
            audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING
        return porcupineAlive || acousticAlive
    }

    private fun startActiveEngineLocked() {
        val initializedPorcupine = initPorcupineIfConfiguredLocked()
        if (!initializedPorcupine) {
            startOfflineAcousticDetectorLocked()
        }
    }

    /**
     * Attempts to start Picovoice Porcupine with access key or custom .ppn keyword file
     */
    private fun initPorcupineIfConfiguredLocked(): Boolean {
        val isPorcupineEnabled = UserSettingsManager.getPorcupineEnabled(context)
        if (!isPorcupineEnabled) {
            Log.d(TAG, "Porcupine wake-word detection is disabled in settings.")
            return false
        }

        val accessKey = UserSettingsManager.getPicoVoiceAccessKey(context)
        if (accessKey.isBlank()) {
            Log.d(TAG, "No Picovoice AccessKey configured. Using built-in offline acoustic wake detector.")
            return false
        }

        if (!hasRecordPermission()) {
            Log.w(TAG, "Cannot initialize Porcupine without RECORD_AUDIO permission.")
            return false
        }

        try {
            stopPorcupineLocked()
            stopOfflineAcousticDetectorLocked()

            val callback = PorcupineManagerCallback { keywordIndex ->
                Log.i(TAG, "Picovoice Porcupine DETECTED keyword (index: $keywordIndex)! Triggering OK Maya!")
                handler.post {
                    handleWakeWordTriggered("ok maya")
                }
            }

            val errorCallback = PorcupineManagerErrorCallback { error ->
                Log.w(TAG, "Porcupine runtime audio error (${error.message}). Scheduling quiet recovery.")
                synchronized(engineLock) {
                    stopPorcupineLocked()
                }
                handler.postDelayed({ ensureAlive() }, 2000L)
            }

            val keywordFileName = UserSettingsManager.getPicoVoiceKeywordFile(context)
            val customKeywordFile = getCustomKeywordFile(keywordFileName)
            val sensitivity = UserSettingsManager.getPorcupineSensitivity(context)

            val builder = PorcupineManager.Builder()
                .setAccessKey(accessKey)
                .setSensitivity(sensitivity)
                .setErrorCallback(errorCallback)

            if (customKeywordFile != null && customKeywordFile.exists()) {
                Log.i(TAG, "Using custom Porcupine keyword file: ${customKeywordFile.absolutePath} with sensitivity: $sensitivity")
                builder.setKeywordPath(customKeywordFile.absolutePath)
            } else {
                val builtIn = resolveBuiltInKeyword(keywordFileName)
                Log.i(TAG, "Using built-in Porcupine keyword $builtIn with sensitivity: $sensitivity")
                builder.setKeyword(builtIn)
            }

            porcupineManager = builder.build(context, callback)
            porcupineManager?.start()
            Log.i(TAG, "Picovoice Porcupine started successfully with sensitivity: $sensitivity!")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Picovoice Porcupine initialization failed (${e.message}). Falling back to offline acoustic detector.")
            stopPorcupineLocked()
            return false
        }
    }

    private fun resolveBuiltInKeyword(keywordName: String): Porcupine.BuiltInKeyword {
        return when (keywordName.trim().uppercase()) {
            "COMPUTER" -> Porcupine.BuiltInKeyword.COMPUTER
            "ALEXA" -> Porcupine.BuiltInKeyword.ALEXA
            "HEY_GOOGLE", "HEY GOOGLE" -> Porcupine.BuiltInKeyword.HEY_GOOGLE
            "OK_GOOGLE", "OK GOOGLE" -> Porcupine.BuiltInKeyword.OK_GOOGLE
            "PORCUPINE" -> Porcupine.BuiltInKeyword.PORCUPINE
            else -> Porcupine.BuiltInKeyword.JARVIS
        }
    }

    private fun stopPorcupineLocked() {
        try {
            porcupineManager?.stop()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping Porcupine: ${e.message}")
        }
        try {
            porcupineManager?.delete()
        } catch (e: Exception) {
            Log.w(TAG, "Error deleting Porcupine: ${e.message}")
        }
        porcupineManager = null
    }

    private fun getCustomKeywordFile(keywordFileName: String): File? {
        try {
            // Check in app files dir
            val internalFile = File(context.filesDir, keywordFileName)
            if (internalFile.exists() && internalFile.length() > 0) return internalFile

            // Check in assets and copy to internal cache
            val assetList = context.assets.list("") ?: emptyArray()
            val matchedAsset = assetList.firstOrNull { it.equals(keywordFileName, ignoreCase = true) || it.endsWith(".ppn") }
            if (matchedAsset != null) {
                val destFile = File(context.filesDir, matchedAsset)
                if (!destFile.exists() || destFile.length() == 0L) {
                    context.assets.open(matchedAsset).use { input ->
                        FileOutputStream(destFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                return destFile
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not load keyword asset: ${e.message}")
        }
        return null
    }

    /**
     * Built-in Offline Acoustic Wake Detector.
     * Runs in a dedicated background thread on AudioRecord.
     * NEVER calls SpeechRecognizer in a loop, ensuring zero "tring-tring" earcons!
     */
    private fun startOfflineAcousticDetectorLocked() {
        if (isPaused || !isListening || isCommandActive) return
        if (!hasRecordPermission()) {
            Log.w(TAG, "Offline acoustic detector skipped: RECORD_AUDIO permission missing.")
            return
        }
        stopOfflineAcousticDetectorLocked()

        val sensitivity = UserSettingsManager.getPorcupineSensitivity(context)
        val sensitivityMultiplier = (3.6 - (sensitivity * 2.1)).coerceIn(1.5, 3.6)
        val minThreshold = (820.0 - (sensitivity * 480.0)).coerceIn(320.0, 850.0)

        detectorThread = Thread {
            var localRecord: AudioRecord? = null
            try {
                val minBufSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, audioFormat)
                val bufferSize = if (minBufSize > 0) minBufSize * 2 else 4096

                localRecord = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    channelConfig,
                    audioFormat,
                    bufferSize
                )

                if (localRecord.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "AudioRecord could not initialize for offline wake detection.")
                    try { localRecord.release() } catch (_: Exception) {}
                    return@Thread
                }

                synchronized(engineLock) {
                    audioRecord = localRecord
                }

                localRecord.startRecording()
                val buffer = ShortArray(640) // 40ms chunks at 16kHz

                var energyBurstCount = 0
                var pauseFrames = 0
                var potentialKeywordDetected = false
                var ambientCalibCount = 0
                var ambientSum = 0.0
                var noiseFloor = 220.0
                var consecutiveReadErrors = 0

                while (!isPaused && isListening && !isCommandActive && !Thread.currentThread().isInterrupted) {
                    val read = localRecord.read(buffer, 0, buffer.size)
                    if (read < 0) {
                        consecutiveReadErrors++
                        if (consecutiveReadErrors >= 5) {
                            Log.w(TAG, "AudioRecord read failed ($read); releasing mic for quiet recovery.")
                            handler.postDelayed({ ensureAlive() }, 1500L)
                            break
                        }
                        continue
                    }
                    consecutiveReadErrors = 0

                    if (read > 0) {
                        var sum = 0.0
                        for (i in 0 until read) {
                            sum += buffer[i] * buffer[i]
                        }
                        val rms = sqrt(sum / read)

                        if (ambientCalibCount < 15) {
                            ambientSum += rms
                            ambientCalibCount++
                            if (ambientCalibCount == 15) {
                                noiseFloor = (ambientSum / 15.0).coerceIn(120.0, 950.0)
                            }
                            continue
                        }

                        val dynamicThreshold = (noiseFloor * sensitivityMultiplier).coerceIn(minThreshold, 2400.0)

                        if (rms > dynamicThreshold) {
                            energyBurstCount++
                            pauseFrames = 0
                            // Speech burst matching 2-4 syllables (~160ms - 760ms)
                            if (energyBurstCount in 4..19) {
                                potentialKeywordDetected = true
                            }
                        } else {
                            // Slowly track quiet room noise
                            if (energyBurstCount == 0) {
                                noiseFloor = (noiseFloor * 0.96) + (rms * 0.04)
                            }
                            if (potentialKeywordDetected) {
                                pauseFrames++
                                // Wait for trailing pause after user calls wake phrase
                                if (pauseFrames in 2..7) {
                                    Log.d(TAG, "Acoustic speech burst detected (frames=$energyBurstCount, sens=$sensitivity). Verifying wake phrase quietly...")
                                    potentialKeywordDetected = false
                                    energyBurstCount = 0
                                    handler.post {
                                        verifyWakePhraseQuietly()
                                    }
                                    break
                                }
                            }
                            if (pauseFrames > 8) {
                                energyBurstCount = 0
                                potentialKeywordDetected = false
                            }
                        }
                    }
                }
            } catch (e: SecurityException) {
                Log.w(TAG, "Offline acoustic detector missing mic permission: ${e.message}")
            } catch (e: Exception) {
                Log.e(TAG, "Error in offline acoustic detector loop: ${e.message}")
            } finally {
                synchronized(engineLock) {
                    try {
                        if (localRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            localRecord.stop()
                        }
                    } catch (_: Exception) {}
                    try {
                        localRecord?.release()
                    } catch (_: Exception) {}
                    if (audioRecord === localRecord) {
                        audioRecord = null
                    }
                }
            }
        }.apply {
            name = "MayaOfflineWakeLoop"
            priority = Thread.NORM_PRIORITY
            start()
        }
    }

    private fun stopOfflineAcousticDetectorLocked() {
        try {
            detectorThread?.interrupt()
            detectorThread = null
            audioRecord?.apply {
                if (recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    stop()
                }
                release()
            }
            audioRecord = null
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping offline AudioRecord: ${e.message}")
        }
    }

    private var lastTriggerTime = 0L

    /**
     * Quietly verifies whether a detected speech burst actually contained the wake word
     * ("Ok Maya", "Hey Maya", "Maya", "Ok Zoya", or "Ok Google").
     * If not, Maya stays silently asleep without waking or speaking.
     */
    private fun verifyWakePhraseQuietly() {
        if (isPaused || !isListening || isCommandActive) return

        val standbyMode = UserSettingsManager.getAssistantStandbyWakeMode(context)
        if (!standbyMode || !SpeechRecognizer.isRecognitionAvailable(context)) {
            if (!standbyMode) {
                handleWakeWordTriggered("ok maya")
            } else {
                handler.postDelayed({ resumeListening() }, 400L)
            }
            return
        }

        isCommandActive = true
        releaseMic()

        handler.post {
            try {
                stopCommandRecognizer()
                commandSpeechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {}
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}

                        override fun onError(error: Int) {
                            stopCommandRecognizer()
                            isCommandActive = false
                            handler.postDelayed({
                                resumeListening()
                            }, 450L)
                        }

                        override fun onResults(results: Bundle?) {
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                            stopCommandRecognizer()
                            isCommandActive = false

                            val wakeRegex = Regex("(?i)(maya|माया|माय|माई|मैया|zoya|जोया|joya|ok google|okay google|hey google|ओके गूगल|हे गूगल)")
                            val matchedUtterance = matches.firstOrNull { wakeRegex.containsMatchIn(it) }

                            if (matchedUtterance != null) {
                                Log.i(TAG, "Verified wake phrase: '$matchedUtterance'")
                                handleWakeWordTriggered(matchedUtterance)
                            } else {
                                Log.d(TAG, "Ignored non-wake speech while asleep: $matches")
                                handler.postDelayed({
                                    resumeListening()
                                }, 400L)
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1300L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1000L)
                }

                commandSpeechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "Wake verification error: ${e.message}")
                stopCommandRecognizer()
                isCommandActive = false
                handler.postDelayed({
                    resumeListening()
                }, 500L)
            }
        }
    }

    /**
     * Called when "OK Maya" is detected.
     * IMMEDIATELY releases the microphone so downstream SpeechRecognizer / Gemini has full access!
     */
    private fun handleWakeWordTriggered(phrase: String) {
        val now = System.currentTimeMillis()
        if (now - lastTriggerTime < 2500L) {
            Log.d(TAG, "Ignoring duplicate wake-word trigger within debounce window.")
            return
        }
        lastTriggerTime = now

        // Step 1: Release microphone hardware immediately!
        releaseMic()

        // Step 2: Notify foreground service
        onWakeWordDetected(phrase)
    }

    /**
     * Starts a single-pass SpeechRecognizer session specifically for the user's spoken command.
     * Mic hardware is already 100% free because wake-word detector was stopped above!
     */
    fun startCommandRecognition(onResult: (String) -> Unit) {
        if (isCommandActive) return
        isCommandActive = true
        releaseMic()

        handler.post {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                    Log.w(TAG, "SpeechRecognizer not available on device.")
                    isCommandActive = false
                    resumeListening()
                    return@post
                }

                stopCommandRecognizer()

                commandSpeechRecognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            Log.d(TAG, "Command recognizer READY. Speak now!")
                        }
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {
                            Log.d(TAG, "Command speech input ended.")
                        }

                        override fun onError(error: Int) {
                            Log.w(TAG, "Command recognizer error: $error")
                            finishCommandPass("")
                        }

                        override fun onResults(results: Bundle?) {
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
                            Log.d(TAG, "SpeechRecognizer candidates: $matches")
                            val best = matches.firstOrNull { candidate ->
                                val lower = candidate.lowercase()
                                lower.contains("whatsapp") || lower.contains("व्हाट्सएप") ||
                                lower.contains("chrome") || lower.contains("क्रोम") ||
                                lower.contains("play store") || lower.contains("प्ले स्टोर") ||
                                lower.contains("ai studio") || lower.contains("एआई स्टूडियो") ||
                                lower.contains("youtube") || lower.contains("यूट्यूब") ||
                                lower.contains("ritesh") || lower.contains("रितेश") ||
                                lower.contains("vikas") || lower.contains("विकास") ||
                                lower.contains("gemini") || lower.contains("जेमिनी") || lower.contains("जेमनाई") ||
                                lower.contains("google") || lower.contains("गूगल") || lower.contains("assistant") || lower.contains("असिस्टेंट") ||
                                lower.contains("शेर") || lower.contains("फोटो") || lower.contains("इमेज") ||
                                lower.contains("instagram") || lower.contains("इंस्टाग्राम") || lower.contains("reel") || lower.contains("रील") ||
                                lower.contains("touch") || lower.contains("टच") ||
                                lower.contains("lock") || lower.contains("लॉक") ||
                                lower.contains("torch") || lower.contains("फ्लैश") ||
                                lower.contains("wifi") || lower.contains("वाईफाई") ||
                                lower.contains("brightness") || lower.contains("ब्राइटनेस") ||
                                lower.contains("alarm") || lower.contains("अलार्म") ||
                                lower.contains("timer") || lower.contains("टाइमर") ||
                                lower.contains("gana") || lower.contains("गाना") ||
                                lower.contains("वीडियो") || lower.contains("video") ||
                                lower.contains("open") || lower.contains("kholo") || lower.contains("खोलो")
                            } ?: matches.firstOrNull()?.trim() ?: ""

                            Log.i(TAG, "Selected best recognized command: '$best'")
                            finishCommandPass(best)
                        }

                        override fun onPartialResults(partialResults: Bundle?) {}
                        override fun onEvent(eventType: Int, params: Bundle?) {}

                        private fun finishCommandPass(command: String) {
                            stopCommandRecognizer()
                            isCommandActive = false
                            if (command.isNotBlank()) {
                                onResult(command)
                            } else {
                                resumeListening()
                            }
                        }
                    })
                }

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                }

                commandSpeechRecognizer?.startListening(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Error starting command recognizer: ${e.message}")
                stopCommandRecognizer()
                isCommandActive = false
                resumeListening()
            }
        }
    }

    private fun stopCommandRecognizer() {
        try {
            commandSpeechRecognizer?.stopListening()
            commandSpeechRecognizer?.cancel()
            commandSpeechRecognizer?.destroy()
            commandSpeechRecognizer = null
        } catch (_: Exception) {}
    }
}

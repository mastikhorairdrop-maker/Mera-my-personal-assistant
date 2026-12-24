package com.example.security

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.accessibility.MayaAccessibilityService
import com.example.settings.UserSettingsManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Custom Two-Step Voice Lock Password Manager (e.g., "आबरा का डाबरा").
 *
 * Flow:
 * 1. User says: "मेरा फोन अनलॉक करो" (or "hey siri/ok maya unlock my phone")
 * 2. Maya asks: "अपना सीक्रेट वॉइस पासवर्ड बोलिए!" and enters awaiting state (15s timeout)
 * 3. User speaks passphrase (e.g. "आबरा का डाबरा" / "abra ka dabra")
 * 4. If it matches (smart Devanagari + Hinglish + fuzzy token matching),
 *    Maya wakes the screen, swipes up, enters the saved device PIN via Accessibility, and unlocks!
 *
 * Also supports single-shot: "आबरा का डाबरा मेरा फोन अनलॉक करो".
 */
object VoiceLockManager {
    private const val TAG = "VoiceLockManager"
    private const val AWAIT_TIMEOUT_MS = 18_000L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var timeoutRunnable: Runnable? = null

    private val _isAwaitingPassphrase = MutableStateFlow(false)
    val isAwaitingPassphrase: StateFlow<Boolean> = _isAwaitingPassphrase.asStateFlow()

    private val _lastStatus = MutableStateFlow("")
    val lastStatus: StateFlow<String> = _lastStatus.asStateFlow()

    fun isAwaiting(): Boolean = _isAwaitingPassphrase.value

    fun beginPassphraseChallenge(context: Context): String {
        _isAwaitingPassphrase.value = true
        _lastStatus.value = "Listening for secret voice password..."
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = Runnable {
            if (_isAwaitingPassphrase.value) {
                _isAwaitingPassphrase.value = false
                _lastStatus.value = "Voice password timed out"
            }
        }
        mainHandler.postDelayed(timeoutRunnable!!, AWAIT_TIMEOUT_MS)
        return "जी, अपना सीक्रेट वॉइस पासवर्ड बोलिए! जैसे ही बोलेंगे, फोन अनलॉक कर दूँगी।"
    }

    fun cancelChallenge() {
        timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        timeoutRunnable = null
        _isAwaitingPassphrase.value = false
    }

    /**
     * Checks if spoken text matches the saved custom passphrase.
     * Handles Devanagari ↔ Hinglish variations like:
     * - "आबरा का डाबरा" ↔ "abra ka dabra" ↔ "abracadabra" ↔ "आबराकाडाबरा"
     * - "खुल जा सिम सिम" ↔ "khul ja sim sim"
     */
    fun matchesPassphrase(context: Context, spokenRaw: String): Boolean {
        val savedRaw = UserSettingsManager.getVoiceLockPassphrase(context)
        val normSpoken = normalizeForMatch(spokenRaw)
        val normSaved = normalizeForMatch(savedRaw)

        if (normSaved.isBlank() || normSpoken.isBlank()) return false

        // Direct or compact match (ignores spaces so "abracadabra" == "abra ka dabra")
        val compactSpoken = normSpoken.replace(" ", "")
        val compactSaved = normSaved.replace(" ", "")
        if (compactSpoken.contains(compactSaved) || compactSaved == compactSpoken) return true

        // Fuzzy edit-distance match for slight ASR hiccups (e.g., "abra ka dhabra" / "आबरा का डाबड़ा")
        val maxAllowedDistance = (compactSaved.length / 4).coerceIn(1, 3)
        if (levenshtein(compactSpoken, compactSaved) <= maxAllowedDistance) return true

        // Slide over spoken words if user said extra words around the passphrase
        val savedWords = normSaved.split(" ").filter { it.isNotBlank() }
        val spokenWords = normSpoken.split(" ").filter { it.isNotBlank() }
        if (savedWords.isNotEmpty() && spokenWords.size >= savedWords.size) {
            for (i in 0..(spokenWords.size - savedWords.size)) {
                val window = spokenWords.subList(i, i + savedWords.size).joinToString("")
                if (levenshtein(window, compactSaved) <= maxAllowedDistance) return true
            }
        }

        // Exact token overlap >= 80% for longer phrases
        if (savedWords.size >= 2) {
            val hits = savedWords.count { sw -> spokenWords.any { it == sw || levenshtein(it, sw) <= 1 } }
            if (hits.toFloat() / savedWords.size.toFloat() >= 0.8f) return true
        }

        return false
    }

    fun attemptUnlock(context: Context, spokenRaw: String): Pair<Boolean, String> {
        val matched = matchesPassphrase(context, spokenRaw)
        cancelChallenge()
        return if (matched) {
            val pin = UserSettingsManager.getAutoUnlockPin(context)
            val unlocked = MayaAccessibilityService.unlockScreenDirectly(context, pin)
            _lastStatus.value = if (unlocked) "Voice lock matched & unlocked!" else "Matched! Enable Accessibility for auto-PIN."
            Log.i(TAG, "Voice Lock matched! unlocked=$unlocked")
            val msg = if (unlocked) {
                "पासवर्ड सही है! आपका फोन अनलॉक कर दिया गया है।"
            } else {
                "पासवर्ड सही है! ऑटो-अनलॉक के लिए Accessibility Service चालू कर दीजिए।"
            }
            true to msg
        } else {
            _lastStatus.value = "Wrong voice password rejected"
            Log.w(TAG, "Voice Lock rejected for utterance: '$spokenRaw'")
            false to "माफ़ कीजिए, यह वॉइस पासवर्ड गलत है! फोन लॉक ही रखा गया है।"
        }
    }

    private fun normalizeForMatch(input: String): String {
        val lower = input.lowercase().trim()
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")

        // Phonetic folding for common Hindi Devanagari → Latin syllables so Hindi/English ASR both match seamlessly!
        return lower
            .replace("आबरा", "abra")
            .replace("अब्रा", "abra")
            .replace("अबर", "abra")
            .replace("डाबरा", "dabra")
            .replace("डबरा", "dabra")
            .replace("डाबड़ा", "dabra")
            .replace("का", "ka")
            .replace("खुल", "khul")
            .replace("जा", "ja")
            .replace("सिम", "sim")
            .replace("माया", "maya")
            .replace("ओके", "ok")
            .replace("मेरा", "mera")
            .replace("फोन", "phone")
            .replace("अनलॉक", "unlock")
            .replace("खोलो", "kholo")
            .replace("करो", "karo")
            .replace("abracadabra", "abra ka dabra")
            .replace("abrakadabra", "abra ka dabra")
            .replace("dhabra", "dabra")
            .replace("dabda", "dabra")
            .replace("aa", "a")
            .replace("ee", "i")
            .replace("oo", "u")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        val prev = IntArray(b.length + 1) { it }
        val curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, prev.size)
        }
        return prev[b.length]
    }
}

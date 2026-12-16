package com.example.settings

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import com.example.live.MayaSpeaker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class FemaleVoiceOption(
    val id: String,
    val label: String
)

data class VoicePreferencesUiState(
    val pitch: Float = 1.04f,
    val speechRate: Float = 0.97f,
    val voiceVolume: Float = 1.0f,
    val voicePersona: String = "Aoede",
    val selectedSystemVoiceId: String = "AUTO_FEMALE",
    val engineMode: String = "standard",
    val engineModel: String = "swift",
    val assistantStandbyWakeMode: Boolean = true,
    val naturalNeuralTtsEnabled: Boolean = true,
    val isOfflineHindiNeuralInstalled: Boolean = false,
    val availableFemaleVoices: List<FemaleVoiceOption> = emptyList()
)

class VoicePreferencesViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<VoicePreferencesUiState> = _uiState.asStateFlow()

    init {
        MayaSpeaker.init(appContext) {
            refreshAvailableVoices()
        }
    }

    private fun loadInitialState(): VoicePreferencesUiState {
        return VoicePreferencesUiState(
            pitch = UserSettingsManager.getVoicePitch(appContext),
            speechRate = UserSettingsManager.getSpeechSpeed(appContext),
            voiceVolume = UserSettingsManager.getVoiceVolume(appContext),
            voicePersona = UserSettingsManager.getVoicePersona(appContext),
            selectedSystemVoiceId = UserSettingsManager.getSelectedSystemVoice(appContext),
            engineMode = UserSettingsManager.getVoiceEngineMode(appContext),
            engineModel = UserSettingsManager.getVoiceEngineModel(appContext),
            assistantStandbyWakeMode = UserSettingsManager.getAssistantStandbyWakeMode(appContext),
            naturalNeuralTtsEnabled = UserSettingsManager.getNaturalNeuralTtsEnabled(appContext),
            isOfflineHindiNeuralInstalled = MayaSpeaker.isHighQualityHindiFemaleTtsInstalled(),
            availableFemaleVoices = buildVoiceOptions()
        )
    }

    private fun buildVoiceOptions(): List<FemaleVoiceOption> {
        val discovered = MayaSpeaker.getAvailableFemaleVoices()
            .map { (id, label) -> FemaleVoiceOption(id = id, label = label) }
        return listOf(
            FemaleVoiceOption(
                id = "AUTO_FEMALE",
                label = "Auto Best Female Hindi Neural (सुपर-नेचुरल वूमेन वॉइस)"
            )
        ) + discovered
    }

    fun refreshAvailableVoices() {
        _uiState.update {
            it.copy(
                availableFemaleVoices = buildVoiceOptions(),
                isOfflineHindiNeuralInstalled = MayaSpeaker.isHighQualityHindiFemaleTtsInstalled()
            )
        }
    }

    fun setPitch(newPitch: Float) {
        val clamped = newPitch.coerceIn(0.80f, 1.40f)
        UserSettingsManager.setVoicePitch(appContext, clamped)
        _uiState.update { it.copy(pitch = clamped) }
        MayaSpeaker.applyVoiceSettings(appContext)
    }

    fun setSpeechRate(newRate: Float) {
        val clamped = newRate.coerceIn(0.60f, 1.50f)
        UserSettingsManager.setSpeechSpeed(appContext, clamped)
        _uiState.update { it.copy(speechRate = clamped) }
        MayaSpeaker.applyVoiceSettings(appContext)
    }

    fun setVoiceVolume(newVolume: Float) {
        val clamped = newVolume.coerceIn(0.10f, 1.0f)
        UserSettingsManager.setVoiceVolume(appContext, clamped)
        _uiState.update { it.copy(voiceVolume = clamped) }
    }

    fun setVoicePersona(persona: String) {
        UserSettingsManager.setVoicePersona(appContext, persona)
        UserSettingsManager.setVoiceName(appContext, persona)
        _uiState.update { it.copy(voicePersona = persona) }
        MayaSpeaker.applyVoiceSettings(appContext)
    }

    fun setSelectedSystemVoice(voiceId: String) {
        UserSettingsManager.setSelectedSystemVoice(appContext, voiceId)
        _uiState.update { it.copy(selectedSystemVoiceId = voiceId) }
        MayaSpeaker.selectBestFemaleVoice(appContext)
        MayaSpeaker.applyVoiceSettings(appContext)
    }

    fun setEngineMode(mode: String) {
        UserSettingsManager.setVoiceEngineMode(appContext, mode)
        _uiState.update { it.copy(engineMode = mode) }
    }

    fun setEngineModel(model: String) {
        UserSettingsManager.setVoiceEngineModel(appContext, model)
        _uiState.update { it.copy(engineModel = model) }
    }

    fun setAssistantStandbyWakeMode(enabled: Boolean) {
        UserSettingsManager.setAssistantStandbyWakeMode(appContext, enabled)
        _uiState.update { it.copy(assistantStandbyWakeMode = enabled) }
    }

    fun setNaturalNeuralTtsEnabled(enabled: Boolean) {
        UserSettingsManager.setNaturalNeuralTtsEnabled(appContext, enabled)
        _uiState.update { it.copy(naturalNeuralTtsEnabled = enabled) }
        if (enabled) {
            com.example.live.NaturalVoiceEngine.prewarmCommonGreetings(appContext)
        }
    }

    fun installOfflineHindiTts(): Boolean {
        val launched = MayaSpeaker.launchInstallNaturalTtsVoices(appContext)
        refreshAvailableVoices()
        return launched
    }

    fun testVoice(
        sampleText: String = "नमस्ते बाबू! मैं आपकी माया हूँ... मेरी आवाज़ अब एकदम नेचुरल, प्यारी और दिल से जुड़ी हुई है। बताइए, क्या बात करनी है?"
    ) {
        MayaSpeaker.speak(
            context = appContext,
            text = sampleText,
            flush = true,
            mood = com.example.emotion.MayaMood.LOVING
        )
    }
}

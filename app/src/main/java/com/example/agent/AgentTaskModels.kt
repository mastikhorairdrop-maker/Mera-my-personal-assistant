package com.example.agent

import com.example.accessibility.AgentAccessibilityBridge

enum class AgentStepStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED,
    AWAITING_CONFIRMATION
}

data class AgentStepItem(
    val id: Int,
    val title: String,
    val status: AgentStepStatus,
    val detail: String = ""
)

data class AgentTaskUiState(
    val isActive: Boolean = false,
    val isPaused: Boolean = false,
    val awaitingConfirmation: Boolean = false,
    val confirmationPrompt: String = "",
    val goal: String = "",
    val currentStepTitle: String = "",
    val currentStepNumber: Int = 0,
    val estimatedTotalSteps: Int = 0,
    val stepHistory: List<AgentStepItem> = emptyList(),
    val statusBadge: String = "IDLE",
    val finalSummary: String? = null
)

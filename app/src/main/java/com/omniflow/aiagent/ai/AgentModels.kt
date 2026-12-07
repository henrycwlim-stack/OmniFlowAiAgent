package com.omniflow.aiagent.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class AgentActionType {
    TAP,
    MULTI_TAP,
    SCROLL_DOWN,
    SCROLL_UP,
    SCROLL_LEFT,
    SCROLL_RIGHT,
    TYPE,
    REFRESH,
    BACK,
    WAIT,
    COMPLETE,
    ABORT
}

@Serializable
data class MultiTapConfig(
    val count: Int = 2,
    @SerialName("tap_duration_ms") val tapDurationMs: Long = 35L,
    @SerialName("interval_ms") val intervalMs: Long = 55L
)

@Serializable
data class AgentDecision(
    val reasoning: String,
    val action: AgentActionType,
    @SerialName("target_bounds") val targetBounds: List<Int>? = null,
    @SerialName("multi_tap_config") val multiTapConfig: MultiTapConfig? = null,
    @SerialName("input_text") val inputText: String? = null,
    @SerialName("wait_after_ms") val waitAfterMs: Long = 800L
)

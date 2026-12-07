package com.omniflow.aiagent.workflow

import kotlinx.serialization.Serializable
import java.time.DayOfWeek

@Serializable
enum class StepOperation {
    TAP_TARGET,
    MULTI_TAP_KEYWORD,
    TYPE_TEXT,
    SCROLL_ALL_THE_WAY,
    SCROLL_UNTIL_MATCH,
    PULL_TO_REFRESH,
    BACK
}

@Serializable
enum class ScrollAxis {
    VERTICAL_DOWN,
    VERTICAL_UP,
    HORIZONTAL_RIGHT,
    HORIZONTAL_LEFT
}

@Serializable
enum class DateRuleMode {
    STATIC_TEXT,
    ROLLING_DAYS_AHEAD,
    NEXT_WEEKDAY_MATCH
}

@Serializable
data class DynamicDateRule(
    val mode: DateRuleMode = DateRuleMode.ROLLING_DAYS_AHEAD,
    val daysAheadOffset: Int = 28,
    val allowedWeekdays: List<DayOfWeek> = emptyList(),
    val staticDateText: String? = null
)

@Serializable
data class DropTriggerConfig(
    val enabled: Boolean = false,
    val hour24: Int = 12,
    val minute: Int = 0,
    val second: Int = 0,
    val refreshAtDrop: Boolean = true,
    val burstRetryDurationMs: Long = 4000L
) {
    fun timeLabel(): String = "%02d:%02d:%02d".format(hour24, minute, second)
}

/** Status labels that disqualify an entry card (matched as whole words, case-insensitive). */
val DEFAULT_EXCLUDE_KEYWORDS = listOf("FULL", "Session full", "Fully booked", "BOOKED", "SOLD OUT")

@Serializable
data class TargetMatcher(
    val requiredKeywords: List<String> = emptyList(),
    val datePattern: String? = null,
    val alternativeDatePatterns: List<String> = emptyList(),
    val timePattern: String? = null,
    val buttonKeyword: String? = null,
    val excludeKeywords: List<String> = DEFAULT_EXCLUDE_KEYWORDS,
    /** View resource id captured while recording; used when the node has no usable text. */
    val viewIdHint: String? = null,
    /** Recorded on-screen bounds [l, t, r, b]; last-resort target when nothing else identifies the node. */
    val fallbackBounds: List<Int>? = null
) {
    fun describe(): String = buildList {
        if (requiredKeywords.isNotEmpty()) add("keywords=$requiredKeywords")
        datePattern?.let { add("date='$it'") }
        timePattern?.let { add("time='$it'") }
        buttonKeyword?.let { add("button='$it'") }
        viewIdHint?.let { add("id=$it") }
    }.joinToString(", ").ifEmpty { "no criteria" }
}

@Serializable
data class CompiledWorkflowStep(
    val stepIndex: Int,
    val label: String,
    val operation: StepOperation,
    val matcher: TargetMatcher = TargetMatcher(),
    val scrollAxis: ScrollAxis? = null,
    val inputText: String? = null,
    val multiTapCount: Int = 1,
    val tapDurationMs: Long = 30L,
    val tapIntervalMs: Long = 50L,
    val maxNetworkWaitMs: Long = 8000L,
    val expectedScreenKeyword: String? = null,
    val dateRule: DynamicDateRule? = null,
    val dropTrigger: DropTriggerConfig? = null,
    /** SCROLL_UNTIL_MATCH only: tap the matched entry once found (false = just bring it on screen). */
    val tapOnMatch: Boolean = true
)

@Serializable
data class StepReplayResult(
    val stepIndex: Int,
    val label: String,
    val passed: Boolean,
    val durationMs: Long,
    val attemptsUsed: Int,
    val matchedTextSnapshot: String? = null,
    val errorReason: String? = null
)

@Serializable
data class WorkflowReplayReport(
    val workflowName: String,
    val totalSteps: Int,
    val passedSteps: Int,
    val failedAtStep: Int?,
    val results: List<StepReplayResult>
)

/** What gets persisted to app-private storage (keywords and settings only; no UI trees or screenshots). */
@Serializable
data class SavedWorkflow(
    val targetPackage: String? = null,
    val steps: List<CompiledWorkflowStep> = emptyList()
)

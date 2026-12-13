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
    val fallbackBounds: List<Int>? = null,
    /**
     * Short weekday+day aliases ("Tue 5", "5 Tue") for date strips that do not show the month.
     * Only tried when none of the full date patterns match anywhere on screen.
     */
    val weakDatePatterns: List<String> = emptyList(),
    /**
     * Accept ANY result card in the main list that shows none of the exclude labels (e.g. not FULL/BOOKED).
     * Keywords / date / time, if set, still narrow which cards qualify.
     */
    val anyAvailable: Boolean = false
) {
    fun describe(): String = buildList {
        if (requiredKeywords.isNotEmpty()) add("keywords=$requiredKeywords")
        datePattern?.let { add("date='$it'") }
        timePattern?.let { add("time='$it'") }
        buttonKeyword?.let { add("button='$it'") }
        if (anyAvailable) add("any result not marked " +
            (excludeKeywords.filter { it == it.uppercase() }.ifEmpty { excludeKeywords }).joinToString("/"))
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
    val tapOnMatch: Boolean = true,
    /** What the recorder saw for this scroll (axis, items passed, tapped item). Informational + container hint. */
    val scrollInfo: ScrollRecordInfo? = null,
    /** If the tapped label was a date, its distance in days from the recording day (e.g. 28). */
    val recordedDateOffsetDays: Int? = null,
    /** The screen this step must start on (recorded, editable). Null = not checked. */
    val screenBefore: ScreenFingerprint? = null,
    /** Booking steps: how to read the app's reply after the tap (null = defaults). */
    val outcome: BookingOutcomeConfig? = null,
    /** Keep trying until found: refresh and re-check while nothing matches. */
    val watch: WatchConfig? = null,
    /** Type-text (search) steps: check the results really are the search results (null = on, defaults). */
    val searchCheck: SearchCheckConfig? = null
)

/** After a search: make sure the app showed the search results, not its default list. */
@Serializable
data class SearchCheckConfig(
    val enabled: Boolean = true,
    /** Texts a correct result list always shows (e.g. "Tomorrow" or an event name). Empty = automatic checks only. */
    val mustShow: List<String> = emptyList(),
    /** How many times to go back, reopen the page and search again (after one refresh in the same page). */
    val reopenTries: Int = 3
)

@Serializable
enum class WatchRefresh { PULL_DOWN, RERUN_SEARCH, REOPEN, NONE }

/** "Keep trying until found" for a list step (e.g. wait for a FULL event to free up). */
@Serializable
data class WatchConfig(
    val enabled: Boolean = true,
    /** Pause between checks (minimum 1 s; each refresh itself also takes ~0.5–1 s). */
    val intervalMs: Long = 10_000L,
    /** Give up after this long (measured from the first check in a run). */
    val maxDurationMs: Long = 30 * 60_000L,
    val refresh: WatchRefresh = WatchRefresh.PULL_DOWN
) {
    fun describe(): String = "keep trying every ${"%.0f".format(intervalMs / 1000.0)} s for up to ${maxDurationMs / 60_000} min (" +
        when (refresh) {
            WatchRefresh.PULL_DOWN -> "pull down to refresh"
            WatchRefresh.RERUN_SEARCH -> "re-run the search"
            WatchRefresh.REOPEN -> "go back and reopen the page"
            WatchRefresh.NONE -> "no refresh"
        } + ")"
}

/**
 * How Run All reads the app's reply after a booking tap. Texts are matched as whole words, any case,
 * in this order: not booked → retry → booked.
 */
@Serializable
data class BookingOutcomeConfig(
    val successTexts: List<String> = listOf("Booked", "Booking confirmed", "Successfully booked", "Booking successful", "You're in"),
    val failTexts: List<String> = listOf("This session is full", "Session full", "Fully booked", "Sold out", "No slots left", "No longer available"),
    val retryTexts: List<String> = listOf(
        "Try Again", "Something went wrong", "Network error", "No internet", "Connection error", "Connection lost",
        "Unable to connect", "Timed out", "Request failed", "Please try again"
    ),
    /** Immediate re-bookings allowed after a retry message. */
    val maxRetries: Int = 5,
    /** How long to wait for any reply after the tap before giving up (then it is not retried). */
    val replyTimeoutMs: Long = 10_000L
)

@Serializable
data class ScreenFingerprint(
    /** Activity/window class reported by the app (weak signal: single-activity apps reuse it). */
    val windowClass: String? = null,
    /** Distinctive, stable texts of that screen (titles, tab names, headers). About half must be visible. */
    val anchorTexts: List<String> = emptyList()
) {
    fun describe(): String = anchorTexts.joinToString(", ").ifEmpty { windowClass?.substringAfterLast('.') ?: "any" }
}

@Serializable
data class ScrollRecordInfo(
    val axis: ScrollAxis,
    val scrollEvents: Int = 0,
    /** 0-based adapter positions reported by the app (null when the app does not report them). */
    val startFirstVisible: Int? = null,
    val endFirstVisible: Int? = null,
    val endLastVisible: Int? = null,
    val itemCount: Int? = null,
    val tappedIndex: Int? = null,
    val tappedLabel: String? = null,
    val containerViewId: String? = null,
    val containerBounds: List<Int>? = null
) {
    val isHorizontal: Boolean get() = axis == ScrollAxis.HORIZONTAL_LEFT || axis == ScrollAxis.HORIZONTAL_RIGHT

    /** Items between the first item visible when scrolling began and the tapped (or last visible) item. */
    fun itemsScrolledPast(): Int? {
        val start = startFirstVisible ?: return null
        val end = tappedIndex ?: endFirstVisible ?: return null
        return kotlin.math.abs(end - start)
    }

    fun summary(): String = buildString {
        append(if (isHorizontal) "Horizontal" else "Vertical")
        append(" scroll ").append(axisArrow(axis))
        val passed = itemsScrolledPast()
        if (passed != null) {
            append(": passed $passed item${if (passed == 1) "" else "s"}")
            val from = startFirstVisible?.plus(1)
            val to = (tappedIndex ?: endFirstVisible)?.plus(1)
            if (from != null && to != null) {
                append(" (#$from → #$to")
                itemCount?.takeIf { it > 0 }?.let { append(" of $it") }
                append(")")
            }
        } else {
            append(": $scrollEvents scroll event${if (scrollEvents == 1) "" else "s"} (app does not report item positions)")
        }
        tappedLabel?.let { append(", then tapped '").append(it.take(40)).append("'") }
    }
}

fun axisArrow(axis: ScrollAxis): String = when (axis) {
    ScrollAxis.VERTICAL_DOWN -> "↓"
    ScrollAxis.VERTICAL_UP -> "↑"
    ScrollAxis.HORIZONTAL_RIGHT -> "→"
    ScrollAxis.HORIZONTAL_LEFT -> "←"
}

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

package com.omniflow.aiagent.workflow

import android.view.accessibility.AccessibilityEvent
import com.omniflow.aiagent.agent.RecordedStep
import kotlin.math.abs

object WorkflowCompiler {

    private val ACTION_LABELS = listOf("Book", "Reserve", "Buy", "Confirm", "Claim", "Submit")
    private val CLICKED = AccessibilityEvent.eventTypeToString(AccessibilityEvent.TYPE_VIEW_CLICKED)
    private val SCROLLED = AccessibilityEvent.eventTypeToString(AccessibilityEvent.TYPE_VIEW_SCROLLED)
    private val TEXT_CHANGED = AccessibilityEvent.eventTypeToString(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)

    fun isActionLabel(text: String): Boolean = ACTION_LABELS.any { TextMatch.containsToken(text, it) }

    fun compileFromRecording(rawSteps: List<RecordedStep>): List<CompiledWorkflowStep> {
        val compiled = mutableListOf<CompiledWorkflowStep>()

        for (raw in rawSteps) {
            when (raw.eventType) {
                SCROLLED -> {
                    val axis = axisFor(raw)
                    val last = compiled.lastOrNull()
                    // Consecutive scrolls along the same axis merge into one adaptive scroll step.
                    if (last?.operation == StepOperation.SCROLL_UNTIL_MATCH &&
                        last.matcher.requiredKeywords.isEmpty() && last.matcher.buttonKeyword == null &&
                        last.scrollAxis == axis
                    ) continue
                    compiled.add(
                        CompiledWorkflowStep(
                            stepIndex = 0,
                            label = "Scroll ${axis.name.lowercase().replace('_', ' ')} to target entry",
                            operation = StepOperation.SCROLL_UNTIL_MATCH,
                            scrollAxis = axis
                        )
                    )
                }

                TEXT_CHANGED -> {
                    val last = compiled.lastOrNull()
                    val value = raw.text.orEmpty()
                    if (last?.operation == StepOperation.TYPE_TEXT && last.matcher.viewIdHint == raw.viewId) {
                        // Incremental keystrokes in the same field collapse into the final value.
                        compiled[compiled.lastIndex] = last.copy(inputText = value, label = "Type '$value'")
                    } else {
                        compiled.add(
                            CompiledWorkflowStep(
                                stepIndex = 0,
                                label = "Type '$value'",
                                operation = StepOperation.TYPE_TEXT,
                                matcher = TargetMatcher(viewIdHint = raw.viewId, excludeKeywords = emptyList()),
                                inputText = value
                            )
                        )
                    }
                }

                CLICKED -> compileClick(raw, compiled)
            }
        }

        // A scroll that was never followed by a click has no target: replay it as "scroll to the end".
        val finalized = compiled.map { s ->
            if (s.operation == StepOperation.SCROLL_UNTIL_MATCH && s.matcher.requiredKeywords.isEmpty() &&
                s.matcher.buttonKeyword == null && s.matcher.datePattern == null && s.dateRule == null
            ) s.copy(operation = StepOperation.SCROLL_ALL_THE_WAY, label = "Scroll ${s.scrollAxis?.name?.lowercase()} to the end")
            else s
        }
        return finalized.mapIndexed { i, s -> s.copy(stepIndex = i) }
    }

    private fun compileClick(raw: RecordedStep, compiled: MutableList<CompiledWorkflowStep>) {
        val labelText = raw.text?.trim()?.takeIf { it.isNotEmpty() }
            ?: raw.contentDesc?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        val isActionBtn = labelText.isNotEmpty() && labelText.length <= 40 && isActionLabel(labelText)
        val recordedBounds = with(raw.bounds) { if (isEmpty) null else listOf(left, top, right, bottom) }
        val viewId = raw.viewId?.takeIf { it.isNotBlank() }

        val prev = compiled.lastOrNull()
        val prevIsOpenScroll = prev?.operation == StepOperation.SCROLL_UNTIL_MATCH &&
            prev.matcher.requiredKeywords.isEmpty() && prev.matcher.buttonKeyword == null

        if (prevIsOpenScroll && labelText.isNotEmpty()) {
            if (isActionBtn) {
                // Scroll until the button is visible (no tap), then fire the multi-tap as its own step.
                compiled[compiled.lastIndex] = prev!!.copy(
                    label = "Scroll until '$labelText' is visible",
                    matcher = TargetMatcher(buttonKeyword = labelText),
                    tapOnMatch = false
                )
                compiled.add(multiTapStep(labelText))
            } else {
                compiled[compiled.lastIndex] = prev!!.copy(
                    label = "Scroll until '$labelText' is visible & open",
                    matcher = TargetMatcher(requiredKeywords = listOf(labelText), viewIdHint = viewId)
                )
            }
            return
        }

        compiled.add(
            if (isActionBtn) multiTapStep(labelText)
            else CompiledWorkflowStep(
                stepIndex = 0,
                label = when {
                    labelText.isNotEmpty() -> "Tap '$labelText'"
                    viewId != null -> "Tap ${viewId.substringAfter('/')}"
                    else -> "Tap recorded position"
                },
                operation = StepOperation.TAP_TARGET,
                matcher = TargetMatcher(
                    requiredKeywords = listOfNotNull(labelText.takeIf { it.isNotEmpty() }),
                    viewIdHint = viewId,
                    fallbackBounds = recordedBounds
                )
            )
        )
    }

    private fun multiTapStep(label: String) = CompiledWorkflowStep(
        stepIndex = 0,
        label = "Multi-tap '$label' button",
        operation = StepOperation.MULTI_TAP_KEYWORD,
        matcher = TargetMatcher(buttonKeyword = label),
        multiTapCount = 5,
        tapDurationMs = 25L,
        tapIntervalMs = 45L
    )

    /** Uses the recorded scroll deltas (API 28+); apps that report none default to vertical-down. */
    private fun axisFor(raw: RecordedStep): ScrollAxis {
        val dx = raw.scrollDeltaX
        val dy = raw.scrollDeltaY
        return when {
            dx == 0 && dy == 0 -> ScrollAxis.VERTICAL_DOWN
            abs(dx) > abs(dy) -> if (dx > 0) ScrollAxis.HORIZONTAL_RIGHT else ScrollAxis.HORIZONTAL_LEFT
            else -> if (dy > 0) ScrollAxis.VERTICAL_DOWN else ScrollAxis.VERTICAL_UP
        }
    }

    fun createSampleTemplateWorkflow(): List<CompiledWorkflowStep> = listOf(
        CompiledWorkflowStep(
            stepIndex = 0,
            label = "Tap target section / tab",
            operation = StepOperation.TAP_TARGET,
            matcher = TargetMatcher(requiredKeywords = listOf("Events")),
            maxNetworkWaitMs = 6000L
        ),
        CompiledWorkflowStep(
            stepIndex = 1,
            label = "At 12:00 PM sharp, refresh & find rolling target date",
            operation = StepOperation.SCROLL_UNTIL_MATCH,
            scrollAxis = ScrollAxis.HORIZONTAL_RIGHT,
            dateRule = DynamicDateRule(mode = DateRuleMode.ROLLING_DAYS_AHEAD, daysAheadOffset = 28),
            dropTrigger = DropTriggerConfig(
                enabled = true, hour24 = 12, minute = 0, second = 0,
                refreshAtDrop = true, burstRetryDurationMs = 4000L
            )
        ),
        CompiledWorkflowStep(
            stepIndex = 2,
            label = "Scroll list for target keyword & open entry",
            operation = StepOperation.SCROLL_UNTIL_MATCH,
            scrollAxis = ScrollAxis.VERTICAL_DOWN,
            matcher = TargetMatcher(requiredKeywords = listOf("Session"))
        ),
        CompiledWorkflowStep(
            stepIndex = 3,
            label = "Locate action button & fire 5 sub-second taps",
            operation = StepOperation.MULTI_TAP_KEYWORD,
            matcher = TargetMatcher(buttonKeyword = "Book"),
            multiTapCount = 5,
            tapDurationMs = 25L,
            tapIntervalMs = 45L
        )
    )
}

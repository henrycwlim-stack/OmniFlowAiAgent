package com.omniflow.aiagent.workflow

import android.view.accessibility.AccessibilityEvent
import com.omniflow.aiagent.agent.RecordedStep
import java.time.LocalDate
import kotlin.math.abs

object WorkflowCompiler {

    private val ACTION_LABELS = listOf("Book", "Reserve", "Buy", "Confirm", "Claim", "Submit")
    private val CLICKED = AccessibilityEvent.eventTypeToString(AccessibilityEvent.TYPE_VIEW_CLICKED)
    private val SCROLLED = AccessibilityEvent.eventTypeToString(AccessibilityEvent.TYPE_VIEW_SCROLLED)
    private val TEXT_CHANGED = AccessibilityEvent.eventTypeToString(AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED)

    /** Event types produced by OmniFlow's own touch recorder (works for apps that never report clicks). */
    const val TOUCH_TAP = "TOUCH_TAP"
    const val TOUCH_SWIPE = "TOUCH_SWIPE"
    const val GLOBAL_BACK = "GLOBAL_BACK"

    fun isActionLabel(text: String): Boolean = ACTION_LABELS.any { TextMatch.containsToken(text, it) }

    /** Running aggregate of consecutive scroll events on the same axis. */
    private class ScrollRun(val stepPos: Int, val axisKind: Boolean /* horizontal? */, first: RecordedStep) {
        var events = 0
        var startFirst: Int? = first.fromIndex.takeIf { it >= 0 }
        var endFirst: Int? = null
        var endLast: Int? = null
        var itemCount: Int? = null
        var startOffset = if (axisKind) first.scrollX else first.scrollY
        var endOffset = startOffset
        var deltaSum = 0
        val containerViewId: String? = first.viewId
        val containerBounds: List<Int>? = with(first.bounds) { if (isEmpty) null else listOf(left, top, right, bottom) }

        fun add(e: RecordedStep) {
            events++
            if (startFirst == null && e.fromIndex >= 0) startFirst = e.fromIndex
            if (e.fromIndex >= 0) endFirst = e.fromIndex
            if (e.toIndex >= 0) endLast = e.toIndex
            if (e.itemCount > 0) itemCount = e.itemCount
            endOffset = if (axisKind) e.scrollX else e.scrollY
            deltaSum += if (axisKind) e.scrollDeltaX else e.scrollDeltaY
        }

        /** Forward = towards later items (right / down). Uses positions, then offsets, then deltas. */
        fun forward(): Boolean {
            val s = startFirst
            val e = endFirst
            return when {
                s != null && e != null && s != e -> e > s
                endOffset != startOffset -> endOffset > startOffset
                deltaSum != 0 -> deltaSum > 0
                else -> true
            }
        }

        fun axis(): ScrollAxis = when {
            axisKind && forward() -> ScrollAxis.HORIZONTAL_RIGHT
            axisKind -> ScrollAxis.HORIZONTAL_LEFT
            forward() -> ScrollAxis.VERTICAL_DOWN
            else -> ScrollAxis.VERTICAL_UP
        }

        fun info(tappedIndex: Int? = null, tappedLabel: String? = null) = ScrollRecordInfo(
            axis = axis(),
            scrollEvents = events,
            startFirstVisible = startFirst,
            endFirstVisible = endFirst,
            endLastVisible = endLast,
            itemCount = itemCount,
            tappedIndex = tappedIndex,
            tappedLabel = tappedLabel,
            containerViewId = containerViewId,
            containerBounds = containerBounds
        )
    }

    fun compileFromRecording(rawSteps: List<RecordedStep>, today: LocalDate = LocalDate.now()): List<CompiledWorkflowStep> {
        val compiled = mutableListOf<CompiledWorkflowStep>()
        // compiled index -> screen snapshot of the screen that step starts on
        val screens = HashMap<Int, RecordedStep>()
        var run: ScrollRun? = null

        fun closeRun() {
            val r = run ?: return
            val step = compiled[r.stepPos]
            compiled[r.stepPos] = step.copy(scrollAxis = r.axis(), scrollInfo = r.info(), label = scrollLabel(r.axis(), null))
            run = null
        }

        for (raw in rawSteps) {
            when (raw.eventType) {
                SCROLLED, TOUCH_SWIPE -> {
                    val horizontal = isHorizontal(raw)
                    val current = run
                    if (current != null && current.axisKind == horizontal && current.stepPos == compiled.lastIndex) {
                        current.add(raw)
                        continue
                    }
                    closeRun()
                    compiled.add(
                        CompiledWorkflowStep(
                            stepIndex = 0,
                            label = "Scroll",
                            operation = StepOperation.SCROLL_UNTIL_MATCH,
                            scrollAxis = if (horizontal) ScrollAxis.HORIZONTAL_RIGHT else ScrollAxis.VERTICAL_DOWN
                        )
                    )
                    run = ScrollRun(compiled.lastIndex, horizontal, raw).also { it.add(raw) }
                    if (raw.screenTexts.isNotEmpty() || raw.windowClass != null) screens[compiled.lastIndex] = raw
                }

                TEXT_CHANGED -> {
                    closeRun()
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
                        screens[compiled.lastIndex] = raw
                    }
                }

                GLOBAL_BACK -> {
                    closeRun()
                    compiled.add(CompiledWorkflowStep(0, "Back", StepOperation.BACK))
                    screens[compiled.lastIndex] = raw
                }

                CLICKED, TOUCH_TAP -> {
                    val r = run
                    run = null
                    val before = compiled.size
                    compileClick(raw, compiled, r, today)
                    // A new step created by this click starts on the screen the click happened on.
                    if (compiled.size > before) screens[compiled.lastIndex] = raw
                }
            }
        }
        closeRun()

        // Expected screen per step: keep the texts that distinguish that screen from the other recorded screens.
        val anchors = ScreenCheck.chooseDistinctAnchors(compiled.indices.map { screens[it]?.screenTexts.orEmpty() })
        compiled.indices.forEach { i ->
            val snap = screens[i] ?: return@forEach
            if (anchors[i].isNotEmpty() || snap.windowClass != null) {
                compiled[i] = compiled[i].copy(screenBefore = ScreenFingerprint(snap.windowClass, anchors[i]))
            }
        }

        // A scroll that was never followed by a click has no target: replay it as "scroll to the end".
        return compiled.map { s ->
            if (s.operation == StepOperation.SCROLL_UNTIL_MATCH && s.matcher.requiredKeywords.isEmpty() &&
                s.matcher.buttonKeyword == null && s.matcher.datePattern == null && s.dateRule == null
            ) s.copy(operation = StepOperation.SCROLL_ALL_THE_WAY, label = "Scroll ${axisArrow(s.scrollAxis ?: ScrollAxis.VERTICAL_DOWN)} to the end")
            else s
        }.mapIndexed { i, s -> s.copy(stepIndex = i) }
    }

    private fun compileClick(
        raw: RecordedStep,
        compiled: MutableList<CompiledWorkflowStep>,
        scrollRun: ScrollRun?,
        today: LocalDate
    ) {
        val labelText = raw.text?.trim()?.takeIf { it.isNotEmpty() }
            ?: raw.contentDesc?.trim()?.takeIf { it.isNotEmpty() }
            ?: ""
        val isActionBtn = labelText.isNotEmpty() && labelText.length <= 40 && isActionLabel(labelText)
        val recordedBounds = with(raw.bounds) { if (isEmpty) null else listOf(left, top, right, bottom) }
        val viewId = raw.viewId?.takeIf { it.isNotBlank() }
        val dateOffset = labelText.takeIf { it.isNotEmpty() }?.let { DateRuleResolver.inferOffsetDays(it, today) }

        // Close a pending scroll by attaching this click as its target.
        if (scrollRun != null && labelText.isNotEmpty()) {
            val tappedIndex = if (scrollRun.axisKind) raw.itemColumnIndex.takeIf { it >= 0 } ?: raw.itemRowIndex.takeIf { it >= 0 }
            else raw.itemRowIndex.takeIf { it >= 0 } ?: raw.itemColumnIndex.takeIf { it >= 0 }
            val info = scrollRun.info(tappedIndex, labelText)
            val prev = compiled[scrollRun.stepPos]
            if (isActionBtn) {
                // Scroll until the button is visible (no tap), then fire the multi-tap as its own step.
                compiled[scrollRun.stepPos] = prev.copy(
                    label = "Scroll ${axisArrow(info.axis)} until '$labelText' is visible",
                    matcher = TargetMatcher(buttonKeyword = labelText),
                    scrollAxis = info.axis,
                    scrollInfo = info,
                    tapOnMatch = false
                )
                compiled.add(multiTapStep(labelText))
            } else {
                compiled[scrollRun.stepPos] = prev.copy(
                    label = scrollLabel(info.axis, labelText),
                    matcher = TargetMatcher(requiredKeywords = listOf(labelText), viewIdHint = viewId, timePattern = raw.timeText),
                    scrollAxis = info.axis,
                    scrollInfo = info,
                    recordedDateOffsetDays = dateOffset
                )
            }
            return
        }
        if (scrollRun != null) {
            // Unlabelled click after a scroll: keep the scroll as "scroll to end" with what was recorded.
            compiled[scrollRun.stepPos] = compiled[scrollRun.stepPos].copy(scrollAxis = scrollRun.axis(), scrollInfo = scrollRun.info())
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
                    timePattern = raw.timeText,
                    viewIdHint = viewId,
                    fallbackBounds = recordedBounds
                ),
                recordedDateOffsetDays = dateOffset
            )
        )
    }

    private fun scrollLabel(axis: ScrollAxis, target: String?): String {
        val dir = when (axis) {
            ScrollAxis.HORIZONTAL_RIGHT -> "right →"
            ScrollAxis.HORIZONTAL_LEFT -> "left ←"
            ScrollAxis.VERTICAL_DOWN -> "down ↓"
            ScrollAxis.VERTICAL_UP -> "up ↑"
        }
        return if (target == null) "Scroll $dir" else "Scroll $dir to '$target' & tap"
    }

    /**
     * Horizontal vs vertical, best evidence first: scroll deltas, list shape (1 row x N columns),
     * which offset can scroll, then container shape (a wide strip is horizontal).
     */
    private fun isHorizontal(raw: RecordedStep): Boolean {
        val dx = raw.scrollDeltaX
        val dy = raw.scrollDeltaY
        return when {
            dx != 0 || dy != 0 -> abs(dx) > abs(dy)
            raw.collectionRows == 1 && raw.collectionCols > 1 -> true
            raw.collectionCols == 1 && raw.collectionRows > 1 -> false
            raw.maxScrollX > 0 && raw.maxScrollY <= 0 -> true
            raw.maxScrollY > 0 && raw.maxScrollX <= 0 -> false
            !raw.bounds.isEmpty -> raw.bounds.width() >= raw.bounds.height() * 2.5f
            else -> false
        }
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

    fun newStep(operation: StepOperation): CompiledWorkflowStep = when (operation) {
        StepOperation.MULTI_TAP_KEYWORD -> multiTapStep("Book")
        StepOperation.SCROLL_UNTIL_MATCH, StepOperation.SCROLL_ALL_THE_WAY ->
            CompiledWorkflowStep(0, "New scroll step", operation, scrollAxis = ScrollAxis.VERTICAL_DOWN)
        StepOperation.TYPE_TEXT -> CompiledWorkflowStep(0, "New type step", operation, matcher = TargetMatcher(excludeKeywords = emptyList()))
        else -> CompiledWorkflowStep(0, "New ${operation.name.lowercase().replace('_', ' ')} step", operation)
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

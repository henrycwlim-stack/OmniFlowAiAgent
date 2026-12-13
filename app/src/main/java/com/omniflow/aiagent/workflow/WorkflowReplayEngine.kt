package com.omniflow.aiagent.workflow

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.omniflow.aiagent.agent.AgentActionExecutor
import com.omniflow.aiagent.agent.UiAutomationService
import com.omniflow.aiagent.ai.AgentActionType
import com.omniflow.aiagent.ai.GeminiJudgeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

class WorkflowReplayEngine(
    private val service: UiAutomationService,
    /** Optional AI fallback for failed deterministic steps; set when the user provides a Gemini key. */
    @Volatile var aiJudge: GeminiJudgeClient? = null,
    private val onProgress: (String) -> Unit
) {
    private val aiExecutor by lazy { AgentActionExecutor(service) }

    private companion object {
        /** No screen change for this long = settled. */
        const val QUIET_MS = 120L
    }

    /** Recorded scroll container of the step being executed (prefer the same strip/list when replaying). */
    private var containerHint: ScrollRecordInfo? = null

    /**
     * @param settleTimeoutOverrideMs replaces each step's maxNetworkWaitMs (used for short burst retries at drop time).
     */
    suspend fun replayAndValidate(
        workflowName: String,
        steps: List<CompiledWorkflowStep>,
        dryRunMultiTap: Boolean = false,
        allowAiRecovery: Boolean = true,
        settleTimeoutOverrideMs: Long? = null,
        /** Booking steps: their reply is read by the booking check instead of "After this step, expect". */
        skipAssertion: Boolean = false
    ): WorkflowReplayReport {
        val results = mutableListOf<StepReplayResult>()
        var failedStepIndex: Int? = null

        for (step in steps) {
            val stepStart = System.currentTimeMillis()
            val settleMs = settleTimeoutOverrideMs ?: step.maxNetworkWaitMs
            onProgress("Replaying Step ${step.stepIndex + 1}: ${step.label}")

            // Steps with a target wait for that target themselves (act the moment it appears); others settle first.
            val waitsForTarget = step.operation == StepOperation.TAP_TARGET ||
                step.operation == StepOperation.MULTI_TAP_KEYWORD || step.operation == StepOperation.SCROLL_UNTIL_MATCH
            if (!waitsForTarget && !waitForNetworkStable(settleMs)) {
                results.add(
                    StepReplayResult(
                        stepIndex = step.stepIndex,
                        label = step.label,
                        passed = false,
                        durationMs = System.currentTimeMillis() - stepStart,
                        attemptsUsed = 1,
                        errorReason = "NETWORK_TIMEOUT: spinner still visible or UI still changing after ${settleMs}ms"
                    )
                )
                failedStepIndex = step.stepIndex
                break
            }

            var outcome = executeStep(step, dryRunMultiTap, settleMs)

            if (!outcome.passed && allowAiRecovery && !dryRunMultiTap && aiJudge != null) {
                onProgress("Step ${step.stepIndex + 1} failed (${outcome.errorReason}). Consulting AI Judge...")
                if (attemptAiRecovery(step, outcome.errorReason)) {
                    waitForNetworkStable(step.maxNetworkWaitMs)
                    outcome = executeStep(step, dryRunMultiTap, settleMs)
                }
            }

            if (outcome.passed && !dryRunMultiTap && !skipAssertion && !step.expectedScreenKeyword.isNullOrBlank()) {
                if (!awaitScreenText(step.expectedScreenKeyword, step.maxNetworkWaitMs)) {
                    outcome = outcome.copy(
                        passed = false,
                        errorReason = "ASSERTION_FAILED: '${step.expectedScreenKeyword}' not on screen after action"
                    )
                }
            }

            results.add(outcome.copy(durationMs = System.currentTimeMillis() - stepStart))
            if (!outcome.passed) {
                failedStepIndex = step.stepIndex
                break
            }
        }

        return WorkflowReplayReport(
            workflowName = workflowName,
            totalSteps = steps.size,
            passedSteps = results.count { it.passed },
            failedAtStep = failedStepIndex,
            results = results
        )
    }

    /** Public settle wait (spinners gone + layout unchanged), used by Run All recovery. */
    suspend fun waitForSettle(timeoutMs: Long): Boolean = waitForNetworkStable(timeoutMs)

    /**
     * Waits until the screen has settled AND matches [expected], up to [timeoutMs].
     * @return true when matched (or when there is nothing to check).
     */
    suspend fun waitForScreen(expected: ScreenFingerprint?, timeoutMs: Long): Boolean {
        if (expected == null) return true // the step itself waits for its target
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (isOnScreen(expected)) return true
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return false
            service.awaitUiChange(minOf(remaining, 400L)) // re-check on the next screen change
        }
    }

    /** Target app texts right now; OCR is added when the app exposes almost no text. */
    suspend fun screenTextsForChecks(): List<String> {
        val tree = service.currentScreenTexts()
        if (tree.size >= 3 || !service.ocrAvailable) return tree
        return tree + service.ocrScreen().map { it.text }
    }

    suspend fun readBooking(cfg: BookingOutcomeConfig, extraSuccess: List<String>): Pair<BookingResult, String?> =
        BookingCheck.classify(screenTextsForChecks(), cfg, extraSuccess)

    /** Polls the screen after a booking tap until the app replies (booked / not booked / retry) or [cfg] times out. */
    suspend fun awaitBooking(cfg: BookingOutcomeConfig, extraSuccess: List<String>): Pair<BookingResult, String?> {
        var deadline = System.currentTimeMillis() + cfg.replyTimeoutMs
        while (true) {
            deadline += com.omniflow.aiagent.agent.PauseGate.await() // paused time doesn't count as "no reply"
            val r = readBooking(cfg, extraSuccess)
            if (r.first != BookingResult.NONE) return r
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return r
            service.awaitUiChange(minOf(remaining, 300L)) // re-read as soon as the app updates the screen
        }
    }

    fun isOnScreen(expected: ScreenFingerprint): Boolean =
        ScreenCheck.matches(expected, service.currentScreenTexts(), service.currentWindowClass)

    fun missingOnScreen(expected: ScreenFingerprint): List<String> =
        ScreenCheck.missing(expected, service.currentScreenTexts())

    /** One AI-chosen recovery action (Run All, last resort). */
    suspend fun aiRecover(step: CompiledWorkflowStep, reason: String?): Boolean = attemptAiRecovery(step, reason)

    /**
     * Watch-mode refresh of a results list: back to the top of the list (pull-to-refresh only works there),
     * then pull down inside the list and wait for it to update.
     */
    suspend fun refreshResultsByPull(hint: ScrollRecordInfo?) {
        val size = service.screenSize()
        containerHint = hint
        for (i in 0 until 15) {
            val r = scrollOnce(ScrollAxis.VERTICAL_UP, size.x, size.y)
            if (r == ScrollResult.AT_END) break
            service.awaitQuiet(if (r == ScrollResult.SWIPED) 120L else 60L, 600L)
            if (r == ScrollResult.SWIPED && i >= 4) break // gesture-only lists: a few swipes reach the top
        }
        val c = findScrollContainer(ScrollAxis.VERTICAL_DOWN, size.x, size.y)
        service.dispatcher.swipeAwait(c.exactCenterX(), c.top + c.height() * 0.12f, c.exactCenterX(), c.top + c.height() * 0.62f, 350L)
        service.awaitUiChange(1500L)
        waitForNetworkStable(4000L)
    }

    // ---------------- search results check ----------------

    /** Texts in editable fields (the search box) of the target app. */
    fun searchBoxTexts(): List<String> {
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30) return
            if (n.isEditable) n.text?.toString()?.takeIf { it.isNotBlank() }?.let { out.add(it) }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(service.targetRoot(), 0)
        return out
    }

    /** The result list's texts right now (search box text left out). */
    suspend fun searchResultTexts(query: String): List<String> =
        SearchCheck.resultTexts(screenTextsForChecks(), searchBoxTexts(), query)

    /** After submitting a search: wait (max [maxMs]) for the list to change from [before], then for it to settle. */
    suspend fun awaitSearchResults(query: String, before: List<String>?, maxMs: Long = 3000L) {
        val deadline = System.currentTimeMillis() + maxMs
        if (before != null) {
            while (System.currentTimeMillis() < deadline) {
                if (searchResultTexts(query).toSet() != before.toSet()) break
                service.awaitUiChange(minOf(300L, deadline - System.currentTimeMillis()).coerceAtLeast(1L))
            }
        }
        waitForNetworkStable((deadline - System.currentTimeMillis()).coerceAtLeast(800L))
        service.awaitQuiet(250L, 1200L) // search lists often fill in a moment later
    }

    /** Taps the first visible button whose label is one of [labels] (whole word). @return true if one was tapped. */
    suspend fun tapButtonIfPresent(labels: List<String>): Boolean {
        val height = service.screenSize().y
        for (label in labels) {
            val m = SemanticMatcher.findBestMatch(service.targetRoot(), TargetMatcher(buttonKeyword = label, excludeKeywords = emptyList()), height)
                ?: continue
            return service.dispatcher.tapAwait(m.actionTargetBounds)
        }
        return false
    }

    /** Immediate pull-to-refresh with no settle wait (used at the exact drop instant). */
    suspend fun pullToRefreshNow(): Boolean {
        val size = service.screenSize()
        return service.dispatcher.pullToRefreshAwait(size.x, size.y)
    }

    private suspend fun executeStep(step: CompiledWorkflowStep, dryRunMultiTap: Boolean, waitMs: Long = step.maxNetworkWaitMs): StepReplayResult {
        val size = service.screenSize()
        val width = size.x
        val height = size.y
        fun result(passed: Boolean, attempts: Int = 1, snapshot: String? = null, error: String? = null) =
            StepReplayResult(step.stepIndex, step.label, passed, 0L, attempts, snapshot, error)

        containerHint = step.scrollInfo
        return when (step.operation) {
            StepOperation.SCROLL_ALL_THE_WAY -> {
                val axis = step.scrollAxis ?: ScrollAxis.VERTICAL_DOWN
                val (swipes, reached) = scrollToBoundary(axis, width, height, step.scrollInfo)
                result(
                    passed = true,
                    attempts = swipes,
                    snapshot = if (reached) "Reached $axis boundary after $swipes swipes"
                    else "Stopped after $swipes swipes (boundary not confirmed)"
                )
            }

            StepOperation.SCROLL_UNTIL_MATCH -> {
                val axis = step.scrollAxis ?: ScrollAxis.VERTICAL_DOWN
                val (match, attempts) = scrollUntilEntryFound(step.matcher, axis, width, height, step.scrollInfo, waitMs)
                when {
                    match == null -> result(
                        false, attempts,
                        error = "ENTRY_NOT_FOUND: reached the end after $attempts swipes without a card matching ${step.matcher.describe()}"
                    )
                    !step.tapOnMatch -> result(true, attempts, "Visible: ${match.combinedCardText.take(140)}")
                    else -> {
                        val target = onScreen(match.actionTargetBounds, width, height)
                            ?: return result(false, attempts, error = "TARGET_NOT_VISIBLE: matched entry is off-screen")
                        val tapped = service.dispatcher.tapAwait(target)
                        result(tapped, attempts, match.combinedCardText.take(140), if (tapped) null else "TARGET_NOT_VISIBLE: tap gesture was rejected")
                    }
                }
            }

            StepOperation.TAP_TARGET, StepOperation.MULTI_TAP_KEYWORD -> {
                // Wait for the target itself (the previous tap may still be loading this screen); act as soon as it is steady.
                val match = awaitTarget(step.matcher, height, waitMs)
                val targetBounds = match?.actionTargetBounds ?: fallbackBounds(step)
                    ?: return result(false, error = "TARGET_NOT_VISIBLE: could not find ${step.matcher.describe()}")
                val target = onScreen(targetBounds, width, height)
                    ?: return result(false, error = "TARGET_NOT_VISIBLE: target is off-screen")

                val isMulti = step.operation == StepOperation.MULTI_TAP_KEYWORD
                val via = if (match == null) " (recorded position)" else ""
                if (isMulti && dryRunMultiTap) {
                    return result(true, snapshot = "DRY-RUN: would fire ${step.multiTapCount} taps at ${target.toShortString()}$via -> ${match?.combinedCardText?.take(100).orEmpty()}")
                }
                val ok = if (isMulti) {
                    service.dispatcher.multiTapAwait(target, step.multiTapCount, step.tapDurationMs, step.tapIntervalMs)
                } else {
                    service.dispatcher.tapAwait(target)
                }
                result(
                    passed = ok,
                    snapshot = "Tapped${if (isMulti) " x${step.multiTapCount}" else ""}$via -> ${match?.combinedCardText?.take(100).orEmpty()}",
                    error = if (ok) null else "TARGET_NOT_VISIBLE: tap gesture was rejected"
                )
            }

            StepOperation.TYPE_TEXT -> {
                val edit = findEditTarget(step.matcher, height)
                    ?: return result(false, error = "EDIT_TEXT_NOT_FOUND: no editable field for ${step.matcher.describe()}")
                if (!edit.isFocused) {
                    if (!edit.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        service.dispatcher.tapAwait(Rect().also { edit.getBoundsInScreen(it) })
                    }
                    service.awaitUiChange(250L)
                    edit.refresh()
                }
                val typed = service.dispatcher.typeTextIntoNode(edit, step.inputText.orEmpty())
                result(typed, error = if (typed) null else "EDIT_TEXT_NOT_FOUND: field rejected ACTION_SET_TEXT")
            }

            StepOperation.PULL_TO_REFRESH -> result(service.dispatcher.pullToRefreshAwait(width, height))

            StepOperation.BACK -> result(service.dispatcher.navigateBack())
        }
    }

    // ---------------- settle / scroll ----------------

    /**
     * Settled = no loading spinner and the app has sent no screen change for 120 ms (event-driven, typically
     * 120–250 ms). Screens that never stop animating (countdowns, banners) fall back to comparing two layout
     * snapshots 150 ms apart with digits ignored.
     */
    private suspend fun waitForNetworkStable(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(150L)
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return false
            if (service.awaitQuiet(QUIET_MS, minOf(remaining, 400L)) && !service.screenSignature().first) return true
            val (busy1, sig1) = service.screenSignature()
            delay(150L)
            val (busy2, sig2) = service.screenSignature()
            if (!busy1 && !busy2 && sig1 != 0 && sig1 == sig2) return true
            if (busy2) service.awaitUiChange(minOf(deadline - System.currentTimeMillis(), 200L).coerceAtLeast(1L))
        }
    }

    /**
     * Polls for the step's target, re-checking on every screen change, and returns it once its position is steady
     * (nothing moved for 80 ms, or the same position twice). Null after [timeoutMs].
     */
    private suspend fun awaitTarget(matcher: TargetMatcher, height: Int, timeoutMs: Long): MatchCandidate? {
        val deadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(100L)
        var last: Rect? = null
        while (true) {
            val m = locate(matcher, height)
            if (m != null) {
                if (m.actionTargetBounds == last || service.msSinceUiChange() >= 80L) return m
                last = m.actionTargetBounds
                service.awaitQuiet(80L, 300L)
                continue
            }
            last = null
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return null
            service.awaitUiChange(minOf(remaining, 300L))
        }
    }

    /** Waits until [text] is visible in the target app (re-checked on each screen change). */
    private suspend fun awaitScreenText(text: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (service.currentScreenTexts().any { it.contains(text, ignoreCase = true) }) return true
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) return false
            service.awaitUiChange(minOf(remaining, 400L))
        }
    }

    /**
     * One page of scrolling. Prefers the list's own scroll action (instant, exactly one page, never skips items);
     * falls back to a quick swipe for lists that do not offer it.
     * @return SCROLLED, AT_END (the list reported it cannot scroll further) or SWIPED (gesture; end unknown)
     */
    private enum class ScrollResult { SCROLLED, AT_END, SWIPED }

    private suspend fun scrollOnce(axis: ScrollAxis, width: Int, height: Int): ScrollResult {
        val node = findScrollContainerNode(axis, width, height)
        val forward = axis == ScrollAxis.VERTICAL_DOWN || axis == ScrollAxis.HORIZONTAL_RIGHT
        val action = if (forward) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
        if (node != null) {
            if (node.actionList.any { it.id == action.id }) {
                return if (node.performAction(action.id)) ScrollResult.SCROLLED else ScrollResult.AT_END
            }
            // Offered no action in this direction although others exist: already at that end.
            val other = if (forward) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD
            else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
            if (node.actionList.any { it.id == other.id }) return ScrollResult.AT_END
        }
        performDirectionalSwipe(axis, width, height)
        return ScrollResult.SWIPED
    }

    /** @return (scrolls performed, boundary reached) */
    private suspend fun scrollToBoundary(
        axis: ScrollAxis, width: Int, height: Int, hint: ScrollRecordInfo?, maxScrolls: Int = 40
    ): Pair<Int, Boolean> {
        containerHint = hint
        var previous = scrollSignature(axis, width, height)
        for (i in 1..maxScrolls) {
            when (scrollOnce(axis, width, height)) {
                ScrollResult.AT_END -> return (i - 1) to true
                ScrollResult.SCROLLED -> service.awaitQuiet(60L, 500L)
                ScrollResult.SWIPED -> {
                    service.awaitQuiet(QUIET_MS, 1200L) // let the fling stop
                    val current = scrollSignature(axis, width, height)
                    if (current == previous) return i to true
                    previous = current
                }
            }
        }
        return maxScrolls to false
    }

    private suspend fun scrollUntilEntryFound(
        matcher: TargetMatcher,
        axis: ScrollAxis,
        width: Int,
        height: Int,
        hint: ScrollRecordInfo?,
        waitMs: Long,
        maxScrolls: Int = 40
    ): Pair<MatchCandidate?, Int> {
        containerHint = hint
        // The screen may still be arriving from the previous tap: give it a short moment, not a full settle.
        service.awaitQuiet(100L, minOf(waitMs, 700L))
        locate(matcher, height)?.let { return it to 0 }

        var previous = scrollSignature(axis, width, height)
        for (attempt in 1..maxScrolls) {
            val r = scrollOnce(axis, width, height)
            if (r == ScrollResult.AT_END) {
                // A list that is still loading more items may report its end briefly: one short wait, one more look.
                service.awaitUiChange(250L)
                return locate(matcher, height) to attempt
            }
            service.awaitQuiet(if (r == ScrollResult.SCROLLED) 70L else QUIET_MS, if (r == ScrollResult.SCROLLED) 600L else 1200L)
            locate(matcher, height)?.let { return it to attempt }
            if (r == ScrollResult.SWIPED) {
                val current = scrollSignature(axis, width, height)
                if (current == previous) return null to attempt // boundary: nothing moved
                previous = current
            }
        }
        return null to maxScrolls
    }

    /** Gesture fallback: a quick swipe inside the container (300 ms keeps the fling short so items are not skipped). */
    private suspend fun performDirectionalSwipe(axis: ScrollAxis, width: Int, height: Int) {
        val c = findScrollContainer(axis, width, height)
        val d = service.dispatcher
        when (axis) {
            ScrollAxis.VERTICAL_DOWN ->
                d.swipeAwait(c.exactCenterX(), c.top + c.height() * 0.75f, c.exactCenterX(), c.top + c.height() * 0.30f, 300L)
            ScrollAxis.VERTICAL_UP ->
                d.swipeAwait(c.exactCenterX(), c.top + c.height() * 0.30f, c.exactCenterX(), c.top + c.height() * 0.75f, 300L)
            ScrollAxis.HORIZONTAL_RIGHT ->
                d.swipeAwait(c.left + c.width() * 0.80f, c.exactCenterY(), c.left + c.width() * 0.20f, c.exactCenterY(), 280L)
            ScrollAxis.HORIZONTAL_LEFT ->
                d.swipeAwait(c.left + c.width() * 0.20f, c.exactCenterY(), c.left + c.width() * 0.80f, c.exactCenterY(), 280L)
        }
    }

    private fun findScrollContainer(axis: ScrollAxis, width: Int, height: Int): Rect =
        findScrollContainerPair(axis, width, height)?.second ?: if (axis == ScrollAxis.HORIZONTAL_LEFT || axis == ScrollAxis.HORIZONTAL_RIGHT) {
            Rect(0, (height * 0.17f).toInt(), width, (height * 0.27f).toInt())
        } else {
            Rect(0, (height * 0.10f).toInt(), width, (height * 0.90f).toInt())
        }

    private fun findScrollContainerNode(axis: ScrollAxis, width: Int, height: Int): AccessibilityNodeInfo? =
        findScrollContainerPair(axis, width, height)?.first

    private fun findScrollContainerPair(axis: ScrollAxis, width: Int, height: Int): Pair<AccessibilityNodeInfo, Rect>? {
        val scrollables = mutableListOf<Pair<AccessibilityNodeInfo, Rect>>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30 || !n.isVisibleToUser) return
            if (n.isScrollable) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.intersect(0, 0, width, height) && r.width() > 50 && r.height() > 30) scrollables.add(n to r)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(service.targetRoot(), 0)

        val horizontal = axis == ScrollAxis.HORIZONTAL_LEFT || axis == ScrollAxis.HORIZONTAL_RIGHT

        // 1) The container recorded for this step: same view id, else the one covering the recorded centre.
        containerHint?.let { hint ->
            hint.containerViewId?.takeIf { it.isNotBlank() }?.let { id ->
                scrollables.firstOrNull { it.first.viewIdResourceName == id }?.let { return it }
            }
            hint.containerBounds?.takeIf { it.size == 4 }?.let { b ->
                val cx = (b[0] + b[2]) / 2
                val cy = (b[1] + b[3]) / 2
                scrollables.filter { it.second.contains(cx, cy) }
                    .minByOrNull { it.second.width().toLong() * it.second.height() }
                    ?.let { return it }
            }
        }

        // 2) Heuristic: widest horizontal strip, or largest vertical list.
        val pick = if (horizontal) {
            scrollables.filter { (_, r) -> r.width() >= r.height() * 1.5f }
                .maxWithOrNull(compareBy<Pair<AccessibilityNodeInfo, Rect>> { it.first.childCount }.thenBy { it.second.width() })
        } else {
            scrollables.filter { (_, r) -> r.height() >= r.width() * 0.5f }
                .maxByOrNull { it.second.width().toLong() * it.second.height() }
        }
        return pick
    }

    /** Content signature of the scroll container (falls back to the whole screen). */
    private fun scrollSignature(axis: ScrollAxis, width: Int, height: Int): Int {
        val container = findScrollContainer(axis, width, height)
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30 || !n.isVisibleToUser) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (Rect.intersects(r, container)) {
                sb.append(n.text).append('|').append(n.contentDescription).append('|').append(r.flattenToString()).append(';')
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(service.targetRoot(), 0)
        return sb.toString().hashCode()
    }

    // ---------------- helpers ----------------

    /**
     * Finds the target in the accessibility tree; on screens that expose almost no text (Android 11+), falls back
     * to OCR of a screenshot.
     */
    private suspend fun locate(matcher: TargetMatcher, height: Int): MatchCandidate? {
        SemanticMatcher.findBestMatch(service.targetRoot(), matcher, height)?.let { return it }
        if (!service.ocrAvailable || !service.isTextPoorScreen()) return null
        val boxes = service.ocrScreen()
        val dates = (listOfNotNull(matcher.datePattern) + matcher.alternativeDatePatterns + matcher.weakDatePatterns).distinct()
        val hit = OcrMatch.find(
            boxes, matcher.requiredKeywords, dates, matcher.timePattern?.let { TimeAliases.expand(it) }.orEmpty(),
            matcher.buttonKeyword, matcher.excludeKeywords
        ) ?: return null
        val r = Rect(hit.left, hit.top, hit.right, hit.bottom)
        return MatchCandidate(r, r, "OCR: ${hit.text}")
    }

    private fun fallbackBounds(step: CompiledWorkflowStep): Rect? {
        val m = step.matcher
        // Only steps with no usable text/id fall back to the recorded coordinates.
        if (m.requiredKeywords.isNotEmpty() || !m.buttonKeyword.isNullOrBlank() || m.datePattern != null) return null
        val b = m.fallbackBounds?.takeIf { it.size == 4 } ?: return null
        return Rect(b[0], b[1], b[2], b[3]).takeIf { !it.isEmpty }
    }

    private fun onScreen(bounds: Rect, width: Int, height: Int): Rect? {
        val r = Rect(bounds)
        return if (r.intersect(0, 0, width, height) && !r.isEmpty) r else null
    }

    private fun findEditTarget(matcher: TargetMatcher, screenHeight: Int): AccessibilityNodeInfo? {
        val root = service.targetRoot() ?: return null
        val editables = mutableListOf<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 30) return
            if (n.isEditable && n.isVisibleToUser) editables.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        if (editables.isEmpty()) return null

        matcher.viewIdHint?.let { id -> editables.firstOrNull { it.viewIdResourceName == id }?.let { return it } }
        editables.firstOrNull { it.isFocused }?.let { return it }
        if (matcher.requiredKeywords.isNotEmpty()) {
            SemanticMatcher.findBestMatch(root, matcher, screenHeight)?.let { m ->
                editables.firstOrNull { e ->
                    val r = Rect().also { e.getBoundsInScreen(it) }
                    Rect.intersects(r, m.cardBounds)
                }?.let { return it }
            }
        }
        return editables.first()
    }

    private suspend fun attemptAiRecovery(failedStep: CompiledWorkflowStep, error: String?): Boolean {
        val judge = aiJudge ?: return false
        return try {
            val decision = judge.decideNextAction(
                userGoal = "Recover so this workflow step can run: '${failedStep.label}' " +
                    "(operation=${failedStep.operation}, target=${failedStep.matcher.describe()}). " +
                    "Failure: $error. Bring the target onto the screen; do NOT perform the step's final action yourself.",
                learnedTraceSummary = "Deterministic replay step failed.",
                currentScreenJson = service.dumpScreenTreeJson(),
                recentHistory = emptyList()
            )
            onProgress("AI recovery: ${decision.action} — ${decision.reasoning}")
            if (decision.action == AgentActionType.ABORT || decision.action == AgentActionType.COMPLETE) return false
            val ok = aiExecutor.execute(decision)
            delay(decision.waitAfterMs.coerceIn(150L, 3000L))
            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onProgress("AI recovery failed: ${e.message}")
            false
        }
    }
}

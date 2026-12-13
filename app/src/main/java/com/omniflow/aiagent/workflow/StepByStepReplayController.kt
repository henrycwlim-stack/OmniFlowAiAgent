package com.omniflow.aiagent.workflow

import com.omniflow.aiagent.agent.PauseGate
import com.omniflow.aiagent.agent.UiAutomationService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class DebuggerState {
    IDLE,
    READY_FOR_STEP,
    WAITING_FOR_DROP_TIME,
    RUNNING_STEP,
    STEP_FAILED,
    WORKFLOW_COMPLETE
}

data class ReplaySessionState(
    val steps: List<CompiledWorkflowStep> = emptyList(),
    val currentIndex: Int = 0,
    val status: DebuggerState = DebuggerState.IDLE,
    val statusMessage: String = "Load a recorded workflow to begin.",
    val resolvedDatePreview: String = "",
    val lastStepResult: StepReplayResult? = null,
    /** True while Run All is executing (including its recoveries). */
    val runAllActive: Boolean = false,
    /** Paused by the user (the run waits; the user can use the target app). */
    val paused: Boolean = false,
    /** Recent run / recovery events, newest last ("22:10:04 Step 2: wrong screen, pressing Back"). */
    val log: List<String> = emptyList()
) {
    val isBusy: Boolean get() = runAllActive || status == DebuggerState.RUNNING_STEP || status == DebuggerState.WAITING_FOR_DROP_TIME
}

class StepByStepReplayController(
    private val service: UiAutomationService,
    private val replayEngine: WorkflowReplayEngine
) {
    companion object {
        /** How long before the drop instant the overlay stops intercepting touches. */
        private const val PASS_THROUGH_LEAD_MS = 1500L
        /** Settle budget per burst attempt, so several attempts fit inside burstRetryDurationMs. */
        private const val BURST_SETTLE_MS = 1200L
        private const val BURST_RETRY_GAP_MS = 100L

        // ---- Run All recovery budgets ----
        /** Recoveries allowed for one step before giving up. Each attempt escalates (wait → Back → restart). */
        const val MAX_RECOVERIES_PER_STEP = 3
        /** Recoveries allowed in one whole run. */
        const val MAX_RECOVERIES_PER_RUN = 8
        /** App restarts allowed in one run. */
        const val MAX_RESTARTS_PER_RUN = 2
        /** Hard time limit for one Run All, excluding time spent waiting for a drop time. */
        const val MAX_RUN_ACTIVE_MS = 10 * 60_000L
        const val RECOVERY_WAIT_MS = 10_000L

        // ---- Error messages on screen ----
        /** Texts that mean "the app hit an error" (whole words, any case); a step's booking-retry texts are added. */
        val DEFAULT_ERROR_TEXTS = listOf(
            "Try Again", "Please try again", "Something went wrong", "Network error", "No internet", "No connection",
            "Connection error", "Connection lost", "Unable to connect", "Unable to load", "Failed to load", "Timed out",
            "Request failed", "Server error", "Service unavailable"
        )
        /** Buttons that make the app reload (tapped first), then buttons that just close an error pop-up. */
        val RELOAD_BUTTONS = listOf("Try Again", "Retry", "Reload", "Refresh")
        val CLOSE_BUTTONS = listOf("OK", "Close", "Dismiss")
        const val ERROR_REFRESH_MS = 1000L
        const val ERROR_MAX_WAIT_MS = 2 * 60_000L
        const val ERROR_STEP_RETRIES = 5
        private const val LOG_LINES = 40
    }

    private data class StepOutcome(val result: StepReplayResult, val attempts: Int, val dropFired: Boolean, val waitedMs: Long = 0L)

    private enum class BookingEnd { BOOKED, STOPPED, LOST }

    /** When the current run first started watching (shared by all watch attempts of one run). */
    private var watchStartedAt: Long? = null
    private var lostRaces = 0

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var activeJob: Job? = null

    private val _state = MutableStateFlow(ReplaySessionState())
    val state: StateFlow<ReplaySessionState> = _state.asStateFlow()

    /** When true (and a Gemini key is configured), failed live steps get one AI recovery attempt. */
    @Volatile
    var aiFallbackEnabled: Boolean = false

    fun loadWorkflowForStepReplay(compiledSteps: List<CompiledWorkflowStep>) {
        cancelActive()
        val steps = compiledSteps.mapIndexed { i, s -> s.copy(stepIndex = i) }
        _state.value = ReplaySessionState(
            steps = steps,
            currentIndex = 0,
            status = if (steps.isEmpty()) DebuggerState.IDLE else DebuggerState.READY_FOR_STEP,
            statusMessage = if (steps.isEmpty()) "No steps recorded." else "Ready at Step 1/${steps.size}. Review or amend before executing.",
            resolvedDatePreview = steps.firstOrNull()?.let { buildDatePreview(it) }.orEmpty()
        )
    }

    fun amendStep(index: Int, amended: CompiledWorkflowStep) {
        if (_state.value.isBusy) return
        _state.update { st ->
            if (index !in st.steps.indices) return@update st
            val list = st.steps.toMutableList()
            list[index] = amended.copy(stepIndex = index)
            st.copy(
                steps = list,
                status = DebuggerState.READY_FOR_STEP,
                statusMessage = "Amended Step ${index + 1}. Tap 'Run Step' or 'Dry-Run' to test.",
                resolvedDatePreview = buildDatePreview(list[index]),
                lastStepResult = null
            )
        }
    }

    /** Inserts [step] at [index] (0..size) and makes it the current step. */
    fun insertStep(index: Int, step: CompiledWorkflowStep) {
        if (_state.value.isBusy) return
        _state.update { st ->
            val at = index.coerceIn(0, st.steps.size)
            val list = st.steps.toMutableList().apply { add(at, step) }.mapIndexed { i, s -> s.copy(stepIndex = i) }
            st.copy(
                steps = list,
                currentIndex = at,
                status = DebuggerState.READY_FOR_STEP,
                statusMessage = "Inserted Step ${at + 1}/${list.size}. Dry-Run it to check.",
                resolvedDatePreview = buildDatePreview(list[at]),
                lastStepResult = null
            )
        }
    }

    fun deleteStep(index: Int) {
        if (_state.value.isBusy) return
        _state.update { st ->
            if (index !in st.steps.indices) return@update st
            val reindexed = st.steps.toMutableList().apply { removeAt(index) }
                .mapIndexed { i, s -> s.copy(stepIndex = i) }
            val nextIdx = index.coerceAtMost((reindexed.size - 1).coerceAtLeast(0))
            st.copy(
                steps = reindexed,
                currentIndex = nextIdx,
                status = if (reindexed.isEmpty()) DebuggerState.IDLE else DebuggerState.READY_FOR_STEP,
                statusMessage = if (reindexed.isEmpty()) "All steps removed."
                else "Removed step. Now at Step ${nextIdx + 1}/${reindexed.size}.",
                resolvedDatePreview = reindexed.getOrNull(nextIdx)?.let { buildDatePreview(it) }.orEmpty(),
                lastStepResult = null
            )
        }
    }

    fun skipCurrentStep() = moveTo(_state.value.currentIndex + 1, "Skipped")

    fun previousStep() = moveTo(_state.value.currentIndex - 1, "Moved back")

    private fun moveTo(target: Int, verb: String) {
        if (_state.value.isBusy) return
        _state.update { st ->
            when {
                st.steps.isEmpty() -> st
                target >= st.steps.size -> st.copy(status = DebuggerState.WORKFLOW_COMPLETE, statusMessage = "Workflow complete.")
                else -> {
                    val idx = target.coerceAtLeast(0)
                    st.copy(
                        currentIndex = idx,
                        status = DebuggerState.READY_FOR_STEP,
                        statusMessage = "$verb to Step ${idx + 1}/${st.steps.size}.",
                        resolvedDatePreview = buildDatePreview(st.steps[idx]),
                        lastStepResult = null
                    )
                }
            }
        }
    }

    /** Holds the run before its next tap/scroll so the user can use the app. */
    fun pause() {
        if (!_state.value.isBusy || PauseGate.isPaused) return
        PauseGate.pause()
        log("Paused by you at Step ${_state.value.currentIndex + 1}. Use the app freely, then tap Resume.")
        _state.update { it.copy(paused = true) }
        service.notifyRunProgress("Paused at step ${_state.value.currentIndex + 1}: tap Resume on the floating bar")
    }

    /** Continues a paused run; the current step looks for its target again (and the screen is re-checked). */
    fun resume() {
        if (!PauseGate.isPaused) return
        val d = PauseGate.resume()
        watchStartedAt = watchStartedAt?.plus(d) // paused time doesn't use up "keep trying" time
        log("Resumed after ${d / 1000} s: checking the screen again")
        _state.update { it.copy(paused = false) }
        service.notifyRunProgress("Resumed at step ${_state.value.currentIndex + 1}")
    }

    fun togglePause() { if (PauseGate.isPaused) resume() else pause() }

    // ---- unattended-run guards: screen on + keep the target app in front ----
    private var guardJob: Job? = null

    private fun startRunGuards() {
        service.holdScreenOn(true)
        guardJob?.cancel()
        guardJob = scope.launch {
            var away = 0
            while (isActive) {
                delay(1000L)
                if (PauseGate.isPaused || !_state.value.runAllActive) { away = 0; continue }
                val top = service.foregroundAppPackage()
                val target = service.targetPackage
                if (top == null || target == null || top == target) { away = if (away < 0) away + 1 else 0; continue }
                if (++away >= 2) { // away for ~2 s and not paused
                    log("The app left the screen ($top is in front): bringing it back")
                    service.bringTargetToFront()
                    away = -3 // give it ~3 s to come back before trying again
                }
            }
        }
    }

    private fun stopRunGuards() {
        guardJob?.cancel()
        guardJob = null
        service.holdScreenOn(false)
    }

    private fun clearPause() {
        PauseGate.resume()
        _state.update { if (it.paused) it.copy(paused = false) else it }
    }

    /** Cancels a running step or a pending drop countdown. */
    fun stop() {
        if (!_state.value.isBusy) return
        cancelActive()
        service.clearRunNotification()
        _state.update {
            it.copy(status = DebuggerState.READY_FOR_STEP, runAllActive = false,
                statusMessage = "Stopped. Still at Step ${it.currentIndex + 1}/${it.steps.size}.")
        }
    }

    fun shutdown() {
        cancelActive()
        scope.cancel()
    }

    private fun cancelActive() {
        clearPause()
        stopRunGuards()
        activeJob?.cancel()
        activeJob = null
        service.setOverlayPassThrough(false)
    }

    fun runCurrentStep(dryRunActionButton: Boolean = false) {
        if (activeJob?.isActive == true) return // ignore double taps while running / counting down
        val index = _state.value.currentIndex
        val step = _state.value.steps.getOrNull(index) ?: return

        activeJob = scope.launch {
            try {
                watchStartedAt = null
                val outcome = performStepWatched(index, step, dryRunActionButton, skipDropWait = false)
                if (outcome == null) {
                    _state.update {
                        it.copy(status = DebuggerState.STEP_FAILED, statusMessage = "Blocked: ${buildDatePreview(step)} is not an allowed weekday.")
                    }
                    return@launch
                }
                finishSingleStep(index, outcome, dryRunActionButton)
                if (!dryRunActionButton && outcome.result.passed && isCommitStep(step)) {
                    val (res, text) = replayEngine.awaitBooking(bookingConfig(step), listOfNotNull(step.expectedScreenKeyword))
                    _state.update { it.copy(statusMessage = "Booking reply: ${describeBooking(res, text)}") }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(status = DebuggerState.STEP_FAILED, statusMessage = "Step ${index + 1} crashed: ${e.message}") }
            } finally {
                withContext(NonCancellable) { service.setOverlayPassThrough(false) }
            }
        }
    }

    private fun finishSingleStep(index: Int, outcome: StepOutcome, dryRun: Boolean) {
        val result = outcome.result
        _state.update { st ->
            val total = st.steps.size
            when {
                !result.passed -> st.copy(
                    status = DebuggerState.STEP_FAILED,
                    statusMessage = "Step ${index + 1} failed${if (outcome.attempts > 1) " after ${outcome.attempts} attempts" else ""}: ${result.errorReason}. Amend & Retry.",
                    lastStepResult = result
                )
                dryRun -> st.copy(
                    status = DebuggerState.READY_FOR_STEP,
                    statusMessage = "Dry-run OK for Step ${index + 1}: ${result.matchedTextSnapshot.orEmpty().take(120)}",
                    lastStepResult = result
                )
                index + 1 >= total -> st.copy(
                    status = DebuggerState.WORKFLOW_COMPLETE,
                    statusMessage = "All $total steps passed!",
                    lastStepResult = result
                )
                else -> st.copy(
                    currentIndex = index + 1,
                    status = DebuggerState.READY_FOR_STEP,
                    statusMessage = "Step ${index + 1} passed. Paused at Step ${index + 2}/$total.",
                    resolvedDatePreview = buildDatePreview(st.steps[index + 1]),
                    lastStepResult = result
                )
            }
        }
    }

    /**
     * Executes one step: date rule, optional drop-time wait (skipped when [skipDropWait], e.g. a retry after the
     * drop already fired), immediate refresh, then the burst retry loop.
     * @return null when the rolling date falls on a blocked weekday.
     */
    private fun errorTextsFor(step: CompiledWorkflowStep): List<String> =
        ((step.outcome?.retryTexts ?: emptyList()) + DEFAULT_ERROR_TEXTS).distinct()

    /** The on-screen text that contains an error message, or null. */
    private suspend fun visibleError(step: CompiledWorkflowStep): String? {
        val terms = errorTextsFor(step)
        return replayEngine.screenTextsForChecks().firstOrNull { t ->
            val tt = TextMatch.spaces(t)
            terms.any { TextMatch.containsToken(tt, it) }
        }
    }

    /**
     * While an error message is on screen: every second tap the app's Try Again / Retry (or close the pop-up), else
     * pull down to refresh, until the message is gone (max 2 min). @return true when the screen is clear.
     */
    private suspend fun waitOutErrors(index: Int, step: CompiledWorkflowStep): Boolean {
        var err = visibleError(step) ?: return true
        log("Step ${index + 1}: error on screen ('${err.take(60)}'), refreshing every ${ERROR_REFRESH_MS / 1000} s until it clears")
        val deadline = System.currentTimeMillis() + ERROR_MAX_WAIT_MS
        var n = 0
        var deadlineAt = deadline
        while (true) {
            deadlineAt += PauseGate.await()
            if (System.currentTimeMillis() >= deadlineAt) return false
            n++
            _state.update { it.copy(status = DebuggerState.RUNNING_STEP, statusMessage = "Step ${index + 1}: error on screen ('${err.take(40)}') · refresh #$n") }
            val t0 = System.currentTimeMillis()
            if (!replayEngine.tapButtonIfPresent(RELOAD_BUTTONS) && !replayEngine.tapButtonIfPresent(CLOSE_BUTTONS)) {
                replayEngine.refreshResultsByPull(null)
            }
            delay((ERROR_REFRESH_MS - (System.currentTimeMillis() - t0)).coerceAtLeast(150L))
            err = visibleError(step) ?: run {
                log("Step ${index + 1}: error cleared after $n refresh${if (n == 1) "" else "es"}, trying the step again")
                return true
            }
        }
    }

    /**
     * Runs a step, guarded against error messages: waits them out before the step, and if the step fails while an
     * error is showing, waits it out and tries the same step again (up to 5 times).
     */
    private suspend fun performStep(
        index: Int, step: CompiledWorkflowStep, dryRun: Boolean, skipDropWait: Boolean, settleOverrideMs: Long? = null
    ): StepOutcome? {
        if (dryRun) return performStepCore(index, step, dryRun, skipDropWait, settleOverrideMs)
        if (step.operation == StepOperation.TYPE_TEXT && step.searchCheck?.enabled != false && !inSearchCheck) {
            return performSearchStep(index, step, settleOverrideMs)
        }
        var last: StepOutcome? = null
        var dropFired = false
        for (attempt in 0 until ERROR_STEP_RETRIES) {
            if (!waitOutErrors(index, step)) {
                val r = StepReplayResult(index, step.label, false, 0L, attempt + 1, null,
                    "ERROR_ON_SCREEN: an error message stayed on screen for ${ERROR_MAX_WAIT_MS / 60_000} min")
                return StepOutcome(r, attempt + 1, dropFired)
            }
            val out = performStepCore(index, step, dryRun, skipDropWait || dropFired, settleOverrideMs) ?: return null
            dropFired = dropFired || out.dropFired
            last = out.copy(dropFired = dropFired)
            if (out.result.passed || visibleError(step) == null) return last
            log("Step ${index + 1} failed with an error on screen; trying again when it clears")
        }
        return last
    }

    // ===================================================================================
    // Search steps: make sure the app shows the search results, not its default list
    // ===================================================================================

    private var inSearchCheck = false

    /** Result texts before typing, if the box doesn't already hold the query (then the list is the default one). */
    private suspend fun defaultListBefore(query: String): List<String>? {
        val box = replayEngine.searchBoxTexts().joinToString(" ")
        if (TextMatch.spaces(box).equals(TextMatch.spaces(query), ignoreCase = true)) return null
        return replayEngine.searchResultTexts(query)
    }

    private suspend fun typeAndRead(index: Int, step: CompiledWorkflowStep, settleOverrideMs: Long?): Pair<StepOutcome?, Pair<SearchCheck.Verdict, String?>> {
        val query = step.inputText.orEmpty()
        val before = defaultListBefore(query)
        val out = performStep(index, step, dryRun = false, skipDropWait = true, settleOverrideMs = settleOverrideMs)
        if (out == null || !out.result.passed) return out to (SearchCheck.Verdict.OK to null)
        replayEngine.awaitSearchResults(query, before)
        val v = SearchCheck.verdict(query, before, replayEngine.searchResultTexts(query), step.searchCheck?.mustShow ?: emptyList())
        return out to v
    }

    /**
     * Types the search, then checks the list. If the app kept its default list: clear and search again in the same
     * page once; if still wrong, go back to the previous page, reopen this page and search again (up to 3 times).
     */
    private suspend fun performSearchStep(index: Int, step: CompiledWorkflowStep, settleOverrideMs: Long?): StepOutcome? {
        val query = step.inputText.orEmpty()
        val cfg = step.searchCheck ?: SearchCheckConfig()
        inSearchCheck = true
        try {
            var (out, v) = typeAndRead(index, step, settleOverrideMs)
            if (out == null || !out.result.passed || v.first != SearchCheck.Verdict.WRONG_LIST) return out

            // 1) Refresh the search once in the same page: clear the box, then search again.
            log("Step ${index + 1}: search '$query' shows the wrong list (${v.second}); searching again on this page")
            _state.update { it.copy(statusMessage = "Step ${index + 1}: search showed the default list, searching again") }
            performStep(index, step.copy(inputText = ""), dryRun = false, skipDropWait = true)
            service.awaitQuiet(200L, 1500L)
            typeAndRead(index, step, settleOverrideMs).let { out = it.first; v = it.second }
            if (out == null || !out!!.result.passed || v.first != SearchCheck.Verdict.WRONG_LIST) return out.also { logSearchOk(index, v) }

            // 2) Back to the previous page, open this page again, search again.
            val steps = _state.value.steps
            val opener = (index - 1 downTo 0).firstOrNull { steps[it].operation != StepOperation.TYPE_TEXT }
            for (n in 1..cfg.reopenTries.coerceIn(1, 10)) {
                if (opener == null) break
                log("Step ${index + 1}: still the wrong list (${v.second}); back, reopen the page (Step ${opener + 1}) and search again ($n/${cfg.reopenTries})")
                _state.update { it.copy(statusMessage = "Step ${index + 1}: reopening the page to redo the search ($n/${cfg.reopenTries})") }
                leavePage(steps[opener], step)
                val reopened = performStep(opener, steps[opener].copy(watch = null), dryRun = false, skipDropWait = true, settleOverrideMs = 3000L)
                if (reopened?.result?.passed != true) continue
                step.screenBefore?.let { replayEngine.waitForScreen(it, 5000L) }
                typeAndRead(index, step, settleOverrideMs).let { out = it.first; v = it.second }
                if (out == null) return null
                if (out!!.result.passed && v.first != SearchCheck.Verdict.WRONG_LIST) return out.also { logSearchOk(index, v) }
            }
            val r = StepReplayResult(index, step.label, false, 0L, 1, null,
                "SEARCH_NOT_APPLIED: the app kept showing the wrong list for '$query' (${v.second})")
            return StepOutcome(r, 1, false)
        } finally {
            inSearchCheck = false
        }
    }

    private fun logSearchOk(index: Int, v: Pair<SearchCheck.Verdict, String?>) {
        if (v.first != SearchCheck.Verdict.WRONG_LIST) log("Step ${index + 1}: search results are showing now")
    }

    /** Back until the page that opens this one is showing (max 3 Backs; once if neither screen is known). */
    private suspend fun leavePage(opener: CompiledWorkflowStep, search: CompiledWorkflowStep) {
        for (i in 0 until 3) {
            val target = opener.screenBefore
            if (target != null && replayEngine.isOnScreen(target)) return
            if (target == null && i > 0) {
                val here = search.screenBefore
                if (here == null || !replayEngine.isOnScreen(here)) return
            }
            service.dispatcher.navigateBack()
            service.awaitQuiet(150L, 1500L)
            replayEngine.waitForSettle(2000L)
        }
    }

    private suspend fun performStepCore(
        index: Int, step: CompiledWorkflowStep, dryRun: Boolean, skipDropWait: Boolean, settleOverrideMs: Long? = null
    ): StepOutcome? {
        PauseGate.await()
        val skipAssertion = isCommitStep(step) // booking replies are read by the booking check
        val resolvedStep = applyDynamicDateRule(step) ?: return null

        val drop = resolvedStep.dropTrigger?.takeIf { it.enabled }
        var dropFired = false
        if (drop != null) {
            if (!skipDropWait) {
                _state.update {
                    it.copy(status = DebuggerState.WAITING_FOR_DROP_TIME, statusMessage = "Waiting for ${drop.timeLabel()} sharp...")
                }
                var passThroughOn = false
                DropClockSynchronizer.awaitExactDropTime(drop) { remMs ->
                    if (!passThroughOn && remMs <= PASS_THROUGH_LEAD_MS) {
                        service.setOverlayPassThrough(true) // no extra latency on the first tap at the drop instant
                        passThroughOn = true
                    }
                    _state.update { it.copy(statusMessage = "Drop at ${drop.timeLabel()} in ${formatRemaining(remMs)} · ${buildDatePreview(step)}") }
                }
                service.setOverlayPassThrough(true)
            }
            dropFired = true
            if (drop.refreshAtDrop) replayEngine.pullToRefreshNow() // fire immediately, no settle wait
        }

        _state.update {
            it.copy(
                status = DebuggerState.RUNNING_STEP,
                statusMessage = "${if (dryRun) "Dry-running" else "Executing"} Step ${index + 1}: ${resolvedStep.label}"
            )
        }

        val burstDeadline = if (drop != null) System.currentTimeMillis() + drop.burstRetryDurationMs else 0L
        var attempt = 0
        var result: StepReplayResult
        try {
            while (true) {
                attempt++
                val report = replayEngine.replayAndValidate(
                    workflowName = "Step",
                    steps = listOf(resolvedStep),
                    dryRunMultiTap = dryRun,
                    allowAiRecovery = aiFallbackEnabled && !dryRun && drop == null && !_state.value.runAllActive && step.watch?.enabled != true,
                    settleTimeoutOverrideMs = if (drop != null) BURST_SETTLE_MS else settleOverrideMs,
                    skipAssertion = skipAssertion
                )
                result = report.results.first()
                if (result.passed || !currentCoroutineIsActive() || System.currentTimeMillis() + BURST_RETRY_GAP_MS >= burstDeadline) break
                _state.update { it.copy(statusMessage = "Burst retry #$attempt: ${result.errorReason}") }
                delay(BURST_RETRY_GAP_MS)
            }
        } finally {
            if (drop != null) service.setOverlayPassThrough(false)
        }
        return StepOutcome(result, attempt, dropFired)
    }

    // ===================================================================================
    // Keep trying until found (watch)
    // ===================================================================================

    private fun isNotFound(r: StepReplayResult): Boolean =
        r.errorReason?.let { it.startsWith("ENTRY_NOT_FOUND") || it.startsWith("TARGET_NOT_VISIBLE") } == true

    /**
     * Runs a step; if it has "Keep trying until found" and nothing matched, refreshes the list every interval
     * (pull down / re-run the search / nothing) and checks again until something matches or the time limit passes.
     */
    private suspend fun performStepWatched(index: Int, step: CompiledWorkflowStep, dryRun: Boolean, skipDropWait: Boolean): StepOutcome? {
        val w = step.watch?.takeIf { it.enabled }
        // Booking step watching its own page: "This session is full" on screen = nothing to book yet (fail fast,
        // without waiting for a button that is not there).
        suspend fun pageSaysFull(): Boolean = w != null && !dryRun && isCommitStep(step) &&
            replayEngine.readBooking(bookingConfig(step), emptyList()).first == BookingResult.NOT_BOOKED
        fun notFoundResult(text: String) = StepReplayResult(index, step.label, false, 0L, 1, null, "TARGET_NOT_VISIBLE: $text")

        var outcome = if (pageSaysFull()) StepOutcome(notFoundResult("the page says the session is full"), 1, false)
        else performStep(index, step, dryRun, skipDropWait) ?: return null
        if (w == null) return outcome
        if (outcome.result.passed || !isNotFound(outcome.result)) return outcome

        val start = watchStartedAt ?: System.currentTimeMillis().also { watchStartedAt = it }
        val interval = w.intervalMs.coerceAtLeast(1000L)
        var checks = 1
        var waited = 0L
        while (true) {
            if (System.currentTimeMillis() - (watchStartedAt ?: start) >= w.maxDurationMs) {
                val r = outcome.result.copy(errorReason = "NOTHING_AVAILABLE: kept trying for ${w.maxDurationMs / 60_000} min " +
                    "($checks checks) and nothing became available (${outcome.result.errorReason?.substringBefore(':')})")
                return outcome.copy(result = r, waitedMs = waited)
            }
            val t0 = System.currentTimeMillis()
            if (checks == 1) log("Step ${index + 1}: nothing available yet, watching (${w.describe()})")
            service.notifyRunProgress("Watching '${step.label}': check $checks found nothing, next in ${interval / 1000} s")
            var left = interval
            while (left > 0) {
                _state.update {
                    it.copy(status = DebuggerState.RUNNING_STEP,
                        statusMessage = "Watching Step ${index + 1} · check $checks: nothing available · next check in ${(left + 999) / 1000} s")
                }
                val chunk = minOf(1000L, left)
                delay(chunk)
                left -= chunk
                PauseGate.await() // Resume moves the watch start forward by the paused time
            }
            when (w.refresh) {
                WatchRefresh.PULL_DOWN -> replayEngine.refreshResultsByPull(step.scrollInfo)
                WatchRefresh.RERUN_SEARCH -> if (!rerunSearch(index)) replayEngine.refreshResultsByPull(step.scrollInfo)
                WatchRefresh.REOPEN -> reopenPage(index)
                WatchRefresh.NONE -> Unit
            }
            waited += System.currentTimeMillis() - t0
            checks++
            // Short wait per check: the refresh already waited for the page, so do not sit 8 s on a missing button.
            outcome = if (pageSaysFull()) StepOutcome(notFoundResult("the page says the session is full"), 1, false)
            else performStep(index, step, dryRun, skipDropWait = true, settleOverrideMs = 1500L) ?: return null
            if (outcome.result.passed || !isNotFound(outcome.result)) {
                if (outcome.result.passed) log("Step ${index + 1}: found on check $checks")
                return outcome.copy(waitedMs = waited)
            }
        }
    }

    /** Back, then re-run the step that opened this page (e.g. tap the event again): forces the page to reload. */
    private suspend fun reopenPage(index: Int) {
        val steps = _state.value.steps
        val opener = (index - 1 downTo 0).firstOrNull { steps[it].operation != StepOperation.TYPE_TEXT } ?: return
        service.dispatcher.navigateBack()
        service.awaitQuiet(100L, 1500L)
        val s = steps[opener]
        performStep(opener, s.copy(watch = null), dryRun = false, skipDropWait = true, settleOverrideMs = 3000L)
    }

    /** Re-runs the nearest earlier "Type text" step (the search), which also submits it. */
    private suspend fun rerunSearch(index: Int): Boolean {
        val steps = _state.value.steps
        val t = (index - 1 downTo 0).firstOrNull { steps[it].operation == StepOperation.TYPE_TEXT } ?: return false
        val r = performStep(t, steps[t], dryRun = false, skipDropWait = true)
        return r?.result?.passed == true
    }

    /**
     * Step a lost booking returns to: the booking step itself if it watches its own page, else the nearest earlier
     * watching step (the results list).
     */
    private fun watchStepBefore(i: Int): Int? {
        val steps = _state.value.steps
        return (i downTo 0).firstOrNull { steps[it].watch?.enabled == true }
    }

    /**
     * After "Session full" on a booking: if an earlier step watches the results and its time limit has not passed,
     * go back to that list (Back until its screen shows) and return its index; otherwise null.
     */
    private suspend fun backToWatch(i: Int, reason: String?): Int? {
        val w = watchStepBefore(i) ?: return null
        val step = _state.value.steps[w]
        val limit = step.watch?.maxDurationMs ?: 0L
        val started = watchStartedAt ?: System.currentTimeMillis()
        if (System.currentTimeMillis() - started >= limit || ++lostRaces > 30) return null
        if (w == i) {
            // Watching this very page: stay here (close a pop-up with Back only if the page itself is gone).
            log("Place taken ('${reason.orEmpty()}'): staying on this page, still watching")
            val fp = step.screenBefore
            if (fp != null && !replayEngine.isOnScreen(fp)) { service.dispatcher.navigateBack(); service.awaitQuiet(100L, 1500L) }
            return w
        }
        log("Place taken ('${reason.orEmpty()}'): back to the results (Step ${w + 1}), still watching")
        repeat(4) {
            val fp = step.screenBefore
            if (fp != null && replayEngine.isOnScreen(fp)) return w
            service.dispatcher.navigateBack()
            delay(400L)
            replayEngine.waitForSettle(3000L)
            if (fp == null) return w
        }
        return w
    }

    // ===================================================================================
    // Run All with screen checks and automatic recovery
    // ===================================================================================

    /** Booking-type steps: once their tap has fired they are never repeated in the same run. */
    private fun isCommitStep(step: CompiledWorkflowStep): Boolean =
        step.operation == StepOperation.MULTI_TAP_KEYWORD ||
            (step.operation == StepOperation.TAP_TARGET &&
                (listOfNotNull(step.matcher.buttonKeyword) + step.matcher.requiredKeywords).any { WorkflowCompiler.isActionLabel(it) })

    /**
     * Runs from the current step to the end. Before each step it checks the app is on the step's recorded screen;
     * on a wrong screen or a failed step it recovers (wait longer → Back → resume from an earlier matching step →
     * restart app → AI Judge) within fixed budgets, then gives up with a notification.
     */
    fun runAll() {
        if (activeJob?.isActive == true) return
        val startIndex = _state.value.currentIndex
        if (_state.value.steps.isEmpty()) return

        activeJob = scope.launch {
            _state.update { it.copy(runAllActive = true, log = emptyList(), lastStepResult = null) }
            val perStep = HashMap<Int, Int>()
            val dropFired = HashSet<Int>()
            var totalRecoveries = 0
            var restarts = 0
            var lastCommitted = -1 // index of a booking step whose tap already fired
            var activeMs = 0L
            var i = startIndex
            watchStartedAt = null
            lostRaces = 0
            log("Run All started at Step ${i + 1}/${_state.value.steps.size}")
            startRunGuards()
            service.notifyRunProgress("Starting at step ${i + 1}")

            try {
                while (true) {
                    val steps = _state.value.steps
                    if (i >= steps.size) {
                        finishRun(true, "All ${steps.size} steps passed${if (totalRecoveries > 0) " ($totalRecoveries recoveries)" else ""}.")
                        return@launch
                    }
                    if (activeMs > MAX_RUN_ACTIVE_MS) {
                        finishRun(false, "Stopped at Step ${i + 1}: run took longer than ${MAX_RUN_ACTIVE_MS / 60_000} minutes.")
                        return@launch
                    }
                    if (PauseGate.await() > 0L) continue // re-read the steps, then re-check the screen
                    val step = steps[i]
                    val tick = System.currentTimeMillis()
                    val paused0 = PauseGate.pausedTotalMs
                    _state.update {
                        it.copy(currentIndex = i, resolvedDatePreview = buildDatePreview(step), status = DebuggerState.RUNNING_STEP,
                            statusMessage = "Run All · Step ${i + 1}/${steps.size}: ${step.label}")
                    }
                    service.notifyRunProgress("Step ${i + 1}/${steps.size}: ${step.label}")

                    // 0) An error message on screen? Refresh every second until it clears (before judging the screen).
                    if (!waitOutErrors(i, step)) {
                        finishRun(false, "Stopped at Step ${i + 1}: an error message stayed on screen for ${ERROR_MAX_WAIT_MS / 60_000} min.")
                        return@launch
                    }

                    // 1) Right screen? (waits out slow loading first)
                    var failure: String? = null
                    val expected = step.screenBefore
                    if (!replayEngine.waitForScreen(expected, step.maxNetworkWaitMs)) {
                        failure = "WRONG_SCREEN: expected '${expected?.describe()}', missing ${replayEngine.missingOnScreen(expected!!).joinToString()}"
                    }

                    // 2a) Booking step: the app may already show the final state (booked / full) before tapping.
                    if (failure == null && isCommitStep(step) && step.watch?.enabled != true) {
                        val (pre, preText) = replayEngine.readBooking(bookingConfig(step), emptyList())
                        when (pre) {
                            BookingResult.BOOKED -> {
                                log("Step ${i + 1}: already booked ('$preText'), not tapping again")
                                lastCommitted = i
                                i++
                                continue
                            }
                            BookingResult.NOT_BOOKED -> {
                                val w = backToWatch(i, preText)
                                if (w == null) {
                                    finishRun(false, "Not booked: the app shows '$preText' (Step ${i + 1}).")
                                    return@launch
                                }
                                i = w
                                continue
                            }
                            else -> Unit
                        }
                    }

                    // 2) Run it
                    var result: StepReplayResult? = null
                    var dropMs = 0L
                    if (failure == null) {
                        val t0 = System.currentTimeMillis()
                        val outcome = performStepWatched(i, step, dryRun = false, skipDropWait = i in dropFired)
                        if (outcome == null) {
                            finishRun(false, "Stopped at Step ${i + 1}: ${buildDatePreview(step)} is not an allowed weekday.")
                            return@launch
                        }
                        if (outcome.dropFired && i !in dropFired) {
                            dropFired.add(i)
                            dropMs = outcome.result.let { System.currentTimeMillis() - t0 - it.durationMs }.coerceAtLeast(0L)
                        }
                        dropMs += outcome.waitedMs // watching time does not count towards the run time limit
                        result = outcome.result
                        _state.update { it.copy(lastStepResult = outcome.result) }
                        if (!outcome.result.passed) failure = outcome.result.errorReason
                    }
                    activeMs += (System.currentTimeMillis() - tick - dropMs - (PauseGate.pausedTotalMs - paused0)).coerceAtLeast(0L)

                    // 2b) A booking tap fired: read the app's reply. Booked → next; full → stop; "Try Again" or a
                    //     connection error → back to the event card at once and book again; no reply → stop (no double booking).
                    val tapFired = result != null && (result.passed || result.errorReason?.startsWith("ASSERTION_FAILED") == true)
                    if (tapFired && isCommitStep(step)) {
                        val b0 = System.currentTimeMillis()
                        val end = runBookingReplies(i, step)
                        activeMs += System.currentTimeMillis() - b0
                        when (end) {
                            BookingEnd.STOPPED -> return@launch // already finished the run with the reason
                            BookingEnd.LOST -> {
                                // Someone took the place first: back to the watched results and keep trying.
                                val w = backToWatch(i, lastBookingText)
                                if (w == null) {
                                    finishRun(false, "Not booked: the app says '$lastBookingText' (Step ${i + 1}).")
                                    return@launch
                                }
                                i = w
                                continue
                            }
                            BookingEnd.BOOKED -> {
                                lastCommitted = i
                                i++
                                continue
                            }
                        }
                    }

                    if (failure == null) {
                        log("Step ${i + 1} OK${result?.matchedTextSnapshot?.let { ": ${it.take(60)}" }.orEmpty()}")
                        i++
                        continue
                    }

                    // Watching ran out of time: refreshing more will not help, so no recovery.
                    if (failure?.startsWith("NOTHING_AVAILABLE") == true) {
                        finishRun(false, "Step ${i + 1}: $failure")
                        return@launch
                    }

                    // 3) Recover
                    log("Step ${i + 1} problem: $failure")
                    val attemptNo = (perStep[i] ?: 0) + 1
                    if (attemptNo > MAX_RECOVERIES_PER_STEP || totalRecoveries >= MAX_RECOVERIES_PER_RUN) {
                        finishRun(false, "Gave up at Step ${i + 1} after ${attemptNo - 1} recoveries: $failure")
                        return@launch
                    }
                    perStep[i] = attemptNo
                    totalRecoveries++
                    val minIndex = lastCommitted + 1
                    val canRestart = lastCommitted < 0 && restarts < MAX_RESTARTS_PER_RUN
                    val r0 = System.currentTimeMillis()
                    val (resumeAt, restarted) = recover(i, attemptNo, minIndex, canRestart)
                    activeMs += System.currentTimeMillis() - r0
                    if (restarted) restarts++
                    if (resumeAt == null) {
                        finishRun(false, "Gave up at Step ${i + 1}: could not get back to a known screen ($failure)")
                        return@launch
                    }
                    if (resumeAt != i) log("Resuming from Step ${resumeAt + 1}")
                    i = resumeAt
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable) {
                    onRunFinished?.invoke(false, "Stopped by user")
                    log("Stopped by user")
                    service.clearRunNotification()
                    _state.update { it.copy(runAllActive = false) }
                }
                throw e
            } catch (e: Exception) {
                finishRun(false, "Run All crashed at Step ${i + 1}: ${e.message}")
            } finally {
                withContext(NonCancellable) { service.setOverlayPassThrough(false) }
            }
        }
    }

    /**
     * Escalating recovery. Attempt 1 starts by waiting; attempt 2 starts at Back; attempt 3 at restart/AI.
     * After each action it looks for the step to resume from: the failing step if its screen is showing,
     * otherwise the latest earlier step (not before [minIndex]) whose recorded screen is showing.
     * @return (resume index or null, whether the app was restarted)
     */
    private suspend fun recover(i: Int, attemptNo: Int, minIndex: Int, canRestart: Boolean): Pair<Int?, Boolean> {
        val steps = _state.value.steps
        val step = steps[i]

        fun resumeIndex(): Int? {
            val exp = step.screenBefore ?: return i // nothing to verify: retry the step
            if (replayEngine.isOnScreen(exp)) return i
            for (j in i - 1 downTo minIndex) {
                val fp = steps[j].screenBefore ?: continue
                if (replayEngine.isOnScreen(fp)) return j
            }
            return null
        }

        // Level 1: slow network / animation
        if (attemptNo <= 1) {
            log("Recovery 1/$MAX_RECOVERIES_PER_STEP: waiting up to ${RECOVERY_WAIT_MS / 1000}s for the screen (slow network?)")
            replayEngine.waitForScreen(step.screenBefore, RECOVERY_WAIT_MS)
            resumeIndex()?.let { return it to false }
        }

        // Level 2: Back (closes pop-ups, undoes a wrong navigation)
        if (attemptNo <= 2) {
            repeat(2) { n ->
                log("Recovery: pressing Back (${n + 1}/2)")
                service.dispatcher.navigateBack()
                delay(700L)
                replayEngine.waitForSettle(6000L)
                resumeIndex()?.let { return it to false }
            }
        }

        // Level 3: restart the app and replay from the first step whose screen shows (never past a booking tap)
        if (canRestart) {
            log("Recovery: restarting the app")
            if (service.restartTargetApp()) {
                delay(1500L)
                replayEngine.waitForSettle(RECOVERY_WAIT_MS)
                val j = (i downTo 0).firstOrNull { k -> steps[k].screenBefore?.let { replayEngine.isOnScreen(it) } == true }
                return (j ?: 0) to true
            }
            log("Recovery: could not restart the app")
        }

        // Level 4: AI Judge (if the user enabled it)
        if (aiFallbackEnabled && replayEngine.aiJudge != null) {
            log("Recovery: asking AI Judge")
            if (replayEngine.aiRecover(step, "Wrong screen or failed step during Run All")) {
                replayEngine.waitForSettle(6000L)
                resumeIndex()?.let { return it to false }
            }
        }

        // Last chance: a step without a screen check just gets retried
        return (if (step.screenBefore == null) i else resumeIndex()) to false
    }

    private fun bookingConfig(step: CompiledWorkflowStep) = step.outcome ?: BookingOutcomeConfig()

    private fun describeBooking(r: BookingResult, text: String?): String = when (r) {
        BookingResult.BOOKED -> "BOOKED ('$text')"
        BookingResult.NOT_BOOKED -> "NOT BOOKED ('$text')"
        BookingResult.RETRY -> "app asks to retry ('$text')"
        BookingResult.NONE -> "no reply seen"
    }

    /**
     * After the booking tap of step [i]: waits for the app's reply and retries immediately on "Try Again"/connection
     * errors (back to the event card, tap again), up to the step's maxRetries.
     * @return true when booked; false after finishing the run with the reason.
     */
    /** Text of the last "not booked" reply (for messages). */
    private var lastBookingText: String? = null

    private suspend fun runBookingReplies(i: Int, step: CompiledWorkflowStep): BookingEnd {
        val cfg = bookingConfig(step)
        val extra = listOfNotNull(step.expectedScreenKeyword)
        val next = _state.value.steps.getOrNull(i + 1)
        // Book → "Confirm" chains: only the last booking tap waits for the app's reply.
        if (next != null && isCommitStep(next)) {
            log("Step ${i + 1} tapped; the reply is checked after Step ${i + 2} ('${next.label}')")
            return BookingEnd.BOOKED
        }
        var retries = 0
        while (true) {
            val (res, text) = replayEngine.awaitBooking(cfg, extra)
            when (res) {
                BookingResult.BOOKED -> {
                    log("Step ${i + 1}: BOOKED ('$text')${if (retries > 0) " after $retries retr${if (retries == 1) "y" else "ies"}" else ""}")
                    return BookingEnd.BOOKED
                }
                BookingResult.NOT_BOOKED -> {
                    lastBookingText = text
                    if (watchStepBefore(i) != null) return BookingEnd.LOST
                    finishRun(false, "Not booked: the app says '$text' (Step ${i + 1}).")
                    return BookingEnd.STOPPED
                }
                BookingResult.NONE -> {
                    // The app moved on to the next recorded screen (e.g. a details form): that is progress, not silence.
                    if (next?.screenBefore?.let { replayEngine.isOnScreen(it) } == true) {
                        log("Step ${i + 1}: app moved on to the next screen")
                        return BookingEnd.BOOKED
                    }
                    finishRun(false, "Step ${i + 1} tapped '${step.matcher.buttonKeyword ?: step.label}' but the app showed no " +
                        "booked/full/retry message within ${cfg.replyTimeoutMs / 1000}s. Not retrying, to avoid a double booking. Please check the app.")
                    return BookingEnd.STOPPED
                }
                BookingResult.RETRY -> {
                    if (retries >= cfg.maxRetries) {
                        finishRun(false, "Gave up booking after ${cfg.maxRetries} retries: the app keeps saying '$text'.")
                        return BookingEnd.STOPPED
                    }
                    retries++
                    log("Step ${i + 1}: app says '$text' (connection problem). Back to the event card, booking again ($retries/${cfg.maxRetries})")
                    if (!backToBookingScreen(step)) {
                        finishRun(false, "Could not get back to the event card after '$text' (Step ${i + 1}).")
                        return BookingEnd.STOPPED
                    }
                    // The event card may now already show the final state.
                    val (now, nowText) = replayEngine.readBooking(cfg, extra)
                    if (now == BookingResult.BOOKED) { log("Step ${i + 1}: BOOKED ('$nowText')"); return BookingEnd.BOOKED }
                    if (now == BookingResult.NOT_BOOKED) {
                        lastBookingText = nowText
                        if (watchStepBefore(i) != null) return BookingEnd.LOST
                        finishRun(false, "Not booked: the app says '$nowText' (Step ${i + 1})."); return BookingEnd.STOPPED
                    }
                    val again = performStep(i, step, dryRun = false, skipDropWait = true)
                    if (again == null || !again.result.passed) {
                        finishRun(false, "Retry of Step ${i + 1} could not tap '${step.matcher.buttonKeyword ?: step.label}': ${again?.result?.errorReason}")
                        return BookingEnd.STOPPED
                    }
                }
            }
        }
    }

    /**
     * Returns to the screen the booking step starts on (the event card): nothing to do if its button or recorded
     * screen is already showing; otherwise Back (closes the error pop-up / goes back), up to 3 times.
     */
    private suspend fun backToBookingScreen(step: CompiledWorkflowStep): Boolean {
        fun onCard(): Boolean {
            step.screenBefore?.let { if (replayEngine.isOnScreen(it)) return true }
            val btn = step.matcher.buttonKeyword ?: return false
            return service.currentScreenTexts().any { TextMatch.buttonScore(it, btn) >= 2 }
        }
        repeat(3) {
            if (onCard()) return true
            service.dispatcher.navigateBack()
            delay(500L)
            replayEngine.waitForSettle(3000L)
        }
        return onCard()
    }

    /** Called when a Run All ends (success or not); used to store the result of scheduled runs. */
    @Volatile
    var onRunFinished: ((success: Boolean, message: String) -> Unit)? = null

    private fun finishRun(success: Boolean, message: String) {
        clearPause()
        stopRunGuards()
        onRunFinished?.invoke(success, message)
        log(message)
        _state.update {
            it.copy(
                runAllActive = false,
                status = if (success) DebuggerState.WORKFLOW_COMPLETE else DebuggerState.STEP_FAILED,
                statusMessage = message
            )
        }
        service.notifyRunResult(if (success) "OmniFlow: workflow complete" else "OmniFlow stopped", message)
    }

    private fun log(line: String) {
        val stamp = java.time.LocalTime.now().withNano(0).toString()
        _state.update { st -> st.copy(log = (st.log + "$stamp $line").takeLast(LOG_LINES), statusMessage = line) }
    }

    private suspend fun currentCoroutineIsActive(): Boolean = kotlin.coroutines.coroutineContext.isActive

    private fun applyDynamicDateRule(step: CompiledWorkflowStep): CompiledWorkflowStep? {
        val rule = step.dateRule ?: return step
        val resolved = DateRuleResolver.resolve(rule)
        if (!resolved.isAllowedWeekday) return null
        return step.copy(
            matcher = step.matcher.copy(
                // A fixed date left in the keywords (e.g. the recorded "Mon, Jan 4") would contradict the rolling date.
                requiredKeywords = step.matcher.requiredKeywords.filterNot { DateRuleResolver.looksLikeDate(it) },
                datePattern = resolved.candidateFormats.first(),
                alternativeDatePatterns = resolved.candidateFormats,
                weakDatePatterns = resolved.weakFormats
            )
        )
    }

    private fun buildDatePreview(step: CompiledWorkflowStep): String {
        val rule = step.dateRule ?: return step.matcher.datePattern?.let { "Date filter: $it" } ?: "No rolling date filter"
        val res = DateRuleResolver.resolve(rule)
        return "Resolved Date: ${res.candidateFormats.first()} (${res.localDate.dayOfWeek}) | Weekday OK: ${res.isAllowedWeekday}"
    }

    private fun formatRemaining(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        val tenths = (ms % 1000) / 100
        return if (h > 0) "%dh %02dm %02ds".format(h, m, s) else "%02d:%02d.%d".format(m, s, tenths)
    }
}

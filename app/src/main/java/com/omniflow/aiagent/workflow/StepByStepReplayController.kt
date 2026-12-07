package com.omniflow.aiagent.workflow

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
    val lastStepResult: StepReplayResult? = null
) {
    val isBusy: Boolean get() = status == DebuggerState.RUNNING_STEP || status == DebuggerState.WAITING_FOR_DROP_TIME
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
        private const val BURST_RETRY_GAP_MS = 250L
    }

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

    /** Cancels a running step or a pending drop countdown. */
    fun stop() {
        if (!_state.value.isBusy) return
        cancelActive()
        _state.update { it.copy(status = DebuggerState.READY_FOR_STEP, statusMessage = "Stopped. Still at Step ${it.currentIndex + 1}/${it.steps.size}.") }
    }

    fun shutdown() {
        cancelActive()
        scope.cancel()
    }

    private fun cancelActive() {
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
                executeStep(index, step, dryRunActionButton)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(status = DebuggerState.STEP_FAILED, statusMessage = "Step ${index + 1} crashed: ${e.message}") }
            } finally {
                withContext(NonCancellable) { service.setOverlayPassThrough(false) }
            }
        }
    }

    private suspend fun executeStep(index: Int, step: CompiledWorkflowStep, dryRun: Boolean) {
        val resolvedStep = applyDynamicDateRule(step)
        if (resolvedStep == null) {
            _state.update {
                it.copy(status = DebuggerState.STEP_FAILED, statusMessage = "Blocked: ${buildDatePreview(step)} is not an allowed weekday.")
            }
            return
        }

        val drop = resolvedStep.dropTrigger?.takeIf { it.enabled }
        if (drop != null) {
            _state.update {
                it.copy(status = DebuggerState.WAITING_FOR_DROP_TIME, statusMessage = "Waiting for ${drop.timeLabel()} sharp...")
            }
            var passThroughOn = false
            DropClockSynchronizer.awaitExactDropTime(drop) { remMs ->
                if (!passThroughOn && remMs <= PASS_THROUGH_LEAD_MS) {
                    service.setOverlayPassThrough(true)
                    passThroughOn = true
                }
                _state.update { it.copy(statusMessage = "Drop at ${drop.timeLabel()} in ${formatRemaining(remMs)} · ${buildDatePreview(step)}") }
            }
            service.setOverlayPassThrough(true)
            if (drop.refreshAtDrop) replayEngine.pullToRefreshNow() // fire immediately, no settle wait
        } else {
            service.setOverlayPassThrough(true)
            delay(120L) // let the window flag change reach the window manager before the first gesture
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
        while (true) {
            attempt++
            val report = replayEngine.replayAndValidate(
                workflowName = "SingleStepDebug",
                steps = listOf(resolvedStep),
                dryRunMultiTap = dryRun,
                allowAiRecovery = aiFallbackEnabled && !dryRun && drop == null,
                settleTimeoutOverrideMs = if (drop != null) BURST_SETTLE_MS else null
            )
            result = report.results.first()
            if (result.passed || !currentCoroutineIsActive() || System.currentTimeMillis() + BURST_RETRY_GAP_MS >= burstDeadline) break
            _state.update { it.copy(statusMessage = "Burst retry #$attempt: ${result.errorReason}") }
            delay(BURST_RETRY_GAP_MS)
        }

        _state.update { st ->
            val total = st.steps.size
            when {
                !result.passed -> st.copy(
                    status = DebuggerState.STEP_FAILED,
                    statusMessage = "Step ${index + 1} failed${if (attempt > 1) " after $attempt attempts" else ""}: ${result.errorReason}. Amend & Retry.",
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

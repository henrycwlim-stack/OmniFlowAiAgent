package com.omniflow.aiagent.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.util.Base64
import android.view.Display
import com.omniflow.aiagent.ai.AgentActionType
import com.omniflow.aiagent.ai.GeminiJudgeClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

class AgentController(
    private val service: UiAutomationService,
    private val judgeClient: GeminiJudgeClient,
    private val onStatusUpdate: (String) -> Unit
) {
    companion object {
        const val HISTORY_WINDOW = 5
        const val MAX_CONSECUTIVE_ERRORS = 3
    }

    private var activeJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val executor = AgentActionExecutor(service)

    fun startGoal(
        userGoal: String,
        learnedSteps: List<RecordedStep>,
        targetPackage: String? = null,
        includeScreenshot: Boolean = true,
        maxSteps: Int = 30
    ) {
        stop()
        val stepLimit = maxSteps.coerceIn(1, 30)
        activeJob = scope.launch {
          try {
            // If the step editor overlay is open, let injected taps pass through it to the target app.
            service.setOverlayPassThrough(true)
            if (targetPackage != null) {
                onStatusUpdate("Waiting for $targetPackage to open...")
                val opened = withTimeoutOrNull(8000L) {
                    while (service.targetRoot()?.packageName?.toString() != targetPackage) delay(250L)
                    true
                } ?: false
                if (!opened) {
                    onStatusUpdate("Aborted: $targetPackage did not come to the foreground.")
                    return@launch
                }
                delay(600L) // let the first screen render
            }

            val traceSummary = formatLearnedTrace(learnedSteps)
            val actionHistory = ArrayDeque<String>(HISTORY_WINDOW + 1)
            var consecutiveErrors = 0

            for (step in 1..stepLimit) {
                if (!isActive) break
                onStatusUpdate("Step $step/$stepLimit: inspecting UI...")

                val screenJson = service.dumpScreenTreeJson()
                val screenshotB64 = if (includeScreenshot) captureScreenshotBase64() else null

                val decision = try {
                    judgeClient.decideNextAction(
                        userGoal = userGoal,
                        learnedTraceSummary = traceSummary,
                        currentScreenJson = screenJson,
                        recentHistory = actionHistory.toList(),
                        screenshotBase64 = screenshotB64
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    consecutiveErrors++
                    onStatusUpdate("AI Judge error ($consecutiveErrors/$MAX_CONSECUTIVE_ERRORS): ${e.message}")
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        onStatusUpdate("Stopped after $MAX_CONSECUTIVE_ERRORS consecutive AI errors: ${e.message}")
                        break
                    }
                    delay(1500L)
                    continue
                }
                consecutiveErrors = 0

                onStatusUpdate("AI: ${decision.action} — ${decision.reasoning}")
                when (decision.action) {
                    AgentActionType.COMPLETE -> { onStatusUpdate("Completed: ${decision.reasoning}"); break }
                    AgentActionType.ABORT -> { onStatusUpdate("Aborted: ${decision.reasoning}"); break }
                    else -> Unit
                }

                val ok = executor.execute(decision)
                if (actionHistory.size >= HISTORY_WINDOW) actionHistory.removeFirst()
                actionHistory.addLast(
                    "Step $step: ${decision.action} bounds=${decision.targetBounds} ok=$ok (${decision.reasoning.take(120)})"
                )
                delay(decision.waitAfterMs.coerceIn(150L, 5000L))
            }
            if (isActive) onStatusUpdate("AI session finished.")
          } finally {
            service.setOverlayPassThrough(false)
          }
        }
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun formatLearnedTrace(steps: List<RecordedStep>): String {
        if (steps.isEmpty()) return "No prior demonstration recorded."
        return steps.takeLast(60).mapIndexed { idx, s ->
            "${idx + 1}. [${s.packageName}] ${s.eventType} text='${s.text.orEmpty().take(80)}' " +
                "desc='${s.contentDesc.orEmpty().take(60)}' id='${s.viewId.orEmpty()}'"
        }.joinToString("\n")
    }

    /** Android 11+: 50% downscale, 65% JPEG, kept in memory only for the current API call. */
    private suspend fun captureScreenshotBase64(): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val bitmap: Bitmap = withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            val buffer = screenshot.hardwareBuffer
                            val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                            hw?.recycle()
                            buffer.close()
                            if (cont.isActive) cont.resume(soft) else soft?.recycle()
                        }

                        // Includes ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT (system limit ~1/s): continue without image.
                        override fun onFailure(errorCode: Int) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            }
        } ?: return null

        return withContext(Dispatchers.Default) {
            val scaled = Bitmap.createScaledBitmap(bitmap, bitmap.width / 2, bitmap.height / 2, true)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 65, out)
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
    }
}

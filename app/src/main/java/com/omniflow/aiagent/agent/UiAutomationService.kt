package com.omniflow.aiagent.agent

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.omniflow.aiagent.ai.GeminiJudgeClient
import com.omniflow.aiagent.overlay.StepEditorOverlayManager
import com.omniflow.aiagent.workflow.CompiledWorkflowStep
import com.omniflow.aiagent.MainActivity
import com.omniflow.aiagent.workflow.OcrMatch
import com.omniflow.aiagent.workflow.ScheduleType
import com.omniflow.aiagent.workflow.ScreenCheck
import com.omniflow.aiagent.workflow.WorkflowLibraryStore
import com.omniflow.aiagent.workflow.TapLabel
import com.omniflow.aiagent.workflow.WorkflowCompiler
import com.omniflow.aiagent.workflow.TextBox
import com.omniflow.aiagent.workflow.ScreenTextNode
import com.omniflow.aiagent.workflow.SemanticMatcher
import com.omniflow.aiagent.workflow.StepByStepReplayController
import com.omniflow.aiagent.workflow.WorkflowReplayEngine
import com.omniflow.aiagent.workflow.WorkflowStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import android.graphics.Bitmap
import android.graphics.PointF
import kotlin.coroutines.resume
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class RecordedStep(
    val timestamp: Long,
    val eventType: String,
    val packageName: String,
    val viewId: String?,
    val text: String?,
    val contentDesc: String?,
    val bounds: Rect,
    val scrollDeltaX: Int = 0,
    val scrollDeltaY: Int = 0,
    // Scroll events: visible adapter range and scroll offsets as reported by the app (-1 / 0 when unknown)
    val fromIndex: Int = -1,
    val toIndex: Int = -1,
    val itemCount: Int = -1,
    val scrollX: Int = 0,
    val scrollY: Int = 0,
    val maxScrollX: Int = 0,
    val maxScrollY: Int = 0,
    /** CollectionInfo of the scroll container: 1 row x N columns = horizontal list. */
    val collectionRows: Int = -1,
    val collectionCols: Int = -1,
    // Click events: position of the tapped item inside its list (CollectionItemInfo), -1 when unknown
    val itemRowIndex: Int = -1,
    val itemColumnIndex: Int = -1,
    // Screen the action happened on: stable texts (top to bottom) and window class
    val screenTexts: List<String> = emptyList(),
    val windowClass: String? = null,
    // Touch recording: all texts of the tapped element (e.g. an event card) and the time shown on it
    val cardTexts: List<String> = emptyList(),
    val timeText: String? = null
)

class UiAutomationService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: UiAutomationService? = null
            private set

        /** Packages whose events are never recorded (system chrome, not the target app). */
        private val IGNORED_RECORD_PACKAGES = setOf("com.android.systemui")
    }

    lateinit var dispatcher: ActionDispatcher
        private set
    lateinit var replayEngine: WorkflowReplayEngine
        private set
    lateinit var stepController: StepByStepReplayController
        private set

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var overlayManager: StepEditorOverlayManager? = null
    private var agentController: AgentController? = null

    /** App being recorded / replayed. When set, recording ignores every other package. */
    @Volatile
    var targetPackage: String? = null

    @Volatile
    var isRecording = false
    val recordedWorkflow: MutableList<RecordedStep> = java.util.Collections.synchronizedList(mutableListOf())

    override fun onServiceConnected() {
        super.onServiceConnected()
        dispatcher = ActionDispatcher(this).also { it.hooks = gestureHooks }
        RunNotifier.ensureChannel(this)
        registerStopReceiver()
        // Touch-recorder work (inspect -> record -> re-inject) runs strictly in order.
        serviceScope.launch { for (job in touchQueue) runCatching { job() } }
        replayEngine = WorkflowReplayEngine(this) { /* status is routed via the controller StateFlow */ }
        stepController = StepByStepReplayController(this, replayEngine)
        instance = this

        // Restore the last workflow, then persist every structural change (amend / delete / new recording).
        serviceScope.launch {
            val saved = withContext(Dispatchers.IO) { WorkflowStore.load(this@UiAutomationService) }
            if (saved.steps.isNotEmpty()) {
                targetPackage = targetPackage ?: saved.targetPackage
                stepController.loadWorkflowForStepReplay(saved.steps)
            }
            stepController.state
                .map { it.steps }
                .distinctUntilChanged()
                .drop(1)
                .collect { steps -> persist(steps) }
        }
    }

    private fun persist(steps: List<CompiledWorkflowStep>) {
        val pkg = targetPackage
        serviceScope.launch(Dispatchers.IO) { WorkflowStore.save(this@UiAutomationService, pkg, steps) }
    }

    // ---------------- Overlay ----------------

    fun showStepDebuggerOverlay() {
        if (overlayManager != null) return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        overlayManager = StepEditorOverlayManager(this, wm, stepController).also { it.attach() }
    }

    fun hideStepDebuggerOverlay() {
        overlayManager?.detach()
        overlayManager = null
    }

    val isOverlayShowing: Boolean get() = overlayManager != null

    /**
     * While gestures run, the overlay must not swallow injected touches that land under it.
     * Pass-through makes the overlay window FLAG_NOT_TOUCHABLE so touches reach the target app.
     */
    fun setOverlayPassThrough(enabled: Boolean) {
        manualPassThrough = enabled
        applyPassThrough()
    }

    private var manualPassThrough = false
    private var gestureDepth = 0

    private fun applyPassThrough() {
        overlayManager?.setPassThrough(manualPassThrough || gestureDepth > 0, dim = manualPassThrough)
    }

    /**
     * The overlay ignores touches only while a gesture is being injected, so Stop / Edit stay tappable
     * between gestures (e.g. during long Run All recoveries).
     */
    private val gestureHooks = object : ActionDispatcher.GestureHooks {
        override suspend fun begin() {
            gestureDepth++
            if (gestureDepth == 1 && !manualPassThrough && overlayManager != null) {
                applyPassThrough()
                delay(30L) // let the window flag reach the window manager before the touch is injected
            }
        }

        override fun end() {
            gestureDepth = (gestureDepth - 1).coerceAtLeast(0)
            if (gestureDepth == 0) applyPassThrough()
        }
    }

    // ---------------- Run notifications ----------------

    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == RunNotifier.ACTION_PAUSE) {
                stepController.togglePause()
                return
            }
            if (intent?.action == RunNotifier.ACTION_STOP) {
                stepController.stop()
                stopAgent()
                RunNotifier.cancelRunning(this@UiAutomationService)
            }
        }
    }

    private fun registerStopReceiver() {
        val filter = IntentFilter(RunNotifier.ACTION_STOP).apply { addAction(RunNotifier.ACTION_PAUSE) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stopReceiver, filter)
        }
    }

    fun notifyRunProgress(text: String) = RunNotifier.running(this, text, PauseGate.isPaused)
    fun notifyRunResult(title: String, text: String) {
        RunNotifier.cancelRunning(this)
        RunNotifier.result(this, title, text)
    }
    fun clearRunNotification() = RunNotifier.cancelRunning(this)

    // ---------------- Scheduled runs ----------------

    /**
     * Runs a saved workflow on its schedule: wake the screen, wait (up to 3 min) for the phone to be unlocked,
     * load the workflow, open the app from its start screen and Run All. Records the result and sets the next alarm.
     */
    fun runScheduledWorkflow(id: String) {
        serviceScope.launch {
            val wf = withContext(Dispatchers.IO) { WorkflowLibraryStore.get(this@UiAutomationService, id) } ?: return@launch
            fun record(result: String) {
                WorkflowLibraryStore.update(this@UiAutomationService, id) { it.copy(lastRunAt = System.currentTimeMillis(), lastResult = result) }
            }
            // Next alarm first, so a weekly schedule continues whatever happens to this run.
            withContext(Dispatchers.IO) {
                if (wf.schedule?.type == ScheduleType.ONCE) {
                    WorkflowLibraryStore.update(this@UiAutomationService, id) { it.copy(schedule = it.schedule?.copy(enabled = false)) }
                } else {
                    WorkflowScheduler.schedule(this@UiAutomationService, wf)
                }
            }
            if (stepController.state.value.isBusy || isRecording) {
                notifyRunResult("OmniFlow skipped \"${wf.name}\"", "Another run or a recording was in progress.")
                record("Skipped: another run or recording in progress")
                return@launch
            }

            notifyRunProgress("Starting \"${wf.name}\"")
            runCatching {
                startActivity(Intent(this@UiAutomationService, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            val km = getSystemService(android.app.KeyguardManager::class.java)
            val unlocked = withTimeoutOrNull(180_000L) {
                var warned = false
                while (km?.isKeyguardLocked == true) {
                    if (!warned) {
                        RunNotifier.result(this@UiAutomationService, "Unlock your phone to start \"${wf.name}\"",
                            "OmniFlow is waiting up to 3 minutes for the phone to be unlocked.")
                        warned = true
                    }
                    delay(1000L)
                }
                true
            } ?: false
            if (!unlocked) {
                notifyRunResult("OmniFlow did not run \"${wf.name}\"", "The phone stayed locked for 3 minutes.")
                record("Not run: phone locked")
                return@launch
            }

            targetPackage = wf.targetPackage
            stepController.loadWorkflowForStepReplay(wf.steps)
            stepController.onRunFinished = { ok, msg ->
                record((if (ok) "OK: " else "Stopped: ") + msg)
                stepController.onRunFinished = null
            }
            showStepDebuggerOverlay() // also keeps the screen on during the run
            if (!restartTargetApp()) {
                notifyRunResult("OmniFlow could not open the app for \"${wf.name}\"", "Is ${wf.targetAppName ?: wf.targetPackage} still installed?")
                record("Not run: app could not be opened")
                return@launch
            }
            delay(1000L) // the first step then waits for its own target as the app opens
            stepController.runAll()
        }
    }

    // ---------------- Unattended runs: screen on, target app kept in front ----------------

    private var screenLock: android.os.PowerManager.WakeLock? = null

    /** Keeps the screen on (dimmed) for the whole run, even if the OmniFlow bar is closed. Taps need a lit screen. */
    @Suppress("DEPRECATION")
    fun holdScreenOn(on: Boolean) {
        if (on) {
            if (screenLock?.isHeld == true) return
            screenLock = getSystemService(android.os.PowerManager::class.java)?.newWakeLock(
                android.os.PowerManager.SCREEN_DIM_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "omniflow:run"
            )?.apply {
                setReferenceCounted(false)
                runCatching { acquire(4 * 60 * 60_000L) } // safety cap: 4 h
            }
        } else {
            screenLock?.let { if (it.isHeld) runCatching { it.release() } }
            screenLock = null
        }
    }

    /** Package of the app window in front (null if OmniFlow's own screen, the lock screen or unknown). */
    fun foregroundAppPackage(): String? = try {
        windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .firstNotNullOfOrNull { w -> w.root?.packageName?.toString() }
            ?.takeIf { it != packageName }
    } catch (e: Exception) {
        null
    }

    /** Brings the target app's existing task back to the front, exactly where it was (no restart). */
    fun bringTargetToFront(): Boolean {
        val pkg = targetPackage ?: return false
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            true
        }.getOrDefault(false)
    }

    /** Relaunches the target app from its launcher screen (task cleared; the app stays logged in). */
    fun restartTargetApp(): Boolean {
        val pkg = targetPackage ?: return false
        val intent = packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return runCatching {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            true
        }.getOrDefault(false)
    }

    // ---------------- AI agent ----------------

    fun configureAiJudge(apiKey: String?) {
        replayEngine.aiJudge = apiKey?.takeIf { it.isNotBlank() }?.let { GeminiJudgeClient(it) }
    }

    fun startAgent(
        apiKey: String,
        goal: String,
        includeScreenshot: Boolean,
        onStatus: (String) -> Unit
    ) {
        stopAgent()
        agentController = AgentController(this, GeminiJudgeClient(apiKey), onStatus).also {
            it.startGoal(
                userGoal = goal,
                learnedSteps = synchronized(recordedWorkflow) { recordedWorkflow.toList() },
                targetPackage = targetPackage,
                includeScreenshot = includeScreenshot
            )
        }
    }

    fun stopAgent() {
        agentController?.stop()
        agentController = null
    }

    // ---------------- Recording ----------------

    private var recordingOverlay: RecordingOverlay? = null
    private val touchQueue = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var touchActions = 0

    /** Shown on the main screen after a recording stops (also when stopped from the REC bar). */
    @Volatile
    var lastRecordingSummary: String? = null

    val isTouchRecording: Boolean get() = recordingOverlay != null

    /**
     * Starts recording. With [captureTouches] a see-through layer catches every tap/swipe, records the text under the
     * finger and passes the gesture on, so apps that never report clicks (e.g. Healthy 365) are recorded too.
     */
    fun startRecording(captureTouches: Boolean) {
        recordedWorkflow.clear()
        lastRecordedType = 0
        touchActions = 0
        lastRecordingSummary = null
        isRecording = true
        if (captureTouches && recordingOverlay == null) {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            recordingOverlay = RecordingOverlay(this, wm, recordingListener).also { it.attach() }
            updateKeyboardState()
        }
    }

    /** Stops recording, compiles the steps and loads them into the step editor. */
    fun stopRecordingAndCompile(): List<CompiledWorkflowStep> {
        isRecording = false
        recordingOverlay?.detach()
        recordingOverlay = null
        val raw = synchronized(recordedWorkflow) { recordedWorkflow.toList() }
        val compiled = WorkflowCompiler.compileFromRecording(raw)
        stepController.loadWorkflowForStepReplay(compiled)
        lastRecordingSummary = "Recorded ${raw.size} events" +
            (if (touchActions > 0) " ($touchActions taps/swipes)" else "") + " -> ${compiled.size} editable steps."
        return compiled
    }

    private fun updateKeyboardState() {
        val open = try { windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } } catch (e: Exception) { false }
        recordingOverlay?.setKeyboardOpen(open)
    }

    private fun shouldRecordPackage(pkg: String?): Boolean =
        pkg != null && pkg != packageName && pkg !in IGNORED_RECORD_PACKAGES && (targetPackage == null || pkg == targetPackage)

    private suspend fun reinject(block: suspend () -> Unit) {
        val overlay = recordingOverlay
        overlay?.setInjecting(true)
        delay(40L) // window flag must reach the window manager before the injected touch
        try {
            block()
        } finally {
            delay(60L)
            overlay?.setInjecting(false)
        }
    }

    private val recordingListener = object : RecordingOverlay.Listener {
        override fun onTap(x: Float, y: Float) {
            touchQueue.trySend {
                val ix = x.toInt()
                val iy = y.toInt()
                val pkg = targetRoot()?.packageName?.toString()
                if (isRecording && shouldRecordPackage(pkg)) {
                    val t = describeAt(ix, iy)
                    var label = t?.label
                    var cardTexts = t?.cardTexts.orEmpty()
                    if (label.isNullOrBlank() && ocrAvailable) {
                        // No accessibility text here (icon, image, canvas): read it with OCR.
                        OcrMatch.nearest(ocrScreen(), ix, iy)?.let { line -> label = line.text; cardTexts = listOf(line.text) }
                    }
                    recordedWorkflow.add(
                        RecordedStep(
                            timestamp = System.currentTimeMillis(),
                            eventType = WorkflowCompiler.TOUCH_TAP,
                            packageName = pkg!!,
                            viewId = t?.viewId,
                            text = label,
                            contentDesc = null,
                            bounds = t?.bounds ?: Rect(ix - 24, iy - 24, ix + 24, iy + 24),
                            itemRowIndex = t?.itemRow ?: -1,
                            itemColumnIndex = t?.itemColumn ?: -1,
                            screenTexts = ScreenCheck.candidates(screenTextNodes()),
                            windowClass = currentWindowClass,
                            cardTexts = cardTexts,
                            timeText = t?.time
                        )
                    )
                    lastRecordedType = AccessibilityEvent.TYPE_VIEW_CLICKED
                    recordingOverlay?.setActionCount(++touchActions)
                }
                reinject { dispatcher.tapAwait(Rect(ix - 1, iy - 1, ix + 1, iy + 1)) }
            }
        }

        override fun onSwipe(points: List<PointF>, durationMs: Long) {
            touchQueue.trySend {
                val start = points.first()
                val end = points.last()
                val pkg = targetRoot()?.packageName?.toString()
                if (isRecording && shouldRecordPackage(pkg)) {
                    val container = nodeChainAt(start.x.toInt(), start.y.toInt()).lastOrNull { it.isScrollable }
                    val snapshot = lastRecordedType != AccessibilityEvent.TYPE_VIEW_SCROLLED
                    recordedWorkflow.add(
                        RecordedStep(
                            timestamp = System.currentTimeMillis(),
                            eventType = WorkflowCompiler.TOUCH_SWIPE,
                            packageName = pkg!!,
                            viewId = container?.viewIdResourceName,
                            text = null,
                            contentDesc = null,
                            bounds = Rect().also { r -> container?.getBoundsInScreen(r) },
                            // finger moving left/up = content moving forward (right/down)
                            scrollDeltaX = (start.x - end.x).toInt(),
                            scrollDeltaY = (start.y - end.y).toInt(),
                            collectionRows = container?.collectionInfo?.rowCount ?: -1,
                            collectionCols = container?.collectionInfo?.columnCount ?: -1,
                            screenTexts = if (snapshot) ScreenCheck.candidates(screenTextNodes()) else emptyList(),
                            windowClass = if (snapshot) currentWindowClass else null
                        )
                    )
                    lastRecordedType = AccessibilityEvent.TYPE_VIEW_SCROLLED
                    recordingOverlay?.setActionCount(++touchActions)
                }
                reinject { dispatcher.pathAwait(points, durationMs) }
            }
        }

        override fun onLongPress(x: Float, y: Float, durationMs: Long) {
            touchQueue.trySend { reinject { dispatcher.longPressAwait(x, y, durationMs) } }
        }

        override fun onBack() {
            touchQueue.trySend {
                val pkg = targetRoot()?.packageName?.toString()
                if (isRecording && shouldRecordPackage(pkg)) {
                    recordedWorkflow.add(
                        RecordedStep(
                            timestamp = System.currentTimeMillis(),
                            eventType = WorkflowCompiler.GLOBAL_BACK,
                            packageName = pkg!!,
                            viewId = null, text = null, contentDesc = null, bounds = Rect(),
                            screenTexts = ScreenCheck.candidates(screenTextNodes()),
                            windowClass = currentWindowClass
                        )
                    )
                    lastRecordedType = 0
                    recordingOverlay?.setActionCount(++touchActions)
                }
                dispatcher.navigateBack()
            }
        }

        override fun onStop() {
            touchQueue.trySend {
                stopRecordingAndCompile()
                // Show the result on OmniFlow's main screen.
                runCatching {
                    startActivity(
                        Intent(this@UiAutomationService, MainActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    )
                }
            }
        }
    }

    private data class TapTarget(
        val label: String?,
        val cardTexts: List<String>,
        val time: String?,
        val viewId: String?,
        val bounds: Rect,
        val itemRow: Int,
        val itemColumn: Int
    )

    /** Nodes under a screen point, root first, always descending into the top-most child that contains it. */
    private fun nodeChainAt(x: Int, y: Int): List<AccessibilityNodeInfo> {
        val chain = mutableListOf<AccessibilityNodeInfo>()
        var node = targetRoot() ?: return chain
        chain.add(node)
        repeat(40) {
            var next: AccessibilityNodeInfo? = null
            for (i in node.childCount - 1 downTo 0) {
                val c = node.getChild(i) ?: continue
                if (!c.isVisibleToUser) continue
                val r = Rect().also { c.getBoundsInScreen(it) }
                if (r.contains(x, y)) { next = c; break }
            }
            node = next ?: return chain
            chain.add(node)
        }
        return chain
    }

    /** What the user tapped: the tappable element under the finger, its texts, label (e.g. card title) and time. */
    private fun describeAt(x: Int, y: Int): TapTarget? {
        val chain = nodeChainAt(x, y)
        if (chain.isEmpty()) return null
        val size = screenSize()
        val screenArea = size.x.toLong() * size.y
        fun area(n: AccessibilityNodeInfo) = Rect().also { n.getBoundsInScreen(it) }.let { it.width().toLong() * it.height() }

        val deepestText = chain.lastOrNull { SemanticMatcher.nodeText(it).isNotEmpty() }
        val clickable = chain.lastOrNull { it.isClickable && area(it) < screenArea / 2 }
        val container = clickable
            ?: deepestText?.let { t -> t.parent?.takeIf { p -> area(p) < screenArea * 2 / 5 } ?: t }
            ?: chain.last()

        val texts = mutableListOf<String>()
        fun collect(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 12 || texts.size >= 15 || !n.isVisibleToUser) return
            SemanticMatcher.nodeText(n).takeIf { it.isNotEmpty() }?.let { texts.add(it) }
            for (i in 0 until n.childCount) collect(n.getChild(i), depth + 1)
        }
        collect(container, 0)
        val pick = TapLabel.pick(texts, deepestText?.let { SemanticMatcher.nodeText(it) })
        val item = findItemInfo(container)
        return TapTarget(
            label = pick.label.ifBlank { null },
            cardTexts = pick.allTexts.take(15),
            time = pick.time,
            viewId = container.viewIdResourceName ?: deepestText?.viewIdResourceName,
            bounds = Rect().also { container.getBoundsInScreen(it) },
            itemRow = item?.rowIndex ?: -1,
            itemColumn = item?.columnIndex ?: -1
        )
    }

    /** Last window/activity class shown by a non-OmniFlow app (TYPE_WINDOW_STATE_CHANGED). */
    @Volatile
    var currentWindowClass: String? = null
        private set
    private var lastRecordedType: Int = 0

    // ---------------- UI change clock (event-driven waits) ----------------

    private val uiChanges = kotlinx.coroutines.flow.MutableStateFlow(0L)
    @Volatile
    private var lastUiChangeAt = 0L

    private fun markUiChange() {
        lastUiChangeAt = android.os.SystemClock.uptimeMillis()
        uiChanges.value = uiChanges.value + 1
    }

    /** Suspends until the target app's screen changes (any content/scroll/window event), or [timeoutMs]. */
    suspend fun awaitUiChange(timeoutMs: Long): Boolean {
        val start = uiChanges.value
        return withTimeoutOrNull(timeoutMs.coerceAtLeast(1L)) { uiChanges.first { it != start } } != null
    }

    /** Suspends until the screen has had no change for [quietMs] (max [maxMs]). @return true if it went quiet. */
    suspend fun awaitQuiet(quietMs: Long, maxMs: Long): Boolean {
        val deadline = android.os.SystemClock.uptimeMillis() + maxMs
        while (true) {
            val now = android.os.SystemClock.uptimeMillis()
            val since = now - lastUiChangeAt
            if (since >= quietMs) return true
            if (now >= deadline) return false
            delay(minOf(quietMs - since, deadline - now).coerceAtLeast(5L))
        }
    }

    /** Milliseconds since the target app's screen last changed. */
    fun msSinceUiChange(): Long = android.os.SystemClock.uptimeMillis() - lastUiChangeAt

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.packageName?.toString() != packageName) {
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED, AccessibilityEvent.TYPE_VIEW_SCROLLED,
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED -> markUiChange()
            }
        }
        if (recordingOverlay != null && (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        ) updateKeyboardState()
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg in IGNORED_RECORD_PACKAGES) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Pop-ups/menus report framework classes (android.widget.FrameLayout...); keep the screen's own class.
            event.className?.toString()
                ?.takeIf { it.isNotBlank() && !it.startsWith("android.widget.") && !it.startsWith("android.view.") }
                ?.let { currentWindowClass = it }
        }
        if (!isRecording) return
        // The touch layer already records every tap with what is under the finger; skip the app's own click events.
        if (recordingOverlay != null && event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val target = targetPackage
        if (target != null && pkg != target) return

        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> Unit
            else -> return
        }

        val source = event.source
        val bounds = Rect().also { source?.getBoundsInScreen(it) }
        val eventTexts = event.text.mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }
        val text = when (event.eventType) {
            // For typing, the latest full field value is what matters.
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> source?.text?.toString() ?: eventTexts.joinToString(" ")
            // For clicks, prefer one concrete label over a concatenation of the whole card.
            // A tab like ["Tue", "5"] keeps both parts ("Tue 5"); a long card keeps only its first label.
            else -> source?.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                ?: eventTexts.takeIf { it.size in 2..4 && it.sumOf { t -> t.length } <= 40 }?.joinToString(" ")
                ?: eventTexts.firstOrNull()
                ?: source?.let { firstDescendantText(it) }
        }

        val isScroll = event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED
        // Snapshot the screen for every click, and for the first event of a scroll / typing run.
        val snapshot = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED || event.eventType != lastRecordedType
        lastRecordedType = event.eventType
        val screenTexts = if (snapshot) ScreenCheck.candidates(screenTextNodes()) else emptyList()
        val collection = if (isScroll) source?.collectionInfo else null
        val itemInfo = if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED) source?.let { findItemInfo(it) } else null

        recordedWorkflow.add(
            RecordedStep(
                timestamp = System.currentTimeMillis(),
                eventType = AccessibilityEvent.eventTypeToString(event.eventType),
                packageName = pkg,
                viewId = source?.viewIdResourceName,
                text = text,
                contentDesc = source?.contentDescription?.toString(),
                bounds = bounds,
                scrollDeltaX = if (isScroll) event.scrollDeltaX else 0,
                scrollDeltaY = if (isScroll) event.scrollDeltaY else 0,
                fromIndex = if (isScroll) event.fromIndex else -1,
                toIndex = if (isScroll) event.toIndex else -1,
                itemCount = if (isScroll) event.itemCount else -1,
                scrollX = if (isScroll) event.scrollX else 0,
                scrollY = if (isScroll) event.scrollY else 0,
                maxScrollX = if (isScroll) event.maxScrollX else 0,
                maxScrollY = if (isScroll) event.maxScrollY else 0,
                collectionRows = collection?.rowCount ?: -1,
                collectionCols = collection?.columnCount ?: -1,
                itemRowIndex = itemInfo?.rowIndex ?: -1,
                itemColumnIndex = itemInfo?.columnIndex ?: -1,
                screenTexts = screenTexts,
                windowClass = if (snapshot) currentWindowClass else null
            )
        )
    }

    /** CollectionItemInfo of the tapped view or its nearest list-item ancestor (RecyclerView/ListView rows & tabs). */
    private fun findItemInfo(node: AccessibilityNodeInfo): AccessibilityNodeInfo.CollectionItemInfo? {
        var n: AccessibilityNodeInfo? = node
        var depth = 0
        while (n != null && depth++ < 6) {
            n.collectionItemInfo?.let { return it }
            n = n.parent
        }
        return null
    }

    private fun firstDescendantText(node: AccessibilityNodeInfo, depth: Int = 0): String? {
        if (depth > 4) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val t = SemanticMatcher.nodeText(child)
            if (t.isNotEmpty()) return t
            firstDescendantText(child, depth + 1)?.let { return it }
        }
        return null
    }

    // ---------------- Screen access ----------------

    /**
     * Root of the target app's top-most window. Never returns OmniFlow's own overlay, even when the overlay
     * currently holds input focus (rootInActiveWindow would return the overlay in that case).
     */
    fun targetRoot(): AccessibilityNodeInfo? {
        val appWindows = try {
            windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        } catch (e: Exception) {
            emptyList()
        }
        val roots = appWindows
            .sortedByDescending { it.layer }
            .mapNotNull { it.root }
            .filter { it.packageName?.toString() != packageName }

        val preferred = targetPackage?.let { pkg -> roots.firstOrNull { it.packageName?.toString() == pkg } }
        return preferred
            ?: roots.firstOrNull()
            ?: rootInActiveWindow?.takeIf { it.packageName?.toString() != packageName }
    }

    /** Real display size in pixels (gesture coordinate space), honouring the current rotation. */
    @Suppress("DEPRECATION")
    fun screenSize(): Point {
        val p = Point()
        val dm = getSystemService(DisplayManager::class.java)
        dm?.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(p)
        if (p.x <= 0 || p.y <= 0) {
            val m = resources.displayMetrics
            p.set(m.widthPixels, m.heightPixels)
        }
        return p
    }

    fun dumpScreenTreeJson(maxElements: Int = 400): String {
        val root = targetRoot() ?: return "{}"
        val nodesArray = JSONArray()
        traverseNode(root, nodesArray, depth = 0, maxElements = maxElements)
        return JSONObject().apply {
            put("package", root.packageName?.toString().orEmpty())
            put("elements", nodesArray)
        }.toString()
    }

    private fun traverseNode(node: AccessibilityNodeInfo?, out: JSONArray, depth: Int, maxElements: Int) {
        if (node == null || depth > 25 || !node.isVisibleToUser || out.length() >= maxElements) return

        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val busy = isIndeterminateSpinner(node)
        val isInteractive = node.isClickable || node.isScrollable || node.isEditable

        if (isInteractive || busy || text.isNotEmpty() || desc.isNotEmpty()) {
            val rect = Rect().also { node.getBoundsInScreen(it) }
            if (rect.width() > 0 && rect.height() > 0) {
                out.put(JSONObject().apply {
                    put("id", node.viewIdResourceName ?: "")
                    put("cls", node.className?.toString()?.substringAfterLast('.') ?: "")
                    if (text.isNotEmpty()) put("text", text.take(200))
                    if (desc.isNotEmpty()) put("desc", desc.take(200))
                    if (node.isClickable) put("click", true)
                    if (node.isScrollable) put("scroll", true)
                    if (node.isEditable) put("edit", true)
                    if (!node.isEnabled) put("disabled", true)
                    if (busy) put("busy", true)
                    put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                })
            }
        }
        for (i in 0 until node.childCount) traverseNode(node.getChild(i), out, depth + 1, maxElements)
    }

    /** Loading spinners: ProgressBar-like nodes without range info (determinate bars and sliders carry RangeInfo). */
    private fun isIndeterminateSpinner(node: AccessibilityNodeInfo): Boolean {
        val cls = node.className?.toString() ?: return false
        return cls.contains("ProgressBar", ignoreCase = true) && node.rangeInfo == null
    }

    /** Visible texts of the target app's screen with position and whether they sit inside a scrolling list. */
    fun screenTextNodes(): List<ScreenTextNode> {
        val root = targetRoot() ?: return emptyList()
        val out = mutableListOf<ScreenTextNode>()
        fun walk(n: AccessibilityNodeInfo?, depth: Int, inScroll: Boolean) {
            if (n == null || depth > 30 || !n.isVisibleToUser || out.size > 400) return
            val t = SemanticMatcher.nodeText(n)
            if (t.isNotEmpty()) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                out.add(ScreenTextNode(t, r.top, inScroll))
            }
            val scroll = inScroll || n.isScrollable
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, scroll)
        }
        walk(root, 0, false)
        return out
    }

    fun currentScreenTexts(): List<String> = screenTextNodes().map { it.text }

    // ---------------- Screenshot + OCR ----------------

    /** Full-resolution screenshot (Android 11+), or null. The system allows about one per second. */
    suspend fun captureScreenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return withTimeoutOrNull(3000L) {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        val soft = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        hw?.recycle()
                        buffer.close()
                        if (cont.isActive) cont.resume(soft) else soft?.recycle()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                })
            }
        }
    }

    val ocrAvailable: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    /** OCR of the current screen, minus anything drawn by OmniFlow's own panels. */
    suspend fun ocrScreen(): List<TextBox> {
        val bmp = captureScreenshot() ?: return emptyList()
        val lines = try { OcrReader.read(bmp) } finally { bmp.recycle() }
        val own = ownOverlayRects()
        return lines.filter { l -> own.none { it.contains(l.centerX, l.centerY) } }
    }

    /** Screen areas covered by OmniFlow's step editor / recording bar (excluded from OCR). */
    fun ownOverlayRects(): List<Rect> = listOfNotNull(overlayManager?.bounds(), recordingOverlay?.barBounds())

    /** True when the app exposes almost no text to accessibility (then OCR is worth its cost). */
    fun isTextPoorScreen(): Boolean = screenTextNodes().size < 3

    /**
     * Snapshot used for settle detection: (spinnerVisible, layoutSignature).
     * Digits are normalised so a ticking clock or countdown label does not count as "still changing";
     * any real layout change still alters the bounds and therefore the signature.
     */
    fun screenSignature(): Pair<Boolean, Int> {
        val root = targetRoot() ?: return false to 0
        var busy = false
        val sb = StringBuilder()
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 25 || !n.isVisibleToUser) return
            if (isIndeterminateSpinner(n)) busy = true
            val r = Rect().also { n.getBoundsInScreen(it) }
            sb.append(n.className).append('|')
                .append(n.text?.toString()?.replace(Regex("\\d"), "#")).append('|')
                .append(r.flattenToString()).append(';')
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return busy to sb.toString().hashCode()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        runCatching { unregisterReceiver(stopReceiver) }
        recordingOverlay?.detach()
        recordingOverlay = null
        touchQueue.close()
        RunNotifier.cancelRunning(this)
        stopAgent()
        if (::stepController.isInitialized) stepController.shutdown()
        hideStepDebuggerOverlay()
        serviceScope.cancel()
        instance = null
        super.onDestroy()
    }
}

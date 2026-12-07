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
import com.omniflow.aiagent.workflow.ScreenCheck
import com.omniflow.aiagent.workflow.ScreenTextNode
import com.omniflow.aiagent.workflow.SemanticMatcher
import com.omniflow.aiagent.workflow.StepByStepReplayController
import com.omniflow.aiagent.workflow.WorkflowReplayEngine
import com.omniflow.aiagent.workflow.WorkflowStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    val windowClass: String? = null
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
                delay(70L) // let the window flag reach the window manager before the touch is injected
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
            if (intent?.action == RunNotifier.ACTION_STOP) {
                stepController.stop()
                stopAgent()
                RunNotifier.cancelRunning(this@UiAutomationService)
            }
        }
    }

    private fun registerStopReceiver() {
        val filter = IntentFilter(RunNotifier.ACTION_STOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stopReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(stopReceiver, filter)
        }
    }

    fun notifyRunProgress(text: String) = RunNotifier.running(this, text)
    fun notifyRunResult(title: String, text: String) {
        RunNotifier.cancelRunning(this)
        RunNotifier.result(this, title, text)
    }
    fun clearRunNotification() = RunNotifier.cancelRunning(this)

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

    /** Last window/activity class shown by a non-OmniFlow app (TYPE_WINDOW_STATE_CHANGED). */
    @Volatile
    var currentWindowClass: String? = null
        private set
    private var lastRecordedType: Int = 0

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName || pkg in IGNORED_RECORD_PACKAGES) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            // Pop-ups/menus report framework classes (android.widget.FrameLayout...); keep the screen's own class.
            event.className?.toString()
                ?.takeIf { it.isNotBlank() && !it.startsWith("android.widget.") && !it.startsWith("android.view.") }
                ?.let { currentWindowClass = it }
        }
        if (!isRecording) return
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
        RunNotifier.cancelRunning(this)
        stopAgent()
        if (::stepController.isInitialized) stepController.shutdown()
        hideStepDebuggerOverlay()
        serviceScope.cancel()
        instance = null
        super.onDestroy()
    }
}

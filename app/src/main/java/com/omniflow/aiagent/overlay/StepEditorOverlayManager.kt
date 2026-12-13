package com.omniflow.aiagent.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.text.TextUtils
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.omniflow.aiagent.agent.UiAutomationService
import com.omniflow.aiagent.workflow.BookingOutcomeConfig
import com.omniflow.aiagent.workflow.CompiledWorkflowStep
import com.omniflow.aiagent.workflow.DateRuleMode
import com.omniflow.aiagent.workflow.DateRuleResolver
import com.omniflow.aiagent.workflow.DebuggerState
import com.omniflow.aiagent.workflow.DropTriggerConfig
import com.omniflow.aiagent.workflow.DynamicDateRule
import com.omniflow.aiagent.workflow.ScreenFingerprint
import com.omniflow.aiagent.workflow.SearchCheckConfig
import com.omniflow.aiagent.workflow.ScrollAxis
import com.omniflow.aiagent.workflow.StepByStepReplayController
import com.omniflow.aiagent.workflow.StepOperation
import com.omniflow.aiagent.workflow.WatchConfig
import com.omniflow.aiagent.workflow.WatchRefresh
import com.omniflow.aiagent.workflow.WorkflowCompiler
import com.omniflow.aiagent.workflow.axisArrow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.time.DayOfWeek

/**
 * Floating TYPE_ACCESSIBILITY_OVERLAY step debugger (no SYSTEM_ALERT_WINDOW needed).
 *
 * Two explicit modes:
 *  - CONTROL mode (default): compact control bar. The window is NOT focusable, so the target app keeps
 *    Back and keyboard input, and taps outside the panel go straight to the app.
 *  - EDIT mode (✎ Edit / + Step): the editor form is shown and the window IS focusable, so tapping a field opens
 *    the keyboard normally. Save / Cancel / Back returns to control mode.
 *
 * While gestures run the panel is touch-pass-through (NOT_TOUCHABLE) so injected taps under it reach the app.
 * KEEP_SCREEN_ON while attached so a drop countdown is not interrupted by the screen timing out.
 */
class StepEditorOverlayManager(
    private val service: UiAutomationService,
    private val windowManager: WindowManager,
    private val controller: StepByStepReplayController
) {
    private companion object {
        val OPERATIONS = listOf(
            StepOperation.TAP_TARGET,
            StepOperation.MULTI_TAP_KEYWORD,
            StepOperation.SCROLL_UNTIL_MATCH,
            StepOperation.SCROLL_ALL_THE_WAY,
            StepOperation.TYPE_TEXT,
            StepOperation.PULL_TO_REFRESH,
            StepOperation.BACK
        )
        val AXES = listOf(ScrollAxis.HORIZONTAL_RIGHT, ScrollAxis.HORIZONTAL_LEFT, ScrollAxis.VERTICAL_DOWN, ScrollAxis.VERTICAL_UP)

        fun opName(op: StepOperation) = when (op) {
            StepOperation.TAP_TARGET -> "Tap"
            StepOperation.MULTI_TAP_KEYWORD -> "Multi-tap button"
            StepOperation.SCROLL_UNTIL_MATCH -> "Scroll until found"
            StepOperation.SCROLL_ALL_THE_WAY -> "Scroll to end"
            StepOperation.TYPE_TEXT -> "Type text"
            StepOperation.PULL_TO_REFRESH -> "Pull to refresh"
            StepOperation.BACK -> "Back"
        }

        fun axisName(axis: ScrollAxis) = when (axis) {
            ScrollAxis.HORIZONTAL_RIGHT -> "→ Right (horizontal)"
            ScrollAxis.HORIZONTAL_LEFT -> "← Left (horizontal)"
            ScrollAxis.VERTICAL_DOWN -> "↓ Down (vertical)"
            ScrollAxis.VERTICAL_UP -> "↑ Up (vertical)"
        }
    }

    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var editing = false
    private var minimized = false
    // Compact floating bar while a run is going (big Pause button over the target app).
    private var compact = false
    private var userExpanded = false
    private var barX = 24
    private var barY = -1
    private lateinit var runBar: LinearLayout
    private lateinit var fullHeader: List<View>
    private var editingIndex = -1
    private var editingIsNew = false
    private var draft: CompiledWorkflowStep? = null
    private var draftOp = StepOperation.TAP_TARGET
    private var draftAxis = ScrollAxis.VERTICAL_DOWN

    private lateinit var controlSection: LinearLayout
    private lateinit var editSection: LinearLayout
    private lateinit var detailSection: LinearLayout

    // editor views
    private lateinit var editTitle: TextView
    private lateinit var editError: TextView
    private lateinit var editNote: TextView
    private lateinit var typeBtn: Button
    private lateinit var axisBtn: Button
    private lateinit var tapOnMatchCheck: CheckBox
    private lateinit var scrollInfoText: TextView
    private lateinit var labelInput: EditText
    private lateinit var keywordInput: EditText
    private lateinit var excludeInput: EditText
    private lateinit var timeInput: EditText
    private lateinit var btnKeywordInput: EditText
    private lateinit var rollingOffsetInput: EditText
    private lateinit var useRecordedBtn: Button
    private lateinit var datePreviewLive: TextView
    private lateinit var dropTimeInput: EditText
    private lateinit var tapsInput: EditText
    private lateinit var typeTextInput: EditText
    private lateinit var searchCheck: CheckBox
    private lateinit var mustShowInput: EditText
    private lateinit var searchSection: LinearLayout
    private lateinit var tueWedCheck: CheckBox
    private lateinit var dropCheck: CheckBox
    private lateinit var screenInput: EditText
    private lateinit var afterInput: EditText
    private lateinit var bookingSection: LinearLayout
    private lateinit var watchSection: LinearLayout
    private lateinit var anyAvailableCheck: CheckBox
    private lateinit var watchCheck: CheckBox
    private lateinit var watchIntervalInput: EditText
    private lateinit var watchMaxInput: EditText
    private lateinit var refreshBtn: Button
    private var draftRefresh = WatchRefresh.PULL_DOWN
    private lateinit var bookedInput: EditText
    private lateinit var notBookedInput: EditText
    private lateinit var retryInput: EditText
    private lateinit var maxRetryInput: EditText
    // rows toggled by step type
    private lateinit var matchRows: List<View>
    private lateinit var axisRow: LinearLayout
    private lateinit var tapsRow: LinearLayout

    fun attach() {
        if (rootView != null) return
        val ctx: Context = service

        val container = object : LinearLayout(ctx) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && editing) {
                    if (event.action == KeyEvent.ACTION_UP) exitEditMode()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#EE1E1E2E"))
            setPadding(24, 16, 24, 16)
        }

        // ---------- control mode ----------
        val stepTitle = label(ctx, 14f, Color.WHITE).apply { setTypeface(typeface, Typeface.BOLD) }
        val stepDetail = label(ctx, 11f, Color.parseColor("#BAC2DE"))
        val stepScrollInfo = label(ctx, 11f, Color.parseColor("#94E2D5"))
        val datePreviewText = label(ctx, 11f, Color.parseColor("#A6E3A1"))
        val statusText = label(ctx, 12f, Color.parseColor("#CDD6F4"))
        val resultText = label(ctx, 11f, Color.parseColor("#F9E2AF"))

        val runStepBtn = button(ctx, "▶ Run") { controller.runCurrentStep(dryRunActionButton = false) }
        val dryRunBtn = button(ctx, "Dry") { controller.runCurrentStep(dryRunActionButton = true) }
        val runAllBtn = button(ctx, "▶▶ All") { controller.runAll() }
        val logText = label(ctx, 10f, Color.parseColor("#9399B2"))
        val stopBtn = button(ctx, "■ Stop") { controller.stop() }
        val editBtn = button(ctx, "✎ Edit") { enterEditMode(insertNew = false) }
        val prevBtn = button(ctx, "◀ Prev") { controller.previousStep() }
        val skipBtn = button(ctx, "Skip ▶") { controller.skipCurrentStep() }
        val deleteBtn = button(ctx, "Delete") { controller.deleteStep(controller.state.value.currentIndex) }
        val insertBtn = button(ctx, "+ Step") { enterEditMode(insertNew = true) }
        val minBtn = button(ctx, "–") {}
        val pauseFullBtn = button(ctx, "⏸ Pause") { controller.togglePause() }
        val closeBtn = button(ctx, "✕") { service.hideStepDebuggerOverlay() }
        minBtn.setOnClickListener {
            minimized = !minimized
            minBtn.text = if (minimized) "+" else "–"
            applyVisibility()
        }

        detailSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(stepDetail)
            addView(stepScrollInfo)
            addView(datePreviewText)
            addView(resultText)
            addView(logText)
        }
        controlSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(row(ctx, runStepBtn, runAllBtn, dryRunBtn, pauseFullBtn, stopBtn, editBtn))
            addView(row(ctx, prevBtn, skipBtn, deleteBtn, insertBtn, minBtn, closeBtn))
        }

        // ---------- edit mode ----------
        editTitle = label(ctx, 14f, Color.parseColor("#89B4FA")).apply { setTypeface(typeface, Typeface.BOLD) }
        editError = label(ctx, 11f, Color.parseColor("#F38BA8")).apply { visibility = View.GONE }
        editNote = label(ctx, 11f, Color.parseColor("#F9E2AF")).apply { visibility = View.GONE }

        typeBtn = button(ctx, "Type") {
            draftOp = OPERATIONS[(OPERATIONS.indexOf(draftOp) + 1) % OPERATIONS.size]
            refreshTypeDependentViews()
        }
        axisBtn = button(ctx, "Scroll") {
            draftAxis = AXES[(AXES.indexOf(draftAxis) + 1) % AXES.size]
            axisBtn.text = "Scroll: ${axisName(draftAxis)}"
        }
        tapOnMatchCheck = check(ctx, "Tap when found")
        scrollInfoText = label(ctx, 11f, Color.parseColor("#94E2D5"))
        labelInput = input(ctx, "Step name")
        keywordInput = input(ctx, "Must contain text (comma-separated), e.g. Badminton")
        excludeInput = input(ctx, "Skip if card shows, e.g. FULL, BOOKED")
        timeInput = input(ctx, "Time e.g. 19:30", weight = 1f)
        btnKeywordInput = input(ctx, "Button e.g. Book", weight = 1f)
        rollingOffsetInput = input(ctx, "+Days (blank=off)", weight = 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        useRecordedBtn = button(ctx, "Use recorded") {}
        datePreviewLive = label(ctx, 11f, Color.parseColor("#A6E3A1"))
        dropTimeInput = input(ctx, "HH:mm:ss", weight = 1f)
        tapsInput = input(ctx, "Taps (1-10)", weight = 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        typeTextInput = input(ctx, "Text to type", weight = 1f)
        searchCheck = check(ctx, "Check the results are the search results (if the app shows its default list: search again, then go back, reopen the page and search again)")
        mustShowInput = input(ctx, "Correct results always show (optional, e.g. event found)")
        searchSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(ctx, 11f, Color.parseColor("#94E2D5")).apply { text = "Search results" })
            addView(searchCheck)
            addView(mustShowInput)
        }
        tueWedCheck = check(ctx, "Only Tue/Wed")
        dropCheck = check(ctx, "Run at time")
        bookedInput = input(ctx, "Booked if the app shows (e.g. Booked)")
        notBookedInput = input(ctx, "Not booked if it shows (e.g. This session is full)")
        retryInput = input(ctx, "Book again if it shows (e.g. Try Again)")
        maxRetryInput = input(ctx, "Max re-bookings").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        bookingSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(ctx, 11f, Color.parseColor("#F9E2AF")).apply {
                text = "Booking reply (Run All, booking taps such as Book/Reserve/Confirm)"
            })
            addView(bookedInput)
            addView(notBookedInput)
            addView(retryInput)
            addView(maxRetryInput)
        }
        anyAvailableCheck = check(ctx, "Any available result (first one not showing an exclude label, e.g. FULL / BOOKED)")
        watchCheck = check(ctx, "Keep trying until found (refresh & check again)")
        watchIntervalInput = input(ctx, "Every … s (min 1)", weight = 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        watchMaxInput = input(ctx, "For up to … min", weight = 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        refreshBtn = button(ctx, "Refresh") {
            draftRefresh = WatchRefresh.values()[(draftRefresh.ordinal + 1) % WatchRefresh.values().size]
            refreshBtn.text = refreshLabel(draftRefresh)
        }
        watchSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(ctx, 11f, Color.parseColor("#94E2D5")).apply { text = "Results list" })
            addView(anyAvailableCheck)
            addView(label(ctx, 10f, Color.GRAY).apply {
                text = "With 'Any available', Must contain text / time only narrow it down (clear them to accept any event)."
            })
            addView(watchCheck)
            addView(row(ctx, watchIntervalInput, watchMaxInput))
            addView(refreshBtn)
        }
        screenInput = input(ctx, "Must start on screen showing (comma-separated)")
        afterInput = input(ctx, "After this step, expect text (e.g. Booking confirmed)")

        // Rolling date: as soon as +Days is filled in, fixed dates leave "Must contain text".
        rollingOffsetInput.addTextChangedListener(afterChange { onRollingChanged() })
        tueWedCheck.setOnCheckedChangeListener { _, _ -> updateLiveDatePreview() }

        axisRow = row(ctx, axisBtn, tapOnMatchCheck)
        tapsRow = row(ctx, tapsInput, typeTextInput)
        val keywordRow = keywordInput
        val timeButtonRow = row(ctx, timeInput, btnKeywordInput)
        val rollingRow = row(ctx, tueWedCheck, rollingOffsetInput, useRecordedBtn)
        matchRows = listOf(keywordRow, timeButtonRow, excludeInput, rollingRow, datePreviewLive)

        val saveBtn = button(ctx, "✓ Save") { saveEdits() }
        val cancelBtn = button(ctx, "Cancel") { exitEditMode() }

        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(editTitle)
            addView(editError)
            addView(editNote)
            addView(typeBtn)
            addView(axisRow)
            addView(scrollInfoText)
            addView(labelInput)
            matchRows.forEach { addView(it) }
            addView(row(ctx, dropCheck, dropTimeInput))
            addView(tapsRow)
            addView(searchSection)
            addView(watchSection)
            addView(label(ctx, 11f, Color.parseColor("#94E2D5")).apply { text = "Screen checks (Run All recovery)" })
            addView(screenInput)
            addView(afterInput)
            addView(bookingSection)
        }
        val formScroll = ScrollView(ctx).apply {
            addView(form)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (service.screenSize().y * 0.42f).toInt()
            )
        }
        editSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(formScroll)
            addView(row(ctx, saveBtn, cancelBtn))
            visibility = View.GONE
        }

        // ---------- compact run bar ----------
        val dp = service.resources.displayMetrics.density
        val barStatus = label(ctx, 12f, Color.WHITE).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = (service.screenSize().x * 0.62f).toInt()
        }
        val dragHandle = label(ctx, 18f, Color.parseColor("#BAC2DE")).apply { text = "⠿"; setPadding((6 * dp).toInt(), 0, (10 * dp).toInt(), 0) }
        val pauseBtn = Button(ctx).apply {
            text = "⏸  PAUSE"
            textSize = 20f
            isAllCaps = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#FAB387"))
            minHeight = (60 * dp).toInt()
            minWidth = (150 * dp).toInt()
            setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            setOnClickListener { controller.togglePause() }
        }
        val barStop = Button(ctx).apply {
            text = "■ Stop"
            textSize = 13f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#D20F39"))
            minHeight = (60 * dp).toInt()
            setPadding((12 * dp).toInt(), 0, (12 * dp).toInt(), 0)
            setOnClickListener { controller.stop() }
        }
        val barExpand = button(ctx, "⤢") { userExpanded = true; applyMode(false) }
        val gap = { v: View -> v.apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = (6 * dp).toInt() } } }
        runBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(dragHandle)
                addView(barStatus)
            })
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, (6 * dp).toInt(), 0, 0)
                addView(pauseBtn)
                addView(gap(barStop))
                addView(gap(barExpand))
            })
        }
        // Drag the bar by its handle / status line so it never sits on the button you need.
        val drag = object : View.OnTouchListener {
            var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                val lp = params ?: return false
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = (ox - (e.rawX - sx)).toInt().coerceAtLeast(0)
                        lp.y = (oy + (e.rawY - sy)).toInt().coerceAtLeast(0)
                        barX = lp.x; barY = lp.y
                        runCatching { windowManager.updateViewLayout(rootView, lp) }
                    }
                }
                return true
            }
        }
        dragHandle.setOnTouchListener(drag)
        barStatus.setOnTouchListener(drag)

        container.addView(runBar)
        container.addView(stepTitle)
        container.addView(statusText)
        fullHeader = listOf(stepTitle, statusText)
        container.addView(detailSection)
        container.addView(controlSection)
        container.addView(editSection)

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        windowManager.addView(container, lp)
        rootView = container
        params = lp

        scope.launch {
            controller.state.collect { state ->
                val step = state.steps.getOrNull(state.currentIndex)
                stepTitle.text = if (step == null) "No steps loaded"
                else "Step ${state.currentIndex + 1}/${state.steps.size} · ${step.label}"
                stepDetail.text = step?.let { describe(it) }.orEmpty()
                stepScrollInfo.text = step?.scrollInfo?.let { "Recorded: " + it.summary() }.orEmpty()
                stepScrollInfo.visibility = if (stepScrollInfo.text.isEmpty()) View.GONE else View.VISIBLE
                statusText.text = "[${state.status}] ${state.statusMessage}"
                datePreviewText.text = state.resolvedDatePreview
                resultText.text = state.lastStepResult?.let { r ->
                    (if (r.passed) "✓ " else "✗ ") + (r.errorReason ?: r.matchedTextSnapshot ?: "") + " (${r.durationMs} ms)"
                }.orEmpty()
                resultText.visibility = if (resultText.text.isEmpty()) View.GONE else View.VISIBLE

                logText.text = state.log.takeLast(3).joinToString("\n")
                logText.visibility = if (state.log.isEmpty()) View.GONE else View.VISIBLE
                val idle = !state.isBusy && step != null
                runAllBtn.isEnabled = idle
                runStepBtn.text = if (state.status == DebuggerState.STEP_FAILED) "↻ Retry" else "▶ Run"
                runStepBtn.isEnabled = idle
                dryRunBtn.isEnabled = idle
                editBtn.isEnabled = idle
                prevBtn.isEnabled = idle
                skipBtn.isEnabled = idle
                deleteBtn.isEnabled = idle
                insertBtn.isEnabled = !state.isBusy
                stopBtn.isEnabled = state.isBusy
                pauseFullBtn.isEnabled = state.isBusy
                pauseFullBtn.text = if (state.paused) "▶ Resume" else "⏸ Pause"

                // Floating run bar: shrink over the target app while running, with a big Pause / Resume button.
                val longRun = state.runAllActive || (state.isBusy && step?.watch?.enabled == true)
                if (!state.isBusy) userExpanded = false
                applyMode(longRun && !userExpanded && !editing)
                val where = if (step == null) "" else "Step ${state.currentIndex + 1}/${state.steps.size} · ${step.label}"
                if (state.paused) {
                    pauseBtn.text = "▶  RESUME"
                    pauseBtn.setBackgroundColor(Color.parseColor("#A6E3A1"))
                    barStatus.text = "PAUSED · $where\nUse the app freely, then tap Resume"
                    container.setBackgroundColor(Color.parseColor("#EE7A2E0E"))
                } else {
                    pauseBtn.text = "⏸  PAUSE"
                    pauseBtn.setBackgroundColor(Color.parseColor("#FAB387"))
                    barStatus.text = "$where\n${state.statusMessage}"
                    container.setBackgroundColor(Color.parseColor("#EE1E1E2E"))
                }

                // A run started (or the edited step moved/vanished) while editing an existing step: leave edit mode.
                if (editing && (state.isBusy || (!editingIsNew && (step == null || state.currentIndex != editingIndex)))) {
                    exitEditMode()
                }
            }
        }
    }

    /** On-screen rectangle of the panel (excluded from OCR). */
    fun bounds(): android.graphics.Rect? {
        val v = rootView ?: return null
        if (!v.isAttachedToWindow) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return android.graphics.Rect(loc[0], loc[1], loc[0] + v.width, loc[1] + v.height)
    }

    fun detach() {
        scope.cancel()
        rootView?.let { v ->
            hideKeyboard(v)
            runCatching { windowManager.removeView(v) }
        }
        rootView = null
        params = null
    }

    fun setPassThrough(enabled: Boolean, dim: Boolean = enabled) {
        val v = rootView ?: return
        val lp = params ?: return
        if (enabled && dim && editing) exitEditMode()
        v.alpha = if (enabled && dim) 0.55f else 1f
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val newFlags = if (enabled) lp.flags or flag else lp.flags and flag.inv()
        if (newFlags == lp.flags) return
        lp.flags = newFlags
        runCatching { windowManager.updateViewLayout(v, lp) }
    }

    // ---------------- edit mode ----------------

    private fun enterEditMode(insertNew: Boolean) {
        val st = controller.state.value
        if (st.isBusy) return
        val total = st.steps.size
        if (insertNew) {
            editingIsNew = true
            editingIndex = if (total == 0) 0 else st.currentIndex + 1 // insert after the current step
            val step = WorkflowCompiler.newStep(StepOperation.TAP_TARGET)
            bindFields(step, "New step ${editingIndex + 1}/${total + 1} (inserted after current)")
        } else {
            val step = st.steps.getOrNull(st.currentIndex) ?: return
            editingIsNew = false
            editingIndex = st.currentIndex
            bindFields(step, "Editing Step ${editingIndex + 1}/$total")
        }
        editing = true
        setFocusable(true)
        applyVisibility()
    }

    private fun exitEditMode() {
        if (!editing) return
        editing = false
        editingIndex = -1
        editingIsNew = false
        draft = null
        setFocusable(false)
        applyVisibility()
    }

    /** Switches between the full panel (bottom, full width) and the small draggable run bar. */
    private fun applyMode(toCompact: Boolean) {
        if (toCompact == compact) return
        val v = rootView ?: return
        val lp = params ?: return
        compact = toCompact
        if (compact) {
            if (barY < 0) barY = (service.screenSize().y * 0.30f).toInt()
            lp.width = WindowManager.LayoutParams.WRAP_CONTENT
            lp.gravity = Gravity.TOP or Gravity.END
            lp.x = barX; lp.y = barY
        } else {
            lp.width = WindowManager.LayoutParams.MATCH_PARENT
            lp.gravity = Gravity.BOTTOM
            lp.x = 0; lp.y = 0
        }
        runCatching { windowManager.updateViewLayout(v, lp) }
        applyVisibility()
    }

    private fun applyVisibility() {
        runBar.visibility = if (compact) View.VISIBLE else View.GONE
        fullHeader.forEach { it.visibility = if (compact) View.GONE else View.VISIBLE }
        if (compact) {
            editSection.visibility = View.GONE
            controlSection.visibility = View.GONE
            detailSection.visibility = View.GONE
            return
        }
        editSection.visibility = if (editing) View.VISIBLE else View.GONE
        controlSection.visibility = if (editing) View.GONE else View.VISIBLE
        detailSection.visibility = if (editing || minimized) View.GONE else View.VISIBLE
    }

    private fun bindFields(step: CompiledWorkflowStep, title: String) {
        draft = step
        draftOp = step.operation
        draftAxis = step.scrollAxis ?: ScrollAxis.VERTICAL_DOWN
        editTitle.text = title
        editError.visibility = View.GONE
        editNote.visibility = View.GONE
        labelInput.setText(step.label)
        keywordInput.setText(step.matcher.requiredKeywords.joinToString(", "))
        excludeInput.setText(step.matcher.excludeKeywords.joinToString(", "))
        timeInput.setText(step.matcher.timePattern.orEmpty())
        btnKeywordInput.setText(step.matcher.buttonKeyword.orEmpty())
        tueWedCheck.isChecked = step.dateRule?.allowedWeekdays?.containsAll(listOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY)) == true
        rollingOffsetInput.setText(step.dateRule?.daysAheadOffset?.toString().orEmpty()) // triggers onRollingChanged
        val drop = step.dropTrigger
        dropCheck.isChecked = drop?.enabled == true
        dropTimeInput.setText((drop ?: DropTriggerConfig()).timeLabel())
        tapsInput.setText(step.multiTapCount.toString())
        typeTextInput.setText(step.inputText.orEmpty())
        searchCheck.isChecked = step.searchCheck?.enabled != false
        mustShowInput.setText(step.searchCheck?.mustShow?.joinToString(", ").orEmpty())
        tapOnMatchCheck.isChecked = step.tapOnMatch
        screenInput.setText(step.screenBefore?.anchorTexts?.joinToString(", ").orEmpty())
        anyAvailableCheck.isChecked = step.matcher.anyAvailable
        val wc = step.watch ?: WatchConfig(enabled = false)
        watchCheck.isChecked = wc.enabled
        watchIntervalInput.setText((wc.intervalMs / 1000).toString())
        watchMaxInput.setText((wc.maxDurationMs / 60_000).toString())
        draftRefresh = wc.refresh
        refreshBtn.text = refreshLabel(draftRefresh)
        val oc = step.outcome ?: BookingOutcomeConfig()
        bookedInput.setText(oc.successTexts.joinToString(", "))
        notBookedInput.setText(oc.failTexts.joinToString(", "))
        retryInput.setText(oc.retryTexts.joinToString(", "))
        maxRetryInput.setText(oc.maxRetries.toString())
        afterInput.setText(step.expectedScreenKeyword.orEmpty())
        axisBtn.text = "Scroll: ${axisName(draftAxis)}"

        scrollInfoText.text = step.scrollInfo?.let { "Recorded: " + it.summary() }.orEmpty()
        scrollInfoText.visibility = if (scrollInfoText.text.isEmpty()) View.GONE else View.VISIBLE

        val recorded = step.recordedDateOffsetDays
        useRecordedBtn.visibility = if (recorded != null) View.VISIBLE else View.GONE
        if (recorded != null) {
            useRecordedBtn.text = "Use +$recorded"
            useRecordedBtn.setOnClickListener { rollingOffsetInput.setText(recorded.toString()) }
        }
        refreshTypeDependentViews()
        updateLiveDatePreview()
    }

    private fun refreshTypeDependentViews() {
        typeBtn.text = "Step type: ${opName(draftOp)}  ▸"
        val usesMatcher = draftOp in setOf(
            StepOperation.TAP_TARGET, StepOperation.MULTI_TAP_KEYWORD, StepOperation.SCROLL_UNTIL_MATCH, StepOperation.TYPE_TEXT
        )
        val isScroll = draftOp == StepOperation.SCROLL_UNTIL_MATCH || draftOp == StepOperation.SCROLL_ALL_THE_WAY
        matchRows.forEach { it.visibility = if (usesMatcher) View.VISIBLE else View.GONE }
        axisRow.visibility = if (isScroll) View.VISIBLE else View.GONE
        tapOnMatchCheck.visibility = if (draftOp == StepOperation.SCROLL_UNTIL_MATCH) View.VISIBLE else View.GONE
        val isMulti = draftOp == StepOperation.MULTI_TAP_KEYWORD
        val isType = draftOp == StepOperation.TYPE_TEXT
        tapsInput.visibility = if (isMulti) View.VISIBLE else View.GONE
        typeTextInput.visibility = if (isType) View.VISIBLE else View.GONE
        tapsRow.visibility = if (isMulti || isType) View.VISIBLE else View.GONE
        searchSection.visibility = if (isType) View.VISIBLE else View.GONE
        btnKeywordInput.hint = if (isMulti) "Button (required)" else "Button e.g. Book"
        bookingSection.visibility = if (isMulti || draftOp == StepOperation.TAP_TARGET) View.VISIBLE else View.GONE
        watchSection.visibility = if (draftOp == StepOperation.SCROLL_UNTIL_MATCH || draftOp == StepOperation.TAP_TARGET ||
            draftOp == StepOperation.MULTI_TAP_KEYWORD) View.VISIBLE else View.GONE
        anyAvailableCheck.visibility = if (draftOp == StepOperation.MULTI_TAP_KEYWORD) View.GONE else View.VISIBLE
        watchCheck.text = if (draftOp == StepOperation.MULTI_TAP_KEYWORD)
            "Keep trying on this page (while it says full, refresh until the button appears)"
        else "Keep trying until found (refresh & check again)"
    }

    /** +Days filled in -> remove fixed date labels ("Mon, Jan 4", "Tue 5") from "Must contain text". */
    private fun onRollingChanged() {
        if (rollingOffsetInput.text.toString().trim().toIntOrNull() != null) {
            val all = csv(keywordInput)
            val (dates, others) = all.partition { DateRuleResolver.looksLikeDate(it) }
            if (dates.isNotEmpty()) {
                keywordInput.setText(others.joinToString(", "))
                editNote.text = "Removed fixed date ${dates.joinToString { "'$it'" }}: the rolling date replaces it."
                editNote.visibility = View.VISIBLE
            }
        }
        updateLiveDatePreview()
    }

    private fun updateLiveDatePreview() {
        val days = rollingOffsetInput.text.toString().trim().toIntOrNull()
        datePreviewLive.text = if (days == null) "No rolling date (blank +Days)." else {
            val weekdays = if (tueWedCheck.isChecked) listOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY) else emptyList()
            val r = DateRuleResolver.resolve(DynamicDateRule(DateRuleMode.ROLLING_DAYS_AHEAD, days, weekdays))
            val tomorrow = DateRuleResolver.resolve(
                DynamicDateRule(DateRuleMode.ROLLING_DAYS_AHEAD, days, weekdays),
                baseDate = java.time.LocalDate.now().plusDays(1)
            )
            "Today → ${r.candidateFormats.first()}${if (!r.isAllowedWeekday) " (blocked: not Tue/Wed)" else ""} · " +
                "Tomorrow → ${tomorrow.candidateFormats.first()}${if (!tomorrow.isAllowedWeekday) " (blocked)" else ""}"
        }
    }

    private fun saveEdits() {
        val base = draft ?: run { exitEditMode(); return }

        val dropTime = parseTime(dropTimeInput.text.toString())
        if (dropCheck.isChecked && dropTime == null) return showError("Run-at time must look like 12:00:00")
        val offsetText = rollingOffsetInput.text.toString().trim()
        val offsetDays = offsetText.toIntOrNull()
        if (offsetText.isNotEmpty() && (offsetDays == null || offsetDays !in 0..365)) return showError("+Days must be a number from 0 to 365")

        val weekdays = if (tueWedCheck.isChecked) listOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY) else emptyList()
        // Rolling date always wins over a fixed date label.
        val keywords = csv(keywordInput).let { k -> if (offsetDays != null) k.filterNot { DateRuleResolver.looksLikeDate(it) } else k }
        val button = btnKeywordInput.text.toString().trim().ifEmpty { null }
        val time = timeInput.text.toString().trim().ifEmpty { null }
        val hasTarget = anyAvailableCheck.isChecked || keywords.isNotEmpty() || button != null || time != null || offsetDays != null ||
            weekdays.isNotEmpty() || base.matcher.viewIdHint != null || base.matcher.fallbackBounds != null

        when (draftOp) {
            StepOperation.MULTI_TAP_KEYWORD -> if (button == null) return showError("A multi-tap step needs a button label, e.g. Book")
            StepOperation.TAP_TARGET, StepOperation.SCROLL_UNTIL_MATCH ->
                if (!hasTarget) return showError("Say what to find: text, date (+Days), time or button")
            StepOperation.TYPE_TEXT -> if (typeTextInput.text.isEmpty()) return showError("Enter the text to type")
            else -> Unit
        }

        val existingRule = base.dateRule
        val newRule = if (offsetDays == null && weekdays.isEmpty()) null else DynamicDateRule(
            mode = existingRule?.mode?.takeIf { it == DateRuleMode.NEXT_WEEKDAY_MATCH } ?: DateRuleMode.ROLLING_DAYS_AHEAD,
            daysAheadOffset = offsetDays ?: existingRule?.daysAheadOffset ?: 0,
            allowedWeekdays = weekdays
        )
        val newDrop = if (dropCheck.isChecked) {
            (base.dropTrigger ?: DropTriggerConfig()).copy(
                enabled = true, hour24 = dropTime!![0], minute = dropTime[1], second = dropTime[2]
            )
        } else base.dropTrigger?.copy(enabled = false)
        val isScroll = draftOp == StepOperation.SCROLL_UNTIL_MATCH || draftOp == StepOperation.SCROLL_ALL_THE_WAY

        val updated = base.copy(
            operation = draftOp,
            label = labelInput.text.toString().trim().ifEmpty { opName(draftOp) },
            matcher = base.matcher.copy(
                requiredKeywords = keywords,
                excludeKeywords = csv(excludeInput),
                timePattern = time,
                buttonKeyword = button,
                anyAvailable = anyAvailableCheck.isChecked && (draftOp == StepOperation.SCROLL_UNTIL_MATCH || draftOp == StepOperation.TAP_TARGET)
            ),
            watch = if (watchCheck.isChecked && (draftOp == StepOperation.SCROLL_UNTIL_MATCH || draftOp == StepOperation.TAP_TARGET ||
                    draftOp == StepOperation.MULTI_TAP_KEYWORD)) {
                WatchConfig(
                    enabled = true,
                    intervalMs = (watchIntervalInput.text.toString().trim().toLongOrNull() ?: 10L).coerceIn(1L, 3600L) * 1000L,
                    maxDurationMs = (watchMaxInput.text.toString().trim().toLongOrNull() ?: 30L).coerceIn(1L, 24 * 60L) * 60_000L,
                    refresh = draftRefresh
                )
            } else base.watch?.copy(enabled = false),
            scrollAxis = if (isScroll) draftAxis else base.scrollAxis,
            scrollInfo = base.scrollInfo?.let { if (isScroll) it.copy(axis = draftAxis) else it },
            tapOnMatch = tapOnMatchCheck.isChecked,
            dateRule = newRule,
            dropTrigger = newDrop,
            screenBefore = csv(screenInput).let { texts ->
                when {
                    texts.isNotEmpty() -> (base.screenBefore ?: ScreenFingerprint()).copy(anchorTexts = texts)
                    base.screenBefore?.windowClass != null -> base.screenBefore.copy(anchorTexts = emptyList())
                    else -> null
                }
            },
            expectedScreenKeyword = afterInput.text.toString().trim().ifEmpty { null },
            outcome = BookingOutcomeConfig(
                successTexts = csv(bookedInput),
                failTexts = csv(notBookedInput),
                retryTexts = csv(retryInput),
                maxRetries = maxRetryInput.text.toString().trim().toIntOrNull()?.coerceIn(0, 20) ?: 5
            ).takeIf { it != BookingOutcomeConfig() || base.outcome != null },
            multiTapCount = tapsInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 10) ?: base.multiTapCount,
            inputText = if (draftOp == StepOperation.TYPE_TEXT) typeTextInput.text.toString() else base.inputText,
            searchCheck = if (draftOp == StepOperation.TYPE_TEXT)
                SearchCheckConfig(enabled = searchCheck.isChecked, mustShow = csv(mustShowInput)).takeIf { it != SearchCheckConfig() }
            else base.searchCheck
        )
        val index = editingIndex
        val isNew = editingIsNew
        exitEditMode()
        if (isNew) controller.insertStep(index, updated) else controller.amendStep(index, updated)
    }

    private fun refreshLabel(r: WatchRefresh) = "Refresh: " + when (r) {
        WatchRefresh.PULL_DOWN -> "pull down  ▸"
        WatchRefresh.RERUN_SEARCH -> "re-run the search  ▸"
        WatchRefresh.REOPEN -> "go back & reopen the page  ▸"
        WatchRefresh.NONE -> "none (app refreshes itself)  ▸"
    }

    private fun showError(msg: String) {
        editError.text = msg
        editError.visibility = View.VISIBLE
    }

    private fun describe(step: CompiledWorkflowStep): String {
        val op = when (step.operation) {
            StepOperation.TAP_TARGET -> "Tap"
            StepOperation.MULTI_TAP_KEYWORD -> "Multi-tap x${step.multiTapCount}"
            StepOperation.TYPE_TEXT -> "Type '${step.inputText.orEmpty()}'"
            StepOperation.SCROLL_ALL_THE_WAY -> "Scroll ${axisArrow(step.scrollAxis ?: ScrollAxis.VERTICAL_DOWN)} to end"
            StepOperation.SCROLL_UNTIL_MATCH -> "Scroll ${axisArrow(step.scrollAxis ?: ScrollAxis.VERTICAL_DOWN)} until found" +
                if (step.tapOnMatch) " & tap" else ""
            StepOperation.PULL_TO_REFRESH -> "Pull to refresh"
            StepOperation.BACK -> "Back"
        }
        val rolling = step.dateRule?.let { " · rolling +${it.daysAheadOffset}d" }.orEmpty() +
            step.watch?.takeIf { it.enabled }?.let { " · ${it.describe()}" }.orEmpty()
        val drop = step.dropTrigger?.takeIf { it.enabled }?.let { " · runs at ${it.timeLabel()}" }.orEmpty()
        val screen = step.screenBefore?.let { "\nScreen: ${it.describe()}" }.orEmpty()
        return "$op · ${step.matcher.describe()}$rolling$drop$screen"
    }

    private fun setFocusable(focusable: Boolean) {
        val v = rootView ?: return
        val lp = params ?: return
        val flag = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if (!focusable) {
            v.findFocus()?.clearFocus()
            hideKeyboard(v)
        }
        val newFlags = if (focusable) lp.flags and flag.inv() else lp.flags or flag
        if (newFlags == lp.flags) return
        lp.flags = newFlags
        runCatching { windowManager.updateViewLayout(v, lp) }
    }

    private fun hideKeyboard(v: View) {
        (service.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(v.windowToken, 0)
    }

    // ---------------- small view helpers ----------------

    private fun csv(field: EditText): List<String> =
        field.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }

    /** "12", "12:00", "12:00:00" -> [h, m, s]; null if invalid. */
    private fun parseTime(raw: String): List<Int>? {
        val parts = raw.trim().split(":").map { it.trim().toIntOrNull() ?: return null }
        if (parts.isEmpty() || parts.size > 3) return null
        val h = parts[0]; val m = parts.getOrElse(1) { 0 }; val s = parts.getOrElse(2) { 0 }
        return if (h in 0..23 && m in 0..59 && s in 0..59) listOf(h, m, s) else null
    }

    private fun afterChange(block: () -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = block()
    }

    private fun label(ctx: Context, size: Float, color: Int) = TextView(ctx).apply {
        setTextColor(color)
        textSize = size
    }

    private fun input(ctx: Context, hintText: String, weight: Float = 0f) = EditText(ctx).apply {
        hint = hintText
        setTextColor(Color.WHITE)
        setHintTextColor(Color.GRAY)
        textSize = 13f
        setSingleLine(true)
        if (weight > 0f) layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight)
    }

    private fun check(ctx: Context, text: String) = CheckBox(ctx).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 12f
    }

    private fun button(ctx: Context, text: String, onClick: () -> Unit) = Button(ctx).apply {
        this.text = text
        textSize = 12f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(8, 0, 8, 0)
        setOnClickListener { onClick() }
    }

    private fun row(ctx: Context, vararg views: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEach { v ->
            if (v.layoutParams == null) {
                v.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            addView(v)
        }
    }
}

package com.omniflow.aiagent.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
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
import com.omniflow.aiagent.workflow.CompiledWorkflowStep
import com.omniflow.aiagent.workflow.DateRuleMode
import com.omniflow.aiagent.workflow.DebuggerState
import com.omniflow.aiagent.workflow.DropTriggerConfig
import com.omniflow.aiagent.workflow.DynamicDateRule
import com.omniflow.aiagent.workflow.StepByStepReplayController
import com.omniflow.aiagent.workflow.StepOperation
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
 *  - CONTROL mode (default): a compact control bar. The window is NOT focusable, so the target app keeps
 *    Back and keyboard input, and taps outside the panel go straight to the app.
 *  - EDIT mode (✎ Edit): the editor form is shown and the window IS focusable, so tapping a field opens the
 *    keyboard normally. Save / Cancel / Back returns to control mode.
 *
 * While gestures run the panel is touch-pass-through (NOT_TOUCHABLE) so injected taps under it reach the app.
 * KEEP_SCREEN_ON while attached so a drop countdown is not interrupted by the screen timing out.
 */
class StepEditorOverlayManager(
    private val service: UiAutomationService,
    private val windowManager: WindowManager,
    private val controller: StepByStepReplayController
) {
    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var editing = false
    private var minimized = false
    private var editingIndex = -1

    // views shared between modes
    private lateinit var controlSection: LinearLayout
    private lateinit var editSection: LinearLayout
    private lateinit var detailSection: LinearLayout

    // editor fields
    private lateinit var labelInput: EditText
    private lateinit var keywordInput: EditText
    private lateinit var excludeInput: EditText
    private lateinit var timeInput: EditText
    private lateinit var btnKeywordInput: EditText
    private lateinit var rollingOffsetInput: EditText
    private lateinit var dropTimeInput: EditText
    private lateinit var tapsInput: EditText
    private lateinit var typeTextInput: EditText
    private lateinit var tueWedCheck: CheckBox
    private lateinit var dropCheck: CheckBox
    private lateinit var tapsRow: LinearLayout
    private lateinit var editTitle: TextView
    private lateinit var editError: TextView

    fun attach() {
        if (rootView != null) return
        val ctx: Context = service

        // Root intercepts Back while editing (only delivered when the window is focusable = edit mode).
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
        val datePreviewText = label(ctx, 11f, Color.parseColor("#A6E3A1"))
        val statusText = label(ctx, 12f, Color.parseColor("#CDD6F4"))
        val resultText = label(ctx, 11f, Color.parseColor("#F9E2AF"))

        val runStepBtn = button(ctx, "▶ Run") { controller.runCurrentStep(dryRunActionButton = false) }
        val dryRunBtn = button(ctx, "Dry-Run") { controller.runCurrentStep(dryRunActionButton = true) }
        val stopBtn = button(ctx, "■ Stop") { controller.stop() }
        val editBtn = button(ctx, "✎ Edit") { enterEditMode() }
        val prevBtn = button(ctx, "◀ Prev") { controller.previousStep() }
        val skipBtn = button(ctx, "Skip ▶") { controller.skipCurrentStep() }
        val deleteBtn = button(ctx, "Delete") { controller.deleteStep(controller.state.value.currentIndex) }
        val minBtn = button(ctx, "–") {}
        val closeBtn = button(ctx, "✕") { service.hideStepDebuggerOverlay() }
        minBtn.setOnClickListener {
            minimized = !minimized
            minBtn.text = if (minimized) "+" else "–"
            applyVisibility()
        }

        detailSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(stepDetail)
            addView(datePreviewText)
            addView(resultText)
        }
        controlSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(row(ctx, runStepBtn, dryRunBtn, stopBtn, editBtn))
            addView(row(ctx, prevBtn, skipBtn, deleteBtn, minBtn, closeBtn))
        }

        // ---------- edit mode ----------
        editTitle = label(ctx, 14f, Color.parseColor("#89B4FA")).apply { setTypeface(typeface, Typeface.BOLD) }
        editError = label(ctx, 11f, Color.parseColor("#F38BA8")).apply { visibility = View.GONE }
        labelInput = input(ctx, "Step name")
        keywordInput = input(ctx, "Must contain text (comma-separated), e.g. Badminton")
        excludeInput = input(ctx, "Skip if card shows, e.g. FULL, BOOKED")
        timeInput = input(ctx, "Time e.g. 19:30", weight = 1f)
        btnKeywordInput = input(ctx, "Button e.g. Book", weight = 1f)
        rollingOffsetInput = input(ctx, "+Days (blank=off)", weight = 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        dropTimeInput = input(ctx, "HH:mm:ss", weight = 1f)
        tapsInput = input(ctx, "Taps (1-10)", weight = 1f).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        typeTextInput = input(ctx, "Text to type", weight = 1f)
        tueWedCheck = check(ctx, "Only Tue/Wed")
        dropCheck = check(ctx, "Run at time")
        tapsRow = row(ctx, tapsInput, typeTextInput)

        val saveBtn = button(ctx, "✓ Save") { saveEdits() }
        val cancelBtn = button(ctx, "Cancel") { exitEditMode() }

        val form = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(editTitle)
            addView(editError)
            addView(labelInput)
            addView(keywordInput)
            addView(row(ctx, timeInput, btnKeywordInput))
            addView(excludeInput)
            addView(row(ctx, tueWedCheck, rollingOffsetInput))
            addView(row(ctx, dropCheck, dropTimeInput))
            addView(tapsRow)
        }
        // Scrollable so the form stays usable above the keyboard on small screens.
        val formScroll = ScrollView(ctx).apply {
            addView(form)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (service.screenSize().y * 0.38f).toInt()
            )
        }
        editSection = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(formScroll)
            addView(row(ctx, saveBtn, cancelBtn))
            visibility = View.GONE
        }

        container.addView(stepTitle)
        container.addView(statusText)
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
                statusText.text = "[${state.status}] ${state.statusMessage}"
                datePreviewText.text = state.resolvedDatePreview
                resultText.text = state.lastStepResult?.let { r ->
                    (if (r.passed) "✓ " else "✗ ") + (r.errorReason ?: r.matchedTextSnapshot ?: "") + " (${r.durationMs} ms)"
                }.orEmpty()
                resultText.visibility = if (resultText.text.isEmpty()) View.GONE else View.VISIBLE

                val idle = !state.isBusy && step != null
                runStepBtn.text = if (state.status == DebuggerState.STEP_FAILED) "↻ Retry" else "▶ Run"
                runStepBtn.isEnabled = idle
                dryRunBtn.isEnabled = idle
                editBtn.isEnabled = idle
                prevBtn.isEnabled = idle
                skipBtn.isEnabled = idle
                deleteBtn.isEnabled = idle
                stopBtn.isEnabled = state.isBusy

                // A run started (or the step disappeared) while editing: leave edit mode.
                if (editing && (state.isBusy || step == null || state.currentIndex != editingIndex)) exitEditMode()
            }
        }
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

    fun setPassThrough(enabled: Boolean) {
        val v = rootView ?: return
        val lp = params ?: return
        if (enabled && editing) exitEditMode()
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val newFlags = if (enabled) lp.flags or flag else lp.flags and flag.inv()
        if (newFlags == lp.flags) return
        lp.flags = newFlags
        v.alpha = if (enabled) 0.55f else 1f
        runCatching { windowManager.updateViewLayout(v, lp) }
    }

    // ---------------- edit mode ----------------

    private fun enterEditMode() {
        val st = controller.state.value
        val step = st.steps.getOrNull(st.currentIndex) ?: return
        if (st.isBusy) return
        editingIndex = st.currentIndex
        bindFields(step, st.currentIndex, st.steps.size)
        editing = true
        setFocusable(true)
        applyVisibility()
    }

    private fun exitEditMode() {
        if (!editing) return
        editing = false
        editingIndex = -1
        setFocusable(false)
        applyVisibility()
    }

    private fun applyVisibility() {
        editSection.visibility = if (editing) View.VISIBLE else View.GONE
        controlSection.visibility = if (editing) View.GONE else View.VISIBLE
        detailSection.visibility = if (editing || minimized) View.GONE else View.VISIBLE
    }

    private fun bindFields(step: CompiledWorkflowStep, index: Int, total: Int) {
        editTitle.text = "Editing Step ${index + 1}/$total (${step.operation.name.lowercase().replace('_', ' ')})"
        editError.visibility = View.GONE
        labelInput.setText(step.label)
        keywordInput.setText(step.matcher.requiredKeywords.joinToString(", "))
        excludeInput.setText(step.matcher.excludeKeywords.joinToString(", "))
        timeInput.setText(step.matcher.timePattern.orEmpty())
        btnKeywordInput.setText(step.matcher.buttonKeyword.orEmpty())
        rollingOffsetInput.setText(step.dateRule?.daysAheadOffset?.toString().orEmpty())
        tueWedCheck.isChecked = step.dateRule?.allowedWeekdays?.containsAll(listOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY)) == true
        val drop = step.dropTrigger
        dropCheck.isChecked = drop?.enabled == true
        dropTimeInput.setText((drop ?: DropTriggerConfig()).timeLabel())

        val isMulti = step.operation == StepOperation.MULTI_TAP_KEYWORD
        val isType = step.operation == StepOperation.TYPE_TEXT
        tapsInput.setText(step.multiTapCount.toString())
        typeTextInput.setText(step.inputText.orEmpty())
        tapsInput.visibility = if (isMulti) View.VISIBLE else View.GONE
        typeTextInput.visibility = if (isType) View.VISIBLE else View.GONE
        tapsRow.visibility = if (isMulti || isType) View.VISIBLE else View.GONE
        btnKeywordInput.hint = if (isMulti) "Button (required)" else "Button e.g. Book"
    }

    private fun saveEdits() {
        val st = controller.state.value
        val current = st.steps.getOrNull(editingIndex) ?: run { exitEditMode(); return }

        val dropTime = parseTime(dropTimeInput.text.toString())
        if (dropCheck.isChecked && dropTime == null) {
            showError("Run-at time must look like 12:00:00")
            return
        }
        val offsetText = rollingOffsetInput.text.toString().trim()
        val offsetDays = offsetText.toIntOrNull()
        if (offsetText.isNotEmpty() && (offsetDays == null || offsetDays !in 0..365)) {
            showError("+Days must be a number from 0 to 365")
            return
        }
        val button = btnKeywordInput.text.toString().trim().ifEmpty { null }
        if (current.operation == StepOperation.MULTI_TAP_KEYWORD && button == null) {
            showError("A multi-tap step needs a button label, e.g. Book")
            return
        }

        val weekdays = if (tueWedCheck.isChecked) listOf(DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY) else emptyList()
        val existingRule = current.dateRule
        // Rolling +N with a weekday filter BLOCKS off-days (spec FR-05) rather than jumping to a later,
        // possibly unreleased, date. NEXT_WEEKDAY_MATCH is kept only if the step already used it.
        val newRule = if (offsetDays == null && weekdays.isEmpty()) null else DynamicDateRule(
            mode = existingRule?.mode?.takeIf { it == DateRuleMode.NEXT_WEEKDAY_MATCH } ?: DateRuleMode.ROLLING_DAYS_AHEAD,
            daysAheadOffset = offsetDays ?: existingRule?.daysAheadOffset ?: 0,
            allowedWeekdays = weekdays
        )
        val newDrop = if (dropCheck.isChecked) {
            (current.dropTrigger ?: DropTriggerConfig()).copy(
                enabled = true, hour24 = dropTime!![0], minute = dropTime[1], second = dropTime[2]
            )
        } else current.dropTrigger?.copy(enabled = false)

        val updated = current.copy(
            label = labelInput.text.toString().trim().ifEmpty { current.label },
            matcher = current.matcher.copy(
                requiredKeywords = csv(keywordInput),
                excludeKeywords = csv(excludeInput),
                timePattern = timeInput.text.toString().trim().ifEmpty { null },
                buttonKeyword = button
            ),
            dateRule = newRule,
            dropTrigger = newDrop,
            multiTapCount = tapsInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 10) ?: current.multiTapCount,
            inputText = if (current.operation == StepOperation.TYPE_TEXT) typeTextInput.text.toString() else current.inputText
        )
        val index = editingIndex
        exitEditMode()
        controller.amendStep(index, updated)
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
            StepOperation.SCROLL_ALL_THE_WAY -> "Scroll to end (${step.scrollAxis?.name?.lowercase()})"
            StepOperation.SCROLL_UNTIL_MATCH -> "Scroll until found (${step.scrollAxis?.name?.lowercase()})"
            StepOperation.PULL_TO_REFRESH -> "Pull to refresh"
            StepOperation.BACK -> "Back"
        }
        val drop = step.dropTrigger?.takeIf { it.enabled }?.let { " · runs at ${it.timeLabel()}" }.orEmpty()
        return "$op · ${step.matcher.describe()}$drop"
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

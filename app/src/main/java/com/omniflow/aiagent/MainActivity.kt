package com.omniflow.aiagent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.ToggleButton
import androidx.appcompat.app.AppCompatActivity
import com.omniflow.aiagent.agent.UiAutomationService
import com.omniflow.aiagent.agent.WorkflowScheduler
import com.omniflow.aiagent.workflow.CompiledWorkflowStep
import com.omniflow.aiagent.workflow.LibraryWorkflow
import com.omniflow.aiagent.workflow.ScheduleCalc
import com.omniflow.aiagent.workflow.ScheduleType
import com.omniflow.aiagent.workflow.WorkflowLibraryStore
import com.omniflow.aiagent.workflow.WorkflowSchedule
import android.view.View
import java.time.ZonedDateTime
import com.omniflow.aiagent.workflow.StepOperation
import com.omniflow.aiagent.workflow.WorkflowCompiler

data class InstalledAppItem(
    val appName: String,
    val packageName: String
) {
    override fun toString(): String = "$appName ($packageName)"
}

class MainActivity : AppCompatActivity() {

    private companion object {
        const val PREFS = "omniflow_prefs"
        const val KEY_API = "gemini_api_key"
        const val KEY_TARGET = "target_package"
        const val KEY_GOAL = "ai_goal"
        const val KEY_SCREENSHOT = "ai_screenshot"
        const val KEY_FALLBACK = "ai_fallback"
        const val KEY_TOUCH_REC = "touch_recording"

        const val GOAL_HELP =
            "How to write the AI goal: describe the END RESULT and how to recognise the right item, " +
                "not every tap. Be specific about names and conditions as they appear on screen " +
                "(tab names, item title, date, time, button label), what to skip, and when to stop.\n" +
                "Good: \"Open the 'Classes' tab, find Badminton on Mon, Jan 4 at 7:30 PM that is not FULL, " +
                "tap Book, then confirm. Stop when 'Booking confirmed' appears.\"\n" +
                "Too vague: \"Book something.\""

        const val GOAL_EXAMPLE =
            "Open the 'Classes' tab. Find the Badminton session on Mon, Jan 4 at 7:30 PM that is not marked FULL. " +
                "Tap it, then tap 'Book' and confirm. Stop when the screen shows 'Booking confirmed'. " +
                "If the session is FULL, stop and report it."
    }

    private var installedApps: List<InstalledAppItem> = emptyList()
    private lateinit var serviceStateText: TextView
    private lateinit var statusText: TextView
    private lateinit var batteryBtn: Button
    private lateinit var stepsText: TextView
    private lateinit var runLogText: TextView
    private lateinit var appSpinner: Spinner
    private lateinit var recordToggleBtn: ToggleButton
    private lateinit var apiKeyInput: EditText
    private lateinit var keyStateText: TextView
    private lateinit var libraryList: LinearLayout
    private lateinit var alarmStateText: TextView

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scrollView = ScrollView(this)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }

        val versionText = TextView(this).apply {
            text = "OmniFlow AI Agent v${appVersion()}"
            setTypeface(typeface, Typeface.BOLD)
            textSize = 16f
        }
        serviceStateText = TextView(this).apply { setPadding(0, 8, 0, 16) }
        statusText = TextView(this).apply {
            text = "Status: Idle"
            setPadding(0, 24, 0, 8)
        }
        stepsText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.DKGRAY)
        }
        runLogText = TextView(this).apply {
            textSize = 11f
            setTextColor(Color.DKGRAY)
            setPadding(0, 16, 0, 0)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1) // Run All progress/result alerts
        }

        // ---------- target app ----------
        val targetAppLabel = sectionLabel("Target Android App")
        appSpinner = Spinner(this)
        installedApps = loadLaunchableApps()
        appSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, installedApps)
        prefs.getString(KEY_TARGET, null)?.let { saved ->
            installedApps.indexOfFirst { it.packageName == saved }.takeIf { it >= 0 }?.let { appSpinner.setSelection(it) }
        }

        val enableServiceBtn = Button(this).apply {
            text = "1. Enable Accessibility Service"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }

        recordToggleBtn = ToggleButton(this).apply {
            textOff = "2. Start Recording (opens the app)"
            textOn = "■ Stop Recording & Compile Steps"
            text = textOff
            setOnCheckedChangeListener { button, isChecked ->
                val svc = UiAutomationService.instance
                if (svc == null) {
                    if (isChecked) {
                        statusText.text = "Enable the Accessibility Service first (step 1)."
                        button.isChecked = false
                    }
                    return@setOnCheckedChangeListener
                }
                if (isChecked) {
                    val app = selectedApp()
                    if (app == null) {
                        statusText.text = "Pick a target app first."
                        button.isChecked = false
                        return@setOnCheckedChangeListener
                    }
                    svc.targetPackage = app.packageName
                    val touch = prefs.getBoolean(KEY_TOUCH_REC, true)
                    svc.startRecording(captureTouches = touch)
                    if (launchSelectedApp()) {
                        statusText.text = "Recording in ${app.appName}. Do the flow once" +
                            (if (touch) ", then tap ■ Stop on the REC bar at the top (◀ Back there records a Back)." else
                                ", then come back here and tap Stop.")
                    } else {
                        svc.stopRecordingAndCompile()
                        button.isChecked = false
                    }
                } else if (svc.isRecording) {
                    val compiled = svc.stopRecordingAndCompile()
                    statusText.text = (svc.lastRecordingSummary ?: "Recorded ${compiled.size} steps.") +
                        " Next: step 3 to test and edit them one by one."
                    showSteps(compiled)
                }
            }
        }

        val touchRecCheck = CheckBox(this).apply {
            text = "Record taps with OmniFlow's touch layer (needed for apps like Healthy 365 that don't report taps)"
            isChecked = prefs.getBoolean(KEY_TOUCH_REC, true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(KEY_TOUCH_REC, on).apply() }
        }

        val stepDebuggerBtn = Button(this).apply {
            text = "3. Open App + Step-by-Step Editor"
            setOnClickListener {
                val svc = requireService() ?: return@setOnClickListener
                svc.targetPackage = selectedApp()?.packageName
                val key = apiKeyInput.text.toString().trim()
                svc.configureAiJudge(key)
                svc.stepController.aiFallbackEnabled = prefs.getBoolean(KEY_FALLBACK, false) && key.isNotEmpty()
                if (svc.stepController.state.value.steps.isEmpty()) {
                    svc.stepController.loadWorkflowForStepReplay(WorkflowCompiler.createSampleTemplateWorkflow())
                    statusText.text = "No recording found: loaded the sample template workflow."
                }
                showSteps(svc.stepController.state.value.steps)
                svc.showStepDebuggerOverlay()
                launchSelectedApp()
            }
        }
        batteryBtn = Button(this).apply {
            text = "Let OmniFlow run without battery limits (for long / unattended runs)"
            setOnClickListener {
                runCatching {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:$packageName")))
                }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }
            }
        }
        val runAllBtn = Button(this).apply {
            text = "3b. Open App + Run All (auto-recovery)"
            setOnClickListener {
                val svc = requireService() ?: return@setOnClickListener
                svc.targetPackage = selectedApp()?.packageName
                val key = apiKeyInput.text.toString().trim()
                svc.configureAiJudge(key)
                svc.stepController.aiFallbackEnabled = prefs.getBoolean(KEY_FALLBACK, false) && key.isNotEmpty()
                if (svc.stepController.state.value.steps.isEmpty()) {
                    statusText.text = "Record steps first (step 2)."
                    return@setOnClickListener
                }
                svc.showStepDebuggerOverlay()
                if (launchSelectedApp()) {
                    statusText.text = "Running all steps from step ${svc.stepController.state.value.currentIndex + 1}. " +
                        "Progress is in the editor panel and the notification (with Stop)."
                    appSpinner.postDelayed({ svc.stepController.runAll() }, 1000L) // let the app open first
                }
            }
        }
        val stopRunBtn = Button(this).apply {
            text = "Stop run"
            setOnClickListener {
                UiAutomationService.instance?.stepController?.stop()
                statusText.text = "Run stopped."
            }
        }
        val editorHelp = helpText(
            "In the editor panel: ▶ Run executes the current step and pauses on the next. " +
                "▶▶ All runs every step and recovers by itself: it checks each step starts on its recorded screen, " +
                "waits out slow loading, presses Back, resumes from an earlier step, restarts the app, then (if enabled) asks the AI Judge. " +
                "A booking tap is never repeated. Dry finds the target without tapping the final button. ✎ Edit opens the form " +
                "(keyboard works there); ✓ Save or Back returns control to the app."
        )

        // ---------- saved workflows & schedules ----------
        val libraryLabel = sectionLabel("Saved workflows & schedules")
        val saveWorkflowBtn = Button(this).apply {
            text = "Save current steps as a workflow…"
            setOnClickListener { saveCurrentDialog() }
        }
        alarmStateText = helpText("")
        libraryList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val libraryHelp = helpText(
            "Schedule a saved workflow to run once (date + time) or every chosen weekday at a time. " +
                "At that time OmniFlow wakes the screen, opens the app from its start and runs all steps with recovery. " +
                "The phone must be unlocked (it waits up to 3 minutes) and the accessibility service on. " +
                "For a 12:00 release, start 2–3 minutes early (e.g. 11:58): the run waits at the drop step until 12:00:00."
        )

        // ---------- AI judge ----------
        val aiLabel = sectionLabel("AI Judge (Gemini)")
        apiKeyInput = EditText(this).apply {
            hint = "Gemini API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(prefs.getString(KEY_API, "").orEmpty())
        }
        keyStateText = helpText("")
        updateKeyState()
        apiKeyInput.addTextChangedListener(afterChange { text ->
            prefs.edit().putString(KEY_API, text.trim()).apply() // saved as you type/paste
            updateKeyState()
        })
        val showKeyCheck = CheckBox(this).apply {
            text = "Show key"
            setOnCheckedChangeListener { _, show ->
                apiKeyInput.inputType = InputType.TYPE_CLASS_TEXT or
                    (if (show) InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD else InputType.TYPE_TEXT_VARIATION_PASSWORD)
                apiKeyInput.setSelection(apiKeyInput.text.length)
            }
        }

        val aiFallbackCheck = CheckBox(this).apply {
            text = "Use AI Judge to recover failed replay steps"
            isChecked = prefs.getBoolean(KEY_FALLBACK, false)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(KEY_FALLBACK, on).apply()
                UiAutomationService.instance?.stepController?.aiFallbackEnabled = on && apiKeyInput.text.isNotBlank()
            }
        }

        val goalInput = EditText(this).apply {
            hint = "AI goal: the end result + how to recognise the right item"
            minLines = 3
            setText(prefs.getString(KEY_GOAL, "").orEmpty())
            addTextChangedListener(afterChange { prefs.edit().putString(KEY_GOAL, it).apply() })
        }
        val goalHelp = helpText(GOAL_HELP)
        val exampleGoalBtn = Button(this).apply {
            text = "Insert example goal"
            setOnClickListener { goalInput.setText(GOAL_EXAMPLE) }
        }
        val goalFromStepsBtn = Button(this).apply {
            text = "Build goal from recorded steps"
            setOnClickListener {
                val steps = UiAutomationService.instance?.stepController?.state?.value?.steps.orEmpty()
                if (steps.isEmpty()) {
                    statusText.text = "Record steps first (step 2), then build the goal from them."
                } else {
                    goalInput.setText(goalFromSteps(steps, selectedApp()?.appName))
                    statusText.text = "Goal drafted from ${steps.size} steps. Edit names/dates if needed before running."
                }
            }
        }
        val screenshotCheck = CheckBox(this).apply {
            text = "Send screenshot to Gemini (Android 11+)"
            isChecked = prefs.getBoolean(KEY_SCREENSHOT, true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(KEY_SCREENSHOT, on).apply() }
        }

        val runAiAgentBtn = Button(this).apply {
            text = "4. Open App + Run AI Judge"
            setOnClickListener {
                val svc = requireService() ?: return@setOnClickListener
                val key = apiKeyInput.text.toString().trim()
                val goal = goalInput.text.toString().trim()
                when {
                    key.isEmpty() -> { statusText.text = "Paste a Gemini API key first."; return@setOnClickListener }
                    goal.isEmpty() -> { statusText.text = "Write a goal first (or tap 'Insert example goal')."; return@setOnClickListener }
                }
                svc.targetPackage = selectedApp()?.packageName
                svc.startAgent(key, goal, screenshotCheck.isChecked) { msg -> runOnUiThread { statusText.text = msg } }
                launchSelectedApp()
            }
        }
        val stopAiBtn = Button(this).apply {
            text = "Stop AI Judge"
            setOnClickListener {
                UiAutomationService.instance?.stopAgent()
                statusText.text = "AI Judge stopped."
            }
        }

        listOf(
            versionText, serviceStateText, enableServiceBtn, batteryBtn,
            targetAppLabel, appSpinner, recordToggleBtn, touchRecCheck, stepDebuggerBtn, runAllBtn, stopRunBtn, editorHelp,
            libraryLabel, saveWorkflowBtn, alarmStateText, libraryList, libraryHelp,
            aiLabel, apiKeyInput, showKeyCheck, keyStateText, aiFallbackCheck,
            goalInput, goalHelp, exampleGoalBtn, goalFromStepsBtn, screenshotCheck, runAiAgentBtn, stopAiBtn,
            statusText, runLogText, stepsText
        ).forEach { layout.addView(it) }
        scrollView.addView(layout)
        setContentView(scrollView)
    }

    override fun onResume() {
        super.onResume()
        val unrestricted = getSystemService(android.os.PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
        batteryBtn.visibility = if (unrestricted) android.view.View.GONE else android.view.View.VISIBLE
        val svc = UiAutomationService.instance
        serviceStateText.text = if (svc != null) {
            "Accessibility Service: CONNECTED"
        } else {
            "Accessibility Service: NOT CONNECTED. Tap step 1 and enable \"OmniFlow AI Agent\". " +
                "On Android 13+ sideloaded installs, first allow restricted settings in App Info ⋮."
        }
        if (recordToggleBtn.isChecked && svc?.isRecording != true) {
            recordToggleBtn.isChecked = false
            // Stopped from the REC bar: show what was recorded.
            svc?.lastRecordingSummary?.let { statusText.text = "$it Next: step 3 to test and edit them one by one." }
        }
        refreshLibrary()
        svc?.stepController?.state?.value?.let { st ->
            if (st.steps.isNotEmpty()) showSteps(st.steps)
            runLogText.text = if (st.log.isEmpty()) "" else "Last run log:\n" + st.log.takeLast(15).joinToString("\n")
        }
    }

    override fun onPause() {
        super.onPause()
        prefs.edit().putString(KEY_API, apiKeyInput.text.toString().trim())
            .putString(KEY_TARGET, selectedApp()?.packageName).apply()
    }

    // ---------------- helpers ----------------

    private fun updateKeyState() {
        val key = apiKeyInput.text.toString().trim()
        keyStateText.text = if (key.isEmpty()) "No key saved."
        else "Key saved on this device (…${key.takeLast(4)}). It will be filled in next time."
    }

    // ---------------- saved workflows ----------------

    private fun refreshLibrary() {
        alarmStateText.text = if (WorkflowScheduler.canScheduleExact(this)) "Exact alarms: allowed."
        else "Exact alarms: not allowed, so scheduled runs may start a few minutes late. Tap Schedule to allow them."
        libraryList.removeAllViews()
        val lib = WorkflowLibraryStore.load(this)
        if (lib.workflows.isEmpty()) {
            libraryList.addView(helpText("No saved workflows yet. Record or edit steps, then tap Save."))
            return
        }
        lib.workflows.forEach { wf -> libraryList.addView(libraryRow(wf)) }
    }

    private fun libraryRow(wf: LibraryWorkflow): LinearLayout {
        val next = wf.schedule?.let { ScheduleCalc.nextRun(it, ZonedDateTime.now()) }
        val info = TextView(this).apply {
            textSize = 13f
            setPadding(0, 16, 0, 4)
            text = buildString {
                append("● ${wf.name}  (${wf.steps.size} steps, ${wf.targetAppName ?: wf.targetPackage ?: "any app"})")
                append("\n   Schedule: ").append(wf.schedule?.let { ScheduleCalc.describe(it) } ?: "none")
                next?.let { append("\n   Next run: ").append(ScheduleCalc.formatRunTime(it)) }
                wf.lastRunAt?.let {
                    val at = java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault())
                    append("\n   Last run ${ScheduleCalc.formatRunTime(at)}: ${wf.lastResult.orEmpty()}")
                }
            }
        }
        fun small(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(small("Load") { loadWorkflow(wf, run = false) })
            addView(small("Run now") { loadWorkflow(wf, run = true) })
            addView(small("Schedule") { scheduleDialog(wf) })
            addView(small("Delete") { confirmDelete(wf) })
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(info)
            addView(buttons)
        }
    }

    private fun saveCurrentDialog() {
        val svc = requireService() ?: return
        val steps = svc.stepController.state.value.steps
        if (steps.isEmpty()) {
            statusText.text = "Nothing to save yet: record steps first (step 2)."
            return
        }
        val app = selectedApp()
        val input = EditText(this).apply {
            hint = "Workflow name"
            setText("${app?.appName ?: "App"} workflow")
            selectAll()
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Save ${steps.size} steps")
            .setMessage("A saved workflow with the same name is replaced (its schedule is kept).")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().trim().ifEmpty { "Workflow" }
                val existing = WorkflowLibraryStore.load(this).workflows.firstOrNull { it.name.equals(name, ignoreCase = true) }
                val wf = (existing ?: LibraryWorkflow(name = name, steps = steps)).copy(
                    name = name,
                    steps = steps,
                    targetPackage = app?.packageName ?: svc.targetPackage,
                    targetAppName = app?.appName,
                    updatedAt = System.currentTimeMillis()
                )
                WorkflowLibraryStore.upsert(this, wf)
                WorkflowScheduler.schedule(this, wf)
                statusText.text = "Saved \"$name\"."
                refreshLibrary()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadWorkflow(wf: LibraryWorkflow, run: Boolean) {
        val svc = requireService() ?: return
        wf.targetPackage?.let { pkg ->
            installedApps.indexOfFirst { it.packageName == pkg }.takeIf { it >= 0 }?.let { appSpinner.setSelection(it) }
        }
        svc.targetPackage = wf.targetPackage
        svc.stepController.loadWorkflowForStepReplay(wf.steps)
        showSteps(wf.steps)
        if (!run) {
            statusText.text = "Loaded \"${wf.name}\". Use step 3 to test or edit it; Save again to keep changes."
            return
        }
        val key = apiKeyInput.text.toString().trim()
        svc.configureAiJudge(key)
        svc.stepController.aiFallbackEnabled = prefs.getBoolean(KEY_FALLBACK, false) && key.isNotEmpty()
        svc.showStepDebuggerOverlay()
        if (svc.restartTargetApp()) {
            statusText.text = "Running \"${wf.name}\" from the start of the app."
            appSpinner.postDelayed({ svc.stepController.runAll() }, 1000L)
        } else {
            statusText.text = "Could not open the app for \"${wf.name}\"."
        }
    }

    private fun confirmDelete(wf: LibraryWorkflow) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Delete \"${wf.name}\"?")
            .setMessage("Its steps and schedule are removed from this phone. This can't be undone.")
            .setPositiveButton("Delete") { _, _ ->
                WorkflowScheduler.cancel(this, wf.id)
                WorkflowLibraryStore.delete(this, wf.id)
                statusText.text = "Deleted \"${wf.name}\"."
                refreshLibrary()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** One-time (date + time) or weekly (days + time) schedule, with an on/off switch. */
    private fun scheduleDialog(wf: LibraryWorkflow) {
        if (!WorkflowScheduler.canScheduleExact(this) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android 12+: exact alarms need "Alarms & reminders"; without it runs may start minutes late.
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, android.net.Uri.parse("package:$packageName")))
            }
            statusText.text = "Allow \"Alarms & reminders\" for OmniFlow so scheduled runs start on time, then tap Schedule again."
            return
        }
        val current = wf.schedule ?: WorkflowSchedule(
            type = ScheduleType.WEEKLY, hour = 11, minute = 58, weekdays = listOf(java.time.LocalDate.now().dayOfWeek)
        )
        var type = current.type
        var date = current.dateEpochDay?.let { java.time.LocalDate.ofEpochDay(it) } ?: java.time.LocalDate.now().plusDays(1)
        var hour = current.hour
        var minute = current.minute
        val days = current.weekdays.toMutableSet()

        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 16, 48, 0) }
        val enabledCheck = CheckBox(this).apply { text = "Schedule on"; isChecked = current.enabled }
        val onceRadio = android.widget.RadioButton(this).apply { text = "Once, on a date"; id = View.generateViewId() }
        val weeklyRadio = android.widget.RadioButton(this).apply { text = "Every week, on these days"; id = View.generateViewId() }
        val typeGroup = android.widget.RadioGroup(this).apply {
            addView(onceRadio); addView(weeklyRadio)
            check(if (type == ScheduleType.ONCE) onceRadio.id else weeklyRadio.id)
        }
        val dateBtn = Button(this).apply { isAllCaps = false }
        val timeBtn = Button(this).apply { isAllCaps = false }
        val dayRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        java.time.DayOfWeek.values().forEach { d ->
            dayRow.addView(CheckBox(this).apply {
                text = d.getDisplayName(java.time.format.TextStyle.NARROW, java.util.Locale.ENGLISH)
                isChecked = d in days
                setOnCheckedChangeListener { _, on -> if (on) days.add(d) else days.remove(d) }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
        val preview = helpText("")

        fun draft() = WorkflowSchedule(
            enabled = enabledCheck.isChecked, type = type, dateEpochDay = date.toEpochDay(),
            hour = hour, minute = minute, weekdays = java.time.DayOfWeek.values().filter { it in days }
        )
        fun refresh() {
            dateBtn.text = "Date: " + date.format(java.time.format.DateTimeFormatter.ofPattern("EEE, d MMM yyyy", java.util.Locale.ENGLISH))
            timeBtn.text = "Start time: %02d:%02d".format(hour, minute)
            dateBtn.visibility = if (type == ScheduleType.ONCE) View.VISIBLE else View.GONE
            dayRow.visibility = if (type == ScheduleType.WEEKLY) View.VISIBLE else View.GONE
            val next = ScheduleCalc.nextRun(draft(), ZonedDateTime.now())
            preview.text = ScheduleCalc.describe(draft()) + "\n" +
                (next?.let { "Next run: " + ScheduleCalc.formatRunTime(it) } ?: "Will not run (off, date passed, or no day chosen).")
        }
        typeGroup.setOnCheckedChangeListener { _, checked -> type = if (checked == onceRadio.id) ScheduleType.ONCE else ScheduleType.WEEKLY; refresh() }
        enabledCheck.setOnCheckedChangeListener { _, _ -> refresh() }
        dayRow.let { row -> (0 until row.childCount).forEach { (row.getChildAt(it) as CheckBox).setOnClickListener { refresh() } } }
        dateBtn.setOnClickListener {
            android.app.DatePickerDialog(this, { _, y, m, d -> date = java.time.LocalDate.of(y, m + 1, d); refresh() },
                date.year, date.monthValue - 1, date.dayOfMonth).show()
        }
        timeBtn.setOnClickListener {
            android.app.TimePickerDialog(this, { _, h, mi -> hour = h; minute = mi; refresh() }, hour, minute, true).show()
        }
        listOf(enabledCheck, typeGroup, dateBtn, dayRow, timeBtn, preview).forEach { box.addView(it) }
        refresh()

        android.app.AlertDialog.Builder(this)
            .setTitle("Schedule \"${wf.name}\"")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Save") { _, _ ->
                val sched = draft()
                WorkflowLibraryStore.update(this, wf.id) { it.copy(schedule = sched) }
                val next = WorkflowLibraryStore.get(this, wf.id)?.let { WorkflowScheduler.schedule(this, it) }
                statusText.text = "\"${wf.name}\": " + ScheduleCalc.describe(sched) +
                    (next?.let { ". Next run " + ScheduleCalc.formatRunTime(it) + "." } ?: ". Nothing scheduled.")
                refreshLibrary()
            }
            .setNeutralButton("Remove schedule") { _, _ ->
                WorkflowLibraryStore.update(this, wf.id) { it.copy(schedule = null) }
                WorkflowScheduler.cancel(this, wf.id)
                statusText.text = "Schedule removed from \"${wf.name}\"."
                refreshLibrary()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSteps(steps: List<CompiledWorkflowStep>) {
        stepsText.text = if (steps.isEmpty()) "" else "Current steps:\n" + steps.mapIndexed { i, s ->
            buildString {
                append("${i + 1}. ${s.label}  [${s.operation.name.lowercase()}; ${s.matcher.describe()}]")
                s.scrollInfo?.let { append("\n     ↳ Recorded: ").append(it.summary()) }
                s.screenBefore?.let { append("\n     ↳ Starts on screen showing: ").append(it.describe()) }
                s.dateRule?.let { append("\n     ↳ Rolling date: +${it.daysAheadOffset} days") }
                    ?: s.recordedDateOffsetDays?.let { append("\n     ↳ Tapped date was +$it days ahead: set +Days $it in ✎ Edit to make it roll daily") }
            }
        }.joinToString("\n")
    }

    /** Drafts a specific AI goal from the compiled steps (the user should still check names/dates). */
    private fun goalFromSteps(steps: List<CompiledWorkflowStep>, appName: String?): String = buildString {
        append("In ${appName ?: "the app"}, complete this flow in order:\n")
        steps.forEachIndexed { i, s ->
            val what = when (s.operation) {
                StepOperation.TAP_TARGET -> "Tap ${s.matcher.requiredKeywords.joinToString(" / ").ifEmpty { s.label }}"
                StepOperation.MULTI_TAP_KEYWORD -> "Tap the '${s.matcher.buttonKeyword ?: "action"}' button"
                StepOperation.TYPE_TEXT -> "Type '${s.inputText.orEmpty()}' into the field"
                StepOperation.SCROLL_UNTIL_MATCH -> "Scroll until you see " + (
                    s.matcher.requiredKeywords.joinToString(" / ").ifEmpty { s.matcher.buttonKeyword ?: "the target item" })
                StepOperation.SCROLL_ALL_THE_WAY -> "Scroll to the end of the list"
                StepOperation.PULL_TO_REFRESH -> "Pull down to refresh"
                StepOperation.BACK -> "Go back"
            }
            append("${i + 1}. $what\n")
        }
        append("Skip anything marked FULL, BOOKED or SOLD OUT. ")
        append("Stop (COMPLETE) when the last step is done and a confirmation is visible; ABORT if it is not possible.")
    }

    private fun requireService(): UiAutomationService? =
        UiAutomationService.instance ?: run {
            statusText.text = "Enable the Accessibility Service first (step 1)."
            null
        }

    private fun selectedApp(): InstalledAppItem? = appSpinner.selectedItem as? InstalledAppItem

    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "?"

    private fun sectionLabel(text: String) = TextView(this).apply {
        this.text = text
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, 32, 0, 8)
    }

    private fun helpText(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(Color.GRAY)
        setPadding(0, 4, 0, 12)
    }

    private fun afterChange(block: (String) -> Unit) = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = block(s?.toString().orEmpty())
    }

    private fun loadLaunchableApps(): List<InstalledAppItem> {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        return pm.queryIntentActivities(mainIntent, 0)
            .mapNotNull { resolveInfo ->
                val pkg = resolveInfo.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == packageName) return@mapNotNull null
                val label = resolveInfo.loadLabel(pm)?.toString() ?: pkg
                InstalledAppItem(label, pkg)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.appName.lowercase() }
    }

    /** @return true if the app was launched. */
    private fun launchSelectedApp(): Boolean {
        val selected = selectedApp() ?: run { statusText.text = "Pick a target app first."; return false }
        prefs.edit().putString(KEY_TARGET, selected.packageName).apply()
        val intent = packageManager.getLaunchIntentForPackage(selected.packageName)
        if (intent == null) {
            statusText.text = "${selected.appName} has no launch screen, open it manually."
            return false
        }
        return runCatching {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            true
        }.getOrElse {
            statusText.text = "Could not open ${selected.appName}: ${it.message}"
            false
        }
    }
}

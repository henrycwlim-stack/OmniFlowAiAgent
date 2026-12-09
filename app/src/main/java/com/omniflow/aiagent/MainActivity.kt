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
import com.omniflow.aiagent.workflow.CompiledWorkflowStep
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
    private lateinit var stepsText: TextView
    private lateinit var runLogText: TextView
    private lateinit var appSpinner: Spinner
    private lateinit var recordToggleBtn: ToggleButton
    private lateinit var apiKeyInput: EditText
    private lateinit var keyStateText: TextView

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
                    appSpinner.postDelayed({ svc.stepController.runAll() }, 1500L) // let the app open first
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
            versionText, serviceStateText, enableServiceBtn,
            targetAppLabel, appSpinner, recordToggleBtn, touchRecCheck, stepDebuggerBtn, runAllBtn, stopRunBtn, editorHelp,
            aiLabel, apiKeyInput, showKeyCheck, keyStateText, aiFallbackCheck,
            goalInput, goalHelp, exampleGoalBtn, goalFromStepsBtn, screenshotCheck, runAiAgentBtn, stopAiBtn,
            statusText, runLogText, stepsText
        ).forEach { layout.addView(it) }
        scrollView.addView(layout)
        setContentView(scrollView)
    }

    override fun onResume() {
        super.onResume()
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

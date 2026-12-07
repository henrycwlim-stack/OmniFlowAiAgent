# OmniFlow AI Agent — Universal Android Workflow & Sub-Second Multi-Tap Automation

## Overview
**OmniFlow AI Agent** (`com.omniflow.aiagent`) is an app-agnostic Android automation framework built on `AccessibilityService` and the Gemini API.

See **REVIEW_NOTES.md** for the v1.0.1 review: defects found against the functional spec and how each was fixed.

## Included Capabilities
1. **Universal App Picker (`MainActivity`)**: lists launchable apps, shows live service state, records only the selected app.
2. **Accessibility Recorder (`UiAutomationService`)**: captures clicks, scrolls (with direction) and text input semantically: package, view id, text, bounds.
3. **AI UI Judge (`GeminiJudgeClient`, `AgentController`, `AgentActionExecutor`)**: Gemini structured-JSON decisions over the UI tree (plus an optional Android 11+ screenshot). Max 30 steps, 5-action history window, Stop button. Optional fallback for failed replay steps.
4. **Sub-Second Multi-Tap Dispatcher (`ActionDispatcher`)**: 1–10 strokes in one gesture (`25 ms` press + `45 ms` gap = `350 ms` for 5 taps). Floors: ≥15 ms press, ≥40 ms gap.
5. **Replay & Scheduling (`WorkflowReplayEngine`, `SemanticMatcher`, `DateAndDropSchedulers`)**:
   - Waits for loading spinners and a stable layout before acting.
   - Scrolls inside the detected list/carousel, all the way or until a card matches `keywords + date + time`, skipping cards marked `FULL`, `BOOKED`, `SOLD OUT` (whole-word).
   - Rolling `+N days` dates with weekday blocking (e.g. Tue/Wed); 12h/24h session-time aliases.
   - Exact wall-clock drop (default 12:00:00) → immediate pull-to-refresh → 4 s burst retry.
6. **Step-by-Step Overlay Debugger (`StepEditorOverlayManager`)**: Run / Dry-Run / Retry / Stop / Prev / Skip / Delete, inline editing of keywords, exclusions, time, button, Tue/Wed, +Days, drop time. Minimisable; passes touches through while gestures run.
7. **Persistence (`WorkflowStore`)**: the compiled workflow is saved to app-private storage and restored automatically.

## How to Build APK in Android Studio
1. Extract `OmniFlowAiAgent.zip`.
2. Open the `OmniFlowAiAgent` folder in **Android Studio (Ladybug or newer)**. If prompted, let it set up the Gradle 8.9 wrapper.
3. Let Gradle sync, then **Run** or **Build > Build Bundle(s) / APK(s) > Build APK(s)**.
4. On Android 13+, open **App Info > ⋮ > Allow restricted settings**, then enable **OmniFlow AI Agent** under **Settings > Accessibility**.

## Typical flow
1. Pick the target app → **Start Recording** (the app opens) → perform the flow once → return → **Stop Recording**.
2. **Launch App & Open Step-by-Step Editor** → for each step: review, amend, **Dry-Run**, then **Run Step**.
3. For a timed release: on the date/session step set **+Days** (e.g. 28), tick **Drop @** (12:00:00), then **Run Step** and leave the screen on.

# OmniFlow AI Agent — Code Review & Refinement Notes (v1.0.16)

Reviewed against *OmniFlowAiAgent_Functional_Specifications.docx* (v1.0, 7 Dec 2026).

**How this was verified:** every source file was compiled with Kotlin 2.0.21 + the kotlinx-serialization plugin
against the Android API 35 `android.jar`, and again against API 28 (minSdk) to find newer-API calls. Pure logic
(date resolver, time aliases, token matching, drop scheduling, JSON persistence) was unit-tested on the JVM against
the spec's own examples. AppCompat and OkHttp were compile-stubbed (their repos were unreachable from the build box).
A full Gradle/APK build and on-device testing still need to be done in Android Studio.

---

## A. Would not build / would crash

| # | Where | Problem | Fix |
|---|-------|---------|-----|
| A1 | `MainActivity` L72 | `isChecked = false` reassigns a lambda parameter: **compile error**, the project could not build. | Reset via `button.isChecked`. |
| A2 | `WorkflowCompiler` | `compiled.removeLast()` compiles to `java.util.List.removeLast()` (API 35 only) → **`NoSuchMethodError` on Android 14 and older** the first time a typed field was compiled. Confirmed in bytecode. | Replaced with index-based updates. |
| A3 | `DropClockSynchronizer` | `Thread.onSpinWait()` is not available on all supported API levels, and the 50 ms spin ran **on the main thread**. | Spin without it, on `Dispatchers.Default`. |
| A4 | `accessibility_service_config.xml` | No `android:canTakeScreenshot="true"` → `takeScreenshot()` fails on every call, so the AI Judge never got a screenshot (FR-08). | Attribute added. |
| A5 | `ActionDispatcher` | If `dispatchGesture()` returns `false`, no callback fires → the awaiting coroutine **hung forever** (step stuck in RUNNING_STEP). | Report failure immediately; every gesture await also has a timeout. |
| A6 | `StepEditorOverlayManager` | `isSingleLine` getter is API 29; minSdk is 28. | `setSingleLine(true)`. |

## B. Logic bugs vs. the spec

| # | Spec | Problem | Fix |
|---|------|---------|-----|
| B1 | FR-04/07 | Replay read `rootInActiveWindow`. Once the overlay had focus, that **was the overlay**, so the matcher searched OmniFlow's own panel (e.g. its "Book" field) and could tap it. | `UiAutomationService.targetRoot()` picks the top-most *application* window of the target package, never the overlay. Used everywhere. |
| B2 | FR-04 | Spinner wait never saw spinners: the UI dump only kept nodes with text/clickable, and ProgressBars have neither. Any on-screen clock/countdown also made "two identical snapshots" impossible → false `NETWORK_TIMEOUT`. | Indeterminate ProgressBars (no `RangeInfo`) flagged `busy`; settle uses a layout signature with digits normalised. |
| B3 | FR-04/05 | Date/time used substring match: target **"Jan 1" matched a "Jan 14" card**, **"9:30" matched "19:30"**, exclude "FULL" hit "Fully refundable". | Whole-token matching for dates, times and excludes (`TextMatch.containsToken`). Session time also matches 12h/24h ("19:30" ⇄ "7:30 PM"). |
| B4 | FR-04 | If the card's `buttonKeyword` wasn't found, it **multi-tapped the card centre** instead. "Book" also matched "Booked"/"Booking details". | A configured button must exist in the card, otherwise the next card is tried. Buttons ranked exact > whole-word > substring, enabled & clickable preferred. |
| B5 | FR-06 | At drop time, the "immediate" refresh went through `replayAndValidate`, which first waits ≥0.5–8 s for the UI to settle. | `pullToRefreshNow()` fires at the drop instant. |
| B6 | FR-06 | Each burst retry ran the full 8 s settle, so the 4 s burst window couldn't work; burst also ran for steps whose drop was *disabled*. | 1.2 s settle per burst attempt; burst only when the drop is enabled. |
| B7 | FR-07 | Overlay save: fields weren't prefilled, so **Save erased the time pattern**, the "+Days" default of 28 **added a rolling-date filter to every step** (navigation taps then never matched), and drop settings were reset. Fields were also re-written on every countdown tick, wiping edits in progress. | Fields bind from the current step only when the step changes; blank +Days = no date rule; drop config preserved. |
| B8 | FR-05 | Overlay turned "Only Tue/Wed" into NEXT_WEEKDAY_MATCH, which picks a *later* date (+29…+34) that may not be released yet, instead of blocking off-days as the spec describes. | Rolling + weekday filter → blocked on off-days (`isAllowedWeekday=false`). Existing NEXT_WEEKDAY_MATCH rules are kept. |
| B9 | FR-07 | Overlay window was focusable → **Back and keyboard went to the overlay, not the target app**. Injected taps landing under the panel hit the panel. | Not focusable except while editing; touch pass-through during gestures; FLAG_KEEP_SCREEN_ON so countdowns aren't interrupted. |
| B10 | FR-04 | Swipes used fixed screen fractions (carousel assumed at 22 % height) and fast 180–220 ms flings that could skip entries. Boundary test compared the whole screen. | Swipes inside the detected scroll container, slower strokes, boundary = container content unchanged. |
| B11 | FR-02 | Typing blind-tapped a guessed rectangle when no match was found. | Resolves the field by view id → focused → near the matched card → first editable; fails with `EDIT_TEXT_NOT_FOUND` otherwise. IME Enter only if the field supports it. |
| B12 | FR-02 | Recorder: recorded launcher/System UI taps; click labels were whole-card concatenations (never matched); icon-only taps compiled to steps that could never match; typing in two fields merged into one; all scrolls assumed vertical; an action-button click after a scroll lost its multi-tap. | Records only the target app; one concrete label per click; view-id + recorded-bounds fallback; merge only same field; axis from scroll deltas; scroll→button becomes "scroll until visible" + MULTI_TAP step; trailing untargeted scroll → SCROLL_ALL_THE_WAY. |
| B13 | FR-08 | AI fallback was never wired (no judge passed in) and only knew how to tap. | Opt-in checkbox; recovery runs any action type through the shared `AgentActionExecutor`. |
| B14 | FR-08 | Screenshot is 50 % scale but the model wasn't told; it could return half-scale coordinates. | Prompt pins coordinates to the UI-tree bounds; schema enforces 4 integers. |
| B15 | FR-03 | Inter-tap interval wasn't clamped to the ≥40 ms floor in §6. | Clamped (tap ≥15 ms, interval ≥40 ms, ≤10 strokes). |

## C. Robustness / security / UX

- Gemini key sent in the `x-goog-api-key` header, not the URL. Calls are cancellable (Stop really stops). The AI loop aborts after 3 consecutive API errors instead of burning all 30 steps.
- The AI session lives in the service with a **Stop AI Judge** button, and waits for the target app to reach the foreground before the first decision.
- Overlay: **Stop** (cancels a running step or a drop countdown), **◀ Prev**, **Minimise**, editable **Exclude** list, editable drop time (`HH:mm:ss`, default 12:00:00), last-result line, Run becomes **↻ Retry** after a failure. Countdown shows h/m/s.
- Workflow persisted to app-private `files/workflow.json` (keywords and settings only; no UI trees or screenshots) and restored when the service reconnects.
- `allowBackup="false"` (the API key sits in app-private SharedPreferences).
- Bitmaps recycled after screenshots; real display size used for gestures (old code used `Resources.getSystem()`, which can exclude the nav bar).

## E. v1.0.2 follow-up fixes

| # | Problem | Fix |
|---|---------|-----|
| E1 | Exclude "FULL" also skipped classes titled "Full Body HIIT". | Per-node rule: a node equal to the term (any case) excludes (badge "Full"); a single ALL-CAPS term must appear in capitals ("Class FULL" yes, "Full Body" no); phrases ("Session full", "SOLD OUT") match whole-word, any case. 10 new tests. |
| E2 | With the step editor open, the autonomous AI Judge's taps landed on the overlay. | Overlay is touch-pass-through for the whole AI session. |
| E3 | First tap on an editor field could need a second tap before the keyboard appeared. | Field is focused and the keyboard requested explicitly after the window becomes focusable. |

## F. v1.0.3: fixes from on-device testing

| # | Reported | Cause | Fix |
|---|----------|-------|-----|
| F1 | Step 2 didn't open the target app. | v1.0.0 never launched it on record; v1.0.2 did but gave no feedback if launch failed. | Recording opens the app, aborts cleanly if it can't. The app version now shows at the top of the main screen. |
| F2 | Step-by-step editing didn't work. | The panel was not focusable, so tapping a field gave no keyboard; the focus-toggle workaround was unreliable. | Explicit **✎ Edit** mode: the panel becomes focusable only while editing (keyboard works normally), with Save / Cancel / Back. Form is scrollable, validates input, and now also edits step name, tap count and text-to-type. Control bar shows what each step does. |
| F3 | Gemini key not saved. | Saved only when step 3/4 was pressed, and step 4 returned *before* saving if the goal was empty. | Key (and goal, checkboxes) saved as you type; "Key saved (…last 4)" confirmation; Show-key toggle. |
| F4 | Unclear what to write as the AI goal. | No guidance. | On-screen guidance, "Insert example goal", and "Build goal from recorded steps". |
| F5 | Hard to tell what was recorded. | Only counts were shown. | Compiled step list shown on the main screen after recording. |

## G. v1.0.4: date strips, scroll recording, editor

| # | Change |
|---|--------|
| G1 | **Rolling date clears the fixed date.** Typing +Days in ✎ Edit removes date labels such as "Mon, Jan 4" or "Tue 5" from *Must contain text* and says what it removed. The run also ignores any leftover fixed date when a rolling rule is set (covers older saved steps). The editor shows "Today → … · Tomorrow → …", and a **Use +28** button fills in the offset of the date you actually tapped while recording. |
| G2 | **Scroll recording.** Each scroll step records horizontal vs vertical, its direction, how many items were passed (e.g. "passed 28 items (#1 → #29 of 60), then tapped 'Mon, Jan 4'"), and which strip/list was scrolled. Evidence used, in order: scroll deltas, list shape (1 row × N columns), scroll offsets, container shape. Apps that do not report positions are labelled as such. Replay prefers the recorded strip/list. |
| G3 | **Editable scroll direction:** → ← ↓ ↑ selector, plus "Tap when found". |
| G4 | **+ Step and step type:** insert a step after the current one; change any step's type (Tap, Multi-tap button, Scroll until found, Scroll to end, Type text, Pull to refresh, Back). Fields shown adapt to the type; Save validates. |
| G5 | **Split dates:** a tab that shows "Tue" and "5" (or "Tue" / "Jan 5") as separate texts now matches. Weekday + day-number aliases ("Tue 5", "5 Tue") are used only when no full date matches, so "Tue 15" never matches "Tue 5". Recorded tap labels keep both parts ("Tue 5"). |

## H. v1.0.5: screen checks and Run All with automatic recovery

**Expected screen per step.** While recording, each action snapshots the screen it happened on (window class + stable texts:
no dates, times or counters). The compiler keeps the texts that are *unique* to that screen (e.g. "Class Schedule"),
so bottom-navigation labels shared between screens do not count. A step's screen matches when at least half of its
texts are visible. Editable in ✎ Edit ("Must start on screen showing"), plus "After this step, expect text"
(e.g. "Booking confirmed") checked after the step.

**▶▶ All (Run All).** Runs every step from the current one. Before each step it waits for loading to finish and checks the
screen. On a wrong screen or a failed step it recovers, escalating with each attempt:

| Attempt | Recovery |
|---|---|
| 1 | Wait up to 10 s more for the screen (slow network) |
| 1–2 | Press Back (up to 2×): closes pop-ups / undoes a wrong jump |
| any | After each action, resume from the failing step if its screen is showing, else from the latest earlier step whose screen is showing |
| 3 | Restart the app from its launcher screen (task cleared, login kept) and resume from the matching step |
| last | AI Judge (only if "Use AI Judge to recover" is ticked) |
| — | Give up with a notification saying which step and why |

Limits: 3 recoveries per step, 8 per run, 2 app restarts per run, 10 minutes of active run time (drop-time waiting not counted).
**Booking safety:** once a booking step (multi-tap, or a tap on Book/Reserve/Buy/Confirm/Claim/Submit) has fired, it is never
repeated, recovery never goes back before it, and the app is not restarted. If its confirmation check fails, the run stops and
asks you to check the app. A drop-time step that already fired is retried immediately, not rescheduled for tomorrow.

**Notifications & Stop.** An ongoing notification shows progress with a **Stop** action; a final notification reports success or
where it stopped (Android 13+ asks for notification permission). The editor panel now ignores touches only while a gesture is
injected, so ■ Stop stays tappable during long runs. The last log lines show in the panel and on the main screen.

## I. v1.0.6: touch-layer recording, OCR fallback, booking replies

**Why taps were missing (Healthy 365 test).** 29 raw events = 7 + 22 scrolls, zero clicks: the app never sends Android's
"view clicked" event, so Explore / Events / date tab / event card / Book were invisible to the recorder.

**Touch-layer recording (default on).** While recording, a see-through OmniFlow layer catches every tap and swipe, records the
element under the finger (texts, card title via `TapLabel`, time such as "8am", view id, list position, screen snapshot), then
re-injects the same gesture into the app. A REC bar offers ◀ Back (recorded as a Back step) and ■ Stop (compiles and returns to
OmniFlow). The layer steps aside while the keyboard is open (typing is recorded from text-change events) and never records its
own re-injected gestures. The app's own click events are ignored while it is on, so nothing is recorded twice.

Your flow now compiles to: Tap 'Explore' → Tap 'Events' → Scroll → until 'Tue, Jan 5' & tap (+27 days recorded) →
Scroll ↓ until 'Jumping® Fitness @ Far East Plaza' at 8am & tap (skipping FULL/BOOKED cards) → Multi-tap 'Book'.

**OCR fallback (Android 11+).** ML Kit on-device text recognition (bundled Latin model, offline) labels taps on elements with no
accessibility text, and finds targets on screens that expose fewer than 3 texts. OmniFlow's own panels are excluded from OCR.

**Times.** "8am", "7.15am", "12.45pm" and "19:30"/"7:30 PM" all match each other.

**Booking replies (Run All).** After a booking tap (Book/Reserve/Buy/Confirm/Claim/Submit) Run All reads the app's reply:

| App shows | Result |
|---|---|
| "This session is full", "Session full", "Fully booked", "Sold out"… | Not booked: stop and notify (checked first) |
| "Try Again", "Something went wrong", "Network error", "No internet"… | Back to the event card at once and book again (max 5) |
| "Booked", "Booking confirmed", "Successfully booked"… (+ "After this step, expect") | Booked: continue / finish |
| nothing within 10 s | Stop and ask you to check (no blind re-booking) |

Before tapping, an event card already showing "Booked" is not tapped again, and a full one stops the run. In a Book → Confirm
chain only the last tap waits for the reply. All lists and the retry count are editable per step (✎ Edit → Booking reply).

## J. v1.0.7: saved workflows and schedules

- **Save** the current (tested) steps as a named workflow; the main screen lists them with **Load**, **Run now**, **Schedule**, **Delete**
  (delete asks first). Saved in app-private `library.json`; saving under an existing name replaces it and keeps its schedule.
- **Schedule** per workflow: **once** on a date at a time, or **weekly** on chosen days at a time; on/off switch; shows the next run.
- Alarms use `AlarmManager.setAlarmClock` (exact, fires in Doze). Android 12+ asks once for "Alarms & reminders"; without it an
  inexact alarm is used (may be minutes late). Alarms are restored after reboot, app update and clock/time-zone changes.
- At run time: the screen is woken; if the phone is locked OmniFlow notifies and waits up to 3 minutes for unlock (it cannot
  enter a PIN); then it opens the app from its start screen and runs all steps with recovery and booking-reply checks.
  The result is stored on the workflow ("Last run …") and notified. Weekly schedules set their next alarm first; one-time
  schedules switch off after firing. A run that would overlap another run or a recording is skipped and notified.
- Tip: for a 12:00 release, schedule ~11:58; the run waits at the step whose "Run at time" is 12:00:00.

## K. v1.0.8: speed (continuous, sub-second scroll and tap)

| Where time went (v1.0.7) | Now |
|---|---|
| Before every step: two identical screen snapshots 250 ms apart (≥ 0.5 s) | Steps with a target poll for **that target** and act the moment it is there and steady (nothing moved for 80 ms); re-checked on every screen-change event, not on a timer |
| "Settled" = snapshot comparison every 250 ms | Event-driven: no spinner and no change event for 120 ms; screens that never stop animating fall back to two snapshots 150 ms apart |
| Each scroll: 450 ms slow swipe + 450 ms pause + ≥ 0.5 s settle ≈ 1.4 s | The list's own scroll action (exactly one page, never skips items, ~100–300 ms incl. animation); quick 300 ms swipe only if the list offers no action; "end of list" is reported by the list itself |
| Finding the target: full screen walk (many cross-process calls) | Asks the app for nodes containing the text in one call (`findAccessibilityNodeInfosByText`), full walk only as fallback |
| 70 ms before each gesture (panel pass-through) | 30 ms (40 ms while recording) |
| Booking reply polled every 300 ms after a 250 ms pause | Re-read on every screen change |
| Run now / scheduled start: 2.5 s pause | 1 s (first step waits for its own target) |
| Accessibility events batched every 50 ms | Delivered immediately (`notificationTimeout=0`) |
| Drop-time retries every 250 ms | Every 100 ms |

Expected per-step time is now dominated by the app itself (network/animation): a tap on a visible target ≈ 0.1–0.2 s,
one page of scrolling ≈ 0.1–0.3 s, the 5-tap booking burst 0.35 s.

## L. v1.0.9: search, take any open event, keep refreshing until one opens

**Any available result** (option on a Tap or Scroll-until-found step): picks the first result card, top to bottom, in the main
list that shows none of the exclude labels (default FULL, Session full, Fully booked, BOOKED, SOLD OUT; add e.g. "Payment
Required" if wanted). Cards = tappable elements with 2+ texts, so date tabs, filters and buttons are never picked; a card inside
another card is ignored. Must-contain text, date and time still narrow it ("any Badminton at 8am").

**Keep trying until found** (same steps): when nothing qualifies, wait the interval (default 10 s, minimum 5 s), refresh, check
again, until something qualifies or the time limit passes (default 30 min). Refresh = pull down (scrolls the list back to the top
first), re-run the search (re-types the nearest earlier Type step and submits), or none. Panel shows "Watching · check 37: nothing
available · next check in 8 s"; the notification shows progress and Stop. Watching time does not count towards Run All's 10-minute
active limit; running out of time ends the run with "nothing became available" (no recovery attempts).

**Lost race:** if the event page (before tapping Book) or the reply (after) says full, Run All returns to the watched results
(Back until that screen shows) and keeps watching, within the same time limit (max 30 lost races). One successful booking ends the
watching; the booking-tap never repeats after "Booked".

Typical setup: Tap Explore → Tap Events → Tap search → Type "badminton" → Scroll-until-found with **Any available** +
**Keep trying** → Multi-tap Book.

## M. v1.0.10: fixes from the "detox yoga outram" search screen

- Taps the matched text (card title, e.g. "Detox Yoga") instead of the card's middle, so floating buttons such as **Map View**
  that cover the lower part of the bottom card are not hit. Cards without a title match are tapped in their upper part.
- Anything containing a text field (the search box showing "detox yoga outram") is never treated as a result.
- When cards are guessed from list children (apps that mark nothing tappable), 3+ texts are required, so day headers like
  "Monday, 21 December · 1 event found" are not taken for events.

## N. v1.0.11: watch a single event page

- **Keep trying on this page** is now available on the booking (multi-tap) step. While the page shows a "not booked" text
  ("This session is full", "Session full", …) or the button is missing, it waits the interval (now down to **1 s**), refreshes,
  and checks again; as soon as the button (e.g. **Book Now**) appears it fires the multi-tap and reads the reply.
  If the place is lost at the last moment it stays on the page and keeps watching (same time limit, max 30 lost races).
- New refresh choice **go back & reopen the page** (Back, then repeat the step that opened it), for pages without pull-to-refresh.
- Each check after a refresh waits at most 1.5 s for the button (not 8 s), so the cycle is the interval + the refresh (~0.5–1 s).
- Button matching is now whole-word on button-sized labels (≤ 30 characters): "Book" matches "Book Now" but never
  "Popular sessions get booked quickly…" or "Booked".

## O. v1.0.12: error messages on screen

Before every step (and before Run All's screen check), and again if a step fails, OmniFlow looks for an error message
("Something went wrong", "Network error", "No internet", "Try Again", "Unable to load", "Timed out", "Server error"… plus the
step's own booking-retry texts). While one is showing it refreshes **every 1 s**: taps the app's own **Try Again / Retry / Reload /
Refresh** button if there is one, otherwise closes an **OK / Close** pop-up, otherwise pulls down to refresh. As soon as the
message is gone it runs the same step again (up to 5 times per step; gives up if an error stays for 2 minutes).
Normal Healthy 365 texts ("This session is full", "Popular sessions get booked quickly…") are not treated as errors.

## P. v1.0.13: search shows the default list instead of the results

After every "Type text" (search) step OmniFlow checks the list. It is the wrong list when:
- the list is exactly the same as before the search was typed (the app didn't reload), or
- a search word appears nowhere in the results (e.g. "detox" missing), or
- an optional "Correct results always show" text (step editor → Search results) is missing.
- (v1.0.14) the screen is the app's default list: a row of 3+ short day tabs ("Today", "Tomorrow", "Tue, Dec 15"…), or
  "Enter Partner Code" with no "N event(s) found". Real Healthy 365 search results have full date headings
  ("Tuesday, 15 December") with "1 event found" and no day tabs.
"No events found" is accepted as a real answer (Keep trying handles it).
Recovery: clear the box and search again on the same page once; if still wrong, Back to the previous page (until the
screen of the step that opened Events shows), re-run that step to open Events again, wait for the Events screen and
search again — up to 3 times. Then the step fails with SEARCH_NOT_APPLIED and Run All's recovery takes over.
Untick the check in the editor if an app's search matches on hidden fields.

## Q. v1.0.15: floating run bar with Pause

While Run All (or a watching step) runs, the panel shrinks to a small draggable bar over the target app (top right,
drag by ⠿ or the status text): status line, a big orange **⏸ PAUSE**, a red **■ Stop**, and ⤢ to open the full panel.
Pause: OmniFlow holds before its next tap/scroll (PauseGate, checked in every injected gesture, each step start, Run All's
loop, the watch countdown, the error wait and the booking-reply wait). The bar turns brown and the button becomes green
**▶ RESUME**; your own touches go straight to the app. A gesture held by Pause is not sent (the screen may have changed):
the step reports it, then after Resume Run All re-checks the screen and looks for the target again (recovery as usual).
Paused time does not count towards the run limit, the keep-trying limit, the 2-min error wait or the booking-reply wait.
The full panel also has ⏸ Pause / ▶ Resume. Stop and the end of a run clear the pause.

## R. v1.0.16: unattended runs

Android only lets an accessibility service tap the app that is on screen, with the screen on. So during Run All:
- **Screen kept on** (dimmed wake lock, WAKE_LOCK) from start to finish, even if the OmniFlow bar is closed; released on
  finish/Stop (4 h safety cap).
- **Target app kept in front**: every second, if another app has been in front for ~2 s and the run isn't paused, OmniFlow
  brings the target app's task back exactly where it was (no restart). Paused = you may use other apps freely.
  Caution: if a booking opens an outside app (e.g. a browser for payment), pause first or it will be pulled back.
- **Battery**: main screen button "Let OmniFlow run without battery limits" (shown until granted) opens Android's
  ignore-battery-optimisation request (REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).
- **Notification**: Pause / Resume and Stop actions; title shows PAUSED while paused.

## D. Known limits (not changed)

- Drop precision depends on the device clock. Keep automatic network time on.
- `SCROLL_UNTIL_MATCH` during a burst rescans from the current scroll position.
- Screen checks rely on the app exposing text to accessibility. Screens drawn as pure images/canvas (some games, Flutter without semantics) have no texts, so their steps run without a screen check (blind retry only).
- The touch layer replays one-finger gestures only (no pinch-zoom). The phone's own navigation Back button is not recorded; use ◀ Back on the REC bar.
- A card excluded as BOOKED in the list cannot be opened by the list step; if you are already booked, Run All stops at that step.
- "Any available" and watching rely on accessibility text (not the OCR fallback).
- Scheduled runs need the phone unlocked (no secure lock entry), the accessibility service on, and ideally OmniFlow excluded from battery optimisation.
- Recovery logic is compile-checked and its screen matching is unit-tested, but the full Run All loop needs on-device testing.

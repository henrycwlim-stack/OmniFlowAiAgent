package com.omniflow.aiagent.agent

import android.app.Activity
import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import com.omniflow.aiagent.MainActivity
import com.omniflow.aiagent.workflow.LibraryWorkflow
import com.omniflow.aiagent.workflow.ScheduleCalc
import com.omniflow.aiagent.workflow.WorkflowLibraryStore
import java.time.ZonedDateTime

/**
 * Sets one alarm per scheduled workflow. Uses AlarmManager.setAlarmClock (exact, fires in Doze) when the
 * "Alarms & reminders" permission is granted; otherwise an inexact alarm that may fire a few minutes late.
 */
object WorkflowScheduler {
    const val ACTION_RUN = "com.omniflow.aiagent.RUN_SCHEDULED_WORKFLOW"
    const val EXTRA_ID = "workflow_id"

    private fun alarmManager(ctx: Context) = ctx.getSystemService(AlarmManager::class.java)

    fun canScheduleExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager(ctx)?.canScheduleExactAlarms() == true

    private fun runIntent(ctx: Context, id: String): PendingIntent = PendingIntent.getBroadcast(
        ctx, id.hashCode(),
        Intent(ctx, ScheduleReceiver::class.java).setAction(ACTION_RUN).putExtra(EXTRA_ID, id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** (Re)sets the alarm of [wf]. @return the next run time, or null when nothing is scheduled. */
    fun schedule(ctx: Context, wf: LibraryWorkflow): ZonedDateTime? {
        val am = alarmManager(ctx) ?: return null
        val pi = runIntent(ctx, wf.id)
        am.cancel(pi)
        val next = wf.schedule?.let { ScheduleCalc.nextRun(it, ZonedDateTime.now()) } ?: return null
        val at = next.toInstant().toEpochMilli()
        if (canScheduleExact(ctx)) {
            val show = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), pi)
        } else {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
        return next
    }

    fun cancel(ctx: Context, id: String) {
        alarmManager(ctx)?.cancel(runIntent(ctx, id))
    }

    /** After boot, app update, clock/time-zone change or permission change. */
    fun rescheduleAll(ctx: Context) {
        WorkflowLibraryStore.load(ctx).workflows.forEach { schedule(ctx, it) }
    }
}

/** Alarm fired: hand the run to the accessibility service (it does the taps). */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != WorkflowScheduler.ACTION_RUN) return
        val id = intent.getStringExtra(WorkflowScheduler.EXTRA_ID) ?: return
        val svc = UiAutomationService.instance
        if (svc == null) {
            val name = WorkflowLibraryStore.get(context, id)?.name ?: "A scheduled workflow"
            RunNotifier.ensureChannel(context)
            RunNotifier.result(context, "OmniFlow could not start \"$name\"",
                "The OmniFlow accessibility service is off. Turn it on in Settings → Accessibility.")
            WorkflowLibraryStore.update(context, id) { it.copy(lastRunAt = System.currentTimeMillis(), lastResult = "Not started: accessibility service off") }
            WorkflowLibraryStore.get(context, id)?.let { WorkflowScheduler.schedule(context, it) }
            return
        }
        svc.runScheduledWorkflow(id)
    }
}

/** Restores alarms (Android clears them on reboot, update, or time change). */
class ScheduleRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        WorkflowScheduler.rescheduleAll(context)
    }
}

/** Invisible screen that turns the display on and asks to dismiss a swipe lock before a scheduled run. */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        val km = getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = finish()
                override fun onDismissCancelled() = finish()
                override fun onDismissError() = finish()
            })
        } else {
            finish()
        }
    }
}

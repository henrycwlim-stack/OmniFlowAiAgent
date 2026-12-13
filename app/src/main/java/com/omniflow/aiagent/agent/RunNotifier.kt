package com.omniflow.aiagent.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

/** Phone notifications for Run All: an ongoing "running" notice with Stop, and a final result. */
object RunNotifier {
    const val ACTION_STOP = "com.omniflow.aiagent.STOP_RUN"
    const val ACTION_PAUSE = "com.omniflow.aiagent.PAUSE_RUN"
    private const val CHANNEL = "omniflow_runs"
    private const val ID_RUNNING = 4101
    private const val ID_RESULT = 4102

    private fun nm(ctx: Context) = ctx.getSystemService(NotificationManager::class.java)

    fun ensureChannel(ctx: Context) {
        nm(ctx)?.createNotificationChannel(
            NotificationChannel(CHANNEL, "Workflow runs", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Progress and results of OmniFlow Run All"
            }
        )
    }

    fun running(ctx: Context, text: String, paused: Boolean = false) {
        val pause = PendingIntent.getBroadcast(
            ctx, 1, Intent(ACTION_PAUSE).setPackage(ctx.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getBroadcast(
            ctx, 0, Intent(ACTION_STOP).setPackage(ctx.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(if (paused) "OmniFlow is PAUSED" else "OmniFlow is running your workflow")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, if (paused) "Resume" else "Pause", pause).build())
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        runCatching { nm(ctx)?.notify(ID_RUNNING, n) }
    }

    fun result(ctx: Context, title: String, text: String) {
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { nm(ctx)?.notify(ID_RESULT, n) }
    }

    fun cancelRunning(ctx: Context) {
        runCatching { nm(ctx)?.cancel(ID_RUNNING) }
    }
}

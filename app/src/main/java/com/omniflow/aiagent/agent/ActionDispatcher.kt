package com.omniflow.aiagent.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

class ActionDispatcher(private val service: AccessibilityService) {

    /** Called around every awaited gesture (used to make the overlay touch-transparent only while injecting). */
    interface GestureHooks {
        suspend fun begin()
        fun end()
    }

    var hooks: GestureHooks? = null

    companion object {
        const val MIN_TAP_DURATION_MS = 15L
        const val MIN_MULTI_TAP_INTERVAL_MS = 40L
        const val MAX_TAPS_PER_BURST = 10
    }

    /**
     * Dispatches 1..10 taps at (x, y) as staggered strokes inside ONE GestureDescription,
     * so the whole burst runs without IPC round-trips between taps.
     * Example: 5 taps x (25 ms press + 45 ms gap) = 350 ms.
     */
    fun dispatchSubSecondMultiTap(
        x: Float,
        y: Float,
        tapCount: Int = 2,
        tapDurationMs: Long = 35L,
        intervalMs: Long = 65L,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val count = tapCount.coerceIn(1, minOf(MAX_TAPS_PER_BURST, GestureDescription.getMaxStrokeCount()))
        val duration = tapDurationMs.coerceAtLeast(MIN_TAP_DURATION_MS)
        val gap = if (count > 1) intervalMs.coerceAtLeast(MIN_MULTI_TAP_INTERVAL_MS) else 0L

        val builder = GestureDescription.Builder()
        var start = 0L
        repeat(count) {
            val tapPath = Path().apply { moveTo(x, y) }
            builder.addStroke(GestureDescription.StrokeDescription(tapPath, start, duration))
            start += duration + gap
        }
        dispatch(builder.build(), onComplete)
    }

    fun swipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long = 400L,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1L))
        dispatch(GestureDescription.Builder().addStroke(stroke).build(), onComplete)
    }

    /** Upper-middle pull-to-refresh: drag from 25% to 70% of screen height. */
    fun pullToRefresh(screenWidth: Int, screenHeight: Int, onComplete: ((Boolean) -> Unit)? = null) {
        val centerX = screenWidth * 0.5f
        swipe(centerX, screenHeight * 0.25f, centerX, screenHeight * 0.70f, 350L, onComplete)
    }

    private fun dispatch(gesture: GestureDescription, onComplete: ((Boolean) -> Unit)?) {
        val accepted = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { onComplete?.invoke(true) }
            override fun onCancelled(gestureDescription: GestureDescription?) { onComplete?.invoke(false) }
        }, null)
        // If the system refuses the gesture no callback ever fires; report failure so callers don't hang.
        if (!accepted) onComplete?.invoke(false)
    }

    // ---- suspend wrappers (with a timeout so a lost callback can never stall a replay) ----

    suspend fun multiTapAwait(target: Rect, count: Int, durationMs: Long, intervalMs: Long): Boolean =
        awaitGesture(count * (durationMs + intervalMs) + 2000L) { done ->
            dispatchSubSecondMultiTap(target.exactCenterX(), target.exactCenterY(), count, durationMs, intervalMs, done)
        }

    suspend fun tapAwait(target: Rect): Boolean = multiTapAwait(target, 1, 35L, 0L)

    suspend fun swipeAwait(sx: Float, sy: Float, ex: Float, ey: Float, durationMs: Long): Boolean =
        awaitGesture(durationMs + 2000L) { done -> swipe(sx, sy, ex, ey, durationMs, done) }

    /** Replays a recorded finger path (down-sampled to <= 24 points) at its original speed. */
    suspend fun pathAwait(points: List<android.graphics.PointF>, durationMs: Long): Boolean {
        if (points.size < 2) return false
        val step = maxOf(1, points.size / 24)
        val sampled = points.filterIndexed { i, _ -> i % step == 0 }.toMutableList()
        if (sampled.last() != points.last()) sampled.add(points.last())
        val duration = durationMs.coerceIn(40L, minOf(5000L, GestureDescription.getMaxGestureDuration()))
        return awaitGesture(duration + 2000L) { done ->
            val path = Path().apply {
                moveTo(sampled[0].x, sampled[0].y)
                for (i in 1 until sampled.size) lineTo(sampled[i].x, sampled[i].y)
            }
            dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, duration)).build(), done)
        }
    }

    suspend fun longPressAwait(x: Float, y: Float, durationMs: Long): Boolean {
        val duration = durationMs.coerceIn(500L, 3000L)
        return awaitGesture(duration + 2000L) { done ->
            val path = Path().apply { moveTo(x, y) }
            dispatch(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0L, duration)).build(), done)
        }
    }

    suspend fun pullToRefreshAwait(width: Int, height: Int): Boolean =
        awaitGesture(2500L) { done -> pullToRefresh(width, height, done) }

    private suspend fun awaitGesture(timeoutMs: Long, block: ((Boolean) -> Unit) -> Unit): Boolean {
        // Paused: wait, then don't fire the stale gesture (the screen may have changed); the step looks again.
        if (PauseGate.await() > 0L) return false
        val h = hooks
        h?.begin()
        try {
            return withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { cont ->
                    block { ok -> if (cont.isActive) cont.resume(ok) }
                }
            } ?: false
        } finally {
            h?.end()
        }
    }

    /**
     * ACTION_SET_TEXT, then (Android 11+) ACTION_IME_ENTER when the field supports it.
     */
    fun typeTextIntoNode(node: AccessibilityNodeInfo, text: String, submit: Boolean = true): Boolean {
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setSuccess = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        if (setSuccess && submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val imeEnter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER
            if (node.actionList.any { it.id == imeEnter.id }) node.performAction(imeEnter.id)
        }
        return setSuccess
    }

    fun navigateBack(): Boolean =
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
}

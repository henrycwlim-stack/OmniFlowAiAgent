package com.omniflow.aiagent.agent

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.hypot

/**
 * See-through full-screen layer used while recording. It catches every touch, reports it to [listener]
 * (which records what is under the finger and then re-injects the same gesture into the app), so
 * recording works even for apps that never send accessibility click events.
 *
 * A small REC bar at the top offers ◀ Back (recorded as a step) and ■ Stop.
 * While the keyboard is open, or while a gesture is being re-injected, the layer lets touches through.
 */
class RecordingOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val listener: Listener
) {
    interface Listener {
        fun onTap(x: Float, y: Float)
        fun onSwipe(points: List<PointF>, durationMs: Long)
        fun onLongPress(x: Float, y: Float, durationMs: Long)
        fun onBack()
        fun onStop()
    }

    private companion object {
        const val TAP_SLOP_PX = 24f
        const val LONG_PRESS_MS = 500L
    }

    private var root: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var bar: View? = null
    private var counter: TextView? = null

    private var injecting = false
    private var keyboardOpen = false

    // current gesture
    private val points = ArrayList<PointF>()
    private var downAt = 0L

    @SuppressLint("ClickableViewAccessibility")
    fun attach() {
        if (root != null) return
        val ctx = context

        val capture = View(ctx).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, ev -> handleTouch(ev); true }
        }

        val recDot = TextView(ctx).apply {
            text = "● REC"
            setTextColor(Color.parseColor("#FF5C5C"))
            textSize = 12f
            setPadding(16, 0, 16, 0)
        }
        counter = TextView(ctx).apply {
            text = "0 actions"
            setTextColor(Color.WHITE)
            textSize = 11f
            setPadding(8, 0, 16, 0)
        }
        fun barButton(label: String, onClick: () -> Unit) = Button(ctx).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(20, 6, 20, 6)
            setOnClickListener { onClick() }
        }
        val barView = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E61E1E2E"))
                cornerRadius = 40f
            }
            setPadding(8, 4, 8, 4)
            addView(recDot)
            addView(counter)
            addView(barButton("◀ Back") { listener.onBack() })
            addView(barButton("■ Stop") { listener.onStop() })
        }
        bar = barView

        val frame = FrameLayout(ctx).apply {
            addView(capture, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(barView, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = 4 })
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        windowManager.addView(frame, lp)
        root = frame
        params = lp
    }

    fun detach() {
        root?.let { runCatching { windowManager.removeView(it) } }
        root = null
        params = null
        bar = null
    }

    fun setActionCount(n: Int) {
        counter?.text = "$n action${if (n == 1) "" else "s"}"
    }

    /** True while a recorded gesture is being re-injected (touches pass through to the app). */
    fun setInjecting(value: Boolean) {
        injecting = value
        applyTouchable()
    }

    /** The keyboard belongs to the app: let typing go straight through (typed text is recorded separately). */
    fun setKeyboardOpen(value: Boolean) {
        if (keyboardOpen == value) return
        keyboardOpen = value
        applyTouchable()
    }

    fun barBounds(): Rect? {
        val b = bar ?: return null
        if (!b.isAttachedToWindow) return null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + b.width, loc[1] + b.height)
    }

    private fun applyTouchable() {
        val v = root ?: return
        val lp = params ?: return
        val passThrough = injecting || keyboardOpen
        val flag = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val newFlags = if (passThrough) lp.flags or flag else lp.flags and flag.inv()
        if (newFlags == lp.flags) return
        lp.flags = newFlags
        runCatching { windowManager.updateViewLayout(v, lp) }
    }

    private fun handleTouch(ev: MotionEvent) {
        if (injecting) return // never record our own re-injected gestures
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                points.clear()
                points.add(PointF(ev.rawX, ev.rawY))
                downAt = SystemClock.uptimeMillis()
            }
            MotionEvent.ACTION_MOVE -> {
                val last = points.lastOrNull()
                if (last == null || hypot(ev.rawX - last.x, ev.rawY - last.y) > 6f) points.add(PointF(ev.rawX, ev.rawY))
            }
            MotionEvent.ACTION_UP -> {
                if (points.isEmpty()) return
                points.add(PointF(ev.rawX, ev.rawY))
                val duration = (SystemClock.uptimeMillis() - downAt).coerceAtLeast(1L)
                val start = points.first()
                val maxMove = points.maxOf { hypot(it.x - start.x, it.y - start.y) }
                val gesture = ArrayList(points)
                points.clear()
                when {
                    maxMove <= TAP_SLOP_PX && duration < LONG_PRESS_MS -> listener.onTap(start.x, start.y)
                    maxMove <= TAP_SLOP_PX -> listener.onLongPress(start.x, start.y, duration)
                    else -> listener.onSwipe(gesture, duration)
                }
            }
            MotionEvent.ACTION_CANCEL -> points.clear()
        }
    }
}

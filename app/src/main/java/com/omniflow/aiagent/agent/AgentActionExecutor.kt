package com.omniflow.aiagent.agent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.omniflow.aiagent.ai.AgentActionType
import com.omniflow.aiagent.ai.AgentDecision
import kotlinx.coroutines.delay

/**
 * Executes one AgentDecision. Shared by the autonomous AgentController loop and by
 * WorkflowReplayEngine's optional AI fallback, so both behave identically.
 */
class AgentActionExecutor(private val service: UiAutomationService) {

    /** @return false when the action could not be performed (e.g. bounds missing for TAP). */
    suspend fun execute(decision: AgentDecision): Boolean {
        val size = service.screenSize()
        val width = size.x
        val height = size.y
        val bounds = decision.targetBounds
            ?.takeIf { it.size == 4 && it[2] > it[0] && it[3] > it[1] }
            ?.let { Rect(it[0], it[1], it[2], it[3]) }
            ?.also { it.intersect(0, 0, width, height) }
        val cx = bounds?.exactCenterX() ?: (width / 2f)
        val cy = bounds?.exactCenterY() ?: (height / 2f)
        val d = service.dispatcher

        return when (decision.action) {
            AgentActionType.TAP -> bounds != null && d.tapAwait(bounds)

            AgentActionType.MULTI_TAP -> {
                if (bounds == null) return false
                val cfg = decision.multiTapConfig
                d.multiTapAwait(bounds, cfg?.count ?: 3, cfg?.tapDurationMs ?: 30L, cfg?.intervalMs ?: 50L)
            }

            AgentActionType.SCROLL_DOWN -> {
                val top = bounds?.top?.toFloat() ?: 0f
                val h = bounds?.height()?.toFloat() ?: height.toFloat()
                d.swipeAwait(cx, top + h * 0.75f, cx, top + h * 0.30f, 450L)
            }

            AgentActionType.SCROLL_UP -> {
                val top = bounds?.top?.toFloat() ?: 0f
                val h = bounds?.height()?.toFloat() ?: height.toFloat()
                d.swipeAwait(cx, top + h * 0.30f, cx, top + h * 0.75f, 450L)
            }

            // SCROLL_LEFT reveals content on the left (finger moves right); SCROLL_RIGHT the opposite.
            AgentActionType.SCROLL_LEFT -> {
                val left = bounds?.left?.toFloat() ?: 0f
                val w = bounds?.width()?.toFloat() ?: width.toFloat()
                d.swipeAwait(left + w * 0.2f, cy, left + w * 0.8f, cy, 400L)
            }

            AgentActionType.SCROLL_RIGHT -> {
                val left = bounds?.left?.toFloat() ?: 0f
                val w = bounds?.width()?.toFloat() ?: width.toFloat()
                d.swipeAwait(left + w * 0.8f, cy, left + w * 0.2f, cy, 400L)
            }

            AgentActionType.TYPE -> {
                val text = decision.inputText.orEmpty()
                val root = service.targetRoot()
                val direct = findEditableAt(root, bounds)
                if (direct != null) {
                    d.typeTextIntoNode(direct, text)
                } else {
                    if (bounds != null) d.tapAwait(bounds)
                    delay(300L)
                    val focused = findFocusedEditable(service.targetRoot())
                    focused != null && d.typeTextIntoNode(focused, text)
                }
            }

            AgentActionType.REFRESH -> d.pullToRefreshAwait(width, height)
            AgentActionType.BACK -> d.navigateBack()
            AgentActionType.WAIT, AgentActionType.COMPLETE, AgentActionType.ABORT -> true
        }
    }

    private fun findEditableAt(root: AccessibilityNodeInfo?, target: Rect?): AccessibilityNodeInfo? {
        if (root == null || target == null) return null
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            val rect = Rect().also { node.getBoundsInScreen(it) }
            if (node.isEditable && node.isVisibleToUser && Rect.intersects(rect, target)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it) }
        }
        return null
    }

    private fun findFocusedEditable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }?.let { return it }
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n.isEditable && n.isFocused) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue.add(it) }
        }
        return null
    }
}

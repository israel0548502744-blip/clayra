package com.triposr.mobile

import android.app.Activity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.math.hypot

/**
 * Writes every touch into [CrashLog]: what was tapped (the button's text or icon name, read from
 * the screen's accessibility tree), drags and two-finger gestures, with the screen they were on.
 * Typed text is never logged.
 */
object TouchLog {
    private var downX = 0f
    private var downY = 0f
    private var downTime = 0L
    private var fingers = 1
    private var moved = false
    private var dragsInRow = 0
    private var lastDragScreen: Screen? = null

    fun onTouch(activity: Activity, ev: MotionEvent) {
        runCatching {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y; downTime = ev.eventTime; fingers = 1; moved = false
                }
                MotionEvent.ACTION_POINTER_DOWN -> fingers = maxOf(fingers, ev.pointerCount)
                MotionEvent.ACTION_MOVE -> if (hypot(ev.x - downX, ev.y - downY) > 24f) moved = true
                MotionEvent.ACTION_UP -> finish(activity, ev)
                MotionEvent.ACTION_CANCEL -> {}
            }
        }
    }

    private fun finish(activity: Activity, ev: MotionEvent) {
        val ms = ev.eventTime - downTime
        val screen = AppState.screen
        if (fingers > 1 || moved) {
            // Turning a model is dozens of drags: one line for the first, then a count.
            if (lastDragScreen == screen && dragsInRow > 0) { dragsInRow++; return }
            lastDragScreen = screen; dragsInRow = 1
            val what = if (fingers > 1) "Two-finger gesture" else "Drag ${(ev.x - downX).toInt()},${(ev.y - downY).toInt()} px"
            CrashLog.log("${what} on ${screen} (${ms} ms)")
            return
        }
        flushDrags()
        val label = runCatching { labelAt(activity, ev.x, ev.y) }.getOrNull()
        val long = if (ms > 500) " (long press)" else ""
        CrashLog.log(if (label != null) "Tap \"${label}\" on ${screen}${long}"
            else "Tap at ${ev.x.toInt()},${ev.y.toInt()} on ${screen} (no button there)${long}")
    }

    private fun flushDrags() {
        if (dragsInRow > 1) CrashLog.log("…${dragsInRow} drags in a row on ${lastDragScreen}")
        dragsInRow = 0; lastDragScreen = null
    }

    /** Text of the innermost clickable thing under (x, y) in window pixels; "" when it has no text. */
    private fun labelAt(activity: Activity, x: Float, y: Float): String? {
        val root = findRoot(activity.window.decorView) ?: return null
        var best: SemanticsNode? = null
        fun visit(n: SemanticsNode) {
            val b = n.boundsInWindow
            if (x < b.left || x > b.right || y < b.top || y > b.bottom) return
            val c = n.config
            if (SemanticsActions.OnClick in c || SemanticsActions.SetProgress in c || SemanticsProperties.ToggleableState in c) best = n
            n.children.forEach(::visit)
        }
        visit(root.semanticsOwner.rootSemanticsNode)
        val n = best ?: return null
        return describe(n).ifBlank { "(icon)" }.take(60)
    }

    private fun describe(n: SemanticsNode): String {
        val c = n.config
        val parts = mutableListOf<String>()
        c.getOrNull(SemanticsProperties.ContentDescription)?.let { parts += it }
        c.getOrNull(SemanticsProperties.Text)?.let { t -> parts += t.map { it.text } }
        c.getOrNull(SemanticsProperties.ToggleableState)?.let { parts += "[${it.name.lowercase()}]" }
        c.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.let { parts += "[%.2f]".format(it.current) }
        return parts.filter { it.isNotBlank() }.joinToString(" · ").replace('\n', ' ')
    }

    private fun findRoot(v: View): ViewRootForTest? {
        if (v is ViewRootForTest) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findRoot(v.getChildAt(i))?.let { return it }
        return null
    }

}

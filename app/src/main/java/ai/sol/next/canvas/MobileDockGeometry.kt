// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import kotlin.math.max
import kotlin.math.roundToInt

/** TOP|LEFT layout coordinates start inside the system bar and cutout fit insets. */
internal data class DockArea(val width: Int, val height: Int) {
    companion object {
        fun fitted(width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int, ime: Int) =
            DockArea((width - left - right).coerceAtLeast(1),
                (height - top - max(bottom, ime)).coerceAtLeast(1))
    }
}

/** A transient resize (including the IME) must never overwrite a user-chosen anchor. */
internal class DockPlacement(private val topBar: Boolean = false) {
    private enum class Edge { LEFT, CENTER, RIGHT }
    private var edge = if (topBar) Edge.CENTER else Edge.RIGHT
    private var anchor = if (topBar) 0f else .36f
    private var open = false
    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var armed = false
    private var maxX = 0
    private var maxY = 0
    private var displayHeight = 1
    val snappedX: Int get() = when (edge) {
        Edge.LEFT -> 0
        Edge.CENTER -> maxX / 2
        Edge.RIGHT -> maxX
    }
    var area = DockArea(1, 1)
        private set
    var x = 0
        private set
    var y = 0
        private set
    var dragging = false
        private set

    fun layout(next: DockArea, width: Int, height: Int, expanded: Boolean, fullHeight: Int = next.height) {
        // API 29 exposes only the visible frame. Remember the unobscured height at
        // this width so an IME resize clamps the panel without rescaling its anchor.
        val parent = if (fullHeight <= 0 && next.width == area.width) displayHeight else fullHeight
        val stableHeight = parent.coerceAtLeast(next.height)
        // An IME animation can continue after a handle drag has crossed touch slop.
        // Pending taps and changes to the display or panel still invalidate the gesture.
        if (next.width != area.width || stableHeight != displayHeight || expanded != open ||
            (!dragging && next.height != area.height)) cancel()
        displayHeight = stableHeight
        area = next
        open = expanded
        maxX = (area.width - width).coerceAtLeast(0)
        maxY = (area.height - height).coerceAtLeast(0)
        if (armed) {
            // Partial transcripts and task updates can rebind the panel mid-drag.
            x = x.coerceIn(0, maxX)
            y = y.coerceIn(0, maxY)
        } else {
            x = snappedX
            y = (anchor * displayHeight - height * .5f).roundToInt().coerceIn(0, maxY)
        }
    }

    fun begin(rawX: Float, rawY: Float, visibleX: Int = x) {
        // Re-grabbing during a snap starts at the displayed pixel, not the previous release.
        x = visibleX.coerceIn(0, maxX)
        downX = rawX
        downY = rawY
        startX = x
        startY = y
        armed = true
        dragging = false
    }

    fun move(rawX: Float, rawY: Float, slop: Int): Boolean {
        if (!armed) return false
        val dx = rawX - downX
        val dy = rawY - downY
        if (!dragging && dx * dx + dy * dy <= slop.toFloat() * slop) return false
        dragging = true
        x = (startX + dx).roundToInt().coerceIn(0, maxX)
        y = (startY + dy).roundToInt().coerceIn(0, maxY)
        return true
    }

    /** TalkBack can position the overlay without synthesizing a gesture or pressing its handle. */
    fun nudge(horizontal: Int, vertical: Int): Boolean {
        if (armed || (horizontal == 0 && vertical == 0)) return false
        val targetX = when {
            horizontal < 0 -> 0
            horizontal > 0 -> maxX
            else -> snappedX
        }
        val targetY = (y + vertical.coerceIn(-1, 1) * maxOf(1, area.height / 5)).coerceIn(0, maxY)
        if (targetX == x && targetY == y) return false
        if (horizontal != 0 && maxX > 0) edge = if (targetX == maxX) Edge.RIGHT else Edge.LEFT
        if (targetY != y) anchor = if (targetY == 0) 0f else (targetY + (area.height - maxY) * .5f) / displayHeight
        x = targetX
        y = targetY
        return true
    }

    enum class Release { IGNORE, CLICK, SNAP }

    fun release(): Release {
        if (!armed) return Release.IGNORE
        if (dragging) {
            if (maxX > 0) edge = when {
                topBar && x > maxX / 4 && x < maxX - maxX / 4 -> Edge.CENTER
                x * 2 >= maxX -> Edge.RIGHT
                else -> Edge.LEFT
            }
            // A temporary clamp during a horizontal drag is not a vertical move.
            if (y != startY.coerceAtMost(maxY) && maxY > 0) {
                if (topBar && y <= displayHeight / 24) y = 0
                anchor = if (y == 0 && topBar) 0f else (y + (area.height - maxY) * .5f) / displayHeight
            }
        }
        return if (cancel()) Release.SNAP else Release.CLICK
    }

    /** A second pointer or system interruption must never open, fold or commit a move. */
    fun cancel(): Boolean {
        val moved = dragging
        armed = false
        dragging = false
        return moved
    }
}

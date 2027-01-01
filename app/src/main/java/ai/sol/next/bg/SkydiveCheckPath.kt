// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.UiItem

/** Selects one of the current tree's validated rows. Never retains a coordinate or a proposed path. */
internal object SkydiveCheckPath {
    /** Adapt the distance only in a dense single column. Leave three complete
     * anchors at the top of the next page. The caller still verifies overlap,
     * row order, unchanged state and another stable page before the next tap. */
    fun scrollEnd(area: UiItem, start: UiItem, rows: List<UiItem>): Int {
        val height = area.nb - area.nt
        val normal = maxOf(area.nt + 46, start.ny - minOf(580, height * 3 / 5))
        val visible = column(rows)?.filter { it.nt > area.nt && it.nb < area.nb } ?: return normal
        if (visible.size < 10 || visible.last() !== start ||
            visible.any { it.nl < area.nl || it.nr > area.nr || it.nx != start.nx ||
                it.className != start.className || it.nb - it.nt < 8 }) return normal
        val third = visible[visible.size - 3]
        val overlap = third.nt - area.nt - 12
        val span = minOf(height * 4 / 5, overlap)
        return maxOf(area.nt + 46, start.ny - span)
    }

    fun column(rows: List<UiItem>): List<UiItem>? {
        if (rows.size <= 1) return rows
        if (rows.maxOf { it.leftPx } >= rows.minOf { it.rightPx }) return null
        val sorted = rows.sortedBy { it.topPx }
        for (i in 1 until sorted.size) if (sorted[i - 1].bottomPx > sorted[i].topPx) return null
        return sorted
    }

    /**
     * Alternating between halves avoids consuming both extremes and leaving a tight cluster.
     * All rotations and both directions of that cycle have the same internal edge costs except
     * for the one edge cut to start the walk. Score that cut and both boundary transitions.
     */
    fun first(
        column: List<UiItem>, previous: UiItem?, scrollStart: UiItem?,
        width: Int, height: Int, slopPx: Int,
    ): UiItem {
        if (column.size == 1) return column.first()
        val n = column.size
        fun at(i: Int) = column[i / 2 + if (i % 2 == 0) n / 2 else 0]
        fun near(a: UiItem?, b: UiItem?): Int {
            if (a == null || b == null) return 0
            val dx = (a.nx - b.nx) * (width - 1.0) / 999.0
            val dy = (a.ny - b.ny) * (height - 1.0) / 999.0
            return if (dx * dx + dy * dy <= slopPx.toDouble() * slopPx) 1 else 0
        }
        var best = at(0)
        var bestCost = Int.MAX_VALUE
        for (i in 0 until n) {
            val first = at(i)
            val enter = near(previous, first)
            for (side in -1..1 step 2) {
                val last = at((i + side + n) % n)
                // Break ties in favor of an immediate safe separation from the last touch.
                val cost = 2 * (enter + near(last, scrollStart) - near(last, first)) + enter
                if (cost < bestCost) {
                    best = first
                    bestCost = cost
                }
            }
        }
        return best
    }
}

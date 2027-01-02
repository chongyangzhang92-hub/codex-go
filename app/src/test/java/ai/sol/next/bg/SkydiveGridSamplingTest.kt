// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SkydiveGridSamplingTest {
    @Test fun fullContrastAndInvertedDiscsKeepExactCentersAtLargestSampleSize() {
        val w = 480
        val h = 1024
        val pixels = IntArray(w * h)
        val centers = ArrayList<Pair<Int, Int>>()
        for (row in 0..4) for (col in 0..4) {
            val x = w * (2 * col + 1) / 10
            val y = h * (2 * row + 1) / 10
            centers += x to y
            for (dy in -17..17) for (dx in -17..17) {
                if (dy * dy + dx * dx <= 17 * 17) pixels[(y + dy) * w + x + dx] = 0xffffff
            }
        }
        val bright = SkydiveVisualGrid.detect(w, h, pixels)
        assertEquals(centers, bright.map { it.x to it.y })
        assertTrue(bright.all { it.radius == 17 && it.kind == SkydiveVisualGrid.Kind.ICON })
        for (i in pixels.indices) pixels[i] = pixels[i] xor 0xffffff
        assertEquals(bright, SkydiveVisualGrid.detect(w, h, pixels))
    }

    @Test fun patchVetoStopsImmediatelyButEveryPassingClaimChecksTheOtherControls() {
        val icon = SkydiveVisualGrid.Target(60, 60, 20, 0, 0, SkydiveVisualGrid.Kind.ICON)
        val neighbor = icon.copy(x = 160, column = 1)
        val grid = SkydiveGridTargets.GridSnapshot(listOf(icon, neighbor)) { _, _ -> 127 }
        val cell = SkydiveGridTargets.Cell("s1", 240, 120, icon, grid = grid) { _, _ -> 127 }
        var reads = 0
        assertFalse(cell.current("s2", 240, 120) { _, _ -> reads++; 127 })
        assertFalse(cell.current("s1", 120, 240) { _, _ -> reads++; 127 })
        assertEquals(0, reads)
        assertFalse(cell.current("s1", 240, 120) { _, _ -> reads++; 136 })
        assertEquals(1, reads)
        reads = 0
        assertTrue(cell.current("s1", 240, 120) { _, _ -> reads++; 135 })
        assertEquals(81 + 2 * 25, reads)
        assertFalse(cell.current("s1", 240, 120) { x, _ -> if (x > 100) 146 else 127 })
        assertFalse(cell.current("s1", 240, 120) { x, y -> if (x == 80 && y == 80) 118 else 127 })
    }
}

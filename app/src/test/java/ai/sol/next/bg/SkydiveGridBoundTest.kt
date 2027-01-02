// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import org.junit.Assert.*
import org.junit.Test

class SkydiveGridBoundTest {
    private val width = 370
    private val height = 389

    private fun scene(rows: Int) = IntArray(width * height) { i ->
        val x = i % width
        val y = i / width
        val luma = if (y < rows) (x * 13 + y * 7 + (x xor y) * 11) and 255 else 226
        luma * 0x010101
    }

    @Test fun aDenseHeadingDoesNotSuppressValidCirclesNearTheBorders() {
        val pixels = scene(15)
        val expected = ArrayList<SkydiveVisualGrid.Target>()
        for (row in 0..4) for (col in 0..5) {
            val x = 19 + col * 66
            val y = 106 + row * 66
            for (dy in -16..16) for (dx in -16..16) {
                val d = dx * dx + dy * dy
                if (d <= 256) pixels[(y + dy) * width + x + dx] = (if (d >= 196) 28 else 162) * 0x010101
            }
            expected += SkydiveVisualGrid.Target(x, y, 14, row, col, SkydiveVisualGrid.Kind.ICON)
        }
        val original = pixels.clone()
        assertEquals(expected, SkydiveVisualGrid.detect(width, height, pixels))
        assertArrayEquals(original, pixels)
    }

    @Test fun fullyTexturedOrFlatFramesDoNotCreateTargets() {
        for (rows in listOf(0, height)) {
            val pixels = scene(rows)
            assertTrue(SkydiveVisualGrid.detect(width, height, pixels).isEmpty())
        }
    }
}

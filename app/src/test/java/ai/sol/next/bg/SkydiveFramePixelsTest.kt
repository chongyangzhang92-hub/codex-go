// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVisualControl.Box
import org.junit.Assert.*
import org.junit.Test

class SkydiveFramePixelsTest {
    private fun mono(v: Int) = -0x1000000 or (v * 0x010101)
    private fun gray(c: Int) = ((c ushr 16 and 255) * 3 + (c ushr 8 and 255) * 6 + (c and 255)) / 10

    private class Snapshot(val w: Int, val h: Int, val pixel: (Int, Int) -> Int) {
        var calls = 0
        val samples = SkydiveFramePixels(w, h, { _, _ -> error("unexpected point read") }) { buf, x, y, n ->
            check(y in 0 until h && x >= 0 && n in 1..128 && x + n <= w)
            calls++
            repeat(n) { i -> buf[i] = pixel(x + i, y) }
        }
    }

    @Test fun forwardAndReverseAcrossClippedEdgesUseTheOriginalPixels() {
        for (w in listOf(1, 127, 128, 129, 257, 1080)) {
            val snap = Snapshot(w, 3) { x, y -> -0x1000000 or (x * 8531 + y * 9007) }
            for (y in 0..2) for (i in 0 until w) {
                val x = if (y == 1) w - 1 - i else i
                val c = snap.pixel(x, y)
                assertEquals(c, snap.samples.argb(x, y))
                assertEquals(gray(c), snap.samples.gray(x, y))
            }
            assertEquals(3 * ((w + 127) / 128), snap.calls)
            assertThrows(IllegalArgumentException::class.java) { snap.samples.argb(w, 2) }
            assertThrows(IllegalArgumentException::class.java) { snap.samples.argb(-1, 0) }
            assertThrows(IllegalArgumentException::class.java) { snap.samples.argb(0, 3) }
        }
    }

    @Test fun partialAlphaAndUnsupportedColorSpacesUseThePointConversion() {
        val point = { x: Int, _: Int -> 0x7f44a39b + x }
        val converted = SkydiveFramePixels(2, 1, point) { buf, _, _, _ -> buf.fill(0x7f44a398) }
        val fallback = SkydiveFramePixels(2, 1, point, null)
        for (reader in listOf(converted, fallback)) {
            assertEquals(point(1, 0), reader.argb(1, 0))
            assertEquals(gray(point(1, 0)), reader.gridLuma(intArrayOf(0, 0x7f44a398))(1, 0))
        }
    }

    @Test fun aPackedGridUsesNoExtraRowReadsAndChecksBothAxes() {
        val snap = Snapshot(130, 4) { x, y -> mono((x * y) and 255) }
        val pixels = IntArray(520) { snap.pixel(it % 130, it / 130) }
        val read = snap.samples.gridLuma(pixels)
        for (i in pixels.indices) assertEquals(gray(pixels[i]), read(i % 130, i / 130))
        assertEquals(0, snap.calls)
        assertThrows(IllegalArgumentException::class.java) { read(130, 0) }
        assertThrows(IllegalArgumentException::class.java) { read(-1, 1) }
        assertThrows(IllegalArgumentException::class.java) { snap.samples.gridLuma(IntArray(519)) }
    }

    @Test fun weakContrastOnOneSideCannotSuppressAControlAtTheExactThresholdOnTheOther() {
        val caption = Box(90, 74, 232, 86)
        fun locate(contrast: Int) = SkydiveVisualControl.beside(320, 160, caption) { x, y ->
            if (x in 238..257 && y in 73..92) 125 + contrast else 125
        }
        assertNull(locate(17))
        assertNotNull(locate(18))
    }

    @Test fun sixFullSizeCaptionsKeepExactBoundsAndReadShortRuns() {
        val snap = Snapshot(1080, 1920) { x, y ->
            val square = y in 236..1555 && (y - 236) % 256 < 40 &&
                (if ((y - 236) / 256 % 2 == 0) x in 268..307 else x in 732..771)
            mono(if (square) 42 else 178)
        }
        repeat(6) { i ->
            val top = 236 + i * 256
            val left = if (i % 2 == 0) 268 else 732
            val caption = Box(320,top+6,720,top+34)
            assertEquals(Box(left, top, left + 40, top + 40),
                SkydiveVisualControl.beside(snap.w, snap.h, caption, snap.samples::gray))
        }
        // 58 samples in each strip row cover 115 adjacent pixels at stride 2.
        // At most two 128-pixel reads per row, including reverse traversal.
        assertTrue(snap.calls in 1..6 * 2 * 85 * 2)
    }

    @Test fun eachClaimReadsItsOwnImageAndRejectsStaleTextOrControl() {
        val caption = Box(90, 74, 232, 86)
        fun frame(change: Int) = Snapshot(320, 160) { x, y ->
            val level = when {
                change == 1 && x in 108..192 && y in 74..85 -> 23
                change == 2 && x == 74 && y == 83 -> 250
                x in 64..83 && y in 73..92 -> 90
                else -> 141
            }
            mono(level)
        }.samples
        val fresh = frame(0)
        val target = requireNotNull(SkydiveVisualControl.beside(320, 160, caption, fresh::gray))
        val proof = SkydiveCanvasTargets.Binding("s1", 320, 160, listOf(caption to target), fresh::gray)
        assertTrue(proof.current("s1", 320, 160, frame(0)::gray))
        assertFalse(proof.current("s1", 320, 160, frame(1)::gray))
        assertFalse(proof.current("s1", 320, 160, frame(2)::gray))
        assertFalse(proof.current("s2", 320, 160, frame(0)::gray))
        assertFalse(proof.current("s1", 319, 160, frame(0)::gray))
    }
}

// Copyright 2027 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import org.junit.Assert.*
import org.junit.Test

class SkydiveControl35Test {
    @Test fun bothEdgesStayDockedWhenRotatingAndOpeningTheKeyboard() = with(SkydiveControlLayout) {
        val head = PILL + 2 * INSET
        val start = anchor(360, head, 0f)
        val end = anchor(360, head, (360 - head).toFloat())
        for (screen in listOf(360, 800)) {
            for (window in listOf(head, 242, 332)) {
                assertEquals(0, left(screen, window, start))
                assertEquals(screen - window, left(screen, window, end))
            }
        }
        assertEquals(0f, anchor(360, head, -70f), 0f)
        assertEquals(1f, anchor(360, head, 589f), 0f)
        assertEquals(.5f, anchor(300, 300, 0f), 0f)
    }

    @Test fun anInteriorDragKeepsItsCenterAndRoundsOnce() = with(SkydiveControlLayout) {
        val fraction = anchor(400, 128, 36f)
        assertEquals(36, left(400, 128, fraction))
        assertEquals(200, left(800, 242, fraction) + 121)
        for (x in 0..(411 - 179)) assertEquals(x, left(411, 179, anchor(411, 179, x.toFloat())))
    }

    @Test fun diagonalAndCancelledGesturesNeverStopEvenAfterReturning() {
        val press = SkydiveControlPress(8)
        press.begin(10f, 10f)
        assertNotNull(press.update(16f, 16f))
        press.update(10f, 10f)
        assertFalse(press.takeTap())
        press.begin(10f, 10f)
        press.cancel()
        assertNull(press.update(10f, 10f))
        assertFalse(press.takeTap())
        press.begin(10f, 10f)
        assertNull(press.update(13f, 14f))
        assertTrue(press.takeTap())
        assertFalse(press.takeTap())
    }

    @Test fun doubleStopIsOneActivationAndDoesNotExtendTheInterval() {
        val clicks = SkydiveStopClicks(300L)
        assertTrue(clicks.accept(0L))
        assertFalse(clicks.accept(0L))
        assertFalse(clicks.accept(299L))
        assertTrue(clicks.accept(300L))
        assertTrue(SkydiveStopClicks(300L).accept(301L))
    }

    @Test fun enterCannotSendAfterClosingEditingChangingTextOrComposing() {
        val enter = SkydiveDraftEnter()
        assertFalse(enter.release(0L, true))
        enter.begin(1L, true)
        enter.cancel()
        assertFalse(enter.release(1L, true))
        enter.begin(2L, false)
        assertFalse(enter.release(2L, true))
        enter.begin(3L, true)
        assertFalse(enter.release(3L, false))
        enter.begin(4L, true)
        assertFalse(enter.release(5L, true))
        enter.begin(6L, true)
        assertTrue(enter.release(6L, true))
        assertFalse(enter.release(6L, true))
    }
}

// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import org.junit.Assert.*
import org.junit.Test

class SolSkydiveControlWindowTest {
    @Test fun stopHasASeparateFingerTargetThatIncludesItsEntireSymbol() = with(SkydiveControlLayout) {
        val header = PILL + 2 * INSET
        val stopCenterX = header - INSET - STOP_FROM_RIGHT
        val stopCenterY = PILL_TOP + PILL_HEIGHT / 2f
        val radius = STOP / 2f
        val target = SkydiveControlBounds(header - TOUCH, STOP_TOP, header, STOP_TOP + TOUCH)
        assertTrue(TOUCH >= 48)
        assertTrue(STOP_TOP >= MARK)
        assertTrue(target.intersects(stopCenterX - radius, stopCenterY - radius))
        assertTrue(target.intersects(stopCenterX + radius, stopCenterY + radius))
        assertFalse(target.intersects(header / 2f, stopCenterY))
        assertFalse(target.intersects(header / 2f, MARK / 2f))
        assertTrue(MARK > PILL_TOP && MARK < stopCenterY)
    }

    @Test fun collapsedAndExpandedCentersStayAnchoredAndFitAfterRotation() {
        val small = SkydiveControlLayout.PILL + 2 * SkydiveControlLayout.INSET
        for (screen in listOf(360, 800)) {
            for (width in listOf(small, 242, 332)) {
                assertEquals(0, SkydiveControlLayout.left(screen, width, -.2f))
                assertEquals(screen - width, SkydiveControlLayout.left(screen, width, 1.2f))
                assertEquals(screen / 2, SkydiveControlLayout.left(screen, width, .5f) + width / 2)
            }
        }
        val x = SkydiveControlLayout.left(800, small, .25f)
        val current = SkydiveControlBounds(x, 20, x + small, 20 + SkydiveControlLayout.STOP_TOP + SkydiveControlLayout.TOUCH)
        assertTrue(current.intersects(200f, 20f))
        assertTrue(current.intersects(200f, 0f, 200f, 200f))
        assertFalse(current.intersects(400f, 20f))
    }

    @Test fun stopOrExpandRequiresOneUncancelledTapAndNoDragInEitherAxis() {
        val press = SkydiveControlPress(8)
        press.begin(100f, 20f)
        assertNull(press.update(104f, 18f))
        assertTrue(press.takeTap())
        assertFalse(press.takeTap())
        press.begin(100f, 20f)
        assertEquals(20f, checkNotNull(press.update(120f, 21f)), .01f)
        press.update(100f, 20f)
        assertFalse(press.takeTap())
        press.begin(100f, 20f)
        press.update(100f, 38f)
        assertFalse(press.takeTap())
        press.begin(100f, 20f)
        press.cancel()
        assertNull(press.update(500f, 20f))
        assertFalse(press.takeTap())
        press.begin(100f, 20f)
        assertNull(press.update(Float.NaN, 20f))
        assertFalse(press.takeTap())
    }

    @Test fun capsuleOnlySaysListeningForAnActiveUnmutedMicrophone() {
        for (phase in SkydiveVoicePhase.entries) {
            val hearing = phase in setOf(SkydiveVoicePhase.LISTENING, SkydiveVoicePhase.SPEAKING_USER,
                SkydiveVoicePhase.CONTINUING)
            val actual = SkydiveControlStatus.resolve(true, false, false, phase)
            assertEquals(hearing, actual.label == "Listening")
            assertNotEquals("Listening", SkydiveControlStatus.resolve(false, false, false, phase).label)
            assertNotEquals("Listening", SkydiveControlStatus.resolve(true, true, false, phase).label)
            assertNotEquals("Listening", SkydiveControlStatus.resolve(true, false, true, phase).label)
        }
        assertEquals(SkydiveControlStatus.MUTED,
            SkydiveControlStatus.resolve(true, true, false, SkydiveVoicePhase.IDLE))
        assertTrue(SkydiveControlStatus.resolve(true, false, true, SkydiveVoicePhase.ACTING).busy)
    }

    @Test fun minimizingAndDraggingOnlyReserveTheCurrentControlRectangle() {
        val full = SkydiveControlBounds(20, 60, 340, 160)
        val small = SkydiveControlBounds(100, 60, 260, 110)
        val moved = SkydiveControlBounds(200, 60, 360, 110)
        assertTrue(full.intersects(80f, 80f))
        assertFalse(small.intersects(80f, 80f))
        assertTrue(small.intersects(110f, 80f))
        assertFalse(moved.intersects(110f, 80f))
        assertTrue(moved.intersects(350f, 80f))
        assertFalse(small.intersects(350f, 80f))
    }

    @Test fun crossingDragsAreBlockedEvenIfBothEndpointsAreOutside() {
        val controls = SkydiveControlBounds(100, 20, 300, 70)
        assertTrue(controls.intersects(10f, 50f, 400f, 50f))
        assertTrue(controls.intersects(200f, 170f, 200f, 0f))
        assertTrue(controls.intersects(10f, 10f, 400f, 120f))
        assertTrue(controls.intersects(100f, 70f))
        assertFalse(controls.intersects(10f, 120f, 400f, 120f))
        assertFalse(controls.intersects(5f, 0f, 130f, 115f))
        assertTrue(controls.intersects(Float.NaN, 70f))
    }

    @Test fun paceAffectsOnlyTheStartOfRealActions() {
        assertEquals(SkydivePace.FAST, SkydivePace.decode(null))
        assertEquals(SkydivePace.FAST, SkydivePace.decode("unknown"))
        for (pace in SkydivePace.entries) assertEquals(pace, SkydivePace.decode(pace.name))
        assertEquals(0L, SkydivePace.FAST.delayMs)
        assertTrue(SkydivePace.BALANCED.delayMs in 1L until SkydivePace.DELIBERATE.delayMs)
        for (method in listOf("type_text", "click", "drag", "press_key", "back", "home")) {
            assertTrue(SkydivePace.shouldPace(method, ""))
        }
        for (method in listOf("cancel_drag", "skydive_ink", "skydive_cursor", "skydive_label", "read_screen")) {
            assertFalse(SkydivePace.shouldPace(method, ""))
        }
        assertTrue(SkydivePace.shouldPace("drag", "down"))
        assertFalse(SkydivePace.shouldPace("drag", "move"))
        assertFalse(SkydivePace.shouldPace("drag", "up"))
    }
}

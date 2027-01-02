// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.*
import org.junit.Test

class MobileDockGeometryTest {
    private val portrait = DockArea(400, 800)
    private val dock = DockPlacement().apply { layout(portrait, 80, 80, false) }

    @Test fun keyboardOverlapsNavigationBarAndSideCutoutsUseTheirOwnAxis() {
        assertEquals(DockArea(758, 315), DockArea.fitted(800, 360, 32, 25, 10, 20, 0))
        assertEquals(DockArea(758, 115), DockArea.fitted(800, 360, 32, 25, 10, 20, 220))
        assertEquals(DockArea(1, 1), DockArea.fitted(30, 16, 32, 25, 10, 20, 18))
    }

    @Test fun skydiveStartsAtTheSafeTopAndSnapsToEitherCornerOrBackToCenter() {
        val top=DockPlacement(topBar=true)
        val safe=DockArea.fitted(440,880,20,52,20,28,0)
        top.layout(safe,180,64,false)
        assertEquals(110,top.x)
        assertEquals(0,top.y)
        fun move(dx:Int,dy:Int) {
            top.begin(0f,0f)
            assertTrue(top.move(dx.toFloat(),dy.toFloat(),5))
            assertEquals(DockPlacement.Release.SNAP,top.release())
            top.layout(safe,180,64,false)
        }
        move(-130,18)
        assertEquals(0,top.x)
        assertEquals(0,top.y)
        move(500,12)
        assertEquals(220,top.x)
        assertEquals(0,top.y)
        top.layout(DockArea(400,129),364,129,true,800)
        assertEquals(36,top.x)
        assertEquals(0,top.y)
        top.layout(safe,180,64,false)
        move(-110,0)
        assertEquals(110,top.x)
        top.layout(DockArea(800,400),364,238,true)
        assertEquals(218,top.x)
        assertEquals(0,top.y)
    }

    @Test fun accessibleSidePlacementSurvivesImeAndMinimizing() {
        val top=DockPlacement(topBar=true)
        top.layout(portrait,160,60,false)
        assertTrue(top.nudge(1,1))
        val y=top.y
        top.layout(DockArea(400,110),364,110,true,800)
        assertEquals(0,top.y)
        top.layout(portrait,160,60,false)
        assertEquals(y,top.y)
        assertEquals(240,top.x)
        assertTrue(top.nudge(-1,-1))
        top.layout(portrait,160,60,false)
        assertEquals(0,top.x)
        assertEquals(0,top.y)
    }

    @Test fun transientResizeAndFoldingPreserveTheUserPosition() {
        dock.begin(330f, 250f)
        assertTrue(dock.move(0f, 700f, 8))
        assertEquals(DockPlacement.Release.SNAP, dock.release())
        dock.layout(portrait, 80, 80, false)
        assertEquals(0, dock.x)
        assertEquals(698, dock.y)
        dock.layout(DockArea(305, 176), 305, 176, true)
        assertEquals(0, dock.x)
        assertEquals(0, dock.y)
        dock.layout(DockArea(800, 400), 360, 200, true)
        assertEquals(0, dock.x)
        assertEquals(200, dock.y)
        dock.layout(portrait, 80, 80, false)
        assertEquals(0, dock.x)
        assertEquals(698, dock.y)
    }

    @Test fun aChangedPanelCannotStealADragOrTurnItIntoAClick() {
        val before=DockState(open=true,listening=true)
        val after=before.copy(listening=false,working=true)
        dock.layout(portrait,220,100,true)
        dock.begin(200f,160f)
        dock.move(48f,310f,8)
        val y=dock.y
        dock.layout(portrait,220,120,true)
        assertFalse(before.cancelRelease(after,false,dock.dragging))
        assertEquals(DockPlacement.Release.SNAP,dock.release())
        dock.layout(portrait,220,120,true)
        assertEquals(y,dock.y)
        assertEquals(0,dock.x)
        assertEquals(DockPlacement.Release.IGNORE,dock.release())
        dock.begin(30f,100f)
        assertFalse(dock.move(35f,100f,8))
        assertTrue(before.cancelRelease(after,false,dock.dragging))
        dock.cancel()
        assertEquals(DockPlacement.Release.IGNORE,dock.release())
        dock.begin(30f,100f)
        dock.move(125f,135f,8)
        assertTrue(dock.cancel())
        assertTrue(before.cancelRelease(after,false,dock.dragging))
        assertEquals(DockPlacement.Release.IGNORE,dock.release())
        dock.layout(portrait,220,120,true)
        assertEquals(y,dock.y)
        assertEquals(0,dock.x)
    }

    @Test fun refreshDuringDragDoesNotJumpToEdge() {
        dock.begin(330f, 250f)
        assertTrue(dock.move(140f, 190f, 8))
        dock.layout(portrait, 100, 116, false)
        assertEquals(130, dock.x)
        assertEquals(188, dock.y)
        assertTrue(dock.move(130f, 200f, 8))
        assertEquals(120, dock.x)
        assertEquals(198, dock.y)
        assertEquals(DockPlacement.Release.SNAP, dock.release())
        dock.layout(portrait, 100, 116, false)
        assertEquals(0, dock.x)
        assertEquals(198, dock.y)
    }

    @Test fun rotationAndPointerCancellationCannotCommitOrClick() {
        dock.begin(330f, 250f)
        dock.move(20f, 40f, 8)
        assertTrue(dock.cancel())
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        dock.layout(portrait, 80, 80, false)
        assertEquals(320, dock.x)
        assertEquals(248, dock.y)
        dock.begin(330f, 250f)
        dock.layout(DockArea(800, 400), 80, 80, false)
        assertFalse(dock.move(20f, 40f, 8))
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        assertEquals(720, dock.x)
        assertEquals(104, dock.y)
    }

    @Test fun oneTapProducesExactlyOneClickAndSwipesNeverClick() {
        dock.begin(330f, 250f)
        assertFalse(dock.move(325f, 255f, 8))
        assertEquals(DockPlacement.Release.CLICK, dock.release())
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        dock.begin(330f, 250f)
        assertTrue(dock.move(500f, 250f, 8))
        assertEquals(320, dock.x)
        assertEquals(DockPlacement.Release.SNAP, dock.release())
    }

    @Test fun compactAndExpandedPositionsAlwaysFitAfterResizing() {
        for (w in listOf(1, 166, 299, 1200)) for (h in listOf(1, 120, 240, 2500)) {
            val area = DockArea(w, h)
            for (open in listOf(true, false)) {
                val width = minOf(w, if (open) 364 else 128)
                val height = minOf(h, if (open) 538 else 128)
                dock.layout(area, width, height, open)
                dock.begin(0f, 0f)
                for (delta in listOf(-5000f, 5000f, 50f, 0f)) {
                    dock.move(delta, -delta, 8)
                    assertTrue(dock.x in 0..(w - width))
                    assertTrue(dock.y in 0..(h - height))
                }
                dock.release()
            }
        }
    }

    @Test fun keyboardClampsButDoesNotScaleTheAnchorOrChangeTheDropLocation() {
        dock.layout(DockArea(400, 540), 80, 80, true, 800)
        assertEquals(248, dock.y)
        dock.begin(330f, 250f)
        assertTrue(dock.move(85f, 390f, 8))
        assertEquals(DockPlacement.Release.SNAP, dock.release())
        dock.layout(DockArea(400, 280), 80, 80, true, 800)
        assertEquals(200, dock.y)
        dock.layout(portrait, 80, 80, true, 800)
        assertEquals(388, dock.y)
        assertEquals(0, dock.x)
    }

    @Test fun visibleFrameOnlyImeKeepsTheExpandedAnchorAndDropAcrossKeyboardDismissal() {
        val top = DockPlacement(topBar = true)
        top.layout(portrait, 180, 64, false, 0)
        top.begin(120f, 14f)
        assertTrue(top.move(120f, 314f, 6))
        assertEquals(DockPlacement.Release.SNAP, top.release())
        top.layout(portrait, 320, 144, true, 0)
        assertEquals(260, top.y)
        top.layout(DockArea(400, 510), 320, 144, true, 0)
        assertEquals(260, top.y)
        top.begin(135f, 285f)
        assertTrue(top.move(100f, 185f, 6))
        assertEquals(DockPlacement.Release.SNAP, top.release())
        top.layout(portrait, 320, 144, true, 0)
        assertEquals(160, top.y)
        top.layout(DockArea(800, 400), 320, 144, true, 0)
        assertEquals(44, top.y)
    }

    @Test fun imeAnimationKeepsAnEstablishedDragButCancelsPendingClicksAndRotation() {
        for (fullHeight in listOf(0, 800)) {
            val moving = DockPlacement()
            moving.layout(portrait, 80, 80, true, fullHeight)
            moving.begin(330f, 250f)
            assertTrue(moving.move(30f, 310f, 8))
            moving.layout(DockArea(400, 510), 80, 80, true, fullHeight)
            assertEquals(308, moving.y)
            assertEquals(DockPlacement.Release.SNAP, moving.release())
            moving.layout(portrait, 80, 80, true, fullHeight)
            assertEquals(0, moving.x)
            assertEquals(308, moving.y)
            moving.begin(30f, 310f)
            moving.layout(DockArea(400, 510), 80, 80, true, fullHeight)
            assertEquals(DockPlacement.Release.IGNORE, moving.release())
            moving.begin(30f, 310f)
            assertTrue(moving.move(330f, 340f, 8))
            moving.layout(DockArea(800, 400), 80, 80, true, if (fullHeight == 0) 0 else 400)
            assertEquals(DockPlacement.Release.IGNORE, moving.release())
            assertEquals(0, moving.x)
        }
    }

    @Test fun anImeClampCannotSaveANewHeightForASidewaysDrag() {
        dock.begin(330f, 250f)
        assertTrue(dock.move(30f, 250f, 8))
        dock.layout(DockArea(400, 180), 80, 80, false, 800)
        assertTrue(dock.move(30f, 250f, 8))
        assertEquals(100, dock.y)
        assertEquals(DockPlacement.Release.SNAP, dock.release())
        dock.layout(portrait, 80, 80, false)
        assertEquals(0, dock.x)
        assertEquals(248, dock.y)
    }

    @Test fun interruptedSnapRestartsAtVisiblePixelAndRotationCancelsPendingClick() {
        dock.begin(330f, 250f)
        assertTrue(dock.move(160f, 250f, 8))
        dock.release()
        assertEquals(0, dock.snappedX)
        dock.begin(90f, 250f, visibleX=80)
        assertTrue(dock.move(120f, 250f, 8))
        assertEquals(110, dock.x)
        dock.layout(DockArea(800, 400), 80, 80, false)
        assertEquals(DockPlacement.Release.IGNORE, dock.release())
        assertEquals(0, dock.x)
    }

    @Test fun keyboardOnlyDragKeepsTheChosenHeightWhenKeyboardCloses() {
        dock.layout(DockArea(400, 340), 80, 80, true, 800)
        dock.begin(330f, 250f)
        dock.move(330f, 168f, 8)
        dock.release()
        dock.layout(portrait, 80, 80, true)
        assertEquals(166, dock.y)
    }

    @Test fun accessibilityMovementUsesTheSameAnchorAndNeverInterferesWithAPointer() {
        assertTrue(dock.nudge(-1,1))
        dock.layout(portrait, 80, 80, false)
        assertEquals(0, dock.x)
        assertEquals(408, dock.y)
        dock.begin(15f, 425f)
        assertFalse(dock.nudge(1,0))
        assertEquals(DockPlacement.Release.CLICK, dock.release())
        repeat(10) { dock.nudge(0,1) }
        assertEquals(720, dock.y)
        assertFalse(dock.nudge(0,1))
    }
}

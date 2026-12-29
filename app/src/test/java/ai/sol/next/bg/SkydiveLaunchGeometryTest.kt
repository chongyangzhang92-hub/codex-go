// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.LaunchGeometry
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveLaunchGeometryTest {
    private val pkg = "dev.solqa.pace"
    private fun grid(dx: Int = 0, dy: Int = 0): ScreenRead {
        val row = listOf("Alpha", "Bravo", "Charlie", "Delta").mapIndexed { index, label ->
            val x = 250 + 500 * (index % 2) + dx
            val y = 375 + 250 * (index / 2) + dy
            val left = (x - 223).coerceAtLeast(0)
            val right = (x + 223).coerceAtMost(999)
            UiItem(index + 3, "btn", label, "", label.lowercase(), "Button",
                left * 720 / 1000, (y - 110) * 1600 / 1000, right * 720 / 1000, (y + 110) * 1600 / 1000,
                (left + right) / 2, y, left, y - 110, right, y + 110,
                clickable = true, editable = false, checkable = false, checked = false,
                scrollable = false, focused = false, isPassword = false, isWebView = false)
        }
        return ScreenRead(5, pkg, 720, 1600, row, hasWebView = false, sparse = false,
            formattedTree = "", structureSig = "same-coarse-bucket")
    }

    @Test fun repeatedSlideCoordinatesCannotPassBeforeTheSettledRow() {
        for ((x,y) in listOf(42 to 0, 28 to 0, -42 to 0, 18 to 37)) {
            val gate = LaunchGeometry(5, pkg)
            val moving = grid(x,y)
            assertEquals(if (x < 0) 215 else 250 + x, moving.items.first().nx)
            assertEquals(375 + y, moving.items.first().ny)
            if (x == 42) assertEquals(784, moving.items[1].nx)
            if (x == 28) assertEquals(777, moving.items[1].nx)
            for (ms in listOf(0L, 45L, 90L, 120L)) assertFalse(gate.observe(moving, "23.1", ms))
            assertFalse(gate.observe(grid(), "23.1", 145L))
            assertFalse(gate.observe(grid(), "23.1", 190L))
            assertTrue(gate.observe(grid(), "23.1", 245L))
            assertTrue(gate.matches(grid(), "23.1"))
            assertFalse(gate.matches(moving, "23.1"))
        }
    }

    @Test fun evenOnePixelResetsTheWindowDespiteIdenticalBuckets() {
        val gate = LaunchGeometry(5, pkg)
        val first = grid()
        val changed = first.copy(items = first.items.mapIndexed { i, item ->
            if (i == 2) item.copy(bottomPx = item.bottomPx + 1) else item
        })
        assertFalse(gate.observe(first, "a", 0L))
        assertFalse(gate.observe(first, "a", 48L))
        assertFalse(gate.observe(changed, "a", 95L))
        assertFalse(gate.observe(changed, "a", 135L))
        assertTrue(gate.observe(changed, "a", 195L))
        assertFalse(gate.matches(changed, "b"))
        assertFalse(gate.matches(first, "a"))
    }

    @Test fun interruptedOrUnstableLaunchNeverConfirms() {
        val gate = LaunchGeometry(5, pkg)
        val good = grid()
        for (read in listOf(good.copy(pkg = "other"), good.copy(displayId = 0), good.copy(items = emptyList()),
                good.copy(items = good.items.map { it.copy(nx = 970) }))) {
            assertFalse(gate.observe(good, "a", 0L))
            assertFalse(gate.observe(good, "a", 50L))
            assertFalse(gate.observe(read, "a", 100L, true))
            assertFalse(gate.observe(good, "a", 150L))
            assertFalse(gate.observe(good, "b", 200L))
        }
        for (i in 0..28) assertFalse(gate.observe(grid(i), "app", i * 25L, true))
    }

    @Test fun sparseCanvasAndStaticPagesNeedNoAdditionalProducerFrame() {
        val gate = LaunchGeometry(5, pkg)
        val canvas = grid().copy(items = emptyList(), hasCanvasSurface = true)
        assertFalse(gate.observe(canvas, "w", 0L))
        assertFalse(gate.observe(canvas, "w", 50L))
        assertFalse(gate.observe(canvas, "w", 300L))
        assertTrue(gate.observe(canvas, "w", 580L, true))
        val movingClock = grid().items.first().copy(clickable = false, role = "txt", label = "12:01")
        val base = grid()
        assertFalse(gate.observe(base, "w", 800L))
        assertFalse(gate.observe(base, "w", 860L))
        assertTrue(gate.observe(base.copy(items = base.items + movingClock), "w", 900L))
    }

    @Test fun recoveringALateMoveRequiresThreeNewSamplesAndCannotValidateLostControls() {
        val gate = LaunchGeometry(5, pkg)
        for (t in listOf(0L, 55L, 102L)) gate.observe(grid(), "w", t)
        gate.restart()
        assertFalse(gate.matches(grid(), "w"))
        assertFalse(gate.observe(grid().copy(items = emptyList()), "w", 700L, true))
        assertFalse(gate.observe(grid(), "w", 710L))
        assertFalse(gate.observe(grid(), "w", 805L))
        assertTrue(gate.observe(grid(), "w", 844L))
    }
}

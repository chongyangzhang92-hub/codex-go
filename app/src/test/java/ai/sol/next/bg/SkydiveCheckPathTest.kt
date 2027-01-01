// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveCheckSession.Next
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class SkydiveCheckPathTest {
    private val pkg = "local.test"
    private fun row(i: Int, name: String = "Task $i", left: Int = 40, top: Int = 110 + i * 44) =
        UiItem(i, "toggle", name, "", "", "android.widget.CheckBox",
            left, top, left + 400, top + 40, left + 200, top + 20,
            left, top, left + 400, top + 40, true, false, true, false, false, false, false, false)

    private val list = UiItem(1024, "scroll", "", "", "", "android.widget.ScrollView",
        10, 60, 990, 990, 500, 525, 10, 60, 990, 990,
        false, false, false, false, true, false, false, false)

    private fun screen(items: List<UiItem>) = ScreenRead(
        5, pkg, 1000, 1000, items, hasWebView = false, sparse = false, formattedTree = "", shellWindowId = 32,
    )

    private fun session(initial: ScreenRead, count: Int, ordered: Boolean = false, slop: Int = 100) =
        SkydiveCheckSession(SkydiveCheckOrder("Notes", "Task", count, checked = true, preserveOrder = ordered),
            initial, pkg, doubleTapSlopPx = slop)

    private fun confirmed(view: ScreenRead, target: UiItem) = view.copy(items = view.items.map {
        if (it.label == target.label) it.copy(checked = true) else it
    })

    @Test fun evenAndOddListsFinishWithoutNearNeighborsOrAClusterByTheScrollHandle() {
        for (n in 6..19) {
            var view = screen(listOf(list) + List(n) { row(it) }.reversed())
            val work = session(view, n + 1)
            val checked = mutableSetOf<String>()
            var previous: UiItem? = null
            repeat(n) {
                val tap = work.inspect(view, previous) as Next.Tap
                assertEquals(tap, work.inspect(view, previous))
                assertSame(view.items.single { it.label == tap.item.label }, tap.item)
                assertTrue(checked.add(tap.item.label))
                previous?.let { assertTrue("n=$n, $checked", abs(tap.item.ny - it.ny) > 100) }
                work.sent(tap)
                assertEquals(Next.Wait, work.inspect(view, previous))
                view = confirmed(view, tap.item)
                previous = tap.item
            }
            val scroll = work.inspect(view, previous) as Next.Scroll
            assertTrue("n=$n, $checked", abs(scroll.from - previous!!.ny) > 100)
            assertEquals(n, work.taps)
            assertEquals(n, work.verified)
        }
    }

    private fun fullColumn() = List(10) { row(it, top = 110 + 88 * it) }

    @Test fun onlyCompleteRowsCountTowardsTheTenRowThreshold() {
        val rows = fullColumn()
        val start = rows.last()
        // In this 930-unit viewport the ordinary 60% drag ends at 922 - 558.
        assertEquals(364, SkydiveCheckPath.scrollEnd(list, start, emptyList()))
        assertEquals(364, SkydiveCheckPath.scrollEnd(list, start, listOf(start)))
        for (overhang in listOf(0, 8)) {
            val head = row(20, top = list.nt - overhang)
            val tail = row(21, top = list.nb - 40 + overhang)
            val nine = listOf(head) + rows.drop(1) + tail
            assertEquals(364, SkydiveCheckPath.scrollEnd(list, start, nine.reversed()))
            val ten = listOf(head) + rows + tail
            assertEquals(268, SkydiveCheckPath.scrollEnd(list, start, ten.reversed()))
        }
    }

    @Test fun denseScrollProtectsThreeWholeRowsEvenWhenTheOrdinaryDragWouldOvershoot() {
        val thinRows = List(10) {
            val top = 700 + 12 * it
            row(it, top = top).copy(bottomPx = top + 12, nb = top + 12, ny = top + 6)
        }
        val cases = listOf(
            List(10) { row(it) } to 346, // Shorter than the ordinary drag.
            fullColumn() to 654, // Longer, stopping just before the third anchor.
            fullColumn().map { if (it.id == 7) row(7, top = 700) else it } to 628, // Unequal gaps.
            List(20) { row(it) } to 744, // 80% of the viewport.
            thinRows to 708, // The endpoint stays 46 units below the top.
        )
        for ((rows, expected) in cases) {
            val start = rows.last()
            val end = SkydiveCheckPath.scrollEnd(list, start, rows)
            val shift = start.ny - end
            val retained = rows.filter { it.nt - shift >= list.nt + 12 && it.nb - shift < list.nb }
            assertTrue("shift=$shift", retained.containsAll(rows.takeLast(3)))
            assertTrue(end >= list.nt + 46)
            assertEquals(expected, shift)
        }
    }

    @Test fun mixedMisalignedOrMalformedRowsAndStaleStartsUseTheOrdinaryDrag() {
        val rows = fullColumn()
        val start = rows.last()
        val middle = rows[4]
        val exceptions = listOf(
            row(4, left = 500, top = middle.nt),
            row(4, left = 41, top = middle.nt),
            row(4, top = rows[3].nb - 1),
            middle.copy(className = "androidx.appcompat.widget.AppCompatCheckBox"),
            middle.copy(leftPx = 0, nl = 0, rightPx = 480, nr = 480),
            middle.copy(bottomPx = middle.nt + 7, nb = middle.nt + 7, ny = middle.nt + 3),
        )
        for (bad in exceptions) {
            val changed = rows.toMutableList().apply { this[4] = bad }
            assertEquals(bad.toString(), 364, SkydiveCheckPath.scrollEnd(list, start, changed))
        }
        assertEquals(364, SkydiveCheckPath.scrollEnd(list, start.copy(), rows))
        assertEquals(276, SkydiveCheckPath.scrollEnd(list, rows[8], rows))
    }

    @Test fun scaledDensePagesKeepTheVerifiedStartAndWaitForStableOverlapBeforeTapping() {
        for ((width, height) in listOf(720 to 1280, 1000 to 1000, 1440 to 3200)) {
            fun page(rows: List<UiItem>): ScreenRead {
                fun px(n: Int, size: Int) = (n * (size - 1) + 499) / 999
                return screen((listOf(list) + rows.reversed()).map {
                    it.copy(leftPx = px(it.nl, width), rightPx = px(it.nr, width),
                        topPx = px(it.nt, height), bottomPx = px(it.nb, height))
                }).copy(width = width, height = height)
            }
            val before = page(fullColumn().map { it.copy(checked = true) })
            val work = session(before, 11)
            val scroll = work.inspect(before) as Next.Scroll
            assertEquals(Next.Scroll(240, 922, 268), scroll)
            work.sent(scroll)
            val after = page((7..10).map {
                row(it, top = 110 + 88 * it - (scroll.from - scroll.to)).copy(checked = it < 10)
            })
            assertEquals(Next.Wait, work.inspect(after))
            assertEquals(10, work.verified)
            assertEquals("Task 10", (work.inspect(after) as Next.Tap).item.label)
            assertEquals(0, work.taps)
        }
    }

    @Test fun tooLittleTravelWithThreeAnchorsCannotIssueAGesture() {
        val rows = List(10) {
            val top = 70 + 21 * it
            row(it, top = top).copy(bottomPx = top + 18, nb = top + 18, ny = top + 9, checked = true)
        }
        // A normal drag would travel 162 units. Retaining three rows allows only 145.
        val before = screen(listOf(list) + rows)
        assertTrue(session(before, 11).inspect(before) is Next.Refuse)
    }

    @Test fun invalidViewportsCannotAuthorizeAnOtherwiseUsableScroll() {
        val rows = List(5) { row(it).copy(checked = true) }
        val valid = screen(listOf(list) + rows)
        assertTrue(session(valid, 6).inspect(valid) is Next.Scroll)
        for (area in listOf(list.copy(nt = -1), list.copy(nb = 1000), list.copy(nb = 349))) {
            val before = screen(listOf(area) + rows)
            assertTrue(session(before, 6).inspect(before) is Next.Refuse)
        }
    }

    @Test fun mixedListAndAlreadySelectedItemsAreNeverTapped() {
        var view = screen(listOf(list) + List(12) {
            if (it == 4 || it == 9) row(it, "Skip $it") else row(it).copy(checked = it == 0)
        })
        val work = session(view, 10)
        var previous: UiItem? = null
        repeat(9) {
            val tap = work.inspect(view, previous) as Next.Tap
            assertFalse(tap.item.checked)
            assertTrue(tap.item.label.startsWith("Task "))
            work.sent(tap)
            view = confirmed(view, tap.item)
            previous = tap.item
        }
        assertEquals(Next.Done, work.inspect(view, previous))
        assertEquals(9, work.taps)
        assertEquals(10, work.verified)
    }

    @Test fun firstStepUsesPhysicalPixelsAndNeverSubstitutesAnUnseenPoint() {
        val column = List(8) { row(it) }
        val last = row(3)
        for (height in listOf(720, 1000, 1680)) {
            val step = SkydiveCheckPath.first(column, last, column.last(), 720, height, 100)
            assertTrue(column.any { it === step })
            assertTrue(abs(step.ny - last.ny) * (height - 1.0) / 999.0 > 100)
        }
        // The only two available options are close. The runner still owns the wait.
        val close = column.slice(3..4)
        assertTrue(SkydiveCheckPath.first(close, last, null, 720, 720, 100) in close)
    }

    @Test fun orderedSelectionsKeepVisualOrderAcrossAReversedTreeAndAnExistingCheck() {
        var view = screen(listOf(list) + List(8) { row(it).copy(checked = it == 4) }.reversed())
        val work = session(view, 8, ordered = true)
        var previous: UiItem? = null
        for (i in (0..7).filter { it != 4 }) {
            val tap = work.inspect(view, previous) as Next.Tap
            assertEquals("Task $i", tap.item.label)
            work.sent(tap)
            view = confirmed(view, tap.item)
            previous = tap.item
        }
        assertEquals(Next.Done, work.inspect(view, previous))
    }

    @Test fun orderedSelectionsNeverSkipAnObstructionOrGuessGridOrder() {
        val blocked = screen(listOf(list, row(0), row(1), row(0, "Overlay").copy(checkable = false)))
        val grid = screen(listOf(list, row(0), row(1, left = 500, top = 110)))
        val stream = screen(listOf(row(0)))
        for (view in listOf(blocked, grid, stream)) {
            val work = session(view, 2, ordered = true)
            assertTrue(work.inspect(view) is Next.Refuse)
            assertEquals(0, work.taps)
        }
    }

    @Test fun anUnsentProposalCannotSurviveAReorderedPageOrNewWindow() {
        val view = screen(listOf(list) + List(8) { row(it) })
        for (changed in listOf(view.copy(shellWindowId = 880), view.copy(width = 999),
            view.copy(items = listOf(list) + List(8) { row(it, "Task ${7 - it}") }))) {
            val work = session(view, 8)
            assertTrue(work.inspect(view) is Next.Tap)
            assertTrue(work.inspect(changed) is Next.Refuse)
            assertEquals(0, work.taps)
        }
    }

    @Test fun applicationWindowSignaturesMustBeUniqueAndAgreeWithShellEvidence() {
        assertTrue(checkWindowMatches("", 8, 1))
        assertTrue(checkWindowMatches("8.1", null, 1))
        assertTrue(checkWindowMatches("8.1", 8, 1))
        for (signature in listOf("8.1|9.1", "8.1|9.3", "8.3", "8", "8.1.", "-1.1", "bogus")) {
            assertFalse(signature, checkWindowMatches(signature, null, 1))
        }
        assertFalse(checkWindowMatches("", null, 1))
        assertFalse(checkWindowMatches("", -1, 1))
        assertFalse(checkWindowMatches("8.1", 9, 1))
    }

    @Test fun fullSensitiveContextIncludesTrailingWarningsAndHints() {
        val items = List(40) { row(it, "x".repeat(60)) } +
            row(41, "最后一项").copy(hint = "此操作会提交付款")
        val text = screen(items).checkScreenText()
        assertTrue(text.indexOf("最后一项") > 2048)
        assertTrue(text.endsWith("此操作会提交付款"))
    }

    private fun title(text: String) = row(405, text, top = 10).copy(
        role = "txt", className = "android.widget.TextView", clickable = false, checkable = false,
    )

    @Test fun anIdenticalChecklistInAnotherDocumentCannotAcknowledgeAPendingTap() {
        val initial = screen(listOf(title("Queue A"), list, row(0), row(1)))
        for (changed in listOf(title("Queue B"), title("Queue A").copy(resId = "other"), null)) {
            val work = session(initial, 2)
            val tap = work.inspect(initial) as Next.Tap
            work.sent(tap)
            val after = confirmed(initial, tap.item)
            val swapped = after.copy(items = listOfNotNull(changed) + after.items.drop(1))
            assertTrue(work.inspect(swapped, tap.item) is Next.Refuse)
            assertEquals(0, work.verified)
        }
    }

    @Test fun growingProgressMayResizeTheTitleButNeverReplaceIt() {
        val first = title("Queue 12")
        val initial = screen(listOf(first, title("Selected 0 / 1").copy(leftPx = 500), list, row(0)))
        val work = session(initial, 1)
        val tap = work.inspect(initial) as Next.Tap
        work.sent(tap)
        val done = screen(listOf(first.copy(id = 12, rightPx = 400, nx = 220),
            title("Selected 1 / 1").copy(leftPx = 475), list, tap.item.copy(checked = true)))
        assertEquals(Next.Done, work.inspect(done))
        assertTrue(work.inspect(done.copy(items = listOf(title("Queue 13")) + done.items.drop(1))) is Next.Refuse)
    }

    @Test fun possiblyTruncatedNonTargetWarningsRefuseBeforeTheFirstTap() {
        for (note in listOf(title("x".repeat(96)), title("Header").copy(hint = "y".repeat(48)))) {
            val initial = screen(listOf(note, list, row(0)))
            assertTrue(session(initial, 1).inspect(initial) is Next.Refuse)
        }
    }
}

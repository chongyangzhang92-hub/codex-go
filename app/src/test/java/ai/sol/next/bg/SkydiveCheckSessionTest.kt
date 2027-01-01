// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveCheckSession.Next
import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveCheckSessionTest {
    private val pkg = "test.local.tasks"
    private val pick = "Pick 037"
    private val spare = "Keep 908"

    // 1000px makes normalized positions identical to pixels. IDs are local to one read.
    private fun node(
        label: String, top: Int, left: Int = 25, width: Int = 440, height: Int = 80,
        role: String = "toggle", checked: Boolean = false,
    ): UiItem {
        val box = role == "toggle"
        val cls = when (role) {
            "toggle" -> "CheckBox"
            "scroll" -> "ScrollView"
            else -> "TextView"
        }
        return UiItem(top + left, role, label, "", role, "android.widget.$cls",
            left, top, left + width, top + height, left + width / 2, top + height / 2,
            left, top, left + width, top + height, box, false, box, checked, role == "scroll", false, false, false)
    }

    private fun page(
        vararg labels: String, checked: Set<String> = emptySet(), scrolling: Boolean = false,
        grid: Boolean = false, count: String? = null, receipt: String? = null,
    ): ScreenRead {
        val items = buildList {
            add(node("Task list", 12, height = 32, role = "txt"))
            if (count != null) add(node(count, 50, height = 32, role = "txt"))
            if (receipt != null) add(node(receipt, 90, height = 32, role = "txt"))
            if (scrolling) add(node("", 150, 0, 999, 820, "scroll"))
            labels.forEachIndexed { i, label ->
                add(node(label, 210 + 120 * (if (grid) i / 2 else i),
                    left = if (grid && i % 2 != 0) 520 else 25, checked = label in checked))
            }
        }
        return ScreenRead(5, pkg, 1000, 1000, items, hasWebView = false, sparse = false,
            formattedTree = "", shellWindowId = 8)
    }

    private fun ScreenRead.edit(label: String, change: (UiItem) -> UiItem) =
        copy(items = items.map { if (it.label == label) change(it) else it })

    private fun session(before: ScreenRead, count: Int = 1, checked: Boolean = true, prefix: String = "Pick") =
        SkydiveCheckSession(SkydiveCheckOrder("Tasks", prefix, count, checked), before, pkg)

    private fun tap(next: Next, label: String = pick): Next.Tap {
        assertTrue("expected $label, got $next", next is Next.Tap)
        assertEquals(label, (next as Next.Tap).item.label)
        return next
    }

    private fun refuse(next: Next) = assertTrue("expected refusal, got $next", next is Next.Refuse)

    @Test fun voiceTakeoverPreservesOnlyTheInterruptedGenerationsCounts() {
        val before = page(pick, spare)
        val work = session(before)
        val step = tap(work.inspect(before))
        val progress = CheckTurnReceipt(turn = 12, total = 1)
        assertNull(progress.interrupted(12))
        progress.dispatching(0)
        assertEquals("已核对 0/1 项。最后一次操作结果待核对。", progress.interrupted(12))
        work.sent(step)
        progress.observed(work)
        val takeover = progress.interrupted(12)
        assertEquals("已核对 0/1 项。另有 1 次点击已发出，结果待核对。", takeover)
        assertNull(progress.interrupted(13))
        assertEquals(Next.Done, work.inspect(page(pick, spare, checked = setOf(pick))))
        progress.observed(work)
        assertEquals("已核对 1/1 项。", progress.interrupted(12))
        assertFalse(takeover!!.contains(pick))
        assertTrue(takeover.contains("待核对"))
        assertNull(progress.interrupted(13))
    }

    @Test fun takeoverBetweenAcceptedInputAndReceiptReportsItSeparately() {
        val before = page(pick, spare)
        val work = session(before)
        val step = tap(work.inspect(before))
        assertEquals("", work.pendingNotice)
        work.sent(step)
        assertSame(step, work.pending)
        assertEquals(Next.Wait, work.inspect(before))
        assertEquals(0, work.verified)
        assertTrue(work.pendingNotice.contains("1 次点击已发出"))
        assertEquals(Next.Done, work.inspect(page(pick, spare, checked = setOf(pick))))
        assertNull(work.pending)
        assertEquals(1, work.verified)
        assertEquals("", work.pendingNotice)
    }

    @Test fun anUnconfirmedChangeNeverLooksLikeACompletedTap() {
        val before = page(pick, spare)
        val work = session(before)
        work.sent(tap(work.inspect(before)))
        refuse(work.inspect(page(pick, spare, checked = setOf(spare))))
        assertEquals(0, work.verified)
        assertTrue(work.pendingNotice.contains("待核对"))
        assertTrue(work.pending is Next.Tap)
    }

    @Test fun aPendingScrollIsNotCountedAsASelection() {
        val before = page(pick, spare, checked = setOf(pick), scrolling = true)
        val work = session(before, count = 2)
        val scroll = work.inspect(before)
        assertTrue(scroll is Next.Scroll)
        work.sent(scroll)
        assertEquals(1, work.verified)
        assertTrue(work.pendingNotice.contains("滑动已发出"))
        assertFalse(work.pendingNotice.contains("点击"))
    }

    private val spokenOrder = SkydiveCheckOrder("Task list", "带整理", 2, checked = true)
    private val sorting = page("待整理 001", "保留 908", "待整理 002", "保留 909",
        grid = true, count = "已整理 0/2")

    private fun spoken(
        before: ScreenRead, order: SkydiveCheckOrder = spokenOrder,
        matches: (String, String) -> Boolean = { from, to -> from == "带整理" && to == "待整理" },
    ) = SkydiveCheckSession(order, before, pkg, spokenMatch = matches)

    @Test fun onlySpokenOrdersMayUseTheWholeWordMatchAndSingleExactGroupsStillWork() {
        refuse(SkydiveCheckSession(spokenOrder, sorting, pkg).inspect(sorting))
        refuse(spoken(sorting) { _, _ -> false }.inspect(sorting))
        for (name in listOf("带整理", "待整理")) {
            val exact = page("$name 009", "$name 010", grid = true)
            tap(spoken(exact, spokenOrder.copy(prefix = name)).inspect(exact), "$name 009")
        }
    }

    @Test fun onlyTypedOrdersCanChooseBetweenHomophonesEvenWhenTheTranscriptMatchesExactly() {
        val names = setOf("带整理", "待整理")
        val mixed = page("待整理 001", "带整理 001", "待整理 002", "带整理 002",
            grid = true, count = "已整理 0/2")
        val pair = page("待整理 001", "带整理 001", grid = true)
        for ((view, count) in listOf(mixed to 2, pair to 1)) {
            for (name in names) {
                val order = spokenOrder.copy(prefix = name, count = count)
                tap(SkydiveCheckSession(order, view, pkg).inspect(view), "$name 001")
                val voice = spoken(view, order) { from, to -> setOf(from, to) == names }
                refuse(voice.inspect(view))
                assertEquals(0, voice.taps)
            }
        }
    }

    @Test fun spokenGroupRequiresEachNewReceiptAndCannotReplayAnUnacknowledgedTap() {
        val work = spoken(sorting)
        val first = tap(work.inspect(sorting), "待整理 001")
        assertEquals(first, work.inspect(sorting))
        work.sent(first)
        assertEquals(Next.Wait, work.inspect(sorting))
        assertEquals(0, work.verified)
        val after = page("保留 908", "待整理 002", "保留 909", grid = true,
            count = "已整理 1/2", receipt = "最近整理 001")
        val second = tap(work.inspect(after, first.item), "待整理 002")
        assertEquals(1, work.verified)
        work.sent(second)
        val done = page("保留 908", "保留 909", grid = true,
            count = "已整理 2/2", receipt = "最近整理 002 · 001")
        repeat(2) { assertEquals(Next.Done, work.inspect(done)) }
        assertEquals(2, work.verified)
        assertEquals(2, work.taps)
    }

    @Test fun aPhoneticMatchCannotChangeTheActionOrRelaxThePrefixShape() {
        val longest = page("待整理历史文件夹 001", "保留 908", "待整理历史文件夹 002", "保留 909",
            grid = true, count = "已整理历史文件夹 0/2")
        val valid = spoken(longest, spokenOrder.copy(prefix = "戴整理历史文件夹")) { from, to ->
            from == "戴整理历史文件夹" && to == "待整理历史文件夹"
        }
        tap(valid.inspect(longest), "待整理历史文件夹 001")
        for (order in listOf(spokenOrder.copy(checked = false), spokenOrder.copy(preserveOrder = true),
            spokenOrder.copy(app = "Task"), spokenOrder.copy(prefix = "带整里"),
            spokenOrder.copy(prefix = "待整里"), spokenOrder.copy(prefix = "带新整理"),
            spokenOrder.copy(prefix = "A整理"))) {
            refuse(spoken(sorting, order) { _, _ -> true }.inspect(sorting))
        }
        for (action in listOf("理", "整理历史文件目录", "整理A", "支付")) {
            val view = page("待$action 001", "保留 908", "待$action 002", "保留 909",
                grid = true, count = "已$action 0/2")
            refuse(spoken(view, spokenOrder.copy(prefix = "带$action")) { _, _ -> true }.inspect(view))
        }
    }

    @Test fun spokenCorrectionNeedsAnUnambiguousNativeGridWithTwoNumberedTargets() {
        val invalid = listOf(
            sorting.copy(sparse = true),
            sorting.copy(items = sorting.items.filterNot { it.label == "Task list" }),
            sorting.edit("Task list") { it.copy(clickable = true) },
            sorting.copy(items = sorting.items + node("", 150, 0, 999, 820, "scroll")),
            sorting.edit("待整理 001") { it.copy(checked = true) },
            sorting.edit("待整理 002") { it.copy(label = "保留 910") },
            sorting.edit("待整理 002") { it.copy(label = "待整理 000") },
            sorting.edit("待整理 002") { it.copy(label = "待整理 003") },
            sorting.edit("待整理 002") { it.copy(label = "待整理 1") },
            sorting.edit("待整理 002") { it.copy(label = "待整理#002") },
            sorting.edit("保留 909") { it.copy(label = "保留项") },
            sorting.edit("保留 909") { it.copy(label = "Keep 909") },
            sorting.edit("保留 909") { it.copy(label = "代整理 001") },
            sorting.edit("保留 909") { it.copy(label = "已整理 001") },
            sorting.edit("保留 909") { it.copy(label = "重新整理 001") },
        )
        for ((index, view) in invalid.withIndex()) {
            val work = spoken(view)
            assertTrue("unsafe grid $index", work.inspect(view) is Next.Refuse)
            assertEquals(0, work.taps)
        }
    }

    @Test fun spokenCorrectionRequiresAnExactZeroCounterAndStableSecondRead() {
        val noCounter = sorting.copy(items = sorting.items.filterNot { it.label == "已整理 0/2" })
        val extraCounter = sorting.copy(items = sorting.items + node("已整理 0/2", 90, height = 32, role = "txt"))
        val changed = listOf(noCounter, extraCounter) +
            listOf("整理 0/2", "已校验 0/2", "已整理 1/2", "已整理 0/3", "已整理 0/2 失败").map { label ->
                sorting.edit("已整理 0/2") { it.copy(label = label) }
            }
        for (view in changed + listOf(
            sorting.copy(sparse = true),
            sorting.edit("Task list") { it.copy(label = "Task list 2") },
            sorting.edit("待整理 002") { it.copy(label = "另行整理 002") },
        )) {
            refuse(spoken(view).inspect(view))
            val work = spoken(sorting)
            tap(work.inspect(sorting), "待整理 001")
            refuse(work.inspect(view))
            refuse(work.inspect(sorting))
            assertEquals(0, work.taps)
        }
    }

    @Test fun aSpokenBatchCannotAdoptAnotherGroupOrAConflictingReceiptAfterDispatch() {
        val after = page("保留 908", "待整理 002", "保留 909", grid = true,
            count = "已整理 1/2", receipt = "最近整理 001")
        for (changed in listOf(
            after.edit("最近整理 001") { it.copy(label = "最近整理 002") },
            after.edit("已整理 1/2") { it.copy(label = "已整理 0/2") },
            after.edit("已整理 1/2") { it.copy(label = "已整理 1/3") },
            after.edit("待整理 002") { it.copy(label = "带整理 002") },
            after.copy(items = after.items + node("重新整理 001", 330, left = 520)),
        )) {
            val work = spoken(sorting)
            work.sent(tap(work.inspect(sorting), "待整理 001"))
            refuse(work.inspect(changed))
            refuse(work.inspect(after))
        }
    }

    @Test fun aProposalIsNotAnActionAndADelayedReceiptDoesNotReissueIt() {
        val before = page(spare, pick)
        val work = session(before)
        val hit = tap(work.inspect(before))
        assertEquals(hit, work.inspect(before))
        assertEquals(0, work.taps)
        work.sent(hit)
        assertTrue(runCatching { work.sent(hit) }.exceptionOrNull() is IllegalStateException)
        repeat(3) { assertEquals(Next.Wait, work.inspect(before)) }
        assertEquals(0, work.verified)
        val after = before.edit(pick) { it.copy(id = 44, checked = true) }
        repeat(2) { assertEquals(Next.Done, work.inspect(after)) }
        assertEquals(1, work.verified)
        assertEquals(1, work.taps)
    }

    @Test fun skipCorrectStatesInBothDirectionsAndNeverTouchTheOtherGroup() {
        for (checked in listOf(true, false)) {
            val existing = "Pick 012"
            val before = page(existing, spare, pick, checked = if (checked) setOf(existing) else setOf(pick, spare))
            val work = session(before, 2, checked)
            work.sent(tap(work.inspect(before)))
            assertEquals(1, work.verified)
            assertEquals(Next.Done, work.inspect(before.edit(pick) { it.copy(checked = checked) }))
            assertEquals(2, work.verified)
            assertEquals(1, work.taps)
        }
    }

    @Test fun labelBoundariesAndNormalizedDuplicatesProtectDistractors() {
        val list = page("Pick", "Pickles 9", "Unpick 9", "PickAndKeep", "Pick#32")
        tap(session(list).inspect(list), "Pick#32")
        val other = page("甲", "甲乙 8", "甲4")
        tap(session(other, prefix = "甲").inspect(other), "甲4")
        for (bad in listOf(page("Pick"), page("Unpick 01", "Pickles 002"), page(pick, "ＰＩＣＫ  ０３７"),
            page(pick, "Pick 010"), page(pick, spare, spare))) {
            refuse(session(bad).inspect(bad))
        }
    }

    @Test fun rejectWrongToggleGeometryDriftAndChangedPageBeforeDispatch() {
        val before = page(pick, spare)
        val after = before.edit(pick) { it.copy(checked = true) }
        val moved = page(spare, pick, checked = setOf(pick))
        val stray = before.edit(spare) { it.copy(checked = true) }
        for (bad in listOf(moved, stray, after.edit(spare) { it.copy(checked = true) },
            after.edit(pick) { it.copy(resId = "changed") }, after.edit(spare) { it.copy(topPx = it.topPx + 4) },
            page(pick, checked = setOf(pick)))) {
            val work = session(before)
            work.sent(tap(work.inspect(before)))
            refuse(work.inspect(bad))
            refuse(work.inspect(after))
            assertEquals(0, work.verified)
        }
        val untouched = session(before)
        tap(untouched.inspect(before))
        refuse(untouched.inspect(after))
        assertEquals(0, untouched.taps)
    }

    @Test fun anInterruptedTurnCannotContinueAcrossDisplaysWindowsOrApps() {
        val before = page(pick, spare)
        val after = before.edit(pick) { it.copy(checked = true) }
        for (lost in listOf(after.copy(displayId = 0), after.copy(displayId = 6), after.copy(pkg = "test.other"),
            after.copy(shellWindowId = null), after.copy(shellWindowId = 9),
            after.copy(width = 800), after.copy(height = 1200), after.copy(translatedRoot = true))) {
            val work = session(before)
            work.sent(tap(work.inspect(before)))
            refuse(work.inspect(lost))
            refuse(work.inspect(after))
            assertEquals(0, work.verified)
        }
    }

    @Test fun nativeEnabledUnobstructedTargetsOnly() {
        val before = page(pick, spare)
        val overlay = node("dialog", 200, role = "txt").copy(clickable = true)
        for (bad in listOf(before.copy(hasWebView = true), before.copy(hasCanvasSurface = true),
            before.copy(items = before.items + overlay), before.edit(spare) { it.copy(isPassword = true) },
            before.edit(spare) { it.copy(isWebView = true) }, before.edit(spare) { it.copy(editable = true) },
            before.edit(pick) { it.copy(enabled = false) }, before.edit(pick) { it.copy(clickable = false) },
            before.edit(pick) { it.copy(leftPx = -1) }, before.edit(pick) { it.copy(ny = 800) },
            before.edit(pick) { it.copy(className = "android.widget.Switch") },
            before.edit(pick) { it.copy(className = "android.widget.RadioButton") })) {
            refuse(session(bad).inspect(bad))
        }
    }

    @Test fun aGridCanRefillTheSameCellAndCompleteInArbitraryIdOrder() {
        val second = "Pick 116"
        val third = "Pick 024"
        val initial = page(pick, spare, second, grid = true, count = "Processed 0 / 3")
        val work = session(initial, 3)
        val a = tap(work.inspect(initial))
        work.sent(a)
        val first = page(third, spare, second, grid = true, count = "Processed 1 / 3", receipt = "Completed $pick")
        val b = tap(work.inspect(first, a.item), second)
        assertEquals(1, work.verified)
        work.sent(b)
        val next = page(third, spare, grid = true, count = "Processed 2 / 3", receipt = "Completed $second")
        val c = tap(work.inspect(next, b.item), third)
        assertEquals(a.item.nx, c.item.nx)
        assertEquals(a.item.ny, c.item.ny)
        assertEquals(2, work.verified)
        work.sent(c)
        val done = page(spare, grid = true, count = "Processed 3 / 3", receipt = "Completed $third")
        repeat(2) { assertEquals(Next.Done, work.inspect(done, c.item)) }
        assertEquals(3, work.taps)
        assertEquals(3, work.verified)
    }

    @Test fun removalNeedsANewReceiptExactIncrementAndUnchangedOtherRows() {
        val before = page(pick, spare, count = "Processed 0 / 1")
        val good = page(spare, count = "Processed 1 / 1", receipt = "Completed $pick")
        val stale = page(pick, spare, count = "Processed 0 / 1", receipt = "Completed $pick")
        val bad = listOf(
            page(spare, count = "Processed 1 / 1"),
            page(spare, receipt = "Completed $pick"),
            page(spare, count = "Processed 1 / 1", receipt = "Completed Pick 0371"),
            page(spare, count = "Processed 1 / 1", receipt = "Completed Pick 137"),
            page(spare, count = "Processed 0 / 1", receipt = "Completed $pick"),
            page(spare, count = "Processed 2 / 1", receipt = "Completed $pick"),
            page(spare, count = "Processed 1 / 2", receipt = "Completed $pick"),
            page(spare, count = "Unrelated 1 / 1", receipt = "Completed $pick"),
            good.copy(items = good.items + node("Another 1 / 1", 8, role = "txt")),
            good.edit(spare) { it.copy(checked = true) },
            page(count = "Processed 1 / 1", receipt = "Completed $pick"),
        )
        for (view in bad) {
            val work = session(before)
            work.sent(tap(work.inspect(before)))
            refuse(work.inspect(view))
            assertEquals(0, work.verified)
        }
        val work = session(stale)
        work.sent(tap(work.inspect(stale)))
        refuse(work.inspect(good))
    }

    @Test fun aRetiredIdentifierCannotReturnAsFreshWork() {
        val initial = page(pick, spare, count = "Processed 0 / 3")
        val work = session(initial, 3)
        val other = "Pick 104"
        work.sent(tap(work.inspect(initial)))
        val first = page(other, spare, count = "Processed 1 / 3", receipt = "Completed $pick")
        work.sent(tap(work.inspect(first), other))
        refuse(work.inspect(page(pick, spare, count = "Processed 2 / 3", receipt = "Completed $other")))
        refuse(work.inspect(initial))
    }

    private val top = page("Pick 074", "Keep 041", pick, spare, checked = setOf("Pick 074", pick), scrolling = true)
    private val middle = page(pick, spare, "Pick 002", "Keep 010", checked = setOf(pick), scrolling = true)

    private fun scrolling(): SkydiveCheckSession {
        val work = session(top, 4)
        val scroll = work.inspect(top) as Next.Scroll
        assertTrue(scroll.x in 26..464)
        assertTrue(scroll.from in 571..649)
        assertTrue(scroll.to in 151 until scroll.from)
        work.sent(scroll)
        assertEquals(2, work.verified)
        return work
    }

    @Test fun overlappingPagesDoNotCountSharedRowsOrScrollGesturesAgain() {
        val work = scrolling()
        assertEquals(Next.Wait, work.inspect(top))
        assertEquals(Next.Wait, work.inspect(middle))
        work.sent(tap(work.inspect(middle), "Pick 002"))
        val checked = middle.edit("Pick 002") { it.copy(checked = true) }
        work.sent(work.inspect(checked) as Next.Scroll)
        val last = page("Pick 002", "Keep 010", "Keep 940", "Pick 028", scrolling = true, checked = setOf("Pick 002"))
        assertEquals(Next.Wait, work.inspect(last))
        assertEquals(3, work.verified)
        work.sent(tap(work.inspect(last), "Pick 028"))
        assertEquals(Next.Done, work.inspect(last.edit("Pick 028") { it.copy(checked = true) }))
        assertEquals(4, work.verified)
        assertEquals(2, work.taps)
    }

    @Test fun noActionOnZeroProgressDiscontinuousOrExternallyChangedPages() {
        val work = scrolling()
        repeat(3) { assertEquals(Next.Wait, work.inspect(top)) }
        assertEquals(0, work.taps)
        for (bad in listOf(page("Pick 990", "Keep 111", scrolling = true),
            middle.edit(pick) { it.copy(checked = false) }, middle.edit(spare) { it.copy(checked = true) })) {
            refuse(scrolling().inspect(bad))
        }
    }

    @Test fun actualSettlingRequiresConsecutiveIdenticalForwardObservations() {
        val work = scrolling()
        val settling = middle.copy(items = middle.items.map {
            if (it.checkable) it.copy(topPx = it.topPx + 10, bottomPx = it.bottomPx + 10,
                nt = it.nt + 10, nb = it.nb + 10, ny = it.ny + 10) else it
        })
        for (frame in listOf(settling, middle, settling, middle)) assertEquals(Next.Wait, work.inspect(frame))
        tap(work.inspect(middle), "Pick 002")
    }

    @Test fun aDifferentLabelWithTheSameNumberIsNotAReceipt() {
        val before = page(pick, spare, count = "Processed 0 / 1")
        for (other in listOf("Keep 037", "Unpick 037", "Pick 0379")) {
            val work = session(before)
            work.sent(tap(work.inspect(before)))
            refuse(work.inspect(page(spare, count = "Processed 1 / 1", receipt = "Completed $other")))
            assertEquals(0, work.verified)
        }
    }

    @Test fun returningToTheOriginalPageResetsTheStabilizationSample() {
        val work = scrolling()
        for (frame in listOf(middle, top, middle)) assertEquals(Next.Wait, work.inspect(frame))
        tap(work.inspect(middle), "Pick 002")
    }

    @Test fun inconsistentOverlapCannotAuthorizeAnotherGesture() {
        val swapped = page(spare, pick, "Pick 002", "Keep 010", checked = setOf(pick), scrolling = true)
        val work = scrolling()
        repeat(2) {
            val result = work.inspect(swapped)
            assertTrue("unsafe scroll result $result", result == Next.Wait || result is Next.Refuse)
        }
        assertEquals(0, work.taps)
    }

    @Test fun anOcrOrSyntheticNameIsNotANativeCheckBox() {
        val before = page(pick, spare)
        for (bad in listOf(before.edit(pick) { it.copy(role = "ocr") },
            before.edit(pick) { it.copy(className = "test.local.FakeCheckBox") })) {
            refuse(session(bad).inspect(bad))
        }
    }

    @Test fun aScrollCannotStartOnAClickableOverlayBelowTheRowCenter() {
        val overlay = node("overlay", 620, height = 30, role = "txt").copy(clickable = true)
        val covered = top.copy(items = top.items + overlay)
        val next = session(covered, 4).inspect(covered)
        if (next is Next.Scroll) {
            assertFalse("scroll starts on overlay $next", next.x in overlay.nl until overlay.nr &&
                next.from in overlay.nt until overlay.nb)
        } else refuse(next)
    }

    @Test fun finalReadCannotContradictTheOnlyProofOfRemoval() {
        val before = page(pick, spare, count = "Processed 0 / 1")
        val work = session(before)
        work.sent(tap(work.inspect(before)))
        assertEquals(Next.Done, work.inspect(page(spare, count = "Processed 1 / 1", receipt = "Completed $pick")))
        refuse(work.inspect(page(spare, count = "Processed 0 / 1")))
    }

    @Test fun scrollingCanExposeTheLastClippedTargetWithoutIntroducingANewLabel() {
        val clipped = page("Keep 214", "Pick 118", spare, pick, checked = setOf("Pick 118"), scrolling = true)
            .edit(pick) { node(pick, 963, height = 7) }
        val exposed = clipped.copy(items = clipped.items.map {
            if (!it.checkable) it else if (it.label == pick) node(pick, 888)
            else node(it.label, it.topPx - 75, checked = it.checked)
        })
        fun waiting(total: Int = 2): SkydiveCheckSession {
            val work = session(clipped, total)
            work.sent(work.inspect(clipped) as Next.Scroll)
            return work
        }

        val work = waiting()
        assertEquals(Next.Wait, work.inspect(exposed))
        assertEquals(Next.Wait, work.inspect(clipped))
        assertEquals(Next.Wait, work.inspect(exposed))
        work.sent(tap(work.inspect(exposed)))
        assertEquals(Next.Done, work.inspect(exposed.edit(pick) { it.copy(checked = true) }))
        assertEquals(2, work.verified)
        assertEquals(1, work.taps)

        val badPages = listOf(
            exposed.edit(pick) { it.copy(enabled = false) },
            exposed.edit(pick) { node(pick, 888, height = 7) },
            exposed.edit(pick) { node(pick, 888, left = 35) },
            exposed.edit("") { it.copy(bottomPx = 981, nb = 981) },
            exposed.copy(items = exposed.items + node("Overlay", 890, role = "txt").copy(clickable = true)),
        )
        for (bad in badPages) {
            val guarded = waiting()
            repeat(3) {
                val next = guarded.inspect(bad)
                assertTrue("unsafe $next", next == Next.Wait || next is Next.Refuse)
            }
            assertEquals(0, guarded.taps)
        }
        val missing = waiting(total = 3)
        repeat(3) { assertEquals(Next.Wait, missing.inspect(exposed)) }
        refuse(waiting().inspect(exposed.edit(pick) { it.copy(checked = true) }))
    }

    @Test fun aCircularFeedCannotAuthorizeEndlessForwardScrolls() {
        val a = page(pick, spare, "Keep 300", "Keep 110", checked = setOf(pick), scrolling = true)
        val b = page("Keep 300", "Keep 110", "Keep 830", "Keep 345", scrolling = true)
        val c = page("Keep 830", "Keep 345", pick, spare, checked = setOf(pick), scrolling = true)
        val work = session(a, 3)
        work.sent(work.inspect(a) as Next.Scroll)
        assertEquals(Next.Wait, work.inspect(b))
        work.sent(work.inspect(b) as Next.Scroll)
        repeat(2) {
            val result = work.inspect(c)
            assertTrue("no new rows $result", result == Next.Wait || result is Next.Refuse)
        }
    }

    @Test fun longRefillingGridVerifiesEveryDistinctLabelOnlyOnce() {
        val total = 500
        // Permute identifiers independently of cell positions and receipt counts.
        val ids = List(total) { "Batch ${(it * 179) % total + 1}" }
        val cells = arrayOf(ids[0], spare, ids[1], "Keep 110", ids[2], "Keep 220")
        val completed = mutableSetOf<String>()
        var cursor = 3
        fun snapshot(last: String?) = page(*cells, grid = true, count = "Processed ${completed.size} / $total",
            receipt = last?.let { "Completed $it" })
        var current = snapshot(null)
        val work = session(current, total, prefix = "Batch")
        var step = work.inspect(current)
        repeat(total) { i ->
            val hit = step as Next.Tap
            val label = hit.item.label
            val slot = cells.indexOf(label)
            assertTrue(label, slot >= 0 && slot % 2 == 0 && completed.add(label))
            work.sent(hit)
            if (i % 17 == 0) assertEquals(Next.Wait, work.inspect(current))
            cells[slot] = if (cursor < total) ids[cursor++] else "Keep finished $slot"
            current = snapshot(label)
            step = work.inspect(current, hit.item)
            assertEquals(i + 1, work.verified)
        }
        assertEquals(Next.Done, step)
        assertEquals(Next.Done, work.inspect(current))
        assertEquals(ids.toSet(), completed)
        assertEquals(total, work.taps)
    }

    @Test fun numberedLabelsNeedOneWholeUnambiguousIdentifier() {
        for (name in listOf("Pick [037]", "Pick: 037", "Pick（037）", "Pick【037】", "Pick-037", "Pick#037")) {
            val screen = page(name, "Keep 037")
            tap(session(screen).inspect(screen), name)
        }
        for (bad in listOf("Pick 037 008", "Pick 037#009", "Pick 037 · 009", "Pick 0.37", "Pick#",
            "Pick 037 suffix", "Pick 037 发送", "Pick[037", "Unpick 037", "Pick 0370B")) {
            val screen = page(bad, spare)
            refuse(session(screen).inspect(screen))
        }
        val ambiguous = page("Pick #1", "Pick 001")
        refuse(session(ambiguous, 2).inspect(ambiguous))
        val extended = page("Pack 127")
        refuse(session(extended, prefix = "Pack 12").inspect(extended))
    }

    @Test fun onlyConcreteNativeCheckboxClassesWithToggleRoleAreAllowed() {
        val initial = page(pick)
        for (cls in listOf("android.widget.CheckBox", "androidx.appcompat.widget.AppCompatCheckBox",
            "com.google.android.material.checkbox.MaterialCheckBox")) {
            val screen = initial.edit(pick) { it.copy(className = cls, role = "toggle") }
            tap(session(screen).inspect(screen))
        }
        for (bad in listOf(initial.edit(pick) { it.copy(role = "btn") },
            initial.edit(pick) { it.copy(className = "other.widget.CheckBox") },
            initial.edit(pick) { it.copy(className = "android.widget.CheckedTextView") })) {
            refuse(session(bad).inspect(bad))
        }
    }

    @Test fun rollingNumericReceiptKeepsTheMostRecentIdentifierFirst() {
        val total = 360
        val names = List(total) { ((it * 139) % total + 1).toString().padStart(3, '0') }
        fun frame(done: Int): ScreenRead {
            val history = if (done == 0) "操作记录 暂无" else "最近归档  " +
                names.subList(maxOf(0, done - 4), done).asReversed().joinToString("  ·  ")
            val cells = if (done == total) arrayOf("乙组 001") else arrayOf("甲组 ${names[done]}", "乙组 001")
            return page(*cells, count = "已归档 $done / $total", receipt = history)
        }
        val work = session(frame(0), total, prefix = "甲组")
        for (i in 0 until total) {
            val ready = frame(i)
            val hit = tap(work.inspect(ready), "甲组 ${names[i]}")
            assertEquals(hit, work.inspect(ready))
            work.sent(hit)
        }
        repeat(2) { assertEquals(Next.Done, work.inspect(frame(total))) }
        assertEquals(total, work.verified)
        assertEquals(total, work.taps)
    }

    @Test fun historyMustBeNewAndConsistentWithTheCounterAndEarlierReceipts() {
        val first = page(pick, spare, count = "已整理 0 / 2")
        fun afterOne(receipt: String) = page("Pick 008", spare, count = "已整理 1 / 2", receipt = receipt)
        for (note in listOf("最近整理 37", "最近整理 0371", "最近整理 037 · 037", "最近整理 037 · 009",
            "最近整理 Keep 037", "最近整理 037 008", "最近退回 037", "未处理 037")) {
            val work = session(first, 2)
            work.sent(tap(work.inspect(first)))
            refuse(work.inspect(afterOne(note)))
        }
        val good = afterOne("最近整理 037")
        for (note in listOf("最近整理 037 · 008", "最近整理 008 · 030", "最近整理 008 · 037 · 099")) {
            val work = session(first, 2)
            work.sent(tap(work.inspect(first)))
            work.sent(tap(work.inspect(good), "Pick 008"))
            refuse(work.inspect(page(spare, count = "已整理 2 / 2", receipt = note)))
        }
    }

    @Test fun aFinalProgressCounterWithoutTheSameReceiptIsInsufficient() {
        val initial = page(pick, spare, count = "已处理 0 / 1")
        val good = page(spare, count = "已处理 1 / 1", receipt = "最近处理 037")
        for (lost in listOf(page(spare, count = "已处理 1 / 1"),
            page(spare, count = "已处理 1 / 1", receipt = "最近处理 038"),
            good.edit("最近处理 037") { it.copy(clickable = true) })) {
            val work = session(initial)
            work.sent(tap(work.inspect(initial)))
            assertEquals(Next.Done, work.inspect(good))
            refuse(work.inspect(lost))
        }
    }

    @Test fun staleConflictingOrNegativeReceiptsNeverCommit() {
        val start = page(pick, spare, count = "已处理 0 / 1")
        val valid = page(spare, count = "已处理 1 / 1", receipt = "最近处理 037")
        val conflicting = valid.copy(items = valid.items + node("最近处理 099", 125, height = 20, role = "txt"))
        val stale = page(pick, spare, count = "已处理 0 / 1", receipt = "已完成 037")
        val failed = page(pick, spare, count = "已失败 0 / 1")
        for ((before, after) in listOf(start to conflicting, stale to valid,
            failed to page(spare, count = "已失败 1 / 1", receipt = "最近失败 037"))) {
            val work = session(before)
            work.sent(tap(work.inspect(before)))
            refuse(work.inspect(after))
            assertEquals(0, work.verified)
        }
        val work = session(start)
        work.sent(tap(work.inspect(start)))
        assertEquals(Next.Done, work.inspect(valid))
        refuse(work.inspect(conflicting))
    }

    @Test fun frameMonitorCanOnlyShareARecentSameDisplaySameTurnObservation() {
        val turn = CheckTurnReceipt(3, 2)
        assertEquals(null, turn.recentWindow(3, 4, "app", 100))
        turn.observedWindow(4, "app", "42", 100)
        assertEquals("42", turn.recentWindow(3, 4, "app", 180))
        assertEquals("", turn.recentWindow(3, 4, "app", 181))
        turn.endWindowObservation()
        assertEquals(null, turn.recentWindow(3, 4, "app", 182))
        turn.observedWindow(4, "app", "42", 100)
        assertEquals(null, turn.recentWindow(3, 4, "app", 99))
        assertEquals(null, turn.recentWindow(2, 4, "app", 100))
        assertEquals(null, turn.recentWindow(3, 5, "app", 100))
        assertEquals(null, turn.recentWindow(3, 4, "other", 100))
        turn.observedWindow(4, "app", "", 100)
        assertEquals(null, turn.recentWindow(3, 4, "app", 100))
    }
}

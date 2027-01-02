// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.bridge.MobileChoiceTools
import org.junit.Assert.*
import org.junit.Test

class SkydiveReadDestinationTest {
    private val goal = "打开时钟的秒表页面。"
    private val nav = requireNotNull(SkydiveReadNavigation.parse(goal))

    private fun node(id: Int, label: String, x: Int, y: Int, clickable: Boolean = false, selected: Boolean = false) =
        UiItem(id, if (clickable) "item" else "txt", label, "", if (clickable) "tab_menu_item_$id" else "",
            if (clickable) "android.widget.FrameLayout" else "android.widget.TextView",
            x - 90, y - 40, x + 90, y + 40, x, y, x - 90, y - 40, x + 90, y + 40,
            clickable, false, false, false, false, false, false, false, selected = selected)

    private fun screen(items: List<UiItem>) =
        ScreenRead(3, "sample.app", 1000, 1000, items, false, sparse = false, formattedTree = "")

    private fun strip(active: Int, labels: List<String> = listOf("Alarm", "Clock", "Timer", "Stopwatch", "Bedtime")) =
        labels.mapIndexed { i, label ->
            val l = i * 1000 / labels.size
            val r = (i + 1) * 1000 / labels.size
            node(i + 1, label, (l + r) / 2, 920, true, i == active).copy(
                leftPx = l, nl = l, rightPx = r, nr = r, topPx = 860, nt = 860,
                bottomPx = 1000, nb = 999, role = if (i == active) "view" else "item", clickable = i != active)
        }

    private val title = node(6, "Stopwatch", 180, 86).copy(resId = "action_bar_title")
    private val body = node(7, "00:00", 500, 460)

    @Test fun directDestinationsKeepTheirBoundGoalWithoutASecondModelTurn() {
        for (text in listOf(goal, "打开时钟的秒表", "打开设置里的电池页面", "请帮我打开资料库的历史记录",
            "打开工具箱的概览，别修改它。")) {
            val request = requireNotNull(SkydiveReadNavigation.parse(text))
            assertNotNull(text, request.receipt)
            assertFalse(request.launchOnly)
            assertTrue(MobileChoiceTools.localReceipt(text))
            assertTrue(MobileChoiceTools.single(text, text, setOf("goal")))
            assertFalse(MobileChoiceTools.single(text, text + "，再发送", setOf("goal")))
        }
        assertEquals("Clock", nav.installedTarget(listOf("sample" to "Clock"))?.second)
        assertNull(nav.installedTarget(listOf("one" to "Clock", "two" to "时钟")))
        assertTrue(nav.matchesPageLabel("Stopwatch"))
        assertFalse(nav.matchesPageLabel("Start stopwatch"))
        for (request in listOf("打开时钟的秒表页面，告诉我读数。", "打开设置里的电池页面，告诉我电量百分比。",
            "打开工具箱，查看概览", "打开时钟的秒表页面，启动计时", "打开文件的历史记录并删除", "打开一个未知应用的付款页面"))
            assertFalse(request, MobileChoiceTools.localReceipt(request))
    }

    @Test fun nativeTabsUseWholeCrossLanguageLabelsNeverAnOrdinalOrResourceSuffix() {
        val first = strip(1)
        assertEquals(first[3], nav.target(screen(first)))
        val other = strip(3, listOf("Statistics", "History", "Week", "Overview"))
        val byName = requireNotNull(SkydiveReadNavigation.parse("打开报表里的历史记录页面"))
        assertEquals(other[1], byName.target(screen(other)))
        val reverse = requireNotNull(SkydiveReadNavigation.parse("Open Reports, switch to History"))
        val chinese = strip(0, listOf("概览", "周视图", "历史记录"))
        assertEquals(chinese[2], reverse.target(screen(chinese.reversed())))
        assertNull(nav.target(screen(first.map { it.copy(label = it.id.toString()) })))
        assertNull(nav.target(screen(first.map { it.copy(resId = "action_tab_${it.id}") })))
    }

    @Test fun extraWindowRequiresAnUnbrokenNativeStripWithIndependentTitleAndBody() {
        val row = strip(1)
        val before = row + title.copy(label = "Clock") + body
        val tabs = requireNotNull(nav.bottomTabs(screen(before), false))
        val after = strip(3) + title + body
        assertEquals(tabs, nav.bottomTabs(screen(after), true))
        assertNull(nav.bottomTabs(screen(before), true))
        assertNull(nav.bottomTabs(screen(after), false))
        val target = row[3]
        for (changed in listOf(
            target.copy(className = "custom.a"), target.copy(leftPx = 450), target.copy(topPx = 810),
            target.copy(resId = "tab_delete_data"), target.copy(resId = "tab_start_task"),
            target.copy(resId = "button"), target.copy(label = "Start Stopwatch"),
            target.copy(hint = "Clock"), target.copy(checked = true), target.copy(isPassword = true),
            target.copy(isWebView = true), target.copy(clickable = false), target.copy(enabled = false),
            target.copy(selected = true), target.copy(checkable = true), target.copy(editable = true),
            target.copy(scrollable = true), target.copy(role = "ocr"), target.copy(bottomPx = 999),
        )) assertNull(changed.toString(), nav.bottomTabs(screen(before.map { if (it === target) changed else it }), false))
        assertNull(nav.bottomTabs(screen(before.map { it.copy(selected = false) }), false))
        assertNull(nav.bottomTabs(screen(before + target.copy(id = 10, label = "秒表")), false))
        assertNull(nav.bottomTabs(screen(before + node(11, "Dismiss", 700, 930, true).copy(resId = "close")), false))
        assertNull(nav.bottomTabs(screen(before).copy(hasWebView = true), false))
        assertNull(nav.bottomTabs(screen(before).copy(shellWindowId = 300), false))
        assertNull(nav.bottomTabs(screen(before).copy(translatedRoot = true), false))
        assertNull(nav.bottomTabs(screen(before).copy(displayId = 0), false))
        assertNull(nav.bottomTabs(screen(listOf(target)), false))
        assertNull(SkydiveReadNavigation.parse("打开时钟的秒表页面，告诉我读数。")!!.bottomTabs(screen(before), false))
        assertNotEquals(tabs, nav.bottomTabs(screen(after.map { if (it === after[0]) it.copy(label = "Different") else it }), true))
    }

    @Test fun selectionAloneClickableSelectionAndMultipleTitlesAreNotReceipts() {
        val selected = strip(3)
        val active = screen(selected + title + body)
        assertNull(nav.target(active))
        assertTrue(nav.arrived(active))
        assertNotNull(nav.bottomTabs(active, true))
        assertNull(nav.bottomTabs(screen(selected + title), true))
        assertNull(nav.bottomTabs(screen(selected + body), true))
        assertNull(nav.bottomTabs(screen(selected + title.copy(label = "World Clock") + body), true))
        assertNull(nav.bottomTabs(screen(strip(1) + title + body), true))
        assertNull(nav.bottomTabs(screen(selected + title + body + node(11, "秒表", 730, 480, true)), true))
        assertNull(nav.bottomTabs(active.copy(hasCanvasSurface = true), true))
        assertNull(nav.bottomTabs(screen(selected + title + title.copy(id = 12) + body), true))
        assertFalse(nav.arrived(screen(selected.map { it.copy(clickable = true) } + title + body)))
    }

    private val main = NativeHintTab.Surface(300, 0, true, false, NativeHintTab.Box(0, 0, 720, 1600))
    private val overlay = NativeHintTab.Surface(301, 1, false, false, NativeHintTab.Box(291, 21, 699, 262))
    private val text = NativeHintTab.Label("body", "You can find more information in the menu.", NativeHintTab.Box(326,42,676,141))
    private val close = NativeHintTab.Label("dismiss_button", "Dismiss", NativeHintTab.Box(326,155,414,239))
    private val hint = NativeHintTab.Hint(overlay, text, close)
    private val observed = NativeHintTab.Proof(main, hint)
    private fun NativeHintTab.Proof.matches(first: NativeHintTab.Proof? = null, after: Boolean = false,
                                           sig: String = "301.1|300.1") = valid(720, 1600, sig, first, after)

    @Test fun onlyStablePassiveHintsCanCoexistWithNavigation() {
        assertTrue(observed.matches())
        assertTrue(observed.matches(observed))
        assertTrue(observed.matches(observed, true))
        for (bad in listOf(
            overlay.copy(focused = true), overlay.copy(active = true), overlay.copy(layer = -1),
            overlay.copy(layer = main.layer), overlay.copy(id = main.id), overlay.copy(id = -1),
            overlay.copy(box = main.box), overlay.copy(box = overlay.box.copy(b = 1500)),
            overlay.copy(box = overlay.box.copy(l = -1)), overlay.copy(box = overlay.box.copy(r = 600)),
        )) assertFalse(observed.copy(hint = hint.copy(window = bad)).matches())
        for (bad in listOf(
            hint.copy(close = close.copy(text = "Allow")), hint.copy(close = close.copy(name = "confirm")),
            hint.copy(body = text.copy(name = "approve")), hint.copy(body = text.copy(text = "Please grant permission.")),
            hint.copy(body = text.copy(text = "请确认并授权")), hint.copy(body = text.copy(text = "https://example.org")),
            hint.copy(close = close.copy(box = text.box)), hint.copy(close = close.copy(box = main.box)),
        )) assertFalse(observed.copy(hint = bad).matches())
        assertFalse(observed.copy(main = main.copy(focused = false)).matches())
        assertFalse(observed.copy(main = main.copy(box = main.box.copy(l = 1))).matches())
        assertFalse(observed.matches(sig = "301.1|300.1|302.1"))
        assertFalse(observed.matches(sig = "301.3|300.1"))
        assertFalse(observed.matches(sig = "300.1|301.1"))
        assertFalse(observed.copy(hint = hint.copy(body = text.copy(text = "Changed"))).matches(observed))
        assertFalse(observed.copy(hint = hint.copy(window = overlay.copy(layer = 2))).matches(observed))
        assertFalse(observed.copy(hint = null).matches(sig = "300.1"))
        assertFalse(observed.copy(hint = null).matches(observed, false, "300.1"))
        assertTrue(observed.copy(hint = null).matches(observed, true, "300.1"))
        assertFalse(observed.copy(hint = null).matches(observed, true, "302.1"))
    }

    private fun lowerHint(bottom: Int = 875, message: String = "Organize related items to find them faster."): NativeHintTab.Proof {
        val base = main.copy(box = NativeHintTab.Box(0, 0, 1000, 1000))
        val tip = overlay.copy(box = NativeHintTab.Box(430, 700, 990, bottom))
        val messageView = text.copy(box = NativeHintTab.Box(450, 710, 950, 780), text = message)
        val closeView = close.copy(box = NativeHintTab.Box(450, 785, 530, 850))
        return NativeHintTab.Proof(base, NativeHintTab.Hint(tip, messageView, closeView))
    }

    private fun NativeHintTab.Proof.validLower(first: NativeHintTab.Proof? = null) =
        valid(1000, 1000, "301.1|300.1", first, after = false)

    @Test fun bottomTeachingHintRequiresAContinuousClearStripAcrossTheFullRow() {
        val before = screen(strip(1) + title.copy(label = "Clock") + body)
        val after = screen(strip(3) + title + body)
        val first = lowerHint()
        assertTrue(first.validLower())
        val layout = requireNotNull(nav.bottomTabs(before, false, first))
        assertEquals(layout, nav.bottomTabs(after, true, first))
        assertNull(nav.bottomTabs(after, false, first))
        // All 140-pixel tall tabs have a clear center and at least 119 intact
        // pixels. A one-pixel excess or even a narrow overlap still fails.
        val limit = lowerHint(bottom = 881)
        assertTrue(limit.validLower())
        assertEquals(layout, nav.bottomTabs(before, false, limit))
        val excess = lowerHint(bottom = 882)
        assertNull(nav.bottomTabs(before, false, excess))
        val excessHint = requireNotNull(excess.hint)
        val narrow = excess.copy(hint = excessHint.copy(window = excessHint.window.copy(
            box = excessHint.window.box.copy(l = 799))))
        assertFalse(narrow.clear(strip(1)[3]))
        assertFalse(lowerHint(940).clear(strip(1)[3]))
        assertFalse(limit.validLower(first))
        val undecidable = before.copy(items = before.items + node(13, "秒表", 710, 500))
        assertNull(nav.bottomTabs(undecidable, false, first))
        assertNull(nav.bottomTabs(before.copy(items = before.items.map {
            if (it.resId == title.resId) it.copy(bottomPx = 730) else it
        }), false, first))
    }

    @Test fun hintContentOrDismissButtonCannotOverlapAnyTabEvenByOnePixel() {
        val original = lowerHint()
        val tip = requireNotNull(original.hint)
        val movement = original.copy(hint = tip.copy(close = tip.close.copy(box = tip.close.box.copy(b = 861))))
        val before = screen(strip(1) + title.copy(label = "Clock") + body)
        assertTrue(movement.validLower())
        assertFalse(movement.clear(strip(1)[3]))
        assertNull(nav.bottomTabs(before, false, movement))
        val boundary = original.copy(hint = tip.copy(close = tip.close.copy(box = tip.close.box.copy(b = 860))))
        assertTrue(boundary.validLower())
        assertTrue(boundary.clear(strip(1)[3]))
        val overlap = original.copy(hint = tip.copy(body = tip.body.copy(box = tip.body.box.copy(b = 861))))
        assertFalse(overlap.validLower())
        assertFalse(overlap.clear(strip(1)[3]))
        assertFalse(original.copy(hint = tip.copy(window = tip.window.copy(active = true))).validLower())
        assertFalse(original.copy(hint = tip.copy(window = tip.window.copy(focused = true))).validLower())
        assertFalse(original.copy(hint = tip.copy(window = tip.window.copy(box = tip.window.box.copy(t = 300)))).validLower())
        assertFalse(original.copy(hint = tip.copy(close = tip.close.copy(text = "Continue"))).validLower())
    }

    @Test fun decisionDialogPromptLinkOrOtherActionNeverQualifiesAsALowerTeachingHint() {
        for (message in listOf("Continue to the next screen", "Do you want to proceed?", "Choose an account",
            "Please confirm", "Accept the terms", "Grant access", "Visit example.com", "Go to https://example.org",
            "Open a://link", "email@example.org", "ＡＬＬＯＷ access", "A\u200Bllow access", "Allow notifications",
            "请阅读并同意条款", "是否确认操作", "请勾选后继续", "請選擇", "继续授权", "拒绝", "刪除資料？")) {
            assertFalse(message, lowerHint(message = message).validLower())
        }
        assertTrue(lowerHint(message = "常用项目可在这里集中查看。").validLower())
    }
}

// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveTapProgressTest {
    private val button = UiItem(
        3, "btn", "更多", "", "id/more", "Button", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = true, editable = false, checkable = false, checked = false, scrollable = false,
        focused = false, isPassword = false, isWebView = false,
    )
    private val page = ScreenRead(7, "demo", 720, 1600, listOf(button, button.copy(id = 4, label = "记录 31")),
        hasWebView = false, sparse = false, formattedTree = "")
    private val history = SkydiveTapProgress()
    private val feed = VirtualScreenFeed()
    private val session = history.session(feed, 1L)
    private fun key(screen: ScreenRead = page, window: String = "1", item: UiItem = screen.items.first()) =
        SkydiveTapProgress.tapKey(screen, window, listOf(item))
    private val pending = SkydiveActionOutcome(false, "tap_dispatched")

    @Test fun firstAttemptClaimsTargetEvenWhenBinderReplyNeverArrives() {
        val target = requireNotNull(key())
        assertFalse(session.blocksTap(target))
        session.attempting(target)
        assertTrue(session.blocksTap(target))
        session.record(target, pending)
        assertTrue(session.blocksTap(target))
        session.record(target, SkydiveActionOutcome(false, "interrupted"))
        assertTrue(session.blocksTap(target))
        assertFalse(session.blocksTap(key(window = "dialog")))
        assertTrue(session.blocksTap(target))
    }

    @Test fun focusRenumberingAndReadTicketsCannotClearSameTurnGuard() {
        val display = Any()
        val owner = MobileScreenOwner("account", "thread")
        val start = history.session(feed, 1L, owner, "a", display)
        val target = requireNotNull(key())
        start.attempting(target)
        start.dispatched(SkydiveTapProgress.sendKey(page, "1"), 20L)
        val read = page.copy(stateId = "next", items = listOf(button.copy(id = 12, focused = true, nx = 50), page.items.last()))
        assertEquals(target, key(read))
        assertFalse(SkydiveTapProgress.tapEffect(target, read, "1"))
        val clock = button.copy(id = 5, label = "12:34:56", role = "txt", clickable = false)
        assertEquals(target, key(read.copy(items = read.items + clock)))
        assertFalse(SkydiveTapProgress.tapEffect(target, read.copy(items = read.items + clock), "1"))
        val renewed = history.session(feed, 2L, owner.copy(), "a", display)
        assertSame(start, renewed)
        assertTrue(renewed.blocksTap(key(read)))
        assertTrue(renewed.blocksSend(SkydiveTapProgress.sendKey(read, "1"), 100_000L))
        assertFalse(history.session(feed, 2L, owner, "b", display).blocksTap(target))
    }

    @Test fun guardBelongsToOnlyOneAccountThreadTurnAndPhysicalDisplay() {
        val owner = MobileScreenOwner("account", "thread")
        val display = Any()
        fun fresh(whose: MobileScreenOwner = owner, screen: Any = display, turn: String = "one") {
            history.session(feed, 12L, owner, "one", display).attempting(key())
            assertFalse(history.session(feed, 12L, whose, turn, screen).blocksTap(key()))
        }
        fresh(owner.copy(account = "other"))
        fresh(owner.copy(thread = "other"))
        fresh(screen = Any())
        fresh(turn = "another")
        assertNotSame(history.session(feed, 12L), history.session(feed, 13L))
        assertNotSame(history.session(feed, 12L), history.session(VirtualScreenFeed(), 12L))
    }

    @Test fun counterToggleAndWindowTransitionsAreNewStepsButUnrelatedScreensAreNotReceipts() {
        val target = requireNotNull(key())
        session.attempting(target)
        for (next in listOf(
            page.copy(items = listOf(button, page.items.last().copy(label = "记录 32"))),
            page.copy(items = listOf(button.copy(checked = true), page.items.last())),
            page.copy(items = listOf(button.copy(selected = true), page.items.last())),
        )) {
            assertFalse(session.blocksTap(key(next)))
            assertTrue(SkydiveTapProgress.tapEffect(target, next, "1"))
        }
        assertTrue(SkydiveTapProgress.tapEffect(target, page, "dialog"))
        assertFalse(SkydiveTapProgress.tapEffect(target, page.copy(displayId = 8), "dialog"))
        assertFalse(SkydiveTapProgress.tapEffect(target, page.copy(items = emptyList()), "1"))
        assertFalse(SkydiveTapProgress.tapEffect(target, page.copy(translatedRoot = true), "dialog"))
        assertTrue(session.blocksTap(target))
        assertFalse(session.blocksTap(key(page.copy(displayId = 8))))
        assertFalse(session.blocksTap(key(page.copy(pkg = "other"))))
    }

    @Test fun verifiedStepsAndPreDispatchRejectionsPermitLegitimateRepetition() {
        repeat(100) {
            assertFalse(session.blocksTap(key()))
            session.attempting(key())
            session.record(key(), SkydiveActionOutcome(true, "precision"))
        }
        session.attempting(key())
        session.record(key(), SkydiveActionOutcome(false, "stale_screen_hit"))
        assertFalse(session.blocksTap(key()))
        val rows = page.copy(items = listOf(button, button.copy(id = 9)))
        assertNotEquals(key(rows), key(rows, item = rows.items.last()))
    }

    @Test fun explicitGesturesAndVisualTargetsDoNotConsumeSingleTapClaims() {
        session.attempting(key())
        assertFalse(session.blocksTap(SkydiveTapProgress.tapKey(page, "1", listOf(button), clicks = 2)))
        assertFalse(session.blocksTap(SkydiveTapProgress.tapKey(page, "1", listOf(button), longPress = true)))
        assertFalse(session.blocksTap(SkydiveTapProgress.tapKey(page, "1", listOf(button), focusOnly = true)))
        assertTrue(session.blocksTap(key()))
        assertNull(key(page.copy(hasCanvasSurface = true)))
        assertNull(key(page.copy(hasWebView = true)))
        assertNotNull(key(page.copy(sparse = true)))
        assertNotNull(key(item = button.copy(label = "7")))
        assertNotNull(key(item = button.copy(checkable = true)))
        for (item in listOf(button.copy(isPassword = true), button.copy(editable = true),
            button.copy(role = "ocr"), button.copy(label = "发送"), button.copy(enabled = false))) {
            assertNull(key(item = item))
        }
        assertNull(SkydiveTapProgress.tapKey(page, "1", listOf(button, button)))
    }

    @Test fun unresolvedSubmissionsSurviveOtherCommandsAndClearedEditors() {
        val editor = button.copy(editable = true, label = "你好")
        fun send(node: UiItem) = SkydiveTapProgress.sendKey(page.copy(items = listOf(node)), "1")
        val sent = send(editor)
        val next = send(editor.copy(label = "另一条"))
        session.dispatched(sent, 10L)
        session.observed(SkydiveFeedback.Update.PENDING)
        assertTrue(session.blocksSend(send(editor.copy(focused = true, ny = 123)), 500L))
        assertFalse(session.blocksSend(next, 500L))
        val cleared = editor.copy(label = "")
        val desired = SkydiveTapProgress.sendKey(page.copy(items = listOf(cleared)), "1", cleared, "你好")
        assertTrue(session.blocksSend(desired, 1_000_000L))
        session.dispatched(next, 700L)
        session.observed(SkydiveFeedback.Update.VISIBLE)
        assertFalse(session.blocksSend(next, 701L))
        assertTrue(session.blocksSend(sent, 701L))
        session.dispatched(next, 720L)
        session.notSent(next)
        assertFalse(session.blocksSend(next, 800L))
    }

    @Test fun failureAndInterruptionAreNotPermissionToResubmit() {
        for (update in listOf(SkydiveFeedback.Update.INTERRUPTED, SkydiveFeedback.Update.FAILED)) {
            val key = SkydiveTapProgress.sendKey(page, update.name)
            session.dispatched(key, 10L)
            session.observed(update)
            assertTrue(session.blocksSend(key, 100_000L))
            assertFalse(history.session(VirtualScreenFeed(), 1L).blocksSend(key, 10L))
        }
    }
}

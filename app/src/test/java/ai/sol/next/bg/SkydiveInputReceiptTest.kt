// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.bg

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import org.junit.Assert.*
import org.junit.Test

class SkydiveInputReceiptTest {
    private val field = UiItem(1, "input", "风景", "搜索", "query", "EditText",
        12, 40, 500, 120, 350, 80, 16, 40, 694, 120,
        clickable = true, editable = true, checkable = false, checked = false,
        scrollable = false, focused = true, isPassword = false, isWebView = false)
    private val button = field.copy(id = 2, role = "btn", label = "搜索", hint = "",
        resId = "action", className = "Button", editable = false, focused = false)
    private val before = ScreenRead(7, "sample", 720, 1000, listOf(field, button),
        false, sparse = true, formattedTree = "", shellWindowId = 38)
    private val destination = before.copy(items = listOf(button.copy(label = "打开")))

    @Test fun onlyMissingImeCapabilityMayTriggerOneKeyPair() {
        for (reply in CliSingleInput.values()) {
            var calls = 0
            val result = SkydiveInputReceipt.submitOnce({ true }, { reply }) { calls++; false }
            if (reply == CliSingleInput.UNSUPPORTED) {
                assertEquals(1, calls)
                assertEquals(CliSingleInput.UNCERTAIN, result)
            } else {
                assertEquals(0, calls)
                assertEquals(reply, result)
            }
        }
        var owned = true
        val result = SkydiveInputReceipt.submitOnce({ owned }, {
            owned = false
            CliSingleInput.UNSUPPORTED
        }) { error("display was transferred") }
        assertEquals(CliSingleInput.BLOCKED, result)
        assertEquals(CliSingleInput.BLOCKED,
            SkydiveInputReceipt.submitOnce({ false }, { error("stale IME") }) { error("stale key") })
        assertEquals(CliSingleInput.UNCERTAIN,
            SkydiveInputReceipt.submitOnce({ true }, { CliSingleInput.UNSUPPORTED }) { error("lost reply") })
        assertEquals(CliSingleInput.UNCERTAIN,
            SkydiveInputReceipt.submitOnce({ true }, { error("lost IME reply") }) { error("unexpected replay") })
    }

    @Test fun focusLockRevalidatesTheDraftAndOriginalEditor() {
        assertTrue(SkydiveInputReceipt.sameForm(before, before, ""))
        assertTrue(SkydiveInputReceipt.hasDraft(before, field, "风景", true))
        assertTrue(SkydiveInputReceipt.hasDraft(before, field.copy(label = "风"), "景", false))
        assertFalse(SkydiveInputReceipt.hasDraft(before, field.copy(resId = "other"), "风景", true))
        assertFalse(SkydiveInputReceipt.hasDraft(before, null, "景", false))
        assertFalse(SkydiveInputReceipt.hasDraft(before, field, "别的", true))
        for (other in listOf(before.copy(shellWindowId = 39), before.copy(pkg = "other"),
            before.copy(items = listOf(field.copy(label = "另一个"))),
            before.copy(items = listOf(field.copy(focused = false))),
            before.copy(items = listOf(field.copy(isPassword = true))),
            before.copy(items = listOf(field, button.copy(label = "发送"))))) {
            assertFalse(SkydiveInputReceipt.sameForm(before, other, ""))
        }
    }

    private fun changed(
        key: String, after: ScreenRead, accepted: Boolean = true, fresh: Boolean = true,
    ) = SkydiveInputReceipt.keyChanged(key, accepted, before, after, "w", "w", fresh)

    @Test fun dispatchOrKeyboardOrTransientStatusCannotVerifySubmission() {
        for (key in SkydiveInputReceipt.submits) {
            assertFalse(changed(key, before))
            assertFalse(changed(key, before.copy(items = listOf(field.copy(focused = false), button))))
            assertFalse(changed(key, before.copy(items = listOf(field.copy(label = ""), button))))
            assertFalse(changed(key, before.copy(items = before.items + button.copy(clickable = false, label = "加载中"))))
            assertFalse(changed(key, destination, accepted = false))
            assertFalse(changed(key, destination, fresh = false))
            assertFalse(changed(key, destination.copy(displayId = 0)))
            assertFalse(changed(key, destination.copy(pkg = "other")))
            assertFalse(changed(key, destination.copy(width = 800)))
            assertTrue(changed(key, destination))
        }
    }

    @Test fun navigationEditingAndClipboardRequireTheirOwnEvidence() {
        fun editing(live: UiItem) = before.copy(items = listOf(live, button))
        assertFalse(changed("back", before))
        assertTrue(changed("back", before.copy(pkg = "next")))
        assertFalse(changed("back", destination, accepted = false))
        assertTrue(changed("delete", editing(field.copy(label = "风"))))
        assertFalse(changed("delete", editing(field.copy(label = "风", resId = "other"))))
        assertFalse(changed("clear", editing(field.copy(label = "风"))))
        assertTrue(changed("clear", editing(field.copy(label = ""))))
        assertFalse(changed("copy", destination))
        assertFalse(changed("select_all", destination))
        assertTrue(changed("tab", before.copy(items = listOf(field.copy(focused = false), button.copy(focused = true)))))
    }

    @Test fun pinchRequiresAnAcceptedGestureAndStableNetChangeWithinTheSameWindow() {
        val baseline = ByteArray(64)
        val moved = baseline.copyOf().apply { this[5] = 40; this[20] = 70 }
        val settled = SkydiveFrameGrid.SettleResult(true, true, 200L, 2, SkydiveFrameGrid.hashGrid(moved), false)
        fun observed(
            ok: Boolean = true, page: ScreenRead = before, fresh: Boolean = true,
            result: SkydiveFrameGrid.SettleResult = settled, grid: ByteArray? = moved, window: String = "w",
        ) = SkydiveInputReceipt.pinchChanged(ok, before, page, "w", window, fresh, result, baseline, grid)
        assertTrue(observed())
        assertFalse(observed(ok = false))
        assertFalse(observed(fresh = false))
        assertFalse(observed(grid = null))
        assertFalse(observed(grid = baseline, result = settled.copy(finalHash = SkydiveFrameGrid.hashGrid(baseline))))
        val tiny = baseline.copyOf().apply { this[5] = 40 }
        assertFalse(observed(grid = tiny, result = settled.copy(finalHash = SkydiveFrameGrid.hashGrid(tiny))))
        assertFalse(observed(grid = moved.copyOf().apply { this[50] = 90 }))
        assertFalse(observed(result = settled.copy(changed = false)))
        assertFalse(observed(result = settled.copy(settled = false)))
        assertFalse(observed(result = settled.copy(windowChanged = true)))
        assertFalse(observed(page = before.copy(pkg = "another")))
        assertFalse(observed(page = before.copy(shellWindowId = 77)))
        assertFalse(observed(window = "different"))
    }
}

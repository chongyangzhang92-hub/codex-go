// SPDX-License-Identifier: Apache-2.0
package ai.sol.next.skydive

import ai.sol.next.bg.SkydiveVirtualCore.ScreenRead
import ai.sol.next.bg.SkydiveVirtualCore.UiItem
import ai.sol.next.skydive.SolUniversalSkydiveEngine.ActionInstruction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SkydiveVoiceDispatchTest {
    private val edit = UiItem(
        1, "edit", "sample", "", "field", "EditText", 0, 0, 100, 40, 50, 20, 0, 0, 100, 40,
        clickable = true, editable = true, checkable = false, checked = false,
        scrollable = false, focused = true, isPassword = false, isWebView = false)
    private val button = edit.copy(id = 2, role = "btn", resId = "search", className = "Button",
        label = "Search", editable = false, focused = false)
    private val before = ScreenRead(7, "demo", 720, 1600, listOf(edit, button),
        hasWebView = false, sparse = true, formattedTree = "")

    @Test fun sparseFirstFrameGetsOcrEvenWhenTheModelCannotTakeImages() {
        fun needsFrame(sparse: Boolean, treeOnly: Boolean = false, jpeg: Boolean = false,
                       verify: Boolean = false, zoom: Boolean = false) =
            skydiveNeedsFrame(treeOnly, sparse, verify, jpeg, zoom)
        assertFalse(needsFrame(false))
        assertTrue(needsFrame(true))
        assertFalse(needsFrame(true, treeOnly = true))
        assertTrue(needsFrame(false, jpeg = true))
        assertTrue(needsFrame(false, verify = true))
        assertTrue(needsFrame(false, zoom = true))
    }

    @Test fun aLostKeyReplyIsVerifiedWithoutClickingSearchOrRepeatingEnter() = runBlocking {
        for (accepted in listOf(true, false)) for (visible in listOf(true, false)) {
            var sends = 0
            var verifies = 0
            val ok = SkydiveVoiceSubmission.once({ true }, { sends++; accepted }, { verifies++; visible })
            assertEquals(visible, ok)
            assertEquals(1, sends)
            assertEquals(1, verifies)
        }
        var valid = true
        assertFalse(SkydiveVoiceSubmission.once({ valid }, { valid = false; true }, { error("lost ownership") }))
        assertFalse(SkydiveVoiceSubmission.once({ false }, { error("must not send") }, { error("must not read") }))
    }

    @Test fun visualNoiseAndCrossDisplayChangesAreNotSubmitReceipts() {
        fun confirmed(after: ScreenRead, changed: Boolean = false) =
            SkydiveVoiceSubmission.confirmed(before, after, changed)
        assertFalse(confirmed(before))
        assertFalse(confirmed(before.copy(items = listOf(edit.copy(focused = false), button))))
        assertTrue(confirmed(before.copy(items = listOf(button.copy(resId = "results", label = "Results")))))
        assertFalse(confirmed(before, true))
        assertTrue(confirmed(before.copy(items = listOf(button)), true))
        assertFalse(confirmed(before.copy(displayId = 0), true))
        assertFalse(confirmed(before.copy(pkg = "other"), true))
        assertFalse(confirmed(before.copy(translatedRoot = true), true))
        assertFalse(confirmed(before.copy(items = emptyList()), true))
        assertFalse(confirmed(before.copy(items = listOf(edit.copy(isPassword = true))), true))
    }

    @Test fun anUncertainSubmitEndsAllDispatchPaths() {
        val editAndSend = ActionInstruction("type_text", text = "sample", submit = true)
        assertTrue(SkydiveVoiceSubmission.isSubmit(editAndSend))
        assertFalse(SkydiveVoiceSubmission.isSubmit(editAndSend.copy(submit = false)))
        for (key in listOf("return", "enter", "search", "go", "send", "done"))
            assertTrue(SkydiveVoiceSubmission.isSubmit(ActionInstruction("press_key", key = key)))
        assertFalse(SkydiveVoiceSubmission.isSubmit(ActionInstruction("press_key", key = "back")))
        val failure = "submit_unconfirmed"
        assertTrue(SkydiveVoiceActionSync.terminalFailure(failure))
        assertTrue(SkydiveVoiceActionSync.terminalFailure("launch_conflict"))
        assertFalse(SkydiveVoiceActionSync.terminalFailure("stale_screen"))
        val speech = checkNotNull(SkydiveVoiceActionSync.verifiedOutcomeSpeech(editAndSend, "已发送", false, failure))
        assertTrue(speech.contains("暂停"))
        assertFalse(speech.contains("已发送"))
        assertTrue(SkydiveVoiceActionHistory().outcome(editAndSend, false, failure, 0).contains("do not replay"))
    }

    @Test fun repeatedFailuresShareOneCounterAcrossActionPathsAndResetAfterSuccess() {
        val history = SkydiveVoiceActionHistory()
        val click = ActionInstruction("click", 321, 123, hasCoords = true, elementId = 12)
        fun failed(act: ActionInstruction) = history.outcome(act, false, "no_ui_change", 0)
        assertFalse("DO NOT repeat" in failed(click))
        history.outcome(ActionInstruction("wait"), true, "", 0)
        assertTrue("DO NOT repeat" in failed(click.copy(elementId = 8)))
        assertFalse("DO NOT repeat" in failed(click.copy(x = 411)))
        assertTrue("DO NOT repeat" in failed(click.copy(x = 411)))
        history.outcome(click, true, "", 1)
        assertFalse("DO NOT repeat" in failed(click.copy(x = 411)))
    }
}

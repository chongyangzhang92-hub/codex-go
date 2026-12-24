// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileTaskWindowTest {
    @Test fun failedQuestionCannotReplaceALaterEditOrResurrectAnErasedDraft() {
        assertTrue(canRestoreDockQuestion(10, 10, ""))
        assertFalse(canRestoreDockQuestion(10, 10, "new"))
        assertFalse(canRestoreDockQuestion(10, 11, ""))
        assertFalse(canRestoreDockQuestion(10, 11, " "))
        assertTrue(DockState(status="提问未完成，可编辑后重试",answer="HTTP 429").phase == DockPhase.ERROR)
    }

    @Test fun explicitOpenSurvivesALateForegroundEventAndFoldKeepsTheBackgroundShortcut() {
        val dock = DockVisibility()
        val idle = DockState()
        dock.open(inApp = false)
        dock.update(inApp = true, preference = true)
        assertTrue(dock.visible(idle))
        dock.hideInApp()
        assertFalse(dock.visible(idle))
        dock.update(inApp = false, preference = true)
        assertTrue(dock.visible(idle))
        dock.update(inApp = true, preference = true)
        assertFalse(dock.visible(idle))
    }

    @Test fun explicitOffSurvivesForegroundChangesAndOnlyAUserOpenShowsThePanelAgain() {
        val dock = DockVisibility()
        dock.open(inApp = true)
        for (foreground in listOf(true, false, true, false)) {
            dock.update(inApp = foreground, preference = false)
            assertFalse(dock.showInApp)
            assertFalse(dock.visible(DockState()))
            assertFalse(dock.visible(DockState(sharing = true)))
        }
        dock.open(inApp = true)
        assertTrue(dock.visible(DockState()))
    }

    @Test fun foregroundRetainsTheOnlyStopControlUntilShareOrTakeoverEnds() {
        val dock = DockVisibility()
        dock.update(inApp = true, preference = true)
        assertTrue(dock.visible(DockState(sharing = true)))
        assertTrue(dock.visible(DockState(control = true)))
        assertFalse(dock.visible(DockState()))
    }

    @Test fun returnsBelongToOneLoginAndCannotFollowAnAccountSwitch() {
        val owner = "a" to 12L
        assertTrue(dockOwnsLogin(owner, "a" to 12L))
        assertFalse(dockOwnsLogin(owner, "b" to 12L))
        assertFalse(dockOwnsLogin(owner, "a" to 13L))
        assertFalse(dockOwnsLogin(owner, null))
        assertFalse(dockOwnsLogin(null, null))
        assertFalse(dockOwnsLogin("" to 1L, "" to 1L))
    }

    @Test fun recognitionCannotSubmitControlOrSetupInstructions() {
        val sharing = DockState(sharing = true)
        assertTrue(sharing.allowsSpokenQuestion())
        assertFalse(DockState().allowsSpokenQuestion())
        assertFalse(sharing.copy(control = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(confirm = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(voiceSetup = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(working = true).allowsSpokenQuestion())
        assertFalse(sharing.copy(listening = true).allowsSpokenQuestion())
    }

    @Test fun onlyTheConsumedUneditedDraftIsRemoved() {
        val handoff = DockReturn(false, null, "draft")
        assertFalse(handoff.consumedDraft(null, 4, 4, "draft"))
        assertFalse(handoff.acceptDraft { false })
        assertFalse(handoff.consumedDraft(null, 4, 4, "draft"))
        assertTrue(handoff.acceptDraft { it == "draft" })
        assertTrue(handoff.acceptDraft { error("already accepted") })
        assertTrue(handoff.consumedDraft(null, 4, 4, " draft "))
        assertFalse(handoff.consumedDraft(handoff, 4, 4, "draft"))
        assertFalse(handoff.consumedDraft(DockReturn(true, null, ""), 4, 4, "draft"))
        assertFalse(handoff.consumedDraft(null, 4, 5, "draft"))
        assertFalse(handoff.consumedDraft(null, 4, 4, "new text"))
    }
}

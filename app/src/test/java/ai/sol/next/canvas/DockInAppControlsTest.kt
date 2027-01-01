// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import org.junit.Assert.*
import org.junit.Test

class DockInAppControlsTest {
    private val slot = SlotView(
        id = "v1", index = 1, displayId = 14, backendMode = "shell_vd", appPkg = "com.android.settings",
        title = "", task = "", status = "idle", humanTakeover = false, lastStep = "",
        previewEpoch = 5, controlEpoch = 9,
    )
    private val normal = slot.copy(appPkg = "org.example.calculator")
    private val selected = DockScreen("v1", 14, 5, 1, "idle", revision = 9)
    private val call = DockSkydiveState(active = true, target = selected, session = DockVoiceSession(false))

    @Test fun protectedViewFollowsTheSameCallStatusWithoutRebindingControls() {
        val policy = DockInAppPolicy()
        val before = checkNotNull(policy.resolve(call, listOf(slot)))
        for (voice in listOf(call, call.copy(listening = true), call.copy(busy = true),
            call.copy(speaking = true), call.copy(muted = true))) {
            val panel = checkNotNull(policy.resolve(voice, listOf(slot)))
            assertEquals(DockState(liveVoice = voice).liveStatus(), panel.phase)
            assertTrue(panel.matches(before))
            assertTrue(panel.accepts(voice, DockInAppAction.END))
        }
    }

    @Test fun foregroundHintCoversAStalePackageOnlyOnAShellVirtualDisplay() {
        assertFalse(normal.mayHideDock())
        for (pkg in listOf("com.android.settings", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller")) {
            assertTrue(normal.mayHideDock(pkg))
            assertFalse(normal.copy(displayId = 0).mayHideDock(pkg))
            assertFalse(normal.copy(displayId = -1).mayHideDock(pkg))
            assertFalse(normal.copy(backendMode = "worker_screen").mayHideDock(pkg))
        }
        assertFalse(normal.mayHideDock("com.android.settings.example"))
        assertFalse(normal.mayHideDock("org.example.permissioncontroller"))
        assertTrue(slot.mayHideDock(normal.appPkg))
        assertTrue(normal.copy(isSecureProtected = true).mayHideDock(normal.appPkg))
    }

    @Test fun onlyAnIdleOpenDockWithoutASelectedTargetCanOfferANewCall() {
        val idle = DockState(open = true)
        assertTrue(idle.mayLaunchFromApp())
        for (blocked in listOf(
            idle.copy(open = false), idle.copy(confirm = true), idle.copy(control = true),
            idle.copy(working = true), idle.copy(sharing = true), idle.copy(speaking = true),
            idle.copy(listening = true), idle.copy(preparingVoice = true), idle.copy(liveVoice = call),
            idle.copy(grid = true), idle.copy(options = true), idle.copy(monitor = selected),
            idle.copy(grid = true, monitor = selected),
        )) assertFalse(blocked.mayLaunchFromApp())
    }

    @Test fun afterHangupAnExplicitReopenSurvivesAStaleSlotWithoutBorrowingItsTarget() {
        val policy = DockInAppPolicy()
        val idle = DockSkydiveState()
        val old = checkNotNull(policy.resolve(call, listOf(slot)))
        assertNull(policy.resolve(idle, listOf(normal)))
        val launch = DockVoiceLaunch(42L)
        policy.request(idle, launch)
        assertNull(policy.resolve(idle, listOf(normal)))
        policy.request(idle, launch, offerGuide = normal.mayHideDock(slot.appPkg))
        val panel = checkNotNull(policy.resolve(idle, listOf(normal)))
        assertFalse(panel.matches(old))
        assertNull(panel.screen)
        assertNull(panel.session)
        assertSame(launch, panel.launcher)
        assertTrue(launch.current(42L))
        assertFalse(launch.current(43L))
        assertFalse(launch.current(null))
        for (action in DockInAppAction.entries) {
            assertEquals(action in setOf(DockInAppAction.START, DockInAppAction.PREVIEW,
                DockInAppAction.DISMISS), panel.accepts(idle, action))
            assertFalse(panel.accepts(call, action))
        }
        assertFalse(panel.copy(screen = selected).accepts(idle, DockInAppAction.START))
        assertFalse(panel.accepts(call.copy(active = false), DockInAppAction.START))
    }

    @Test fun aSecondOpenInTheSameConversationInvalidatesThePreviousLaunchGesture() {
        val policy = DockInAppPolicy()
        val idle = DockSkydiveState()
        fun reopen(): DockInAppPanel {
            policy.request(idle, DockVoiceLaunch(7L), offerGuide = true)
            return checkNotNull(policy.resolve(idle, listOf(normal)))
        }
        val first = reopen()
        assertTrue(first.matches(checkNotNull(policy.resolve(idle, listOf(normal)))))
        val next = reopen()
        assertFalse(first.matches(next))
        assertFalse(next.matches(first))
        assertFalse(next.matches(DockInAppPanel()))
        policy.dismiss(next)
        assertNull(policy.resolve(idle, listOf(slot)))
        val fresh = reopen()
        assertFalse(next.matches(fresh))
        policy.reset()
        assertNull(policy.resolve(idle, listOf(slot)))
        policy.request(idle, offerGuide = true)
        val guide = checkNotNull(policy.resolve(idle, listOf(normal)))
        assertNull(guide.launcher)
        assertFalse(guide.accepts(idle, DockInAppAction.START))
    }

    @Test fun aStartedCallRetainsHangupButCannotReuseAnIdleLaunchAfterAnotherHangup() {
        val policy = DockInAppPolicy()
        val idle = DockSkydiveState()
        val launch = DockVoiceLaunch(8L)
        policy.request(idle, launch, offerGuide = true)
        val before = checkNotNull(policy.resolve(idle, listOf(normal)))
        val connecting = call.copy(target = null)
        policy.request(connecting, launch, offerGuide = true)
        val live = checkNotNull(policy.resolve(connecting, listOf(normal)))
        assertFalse(before.matches(live))
        assertNull(live.launcher)
        assertNull(live.screen)
        assertFalse(live.accepts(connecting, DockInAppAction.START))
        assertTrue(live.accepts(connecting, DockInAppAction.END))
        val bound = checkNotNull(policy.resolve(call, listOf(normal)))
        assertTrue(live.matches(bound))
        assertFalse(bound.matches(bound.copy(session = DockVoiceSession(false))))
        assertNull(policy.resolve(idle, listOf(slot)))
        assertNull(policy.resolve(call.copy(session = DockVoiceSession(false)), listOf(normal)))
    }

    @Test fun onlyAnExactBoundRestrictedDisplayOffersAutomaticControls() {
        val policy = DockInAppPolicy()
        for (sensitive in listOf(
            slot, normal.copy(isSecureProtected = true),
            normal.copy(appPkg = "com.android.permissioncontroller"),
            normal.copy(appPkg = "com.google.android.permissioncontroller"),
        )) {
            val panel = checkNotNull(policy.resolve(call, listOf(sensitive)))
            assertSame(call.session, panel.session)
            assertEquals(selected, panel.screen)
        }
        for (other in listOf(
            normal, normal.copy(appPkg = "org.example.permissioncontroller"),
            slot.copy(displayId = 0), slot.copy(displayId = 15), slot.copy(id = "v2"),
            slot.copy(backendMode = "worker_screen"), slot.copy(previewEpoch = 6),
            slot.copy(controlEpoch = 10), slot.copy(humanTakeover = true), slot.copy(taskActive = true),
        )) assertNull(policy.resolve(call, listOf(other)))
        assertNull(policy.resolve(call, listOf(normal, slot.copy(id = "v2", displayId = 18))))
        assertNull(policy.resolve(call.copy(target = null), listOf(slot)))
        assertNull(policy.resolve(call.copy(session = null), listOf(slot)))
    }

    @Test fun closingTheAlternativeDoesNotEndTheCallAndOnlyAUserTapReopensIt() {
        val policy = DockInAppPolicy()
        val first = checkNotNull(policy.resolve(call, listOf(slot)))
        policy.dismiss(first)
        assertNull(policy.resolve(call.copy(muted = true), listOf(slot)))
        policy.request(call)
        assertTrue(checkNotNull(policy.resolve(call.copy(muted = true), listOf(normal))).muted)
        val next = call.copy(session = DockVoiceSession(false))
        assertNull(policy.resolve(next, listOf(normal)))
        assertSame(next.session, checkNotNull(policy.resolve(next, listOf(slot))).session)
        policy.reset()
        assertNull(policy.resolve(call, listOf(normal)))
    }

    @Test fun aGuideHasNoCallAuthorityAndNeverChoosesAnUnrelatedDisplay() {
        val policy = DockInAppPolicy()
        val idle = DockSkydiveState()
        assertNull(policy.resolve(idle, listOf(slot)))
        policy.request(idle)
        val guide = checkNotNull(policy.resolve(idle, listOf(slot, normal.copy(id = "v2"))))
        assertNull(guide.session)
        assertNull(guide.screen)
        for (action in DockInAppAction.entries) {
            assertEquals(action == DockInAppAction.PREVIEW || action == DockInAppAction.DISMISS,
                guide.accepts(idle, action))
            assertFalse(guide.accepts(call, action))
        }
        assertNull(policy.resolve(idle, listOf(normal)))
        assertNull(policy.resolve(idle, listOf(slot)))
    }

    @Test fun aStaleControlCannotMuteStopRevealOrHangUpANewCall() {
        val panel = checkNotNull(DockInAppPolicy().resolve(call, listOf(slot)))
        for (action in DockInAppAction.entries) {
            assertEquals(action != DockInAppAction.START, panel.accepts(call, action))
            assertFalse(panel.accepts(call.copy(session = DockVoiceSession(false)), action))
            assertFalse(panel.accepts(call.copy(active = false), action))
        }
        assertFalse(panel.accepts(call.copy(muted = true), DockInAppAction.MUTE))
        val rotated = call.copy(target = selected.copy(generation = 6))
        assertFalse(panel.accepts(rotated, DockInAppAction.PREVIEW))
        assertFalse(panel.accepts(rotated, DockInAppAction.STOP))
        assertTrue(panel.accepts(rotated, DockInAppAction.END))
    }

    @Test fun connectingCallAndChangedScreenAllowHangupWithoutPreviewRedirection() {
        val policy = DockInAppPolicy()
        policy.request(call)
        for (voice in listOf(call, call.copy(target = null))) {
            val panel = checkNotNull(policy.resolve(voice, listOf(slot.copy(controlEpoch = 10))))
            assertNull(panel.screen)
            assertTrue(panel.accepts(voice, DockInAppAction.END))
            assertTrue(panel.accepts(voice, DockInAppAction.MUTE))
            assertFalse(panel.accepts(voice, DockInAppAction.STOP))
            assertFalse(panel.accepts(voice, DockInAppAction.PREVIEW))
        }
        assertNull(policy.resolve(DockSkydiveState(), listOf(slot)))
    }

    @Test fun workerControlsRequireAnActiveWorkerOnTheSameScreen() {
        val policy = DockInAppPolicy()
        val worker = call.copy(session = DockVoiceSession(true, worker = true), target = selected.copy(active = true))
        assertNull(policy.resolve(worker, listOf(slot)))
        val running = slot.copy(taskActive = true, status = "running")
        val panel = checkNotNull(policy.resolve(worker, listOf(running)))
        assertTrue(panel.accepts(worker, DockInAppAction.STOP))
        assertFalse(panel.accepts(call, DockInAppAction.END))
    }
}

// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
package ai.sol.next.canvas

import ai.sol.next.bg.SolMultiVirtualScreenPool.SlotView
import ai.sol.next.skydive.CodexVoiceHandoffs
import org.junit.Assert.*
import org.junit.Test

class DockSkydiveVoiceTest {
    private val slot = SlotView(
        id = "v1", index = 1, title = "A", task = "unchanged", appPkg = "app",
        displayId = 4, backendMode = "shell_vd", status = "running", humanTakeover = false,
        lastStep = "started", previewEpoch = 5, controlEpoch = 9, taskActive = true,
    )
    private val selected = DockScreen("v1", 4, 5, 1, "running", revision = 9, active = true)

    @Test fun acceptedStartFoldsOnceEvenWhenTheFirstFlowUpdateRunsSynchronously() {
        val idle = DockSkydiveState()
        val starting = DockSkydiveState(active = true, session = DockVoiceSession(false))
        val expanded = DockState(open = true, options = true)
        for (source in listOf(expanded, expanded.withVoice(starting))) {
            val compact = source.afterVoiceStart(idle, starting)
            assertFalse(compact.open)
            assertFalse(compact.options)
            assertFalse(compact.grid)
            assertTrue(compact.liveVoice.sameCall(starting))
            val opened = compact.openFromBadge()
            assertTrue(opened.open)
            assertNull(opened.currentMonitor())
            val target = selected.copy(active = false)
            val listening = starting.copy(target = target, listening = true)
            val ready = opened.copy(screens = listOf(target)).withVoice(listening)
            assertTrue(ready.open)
            assertEquals(target, ready.currentMonitor())
            assertTrue(ready.withVoice(listening.copy(muted = true, busy = true)).open)
            assertSame(ready, ready.afterVoiceStart(starting, listening))
        }
    }

    @Test fun declinedOrUnidentifiedStartsLeaveTheExistingEditorAlone() {
        val idle = DockSkydiveState()
        val panel = DockState(open = true, options = true, grid = true, monitor = selected)
        assertSame(panel, panel.afterVoiceStart(idle, idle.copy(error = "denied")))
        assertSame(panel, panel.afterVoiceStart(idle, DockSkydiveState(active = true)))
    }

    @Test fun compactCallExpandsToTheAssignedScreenAndNeverARecycledOrFocusedDisplay() {
        val other = selected.copy(key = "v2", display = 5, number = 2)
        val worker = DockSkydiveState(active = true, target = selected, session = DockVoiceSession(true, true))
        val panel = DockState(open = true, monitor = selected, grid = true, screens = listOf(other, selected))
        val compact = panel.afterVoiceStart(DockSkydiveState(), worker)
        assertNull(compact.monitor)
        assertNull(compact.tracked)
        assertEquals(selected, compact.openFromBadge().currentMonitor())
        val changed = compact.copy(screens = listOf(other, selected.copy(revision = 10)))
        assertNull(changed.openFromBadge().currentMonitor())
        val rotated = selected.copy(generation = 6)
        val updated = compact.copy(screens = listOf(other, rotated)).withVoice(worker.copy(target = rotated))
        assertFalse(updated.open)
        assertEquals(rotated, updated.openFromBadge().currentMonitor())
    }

    @Test fun allocatingWhileCompactKeepsOrdinaryAndLiveDraftsSeparate() {
        val drafts = DockDrafts()
        val target = selected.copy(active = false)
        val pending = DockSkydiveState(active = true, session = DockVoiceSession(false))
        val starting = DockState(open = true).afterVoiceStart(DockSkydiveState(), pending)
        assertNull(drafts.switch(null, emptyList(), starting.liveVoice) { error("read before allocation") })
        val assigned = starting.copy(screens = listOf(target)).withVoice(pending.copy(target = target))
        assertEquals("", drafts.switch(null, assigned.screens, assigned.liveVoice) { "ordinary draft" })
        drafts.edited()
        val sent = drafts.version
        val expanded = assigned.openFromBadge()
        assertNull(drafts.switch(expanded.monitor, expanded.screens, expanded.liveVoice) { error("lost correction") })
        assertSame(sent, drafts.version)
        assertEquals("ordinary draft", drafts.switch(null, assigned.screens) { "correction" })
        assertEquals("correction", drafts.switch(null, assigned.screens, assigned.liveVoice) { "ordinary draft" })
    }

    @Test fun onlyAnExactDisplayAndWorkerCanReceiveASpokenTurn() {
        assertTrue(selected.acceptsVoice(slot.copy(frameVersion = 79, lastStep = "progress")))
        for (changed in listOf(
            slot.copy(id = "v2"), slot.copy(displayId = 0), slot.copy(displayId = 5),
            slot.copy(previewEpoch = 6), slot.copy(controlEpoch = 10),
            slot.copy(backendMode = "worker_screen"), slot.copy(status = "done"),
            slot.copy(humanTakeover = true), slot.copy(waitingForConfirmation = true),
            slot.copy(isSecureProtected = true), slot.copy(taskActive = false),
        )) assertFalse(selected.acceptsVoice(changed))
        assertFalse(selected.copy(waiting = true).acceptsVoice(slot))
        assertFalse(selected.copy(shielded = true).acceptsVoice(slot))
        assertFalse(selected.copy(manual = true).acceptsVoice(slot))
    }

    @Test fun idleTargetNeverBecomesWorkerGuidanceOrMainDisplay() {
        val target = selected.copy(active = false)
        val idle = slot.copy(taskActive = false, status = "idle")
        assertTrue(target.acceptsVoice(idle))
        assertTrue(target.acceptsVoice(idle.copy(status = "done")))
        assertFalse(target.acceptsVoice(slot))
        assertFalse(selected.acceptsVoice(idle))
        assertFalse(target.acceptsVoice(idle.copy(status = "running")))
        assertFalse(target.copy(display = 0).acceptsVoice(idle.copy(displayId = 0)))
    }

    @Test fun handoffIsBoundToOneLoginAndConversationEvenAfterRoundTripNavigation() {
        val q = CodexVoiceHandoffs
        try {
            q.setPath(null, "")
            val detached = checkNotNull(q.destination("account@1"))
            assertFalse(q.enqueueAt(detached, "no renderer"))
            q.setPath("account@1", "/thread/first")
            val target = checkNotNull(q.destination("account@1"))
            q.setPath("account@1", "/thread/first")
            assertTrue(q.enqueueAt(target, "first turn"))
            assertEquals("/thread/first", q.pending.value.single().path)
            q.setPath("account@1", "/thread/other")
            assertFalse(q.enqueueAt(target, "late"))
            q.setPath("account@1", "/thread/first")
            assertFalse(q.enqueueAt(target, "late again"))
            val fresh = checkNotNull(q.destination("account@1"))
            q.setPath("account@2", "/thread/first")
            assertNull(q.destination("account@1"))
            assertFalse(q.enqueueAt(fresh, "old login"))
            assertTrue(q.pending.value.isEmpty())
        } finally { q.setPath(null, "") }
    }

    @Test fun staleAndroidIntentHasNoPermissionToUnmute() {
        assertFalse(DockSkydiveVoice.reserved())
        assertTrue(DockSkydiveVoice.initialMute("expired"))
        assertEquals(DockSkydiveState(), DockSkydiveState(active = false, muted = false))
    }

    @Test fun directControlsStayOnTheCurrentCallEvenWhenMutedAndBusy() {
        val idle=slot.copy(status="idle",taskActive=false)
        val target=selected.copy(active=false)
        val call=DockSkydiveState(active=true,target=target,muted=true,busy=true,
            session=DockVoiceSession(fromMonitor=false))
        for(command in DockLiveCommand.entries) {
            assertTrue(call.acceptsCommand(call,idle,command,"new goal"))
            assertTrue(call.acceptsCommand(call,idle.copy(status="running"),command,"new goal"))
            val next=call.copy(session=DockVoiceSession(fromMonitor=false))
            assertFalse(next.acceptsCommand(call,idle,command,"new goal"))
            assertFalse(call.copy(active=false).acceptsCommand(call,idle,command,"new goal"))
            for(changed in listOf(slot,idle.copy(controlEpoch=10),idle.copy(displayId=5),
                idle.copy(id="another"),idle.copy(humanTakeover=true),idle.copy(backendMode="worker_screen")))
                assertFalse(call.acceptsCommand(call,changed,command,"new goal"))
        }
        assertFalse(call.acceptsCommand(call,idle,DockLiveCommand.TEXT,"  "))
        assertFalse(call.acceptsCommand(call,idle.copy(isSecureProtected=true),DockLiveCommand.TEXT,"no"))
        assertFalse(call.acceptsCommand(call,idle.copy(waitingForConfirmation=true),DockLiveCommand.TEXT,"no"))
        val next=idle.copy(previewEpoch=6)
        val rotated=call.copy(target=target.copy(generation=6))
        assertTrue(rotated.acceptsCommand(call,next,DockLiveCommand.STOP))
        assertFalse(rotated.acceptsCommand(call,next,DockLiveCommand.TEXT,"not on another frame"))
        assertFalse(rotated.acceptsCommand(call,next,DockLiveCommand.CLEAR_INK))
        assertTrue(rotated.acceptsCommand(rotated,next,DockLiveCommand.TEXT,"new goal"))
    }

    @Test fun workerControlsOnlyUseTheGuidanceAndStopCapabilities() {
        val target=selected.copy(guidance=true)
        val call=DockSkydiveState(active=true,target=target,session=DockVoiceSession(true,worker=true))
        assertTrue(call.acceptsCommand(call,slot,DockLiveCommand.TEXT,"updated goal"))
        assertTrue(call.acceptsCommand(call,slot,DockLiveCommand.STOP))
        assertFalse(call.acceptsCommand(call,slot,DockLiveCommand.CLEAR_INK))
        assertFalse(call.acceptsCommand(call,slot.copy(acceptsGuidance=false),DockLiveCommand.TEXT,"no"))
        assertFalse(call.acceptsCommand(call,slot.copy(taskActive=false),DockLiveCommand.TEXT,"no"))
        assertFalse(call.acceptsCommand(call,slot.copy(taskActive=false),DockLiveCommand.STOP))
        assertFalse(call.acceptsCommand(call.copy(target=target.copy(guidance=false)),slot,DockLiveCommand.TEXT,"no"))
    }

    @Test fun skydiveKeepsListeningAfterSilenceAndLongCalls() {
        val timer = MobileVoiceTimeout(0)
        for (ms in listOf(60_000L, 600_000L, 3_600_000L)) {
            assertFalse(timer.expired(ms, dockSkydive = true))
        }
        assertTrue(timer.expired(600_000L))
    }
}

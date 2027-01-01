/*
 * Copyright (c) 2026 codex go (codex go) — Sol Next Project
 * Licensed under the Apache License, Version 2.0.
 */

package ai.sol.next.skydive

import ai.sol.next.canvas.MobileVoiceGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.runTest

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SkydiveVoiceRecoveryPolicyTest {
    @Test fun captureTimePlaybackSurvivesSlowAsrAndChangingNarration() {
        val overlap = SkydiveVoiceRecoveryPolicy.Overlap(7)
        overlap.observe("现在我来检查文件，打开目录。")
        overlap.observe("现在我来检查文件，打开目录。查看最后一行。")
        overlap.observe("")
        assertTrue(overlap.echo("打开目录", "打开木录", ""))
        assertTrue(overlap.echo("查看最后一行", "查看最后一行", "下一份文档"))
        assertTrue(overlap.echo("无关原文", "检查文件", ""))
        assertTrue(overlap.echo("下一份文档", "下一份文档", "下一份文档"))
        assertFalse(overlap.echo("别动", "别动", ""))
        assertFalse(overlap.echo("换成英文", "换成英文", "下一份文档"))
        assertFalse(SkydiveVoiceRecoveryPolicy.Overlap(7).echo("打开目录", "打开目录", ""))
    }

    @Test fun awaitingEchoVerificationDoesNotCancelOrReleaseAnotherUtterance() {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val first = SkydiveVoiceRecoveryPolicy.Overlap(4)
        val second = SkydiveVoiceRecoveryPolicy.Overlap(4)
        checks.hold(first)
        checks.hold(first) // multiple system partials
        checks.hold(second)
        checks.release(first)
        checks.release(first)
        assertTrue(checks.waiting(4))
        assertFalse(checks.waiting(5))
        checks.release(second)
        assertFalse(checks.waiting(4))
    }

    @Test fun actionsWakeOnlyWhenAllPendingSpeechHasCleared() = runTest {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val a = SkydiveVoiceRecoveryPolicy.Overlap(8)
        val b = SkydiveVoiceRecoveryPolicy.Overlap(8)
        checks.hold(a)
        checks.hold(b)
        val ready = async(start = CoroutineStart.UNDISPATCHED) { checks.awaitQuiet(8) { true } }
        checks.release(a)
        testScheduler.runCurrent()
        assertFalse(ready.isCompleted)
        checks.release(b)
        assertTrue(ready.await())
        assertEquals(0L, testScheduler.currentTime)
        checks.hold(a)
        var valid = true
        val stale = async(start = CoroutineStart.UNDISPATCHED) { checks.awaitQuiet(8) { valid } }
        valid = false
        checks.invalidate()
        assertFalse(stale.await())
        checks.hold(b)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { checks.awaitQuiet(8) { true } }
        cancelled.cancelAndJoin()
        assertTrue(cancelled.isCancelled)
        assertFalse(checks.awaitQuiet(8) { true })
        assertEquals(SkydiveVoiceRecoveryPolicy.SpeakerChecks.INPUT_PAUSE_MS, testScheduler.currentTime)
    }

    @Test fun pcmRequiresSustainedCoherentSpeechBeforePausingInput() {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val clip = SkydiveVoiceRecoveryPolicy.Overlap(9)
        val gate = MobileVoiceGate(silenceMs = SkydiveUtteranceStitcher.SILENCE_MS)
        val tone = ByteArray(640)
        repeat(320) { i ->
            val sample = (3_500 * Math.sin(2 * Math.PI * 220 * i / 16_000)).toInt()
            tone[i * 2] = sample.toByte()
            tone[i * 2 + 1] = (sample shr 8).toByte()
        }
        gate.accept(tone)
        assertFalse(checks.holdPcm(clip, gate))
        gate.accept(ByteArray(640))
        repeat(4) {
            gate.accept(tone)
            assertFalse(checks.holdPcm(clip, gate))
        }
        val noise = MobileVoiceGate()
        repeat(8) { noise.accept(ByteArray(640) { 15 }) }
        assertFalse(checks.holdPcm(clip, noise))
        assertFalse(checks.waiting(9))
        gate.accept(tone)
        assertTrue(checks.holdPcm(clip, gate))
        assertTrue(checks.waiting(9))
        checks.release(clip)
        assertFalse(checks.waiting(9))
    }

    @Test fun systemPartialsRequireWordsOrAnExplicitStopAndExcludePlayback() {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val clip = SkydiveVoiceRecoveryPolicy.Overlap(8)
        clip.observe("正在打开相册")
        assertFalse(checks.holdPartial(clip, "…", ""))
        assertFalse(checks.holdPartial(clip, "嗯", ""))
        assertFalse(checks.holdPartial(clip, "打开相册", ""))
        assertFalse(checks.holdPartial(clip, "现在检查", "我现在检查文件"))
        assertFalse(checks.waiting(8))
        assertTrue(checks.holdPartial(clip, "不要打开相册", ""))
        assertTrue(checks.holdPartial(clip, "不要打开相册。", ""))
        assertTrue(checks.waiting(8))
        checks.release(clip)
        assertFalse(checks.waiting(8))
        assertTrue(checks.holdPartial(clip, "停！", ""))
    }

    @Test fun correctionRetiresTheProposalBeforeReleasingItsOwnCapture() = runTest {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val lane = Mutex()
        val clip = SkydiveVoiceRecoveryPolicy.Overlap(3)
        checks.hold(clip)
        var generation = 11L
        val actions = mutableListOf<Long>()
        fun propose(expected: Long) = async(start = CoroutineStart.UNDISPATCHED) {
            checks.withQuietInput(3, lane, { generation == expected }) {
                actions.add(expected)
            }
        }
        val old = propose(11)
        assertFalse(lane.isLocked)
        generation++
        val next = propose(12)
        assertFalse(next.isCompleted)
        assertFalse(lane.isLocked)
        checks.release(clip)
        assertNull(old.await())
        assertEquals(true, next.await())
        assertEquals(listOf(12L), actions)
        assertFalse(lane.isLocked)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun emptyEchoMuteOrCancellationCanReleaseTheLaneWithoutRepeatingInput() = runTest {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val lane = Mutex()
        var writes = 0
        fun propose() = async(start = CoroutineStart.UNDISPATCHED) {
            checks.withQuietInput(7, lane, { true }) {
                assertTrue(lane.isLocked)
                writes++
                true
            }
        }
        val first = SkydiveVoiceRecoveryPolicy.Overlap(7)
        checks.hold(first)
        val emptyOrEcho = propose()
        assertFalse(lane.isLocked)
        checks.release(first)
        assertEquals(true, emptyOrEcho.await())
        val second = SkydiveVoiceRecoveryPolicy.Overlap(7)
        checks.hold(second)
        val cancelled = propose()
        cancelled.cancelAndJoin()
        val muted = propose()
        checks.invalidate()
        assertEquals(true, muted.await())
        checks.release(second)
        assertEquals(2, writes)
        assertFalse(lane.isLocked)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun newSpeechWhileQueuedForLaneMustRevalidateBeforeInjecting() = runTest {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val lane = Mutex(locked = true)
        val clip = SkydiveVoiceRecoveryPolicy.Overlap(1)
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            checks.withQuietInput(1, lane, { true }) { error("stale input") }
        }
        checks.hold(clip)
        lane.unlock()
        assertNull(queued.await())
        assertFalse(lane.isLocked)
        checks.release(clip)
        assertEquals(true, checks.withQuietInput(1, lane, { true }) { true })
    }

    @Test fun repeatedNoiseCannotExtendTheDeadlineOrPermitAStaleAction() = runTest {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val lane = Mutex()
        val limit = SkydiveVoiceRecoveryPolicy.SpeakerChecks.INPUT_PAUSE_MS
        val first = SkydiveVoiceRecoveryPolicy.Overlap(1)
        val second = SkydiveVoiceRecoveryPolicy.Overlap(1)
        checks.hold(first)
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            checks.withQuietInput(1, lane, { true }) { error("expired input") }
        }
        testScheduler.advanceTimeBy(limit - 1)
        checks.hold(second)
        checks.release(first)
        assertNull(queued.await())
        assertEquals(limit, testScheduler.currentTime)
        assertFalse(lane.isLocked)
        assertTrue(checks.waiting(1))
        checks.release(second)
        assertEquals(true, checks.withQuietInput(1, lane, { true }) { true })
    }

    @Test fun speechAfterEnterAllowsVerificationButNoSecondKey() = runTest {
        val checks = SkydiveVoiceRecoveryPolicy.SpeakerChecks()
        val clip = SkydiveVoiceRecoveryPolicy.Overlap(1)
        var sends = 0
        var reads = 0
        val result = checks.withQuietInput(1, Mutex(), { true }) {
            SkydiveVoiceSubmission.once({ true }, send = {
                sends++
                checks.hold(clip)
                false // key acknowledgement lost
            }, verify = {
                reads++
                true
            })
        }
        assertEquals(true, result)
        assertEquals(1, sends)
        assertEquals(1, reads)
        assertTrue(checks.waiting(1))
    }

    @Test fun transientZeroReadsRetryBeforeRecorderIsReopened() {
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.RETRY,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(0, 1),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.RETRY,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(0, 2),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.REOPEN,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(0, SkydiveVoiceRecoveryPolicy.ZERO_READ_RETRY_LIMIT),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.REOPEN,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(-6, 0),
        )
        assertEquals(
            SkydiveVoiceRecoveryPolicy.RecorderReadAction.ACCEPT,
            SkydiveVoiceRecoveryPolicy.recorderReadAction(640, 0),
        )
    }

    @Test fun recorderRecoveryBackoffIsExponentialAndBounded() {
        assertEquals(150L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(1))
        assertEquals(300L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(2))
        assertEquals(600L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(3))
        assertEquals(1_200L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(4))
        assertEquals(2_400L, SkydiveVoiceRecoveryPolicy.recorderRetryDelayMs(9))
    }

    @Test fun ttsWatchdogHasMinimumAndMaximumBounds() {
        assertEquals(2_800L, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(1))
        assertEquals(15_800L, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(55))
        assertEquals(90_000L, SkydiveVoiceRecoveryPolicy.ttsWatchdogDelayMs(500))
    }

    @Test fun bargeInAcceptsLoudPeaksOrSustainedModerateSpeechEnergy() {
        assertTrue(SkydiveVoiceRecoveryPolicy.shouldBargeIn(5_200, 100.0))
        assertTrue(SkydiveVoiceRecoveryPolicy.shouldBargeIn(2_600, 1_200.0))
        assertFalse(SkydiveVoiceRecoveryPolicy.shouldBargeIn(2_599, 2_000.0))
        assertFalse(SkydiveVoiceRecoveryPolicy.shouldBargeIn(3_000, 1_199.0))
    }
}
